// Stub local de Core para la tarea 1.6.
//
//   node server.mjs --enroll "Nombre" [--data dir]
//   node server.mjs --revoke "Nombre" [--data dir]
//   node server.mjs [--port 8443] [--data dir] [--heartbeat-ms 15000]
//   node server.mjs --host 192.168.1.20
//
// Escucha en 127.0.0.1 salvo que se pase --host con una sola dirección.
// Rechaza toda dirección no especificada, en IPv4 y en IPv6. El certificado
// autofirmado queda en --data (no se versiona) para que un reinicio conserve
// el pin. El token de 32 bytes se imprime una sola vez, en hex; en disco solo
// está el SHA-256 de esos bytes.

import { createHash, randomBytes, timingSafeEqual, X509Certificate } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import { createServer } from 'node:https';
import { existsSync, mkdirSync, readFileSync, writeFileSync, chmodSync, rmSync } from 'node:fs';
import { isIP } from 'node:net';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i += 1) {
    const arg = argv[i];
    if (!arg.startsWith('--')) {
      throw new Error(`argumento inesperado: ${arg}`);
    }
    const key = arg.slice(2);
    const next = argv[i + 1];
    if (next === undefined || next.startsWith('--')) {
      out[key] = true;
    } else {
      out[key] = next;
      i += 1;
    }
  }
  return out;
}

function dataDir(args) {
  return path.resolve(args.data ?? path.join(here, 'data'));
}

function devicesPath(dir) {
  return path.join(dir, 'devices.json');
}

function loadDevices(dir) {
  const file = devicesPath(dir);
  if (!existsSync(file)) return [];
  const parsed = JSON.parse(readFileSync(file, 'utf8'));
  if (!Array.isArray(parsed.devices)) throw new Error('devices.json inválido');
  return parsed.devices;
}

function saveDevices(dir, devices) {
  mkdirSync(dir, { recursive: true });
  const file = devicesPath(dir);
  writeFileSync(file, `${JSON.stringify({ devices }, null, 2)}\n`, { mode: 0o600 });
  chmodSync(file, 0o600);
}

function assertName(name) {
  if (typeof name !== 'string' || name.trim() === '' || /[\r\n]/.test(name)) {
    throw new Error('falta el nombre del dispositivo');
  }
  return name.trim();
}

function enroll(dir, name) {
  const deviceName = assertName(name);
  const devices = loadDevices(dir);
  if (devices.some((device) => device.name === deviceName)) {
    throw new Error(`ya existe un dispositivo llamado ${deviceName}`);
  }
  const token = randomBytes(32).toString('hex');
  const tokenSha = createHash('sha256').update(Buffer.from(token, 'hex')).digest('hex');
  devices.push({ name: deviceName, token_sha256: tokenSha });
  saveDevices(dir, devices);
  process.stdout.write(`token=${token}\nname=${deviceName}\n`);
}

function revoke(dir, name) {
  const deviceName = assertName(name);
  const devices = loadDevices(dir);
  const next = devices.filter((device) => device.name !== deviceName);
  if (next.length === devices.length) {
    throw new Error(`no existe ${deviceName}`);
  }
  saveDevices(dir, next);
  process.stdout.write(`revoked=${deviceName}\n`);
}

function expandIpv6(host) {
  let text = host.toLowerCase().split('%')[0];
  const mapped = text.match(/^(.*:)(\d{1,3}(?:\.\d{1,3}){3})$/);
  if (mapped) {
    const parts = mapped[2].split('.').map((part) => Number(part));
    if (parts.some((part) => !Number.isInteger(part) || part > 255)) return null;
    const hi = ((parts[0] << 8) | parts[1]).toString(16);
    const lo = ((parts[2] << 8) | parts[3]).toString(16);
    text = `${mapped[1]}${hi}:${lo}`;
  }
  const halves = text.split('::');
  if (halves.length > 2) return null;
  const head = halves[0] === '' ? [] : halves[0].split(':');
  const tail = halves.length === 1 ? [] : (halves[1] === '' ? [] : halves[1].split(':'));
  if (halves.length === 1 && head.length !== 8) return null;
  const missing = 8 - head.length - tail.length;
  if (missing < 0) return null;
  const full = halves.length === 1 ? head : [...head, ...Array(missing).fill('0'), ...tail];
  if (full.length !== 8) return null;
  const words = full.map((part) => (/^[0-9a-f]{1,4}$/.test(part) ? Number.parseInt(part, 16) : Number.NaN));
  if (words.some((word) => Number.isNaN(word))) return null;
  return words;
}

function isUnspecified(host) {
  const version = isIP(host);
  if (version === 4) return host.split('.').every((part) => Number(part) === 0);
  if (version !== 6) return false;
  const words = expandIpv6(host);
  if (!words) return true;
  if (words.every((word) => word === 0)) return true;
  return words[0] === 0 && words[1] === 0 && words[2] === 0 && words[3] === 0
    && words[4] === 0 && words[5] === 0xffff && words[6] === 0 && words[7] === 0;
}

function assertHost(host) {
  if (typeof host !== 'string' || isUnspecified(host)) {
    throw new Error('no se escucha en todas las interfaces; pasa una sola dirección con --host');
  }
  if (isIP(host) === 0 && !/^[A-Za-z0-9.-]+$/.test(host)) {
    throw new Error(`host inválido: ${host}`);
  }
  return host;
}

function formatHost(host) {
  return host.includes(':') ? `[${host}]` : host;
}

function pinOfPem(pem) {
  const cert = new X509Certificate(pem);
  const spki = cert.publicKey.export({ type: 'spki', format: 'der' });
  return `sha256/${createHash('sha256').update(spki).digest('base64')}`;
}

function ensureCert(dir, host) {
  const certPath = path.join(dir, 'cert.pem');
  const keyPath = path.join(dir, 'key.pem');
  if (existsSync(certPath) && existsSync(keyPath)) {
    return { certPath, keyPath };
  }
  rmSync(certPath, { force: true });
  rmSync(keyPath, { force: true });
  mkdirSync(dir, { recursive: true });
  const san = isIP(host) !== 0 ? `IP:${host}` : `DNS:${host}`;
  const generated = spawnSync('openssl', [
    'req', '-x509', '-newkey', 'rsa:2048',
    '-keyout', keyPath,
    '-out', certPath,
    '-days', '3650',
    '-nodes',
    '-subj', `/CN=${host}`,
    '-addext', `subjectAltName=${san}`,
  ], { stdio: ['ignore', 'ignore', 'pipe'] });
  if (generated.status !== 0 || !existsSync(certPath) || !existsSync(keyPath)) {
    const detail = generated.stderr ? generated.stderr.toString('utf8').trim() : '';
    throw new Error(detail || 'openssl no pudo crear el certificado');
  }
  chmodSync(keyPath, 0o600);
  return { certPath, keyPath };
}

function authorized(header, devices) {
  const match = /^Bearer ([0-9a-f]{64})$/.exec(header ?? '');
  if (!match) return false;
  const digest = createHash('sha256').update(Buffer.from(match[1], 'hex')).digest();
  let ok = false;
  for (const device of devices) {
    let stored;
    try {
      stored = Buffer.from(device.token_sha256, 'hex');
    } catch {
      continue;
    }
    if (stored.length !== digest.length) continue;
    if (timingSafeEqual(digest, stored)) ok = true;
  }
  return ok;
}

function reject(res) {
  res.writeHead(401, {
    'Content-Type': 'text/plain; charset=utf-8',
    'Cache-Control': 'no-store',
    Connection: 'close',
  });
  res.end('unauthorized\n');
}

function start(args) {
  const dir = dataDir(args);
  const host = assertHost(args.host ?? '127.0.0.1');
  const port = args.port === undefined ? 8443 : Number(args.port);
  if (!Number.isInteger(port) || port < 0 || port > 65535) {
    throw new Error('puerto inválido');
  }
  const heartbeatMs = args['heartbeat-ms'] === undefined ? 15_000 : Number(args['heartbeat-ms']);
  if (!Number.isInteger(heartbeatMs) || heartbeatMs < 200) {
    throw new Error('heartbeat-ms tiene que ser un entero >= 200');
  }
  const { certPath, keyPath } = ensureCert(dir, host);
  const pin = pinOfPem(readFileSync(certPath));
  const server = createServer({
    key: readFileSync(keyPath),
    cert: readFileSync(certPath),
    minVersion: 'TLSv1.2',
  }, (req, res) => {
    const pathname = new URL(req.url ?? '/', 'https://core.local').pathname;
    if (req.method === 'GET' && pathname === '/v1/health') {
      res.writeHead(200, {
        'Content-Type': 'application/json; charset=utf-8',
        'Cache-Control': 'no-store',
      });
      res.end('{"ok":true,"version":"stub","openai":"stub","home_assistant":"stub"}\n');
      return;
    }
    if (req.method === 'GET' && pathname === '/v1/live/events') {
      // Last-Event-ID se ignora: este canal no repite eventos.
      if (!authorized(req.headers.authorization, loadDevices(dir))) {
        reject(res);
        return;
      }
      res.writeHead(200, {
        'Content-Type': 'text/event-stream; charset=utf-8',
        'Cache-Control': 'no-cache, no-transform',
        Connection: 'keep-alive',
        'X-Accel-Buffering': 'no',
      });
      const beat = () => {
        res.write(': heartbeat\n\n');
      };
      beat();
      const timer = setInterval(beat, heartbeatMs);
      res.on('close', () => clearInterval(timer));
      return;
    }
    res.writeHead(404, { 'Content-Type': 'text/plain; charset=utf-8' });
    res.end('not found\n');
  });
  server.requestTimeout = 0;
  server.timeout = 0;
  server.listen(port, host, () => {
    const bound = server.address().port;
    process.stdout.write(
      `pin=${pin}\nurl=https://${formatHost(host)}:${bound}\nport=${bound}\nlistening=1\n`,
    );
  });
}

function main() {
  const args = parseArgs(process.argv.slice(2));
  const dir = dataDir(args);
  if (args.enroll) {
    enroll(dir, args.enroll === true ? '' : String(args.enroll));
    return;
  }
  if (args.revoke) {
    revoke(dir, args.revoke === true ? '' : String(args.revoke));
    return;
  }
  start(args);
}

const invokedPath = process.argv[1] ? path.resolve(process.argv[1]) : '';
if (invokedPath === fileURLToPath(import.meta.url)) {
  try {
    main();
  } catch (error) {
    process.stderr.write(`${error.message}\n`);
    process.exit(1);
  }
}
