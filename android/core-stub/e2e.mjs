// Enrolar → guardar el texto cifrado → SSE → cortar el stub → reconectar.
// El layout AES-GCM (IV de 12 || ciphertext || tag) es el de AesGcmTokenCipher.
// El pin Java es SHA-256 del SubjectPublicKeyInfo, el de CertificatePin.

import { createCipheriv, createDecipheriv, createHash, randomBytes, X509Certificate } from 'node:crypto';
import { spawn, spawnSync, execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import https from 'node:https';

const here = path.dirname(fileURLToPath(import.meta.url));
const serverPath = path.join(here, 'server.mjs');
const VECTOR = 'IiIiIiIiIiIiIiIidpVkLTGIQRL6tIkjUDQr+V07Yuc=';
const INITIAL_MS = 1000;
const CAP_MS = 30000;

function fail(message) {
  process.stderr.write(`${message}\n`);
  process.exitCode = 1;
  throw new Error(message);
}

function assertLayout() {
  const key = Buffer.alloc(32, 0x11);
  const iv = Buffer.alloc(12, 0x22);
  const cipher = createCipheriv('aes-256-gcm', key, iv);
  const sealed = Buffer.concat([
    cipher.update(Buffer.from('abcd', 'utf8')),
    cipher.final(),
    cipher.getAuthTag(),
  ]);
  const payload = Buffer.concat([iv, sealed]).toString('base64');
  if (payload !== VECTOR) fail(`layout distinto: ${payload}`);
}

function seal(token) {
  const key = randomBytes(32);
  const iv = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', key, iv);
  const sealed = Buffer.concat([
    cipher.update(Buffer.from(token, 'utf8')),
    cipher.final(),
    cipher.getAuthTag(),
  ]);
  return { key, payload: Buffer.concat([iv, sealed]) };
}

function openToken(key, payload) {
  const iv = payload.subarray(0, 12);
  const tag = payload.subarray(payload.length - 16);
  const body = payload.subarray(12, payload.length - 16);
  const decipher = createDecipheriv('aes-256-gcm', key, iv);
  decipher.setAuthTag(tag);
  return Buffer.concat([decipher.update(body), decipher.final()]).toString('utf8');
}

function pinOfCert(cert) {
  const spki = cert.publicKey.export({ type: 'spki', format: 'der' });
  return `sha256/${createHash('sha256').update(spki).digest('base64')}`;
}

function pinOfDer(raw) {
  return pinOfCert(new X509Certificate(raw));
}

function javaPin(certPath) {
  const dir = mkdtempSync(path.join(tmpdir(), 'core-pin-'));
  const source = path.join(dir, 'PinOfCert.java');
  writeFileSync(source, `
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
public class PinOfCert {
  public static void main(String[] args) throws Exception {
    var factory = CertificateFactory.getInstance("X.509");
    var cert = (X509Certificate) factory.generateCertificate(new FileInputStream(args[0]));
    var digest = MessageDigest.getInstance("SHA-256").digest(cert.getPublicKey().getEncoded());
    System.out.print("sha256/" + Base64.getEncoder().encodeToString(digest));
  }
}
`);
  execFileSync('javac', [source], { cwd: dir });
  return execFileSync('java', ['-cp', dir, 'PinOfCert', certPath], { encoding: 'utf8' }).trim();
}

function run(args) {
  const child = spawn(process.execPath, [serverPath, ...args], { stdio: ['ignore', 'pipe', 'pipe'] });
  let out = '';
  let err = '';
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`el stub no arrancó\n${out}\n${err}`)), 20000);
    child.stdout.on('data', (chunk) => {
      out += chunk.toString('utf8');
      if (out.includes('listening=1\n')) {
        clearTimeout(timer);
        resolve(Object.fromEntries(out.trim().split('\n').map((line) => line.split(/=(.*)/s).slice(0, 2))));
      }
    });
    child.stderr.on('data', (chunk) => {
      err += chunk.toString('utf8');
    });
    child.on('exit', (code) => {
      if (!out.includes('listening=1\n')) {
        clearTimeout(timer);
        reject(new Error(`stub salió con ${code}\n${out}\n${err}`));
      }
    });
  });
  return { child, ready };
}

function stop(child) {
  if (child.exitCode !== null) return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(() => child.kill('SIGKILL'), 2000);
    child.once('exit', () => {
      clearTimeout(timer);
      resolve();
    });
    child.kill('SIGTERM');
  });
}

function request(url, { pin, token, timeoutMs }) {
  const target = new URL(url);
  return new Promise((resolve, reject) => {
    const headers = {};
    if (token) {
      headers.Authorization = `Bearer ${token}`;
      headers.Accept = 'text/event-stream';
      headers['Cache-Control'] = 'no-cache';
    }
    if (Object.keys(headers).some((name) => name.toLowerCase() === 'last-event-id')) {
      reject(new Error('el cliente no debe enviar Last-Event-ID'));
      return;
    }
    let settled = false;
    const fail = (error) => {
      if (settled) return;
      settled = true;
      reject(error);
    };
    const req = https.request(target, {
      method: 'GET',
      headers,
      rejectUnauthorized: false,
      timeout: timeoutMs,
      agent: new https.Agent({ keepAlive: false, maxCachedSessions: 0 }),
    }, (res) => {
      if (settled) {
        res.destroy();
        return;
      }
      settled = true;
      resolve(res);
    });
    req.on('socket', (socket) => {
      socket.once('secureConnect', () => {
        try {
          const peer = socket.getPeerX509Certificate();
          if (!peer) throw new Error('sin certificado del par');
          const actual = pinOfCert(peer);
          if (actual !== pin) throw new Error(`pin ${actual}`);
        } catch (error) {
          req.destroy();
          fail(error);
        }
      });
    });
    req.on('error', fail);
    req.end();
  });
}

function readBody(res) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    res.on('data', (chunk) => chunks.push(chunk));
    res.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')));
    res.on('error', reject);
  });
}

function readUntil(res, needle, timeoutMs) {
  return new Promise((resolve, reject) => {
    let buf = '';
    const timer = setTimeout(() => {
      res.destroy();
      reject(new Error(`no llegó ${JSON.stringify(needle)} en ${buf.slice(0, 120)}`));
    }, timeoutMs);
    res.on('data', (chunk) => {
      buf += chunk.toString('utf8');
      if (buf.includes(needle)) {
        clearTimeout(timer);
        resolve(buf);
      }
    });
    res.on('error', (error) => {
      clearTimeout(timer);
      reject(error);
    });
  });
}

function delayOf(step) {
  return Math.min(CAP_MS, INITIAL_MS * (2 ** step));
}

async function connectEvents(base, pin, token) {
  let last = null;
  for (let step = 0; step < 4; step += 1) {
    try {
      const res = await request(`${base}/v1/live/events`, { pin, token, timeoutMs: 5000 });
      if (res.statusCode === 401) fail('el token guardado recibió 401');
      if (res.statusCode !== 200) fail(`eventos ${res.statusCode}`);
      const body = await readUntil(res, ': heartbeat', 5000);
      res.destroy();
      return body;
    } catch (error) {
      last = error;
      await new Promise((resolve) => setTimeout(resolve, delayOf(step)));
    }
  }
  fail(`no reconectó: ${last}`);
}

function rejectsHost(args) {
  const result = spawnSync(process.execPath, [serverPath, ...args], {
    encoding: 'utf8',
    timeout: 5000,
  });
  if (result.status === 0 || result.error) {
    fail(`el stub aceptó ${args.join(' ') || '--host'} (${result.status}): ${result.stdout} ${result.stderr}`);
  }
}

async function expectWrongPin(url) {
  const bad = `sha256/${'A'.repeat(43)}=`;
  try {
    await request(url, { pin: bad, timeoutMs: 5000 });
  } catch (error) {
    if (String(error?.message || error).includes('pin ')) return;
    fail(`un pin incorrecto falló por otra causa: ${error?.message || error}`);
  }
  fail('un pin incorrecto llegó a Core');
}

async function main() {
  assertLayout();
  for (const host of [
    '0.0.0.0',
    '::',
    '::0',
    '0::',
    '::0:0',
    '0:0:0:0:0:0:0:0',
    '::ffff:0.0.0.0',
  ]) {
    rejectsHost(['--host', host]);
  }
  rejectsHost(['--host']);
  process.stdout.write('ok host\n');
  const dir = mkdtempSync(path.join(tmpdir(), 'core-stub-'));
  let child = null;
  try {
    const enrolled = spawn(process.execPath, [serverPath, '--enroll', 'tablet', '--data', dir], {
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    const enrollOut = await new Promise((resolve, reject) => {
      let out = '';
      let err = '';
      enrolled.stdout.on('data', (chunk) => { out += chunk; });
      enrolled.stderr.on('data', (chunk) => { err += chunk; });
      enrolled.on('exit', (code) => {
        if (code === 0) resolve(out);
        else reject(new Error(err || out || `enroll ${code}`));
      });
    });
    const token = enrollOut.match(/^token=([0-9a-f]{64})$/m)?.[1];
    if (!token) fail(`sin token\n${enrollOut}`);
    const devices = readFileSync(path.join(dir, 'devices.json'), 'utf8');
    if (devices.includes(token)) fail('devices.json guardó el token en claro');
    process.stdout.write('ok enrolar\n');

    const started = run(['--data', dir, '--port', '0', '--heartbeat-ms', '1000']);
    child = started.child;
    const info = await started.ready;
    if (!info.pin?.startsWith('sha256/')) fail(`sin pin: ${JSON.stringify(info)}`);
    const certPin = pinOfDer(readFileSync(path.join(dir, 'cert.pem')));
    if (certPin !== info.pin) fail('el pin anunciado no es el SPKI');
    const fromJava = javaPin(path.join(dir, 'cert.pem'));
    if (fromJava !== info.pin) fail(`Java ${fromJava} != stub ${info.pin}`);

    const sealed = seal(token);
    const file = [
      `url=${info.url}`,
      `pin=${info.pin}`,
      `token=${sealed.payload.toString('base64')}`,
      'revoked=0',
      '',
    ].join('\n');
    const savedPath = path.join(dir, 'core-enrollment.v1');
    writeFileSync(savedPath, file, { mode: 0o600 });
    const stored = readFileSync(savedPath, 'utf8');
    if (stored.includes(token)) fail('el archivo de enrolamiento tiene el token en claro');
    if (openToken(sealed.key, sealed.payload) !== token) fail('no se pudo abrir el token guardado');
    process.stdout.write('ok guardar\n');

    const health = await request(`${info.url}/v1/health`, { pin: info.pin, timeoutMs: 5000 });
    const healthBody = await readBody(health);
    if (health.statusCode !== 200 || !healthBody.includes('"ok":true')) {
      fail(`salud ${health.statusCode} ${healthBody}`);
    }
    await expectWrongPin(`${info.url}/v1/health`);
    process.stdout.write('ok pin\n');
    const wrong = await request(`${info.url}/v1/live/events`, {
      pin: info.pin,
      token: '00'.repeat(32),
      timeoutMs: 5000,
    });
    wrong.resume();
    if (wrong.statusCode !== 401) fail(`se esperaba 401 y llegó ${wrong.statusCode}`);

    const live = await request(`${info.url}/v1/live/events`, { pin: info.pin, token, timeoutMs: 5000 });
    if (live.statusCode !== 200) fail(`eventos ${live.statusCode}`);
    await readUntil(live, ': heartbeat', 5000);
    live.destroy();
    process.stdout.write('ok sse\n');

    await stop(child);
    child = null;
    process.stdout.write('ok corte\n');

    const reconnecting = connectEvents(info.url, info.pin, token);
    const again = run(['--data', dir, '--port', info.port, '--heartbeat-ms', '1000']);
    child = again.child;
    const second = await again.ready;
    if (second.pin !== info.pin) fail('el reinicio cambió el pin');
    await reconnecting;
    process.stdout.write('ok reconectar\n');
  } finally {
    if (child) await stop(child);
    rmSync(dir, { recursive: true, force: true });
  }
}

main().catch((error) => {
  if (!process.exitCode) process.exitCode = 1;
  if (error?.message) process.stderr.write(`${error.message}\n`);
});
