// Prueba local de Core: enrolar, pin SPKI (incluido Java), SSE y una sesión
// contra un OpenAI falso, y otra contra un Gemini falso con la luz configurada.
// No llama a la API real ni a Home Assistant.
// El layout AES-GCM (IV de 12 || ciphertext || tag) es el de AesGcmTokenCipher.

import { createCipheriv, createDecipheriv, createHash, randomBytes, X509Certificate } from 'node:crypto';
import { spawn, spawnSync, execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, writeFileSync, rmSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import https from 'node:https';

const here = path.dirname(fileURLToPath(import.meta.url));
const python = path.join(here, '.venv/bin/python');
const fakePath = path.join(here, 'e2e_fake.py');
const VECTOR = 'IiIiIiIiIiIiIiIidpVkLTGIQRL6tIkjUDQr+V07Yuc=';
const INITIAL_MS = 1000;
const CAP_MS = 30000;
const OPENAI_KEY = 'sk-e2e-jarvis-core-DO-NOT-LEAK-4c91';
const GEMINI_KEY = 'AIza-e2e-jarvis-gemini-DO-NOT-LEAK';
const HA_TOKEN = 'ha-e2e-jarvis-core-DO-NOT-LEAK-77ab';
const OFFER = [
  'v=0',
  'o=- 1 1 IN IP4 127.0.0.1',
  's=-',
  't=0 0',
  'm=audio 9 UDP/TLS/RTP/SAVPF 111',
  '',
].join('\r\n');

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
  try {
    execFileSync('javac', [source], { cwd: dir });
    return execFileSync('java', ['-cp', dir, 'PinOfCert', certPath], { encoding: 'utf8' }).trim();
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

function tomlString(value) {
  return `'${String(value).replaceAll("'", "''")}'`;
}

function writeConfig(dir, { dataDir, openaiUrl }) {
  const secrets = path.join(dir, 'secrets');
  mkdirSync(secrets, { recursive: true });
  mkdirSync(dataDir, { recursive: true });
  writeFileSync(path.join(secrets, 'openai_key'), `${OPENAI_KEY}\n`, { mode: 0o600 });
  writeFileSync(path.join(secrets, 'ha_token'), `${HA_TOKEN}\n`, { mode: 0o600 });
  const configPath = path.join(dir, 'config.toml');
  writeFileSync(configPath, `
[server]
host = '127.0.0.1'
port = 0
data_dir = ${tomlString(dataDir)}
heartbeat_ms = 1000

[live]
provider = 'openai'

[openai]
key_file = ${tomlString(path.join(secrets, 'openai_key'))}
base_url = ${tomlString(openaiUrl)}
voice = 'luciernaga'
max_seconds = 120
attach_backoff_ms = [0, 0, 0]

[home_assistant]
url = 'http://127.0.0.1:9'
token_file = ${tomlString(path.join(secrets, 'ha_token'))}
control_flag_entity = 'input_boolean.asistente_control'
timeout_seconds = 5

[luces]
living = 'switch.ejemplo_living'
cocina = 'switch.ejemplo_cocina'
dormitorio = 'switch.ejemplo_dormitorio'

[budget]
day_limit_usd = '2'
total_limit_usd = '20'
timezone = 'America/Santiago'

[sideband]
settle_ms = 0
max_wait_ms = 0
`);
  return configPath;
}

function run(args) {
  const child = spawn(python, ['-m', 'nucleo', ...args], {
    cwd: here,
    stdio: ['ignore', 'pipe', 'pipe'],
  });
  let out = '';
  let err = '';
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`Core no arrancó\n${out}\n${err}`)), 20000);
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
        reject(new Error(`Core salió con ${code}\n${out}\n${err}`));
      }
    });
  });
  return {
    child,
    ready,
    captured() {
      return out + err;
    },
  };
}

function startFake(args = []) {
  const child = spawn(python, [fakePath, ...args], { cwd: here, stdio: ['ignore', 'pipe', 'pipe'] });
  let out = '';
  let err = '';
  const ready = new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`el falso no arrancó\n${out}\n${err}`)), 20000);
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
        reject(new Error(`el falso salió con ${code}\n${out}\n${err}`));
      }
    });
  });
  return { child, ready };
}

function stop(child) {
  if (!child || child.exitCode !== null) return Promise.resolve();
  return new Promise((resolve) => {
    const timer = setTimeout(() => child.kill('SIGKILL'), 2000);
    child.once('exit', () => {
      clearTimeout(timer);
      resolve();
    });
    child.kill('SIGTERM');
  });
}

function request(url, { pin, token, method = 'GET', body = null, timeoutMs }) {
  const target = new URL(url);
  return new Promise((resolve, reject) => {
    const headers = {};
    if (token) headers.Authorization = `Bearer ${token}`;
    if (method === 'GET' && token) {
      headers.Accept = 'text/event-stream';
      headers['Cache-Control'] = 'no-cache';
    }
    if (body !== null) {
      headers['Content-Type'] = 'application/json';
      headers['Content-Length'] = Buffer.byteLength(body);
    }
    if (Object.keys(headers).some((name) => name.toLowerCase() === 'last-event-id')) {
      reject(new Error('el cliente no debe enviar Last-Event-ID'));
      return;
    }
    let settled = false;
    const failRequest = (error) => {
      if (settled) return;
      settled = true;
      reject(error);
    };
    const req = https.request(target, {
      method,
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
          failRequest(error);
        }
      });
    });
    req.on('error', failRequest);
    if (body !== null) req.write(body);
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
  const result = spawnSync(python, ['-m', 'nucleo', ...args], {
    cwd: here,
    encoding: 'utf8',
    timeout: 20000,
  });
  if (result.status === 0 || result.error) {
    fail(`Core aceptó ${args.join(' ') || '--host'} (${result.status})`);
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

function assertNoSecrets(label, text) {
  if (text.includes(OPENAI_KEY) || text.includes(GEMINI_KEY) || text.includes(HA_TOKEN)) {
    fail(`un secreto apareció en ${label}`);
  }
}

function writeGeminiConfig(dir, { dataDir, upstream }) {
  const secrets = path.join(dir, 'secrets');
  mkdirSync(secrets, { recursive: true });
  mkdirSync(dataDir, { recursive: true });
  writeFileSync(path.join(secrets, 'gemini_key'), `${GEMINI_KEY}\n`, { mode: 0o600 });
  writeFileSync(path.join(secrets, 'ha_token'), `${HA_TOKEN}\n`, { mode: 0o600 });
  const configPath = path.join(dir, 'config.toml');
  writeFileSync(configPath, `
[server]
host = '127.0.0.1'
port = 0
data_dir = ${tomlString(dataDir)}
heartbeat_ms = 1000

[live]
provider = 'gemini'

[gemini]
key_file = ${tomlString(path.join(secrets, 'gemini_key'))}
base_url = ${tomlString(upstream)}
model = 'gemini-live-1'
voice = 'Fola'
language = 'es-MX'
max_seconds = 120
thinking_level = 'minimal'

[home_assistant]
url = ${tomlString(upstream)}
token_file = ${tomlString(path.join(secrets, 'ha_token'))}
control_flag_entity = 'input_boolean.asistente_control'
timeout_seconds = 5

[luces]
living = 'switch.ejemplo_living'
cocina = 'switch.ejemplo_cocina'
dormitorio = 'switch.ejemplo_dormitorio'

[budget]
day_limit_usd = '2'
total_limit_usd = '20'
timezone = 'America/Santiago'
`);
  return configPath;
}

async function enrollTablet(dataDir) {
  const enrolled = spawn(python, ['-m', 'nucleo', '--enroll', 'tablet', '--data', dataDir], {
    cwd: here,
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
  if (!token) fail('sin token');
  return { token, enrollOut };
}

async function geminiScenario() {
  const dir = mkdtempSync(path.join(tmpdir(), 'nucleo-e2e-gemini-'));
  const dataDir = path.join(dir, 'data');
  let child = null;
  let fake = null;
  try {
    const startedFake = startFake(['gemini']);
    fake = startedFake.child;
    const fakeInfo = await startedFake.ready;
    if (!fakeInfo.url?.startsWith('http://127.0.0.1:')) fail('el falso de gemini no publicó su url');
    const configPath = writeGeminiConfig(dir, { dataDir, upstream: fakeInfo.url });
    const { token, enrollOut } = await enrollTablet(dataDir);
    assertNoSecrets('el enrolamiento de gemini', enrollOut);

    const started = run(['--config', configPath, '--host', '127.0.0.1', '--port', '0', '--heartbeat-ms', '1000']);
    child = started.child;
    const info = await started.ready;
    const session = await request(`${info.url}/v1/live/session`, {
      pin: info.pin,
      token,
      method: 'POST',
      body: JSON.stringify({ mode: 'station', offer_sdp: OFFER, client_version: 'e2e' }),
      timeoutMs: 10000,
    });
    const sessionText = await readBody(session);
    if (session.statusCode !== 201) fail(`sesión gemini ${session.statusCode} ${sessionText}`);
    const payload = JSON.parse(sessionText);
    if (payload.provider !== 'gemini') fail('provider inesperado');
    const geminiId = 'v1_Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12Ab12xyz';
    if (payload.session_id !== geminiId) fail('session_id de gemini inesperado');
    if (payload.answer_sdp !== 'v=0\r\ns=gemini-answer\r\n') fail('answer_sdp de gemini inesperado');
    if (payload.max_seconds !== 120) fail('max_seconds de gemini inesperado');
    if (payload.renewable !== true) fail('la sesión de gemini debería ser renovable');
    if (!sessionText.includes('"budget_remaining_usd": 1.896500')) {
      fail(`budget_remaining_usd de gemini inesperado: ${sessionText}`);
    }
    assertNoSecrets('la respuesta de gemini', sessionText);
    const budget = readFileSync(path.join(dataDir, 'budget.json'), 'utf8');
    if (!budget.includes('0.103500')) fail('la reserva de gemini no quedó en el presupuesto');
    assertNoSecrets('budget.json de gemini', budget);

    const renew = await request(`${info.url}/v1/live/session/${payload.session_id}/renew`, {
      pin: info.pin,
      token,
      method: 'POST',
      body: JSON.stringify({}),
      timeoutMs: 10000,
    });
    const renewText = await readBody(renew);
    if (renew.statusCode !== 200) fail(`renovación ${renew.statusCode} ${renewText}`);
    if (JSON.parse(renewText).max_seconds !== 120) fail(`renovación inesperada: ${renewText}`);
    const budgetAfterRenew = readFileSync(path.join(dataDir, 'budget.json'), 'utf8');
    if (!budgetAfterRenew.includes('0.103500')) fail('la renovación temprana no debía cobrar');
    assertNoSecrets('la renovación', renewText);

    const tool = await request(`${info.url}/v1/live/session/${payload.session_id}/tool`, {
      pin: info.pin,
      token,
      method: 'POST',
      body: JSON.stringify({
        call_id: 'call_1',
        name: 'luz',
        arguments: { area: 'living', estado: 'off' },
      }),
      timeoutMs: 10000,
    });
    const toolText = await readBody(tool);
    if (tool.statusCode !== 200) fail(`herramienta ${tool.statusCode} ${toolText}`);
    const toolBody = JSON.parse(toolText);
    if (toolBody.is_error !== false) fail('la luz debería confirmarse');
    if (toolBody.result !== 'Listo, apagué la luz del living.') fail(`resultado inesperado: ${toolText}`);
    assertNoSecrets('la herramienta', toolText);
    assertNoSecrets('la salida de gemini', started.captured());
    process.stdout.write('ok gemini\n');
  } finally {
    if (child) await stop(child);
    if (fake) await stop(fake);
    rmSync(dir, { recursive: true, force: true });
  }
}

async function main() {
  assertLayout();
  const dir = mkdtempSync(path.join(tmpdir(), 'nucleo-e2e-'));
  const dataDir = path.join(dir, 'data');
  const configPath = writeConfig(dir, { dataDir, openaiUrl: 'http://127.0.0.1:9' });
  let child = null;
  let fake = null;
  try {
    for (const host of [
      '0.0.0.0',
      '::',
      '::0',
      '0::',
      '::0:0',
      '0:0:0:0:0:0:0:0',
      '::ffff:0.0.0.0',
    ]) {
      rejectsHost(['--config', configPath, '--host', host]);
    }
    rejectsHost(['--config', configPath, '--host']);
    process.stdout.write('ok host\n');

    const startedFake = startFake();
    fake = startedFake.child;
    const fakeInfo = await startedFake.ready;
    if (!fakeInfo.url?.startsWith('http://127.0.0.1:')) fail('el falso no publicó su url');
    writeConfig(dir, { dataDir, openaiUrl: fakeInfo.url });

    const enrolled = spawn(python, ['-m', 'nucleo', '--enroll', 'tablet', '--data', dataDir], {
      cwd: here,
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
    if (!token) fail('sin token');
    const devices = readFileSync(path.join(dataDir, 'devices.json'), 'utf8');
    if (devices.includes(token)) fail('devices.json guardó el token en claro');
    assertNoSecrets('el enrolamiento', enrollOut + devices);
    process.stdout.write('ok enrolar\n');

    const started = run(['--config', configPath, '--host', '127.0.0.1', '--port', '0', '--heartbeat-ms', '1000']);
    child = started.child;
    const info = await started.ready;
    if (!info.pin?.startsWith('sha256/')) fail('sin pin');
    const certPin = pinOfDer(readFileSync(path.join(dataDir, 'cert.pem')));
    if (certPin !== info.pin) fail('el pin anunciado no es el SPKI');
    const fromJava = javaPin(path.join(dataDir, 'cert.pem'));
    if (fromJava !== info.pin) fail('Java no coincide con el pin anunciado');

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
    const healthJson = JSON.parse(healthBody);
    if (health.statusCode !== 200 || healthJson.ok !== true) {
      fail(`salud ${health.statusCode}`);
    }
    await expectWrongPin(`${info.url}/v1/health`);
    process.stdout.write('ok pin\n');
    const wrong = await request(`${info.url}/v1/live/events`, {
      pin: info.pin,
      token: '00'.repeat(32),
      timeoutMs: 5000,
    });
    const wrongBody = await readBody(wrong);
    if (wrong.statusCode !== 401) fail(`se esperaba 401 y llegó ${wrong.statusCode}`);
    assertNoSecrets('el 401', wrongBody);

    const live = await request(`${info.url}/v1/live/events`, { pin: info.pin, token, timeoutMs: 5000 });
    if (live.statusCode !== 200) fail(`eventos ${live.statusCode}`);
    const sse = await readUntil(live, ': heartbeat', 5000);
    live.destroy();
    assertNoSecrets('el sse', sse);
    process.stdout.write('ok sse\n');

    const sessionBody = JSON.stringify({
      mode: 'station',
      offer_sdp: OFFER,
      client_version: 'e2e',
    });
    const session = await request(`${info.url}/v1/live/session`, {
      pin: info.pin,
      token,
      method: 'POST',
      body: sessionBody,
      timeoutMs: 10000,
    });
    const sessionText = await readBody(session);
    if (session.statusCode !== 201) fail(`sesión ${session.statusCode}`);
    const payload = JSON.parse(sessionText);
    if (payload.session_id !== 'live_e2e_1') fail('session_id inesperado');
    if (payload.answer_sdp !== 'v=0\r\ns=answer\r\n') fail('answer_sdp inesperado');
    if (payload.max_seconds !== 120) fail('max_seconds inesperado');
    if (!sessionText.includes('"budget_remaining_usd": 1.887500')) {
      fail('budget_remaining_usd inesperado');
    }
    assertNoSecrets('la respuesta de sesión', sessionText);
    const budget = readFileSync(path.join(dataDir, 'budget.json'), 'utf8');
    if (!budget.includes('0.112500')) fail('la reserva no quedó en el presupuesto');
    assertNoSecrets('budget.json', budget);
    assertNoSecrets('la salida de Core', started.captured());
    process.stdout.write('ok sesion\n');

    await stop(child);
    child = null;
    process.stdout.write('ok corte\n');

    const reconnecting = connectEvents(info.url, info.pin, token);
    const again = run([
      '--config', configPath,
      '--host', '127.0.0.1',
      '--port', info.port,
      '--heartbeat-ms', '1000',
    ]);
    child = again.child;
    const second = await again.ready;
    if (second.pin !== info.pin) fail('el reinicio cambió el pin');
    await reconnecting;
    assertNoSecrets('el reinicio', again.captured());
    process.stdout.write('ok reconectar\n');
    await geminiScenario();
  } finally {
    if (child) await stop(child);
    if (fake) await stop(fake);
    rmSync(dir, { recursive: true, force: true });
  }
}

main().catch((error) => {
  if (!process.exitCode) process.exitCode = 1;
  if (error?.message) process.stderr.write(`${error.message}\n`);
});
