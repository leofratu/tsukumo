import crypto from "node:crypto";

// Implementacion bit-exacta respecto a MulawCodec.kt y g711.h de libwebrtc.

const ULAW_BIAS = 0x84;

function topBit(bits) {
  if (bits === 0) return -1;
  return 31 - Math.clz32(bits >>> 0);
}

export function encodeMulaw(sample) {
  let linear = sample;
  let mask;
  if (linear < 0) {
    linear = ULAW_BIAS - linear - 1;
    mask = 0x7f;
  } else {
    linear = ULAW_BIAS + linear;
    mask = 0xff;
  }
  const seg = topBit(linear | 0xff) - 7;
  const uVal =
    seg >= 8
      ? 0x7f ^ mask
      : ((seg << 4) | ((linear >> (seg + 3)) & 0x0f)) ^ mask;
  return uVal & 0xff;
}

export function decodeMulaw(ulaw) {
  const inverted = ~ulaw & 0xff;
  const t = (((inverted & 0x0f) << 3) + ULAW_BIAS) << ((inverted & 0x70) >> 4);
  return (inverted & 0x80) !== 0 ? ULAW_BIAS - t : t - ULAW_BIAS;
}

export function sha256Hex(buf) {
  return crypto.createHash("sha256").update(buf).digest("hex");
}

export function generateSyntheticClip(sampleRate = 16000, durationMs = 4000, ulawQuantized = false) {
  const totalSamples = Math.floor((sampleRate * durationMs) / 1000);
  const durationSec = durationMs / 1000;
  const f0 = 300.0;
  const f1 = 2400.0;
  const rate = (f1 - f0) / durationSec;
  const amp = 12000.0;

  const pcm = Buffer.alloc(totalSamples * 2);
  const ulaw = Buffer.alloc(totalSamples);
  const samples = new Int16Array(totalSamples);

  for (let i = 0; i < totalSamples; i++) {
    const t = i / sampleRate;
    const phase = 2.0 * Math.PI * (f0 * t + 0.5 * rate * t * t);
    let raw = Math.round(amp * Math.cos(phase));
    if (raw > 32767) raw = 32767;
    if (raw < -32768) raw = -32768;
    const enc = encodeMulaw(raw);
    const val = ulawQuantized ? decodeMulaw(enc) : raw;
    ulaw[i] = encodeMulaw(val);
    samples[i] = val;
    pcm.writeInt16LE(val, i * 2);
  }

  return {
    sampleRate,
    durationMs,
    sampleCount: totalSamples,
    pcmBytes: pcm,
    ulawBytes: ulaw,
    samples,
    pcmSha256: sha256Hex(pcm),
    ulawSha256: sha256Hex(ulaw),
  };
}

export function decodeMulawBufferToPcm16Le(ulawBuf) {
  const pcm = Buffer.alloc(ulawBuf.length * 2);
  for (let i = 0; i < ulawBuf.length; i++) {
    pcm.writeInt16LE(decodeMulaw(ulawBuf[i]), i * 2);
  }
  return pcm;
}

export function writeWavHeader(dataBytes, sampleRate, channels = 1) {
  const header = Buffer.alloc(44);
  header.write("RIFF", 0);
  header.writeUInt32LE(36 + dataBytes, 4);
  header.write("WAVE", 8);
  header.write("fmt ", 12);
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(channels, 22);
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(sampleRate * channels * 2, 28);
  header.writeUInt16LE(channels * 2, 32);
  header.writeUInt16LE(16, 34);
  header.write("data", 36);
  header.writeUInt32LE(dataBytes, 40);
  return header;
}

// Empaquetador minimo RFC 7845 Ogg-Opus para decodificar paquetes RTP Opus con ffmpeg.
const OGG_CRC_TABLE = new Uint32Array(256);
for (let i = 0; i < 256; i++) {
  let r = i << 24;
  for (let j = 0; j < 8; j++) {
    r = (r & 0x80000000) !== 0 ? ((r << 1) ^ 0x04c11db7) >>> 0 : (r << 1) >>> 0;
  }
  OGG_CRC_TABLE[i] = r >>> 0;
}

function oggCrc(buf) {
  let crc = 0;
  for (let i = 0; i < buf.length; i++) {
    crc = ((crc << 8) ^ OGG_CRC_TABLE[((crc >>> 24) ^ buf[i]) & 0xff]) >>> 0;
  }
  return crc >>> 0;
}

function makeOggPage(headerType, granulePos, serial, seqNo, payload) {
  const segments = [];
  let rem = payload.length;
  while (rem >= 255) {
    segments.push(255);
    rem -= 255;
  }
  segments.push(rem);

  const page = Buffer.alloc(27 + segments.length + payload.length);
  page.write("OggS", 0);
  page[4] = 0; // version
  page[5] = headerType;
  page.writeBigInt64LE(BigInt(granulePos), 6);
  page.writeUInt32LE(serial >>> 0, 14);
  page.writeUInt32LE(seqNo >>> 0, 18);
  page.writeUInt32LE(0, 22); // CRC placeholder
  page[26] = segments.length;
  for (let i = 0; i < segments.length; i++) {
    page[27 + i] = segments[i];
  }
  payload.copy(page, 27 + segments.length);
  page.writeUInt32LE(oggCrc(page), 22);
  return page;
}

export function buildOggOpus(rtpPackets, sampleRate = 48000, channels = 1) {
  const serial = 0x4a415256;
  const pages = [];
  let seq = 0;

  // Pagina 0: OpusHead (RFC 7845)
  const head = Buffer.alloc(19);
  head.write("OpusHead", 0);
  head[8] = 1; // version
  head[9] = channels;
  head.writeUInt16LE(312, 10); // pre-skip estandar 6.5 ms a 48 kHz
  head.writeUInt32LE(sampleRate, 12);
  head.writeInt16LE(0, 16); // gain
  head[18] = 0; // channel mapping family
  pages.push(makeOggPage(0x02, 0n, serial, seq++, head));

  // Pagina 1: OpusTags
  const vendor = Buffer.from("tsukumo-spike-stub");
  const tags = Buffer.alloc(8 + 4 + vendor.length + 4);
  tags.write("OpusTags", 0);
  tags.writeUInt32LE(vendor.length, 8);
  vendor.copy(tags, 12);
  tags.writeUInt32LE(0, 12 + vendor.length);
  pages.push(makeOggPage(0x00, 0n, serial, seq++, tags));

  let granule = 0n;
  for (let i = 0; i < rtpPackets.length; i++) {
    const pkt = rtpPackets[i];
    const step = i > 0 ? BigInt((pkt.timestamp - rtpPackets[i - 1].timestamp) >>> 0) : 960n;
    const clampedStep = step > 0n && step <= 2880n ? step : 960n;
    granule += clampedStep;
    const isLast = i === rtpPackets.length - 1;
    pages.push(makeOggPage(isLast ? 0x04 : 0x00, granule, serial, seq++, pkt.payload));
  }

  return Buffer.concat(pages);
}

/**
 * Busca el mejor desplazamiento (en muestras) de `refSamples` dentro de
 * `decodedSamples` alrededor de [0, maxLag] y devuelve correlacion de Pearson.
 */
export function correlateBestOffset(decodedSamples, refSamples, maxLag = 3200) {
  const n = Math.min(refSamples.length, decodedSamples.length);
  if (n < 160) {
    return { bestLag: -1, correlation: 0, matchedSamples: 0 };
  }
  const limitLag = Math.min(maxLag, Math.max(0, decodedSamples.length - refSamples.length));
  // Barrido grueso cada 8 muestras, luego refinamiento exacto +-16 muestras.
  const evalLen = Math.min(refSamples.length, 16000);
  let coarseLag = 0;
  let coarseBest = -2;
  for (let lag = 0; lag <= limitLag; lag += 8) {
    const c = pearson(decodedSamples, lag, refSamples, 0, evalLen);
    if (c > coarseBest) {
      coarseBest = c;
      coarseLag = lag;
    }
  }
  let bestLag = coarseLag;
  let bestCorr = -2;
  const lo = Math.max(0, coarseLag - 16);
  const hi = Math.min(limitLag, coarseLag + 16);
  for (let lag = lo; lag <= hi; lag++) {
    const c = pearson(decodedSamples, lag, refSamples, 0, evalLen);
    if (c > bestCorr) {
      bestCorr = c;
      bestLag = lag;
    }
  }
  const fullLen = Math.min(refSamples.length, decodedSamples.length - bestLag);
  const fullCorr = pearson(decodedSamples, bestLag, refSamples, 0, fullLen);
  return { bestLag, correlation: fullCorr, matchedSamples: fullLen };
}

function pearson(a, aOff, b, bOff, len) {
  let sumA = 0;
  let sumB = 0;
  for (let i = 0; i < len; i++) {
    sumA += a[aOff + i];
    sumB += b[bOff + i];
  }
  const meanA = sumA / len;
  const meanB = sumB / len;
  let num = 0;
  let denA = 0;
  let denB = 0;
  for (let i = 0; i < len; i++) {
    const da = a[aOff + i] - meanA;
    const db = b[bOff + i] - meanB;
    num += da * db;
    denA += da * da;
    denB += db * db;
  }
  const den = Math.sqrt(denA * denB);
  return den > 0 ? num / den : 0;
}
