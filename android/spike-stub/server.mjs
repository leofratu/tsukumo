import http from "node:http";
import os from "node:os";
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { execFileSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { RTCPeerConnection, RTCRtpCodecParameters } from "werift";
import {
  buildOggOpus,
  correlateBestOffset,
  decodeMulawBufferToPcm16Le,
  generateSyntheticClip,
  sha256Hex,
  writeWavHeader,
} from "./audio_analysis.mjs";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const RECORDINGS_DIR = path.join(__dirname, "recordings");

function listLanIpv4() {
  const result = [];
  const ifaces = os.networkInterfaces();
  for (const [name, entries] of Object.entries(ifaces)) {
    if (!entries) continue;
    for (const entry of entries) {
      if (entry.family === "IPv4" && !entry.internal) {
        result.push({ iface: name, address: entry.address });
      }
    }
  }
  return result;
}

const MAX_JSON_BODY_BYTES = 1024 * 1024;
const DEFAULT_SESSION_TTL_MS = 5 * 60 * 1000;

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    let failed = false;
    req.on("data", (c) => {
      if (failed) return;
      size += c.length;
      if (size > MAX_JSON_BODY_BYTES) {
        failed = true;
        const err = new Error("cuerpo JSON mayor que 1 MiB");
        err.statusCode = 413;
        reject(err);
        return;
      }
      chunks.push(c);
    });
    req.on("end", () => {
      if (failed) return;
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8")));
      } catch (err) {
        reject(err);
      }
    });
    req.on("error", (err) => {
      if (!failed) reject(err);
    });
  });
}

function sweepSessions(sessions, ttlMs) {
  const now = Date.now();
  for (const [id, session] of sessions) {
    if (now - session.createdAtMs > ttlMs) {
      session.pc.close().catch(() => {});
      sessions.delete(id);
      console.log(`[stub] sesion=${id} expirada`);
    }
  }
}

function writeJson(res, status, obj) {
  const payload = JSON.stringify(obj, null, 2);
  res.writeHead(status, {
    "Content-Type": "application/json; charset=utf-8",
    "Content-Length": Buffer.byteLength(payload),
  });
  res.end(payload);
}

function seqDistance16(prev, curr) {
  return (curr - prev + 65536) & 0xffff;
}

function analyzeRtpPackets(rawPackets, codec) {
  if (rawPackets.length === 0) {
    return {
      packets_received: 0,
      unique_packets: 0,
      seq_gaps: 0,
      seq_duplicates: 0,
      out_of_order: 0,
      timestamp_jumps: [],
      ordered: [],
    };
  }

  // Deduplica por numero de secuencia (ventana simple) y ordena en orden RTP.
  const seen = new Set();
  let duplicates = 0;
  let outOfOrder = 0;
  let lastRawSeq = null;
  const unique = [];

  for (const pkt of rawPackets) {
    if (seen.has(pkt.seq)) {
      duplicates++;
      continue;
    }
    seen.add(pkt.seq);
    if (lastRawSeq !== null) {
      const dist = seqDistance16(lastRawSeq, pkt.seq);
      if (dist > 32768) outOfOrder++;
    }
    lastRawSeq = pkt.seq;
    unique.push(pkt);
  }

  // Ordena tomando como base la primera secuencia recibida.
  const baseSeq = unique[0].seq;
  unique.sort((a, b) => {
    const da = (a.seq - baseSeq + 65536) & 0xffff;
    const db = (b.seq - baseSeq + 65536) & 0xffff;
    const sa = da > 32768 ? da - 65536 : da;
    const sb = db > 32768 ? db - 65536 : db;
    return sa - sb;
  });

  let seqGaps = 0;
  const tsDeltas = new Map();
  const timestampJumps = [];
  const expectedStep = codec === "pcmu" ? 160 : 960; // 20 ms a 8 kHz o 48 kHz

  for (let i = 1; i < unique.length; i++) {
    const prev = unique[i - 1];
    const curr = unique[i];
    const seqDelta = seqDistance16(prev.seq, curr.seq);
    if (seqDelta > 1) {
      seqGaps += seqDelta - 1;
    }
    const tsDelta = (curr.timestamp - prev.timestamp) >>> 0;
    tsDeltas.set(tsDelta, (tsDeltas.get(tsDelta) || 0) + 1);
    if (tsDelta !== expectedStep && tsDelta !== expectedStep / 2 && tsDelta !== expectedStep * 2) {
      timestampJumps.push({
        packet_index: i,
        seq: curr.seq,
        ts_delta: tsDelta,
        wall_delta_ms: Number((curr.receivedAtMs - prev.receivedAtMs).toFixed(2)),
      });
    }
  }

  const firstMs = unique[0].receivedAtMs;
  const lastMs = unique[unique.length - 1].receivedAtMs;
  const totalTsSpan = (unique[unique.length - 1].timestamp - unique[0].timestamp) >>> 0;

  return {
    packets_received: rawPackets.length,
    unique_packets: unique.length,
    seq_gaps: seqGaps,
    seq_duplicates: duplicates,
    out_of_order: outOfOrder,
    wall_span_ms: Number((lastMs - firstMs).toFixed(2)),
    rtp_timestamp_span: totalTsSpan,
    timestamp_delta_histogram: Object.fromEntries(tsDeltas),
    timestamp_jumps: timestampJumps.slice(0, 20),
    ordered: unique,
  };
}

function inspectOfferSdp(sdp) {
  const lines = String(sdp || "")
    .split(/\r?\n/)
    .map((l) => l.trim());
  let currentMedia = null;
  let hasAudio = false;
  let hasVideo = false;
  let videoSendOnly = false;
  let hasDataChannel = false;
  let iceCandidates = 0;

  for (const line of lines) {
    if (line.startsWith("m=")) {
      currentMedia = line.slice(2).split(" ")[0].toLowerCase();
      if (currentMedia === "audio") hasAudio = true;
      if (currentMedia === "video") hasVideo = true;
      if (currentMedia === "application" && line.toLowerCase().includes("webrtc-datachannel")) {
        hasDataChannel = true;
      }
    } else if (line === "a=sendonly" && currentMedia === "video") {
      videoSendOnly = true;
    } else if (line.startsWith("a=candidate:")) {
      iceCandidates++;
    }
  }

  return {
    has_audio: hasAudio,
    has_video: hasVideo,
    video_sendonly: videoSendOnly,
    has_datachannel: hasDataChannel,
    ice_candidates: iceCandidates,
  };
}

function analyzePcmuStream(orderedPackets, meta, clientBody, sessionDir) {
  const ulawAll = Buffer.concat(orderedPackets.map((p) => p.payload));
  const pcmAll = decodeMulawBufferToPcm16Le(ulawAll);
  const wavPath = path.join(sessionDir, "received-pcmu-8k.wav");
  fs.writeFileSync(wavPath, Buffer.concat([writeWavHeader(pcmAll.length, 8000, 1), pcmAll]));

  if (meta.clip_sent === false) {
    const expectedRingSamples =
      meta.expected_ring_samples ||
      Math.floor(((clientBody?.feeder?.ring_bytes_sent || 0) / 2));
    const expectedUlawSha =
      meta.expected_ring_ulaw_sha256 || clientBody?.feeder?.ring_ulaw_sha256 || null;
    const expectedPcmSha =
      meta.expected_ring_pcm_sha256 || clientBody?.feeder?.ring_sha256 || null;

    let drainUlawSha256 = null;
    let drainPcmSha256 = null;
    let exactUlawMatch = false;
    let exactPcmMatch = false;
    let matchedSamples = 0;
    let liveSamplesAfterDrain = 0;

    if (expectedRingSamples > 0 && ulawAll.length >= expectedRingSamples) {
      const sliceUlaw = ulawAll.subarray(0, expectedRingSamples);
      const slicePcm = decodeMulawBufferToPcm16Le(sliceUlaw);
      drainUlawSha256 = sha256Hex(sliceUlaw);
      drainPcmSha256 = sha256Hex(slicePcm);
      exactUlawMatch = expectedUlawSha ? drainUlawSha256 === expectedUlawSha : false;
      exactPcmMatch = expectedPcmSha ? drainPcmSha256 === expectedPcmSha : false;
      matchedSamples = expectedRingSamples;
      liveSamplesAfterDrain = ulawAll.length - expectedRingSamples;
    }

    return {
      codec: "pcmu",
      drain_mode: meta.drain_mode || "RING",
      total_samples_received: ulawAll.length,
      expected_drain_samples: expectedRingSamples,
      matched_drain_samples: matchedSamples,
      expected_drain_ulaw_sha256: expectedUlawSha,
      stub_drain_ulaw_sha256: drainUlawSha256,
      stub_drain_ulaw_sha256_matches: exactUlawMatch,
      expected_drain_pcm_sha256: expectedPcmSha,
      stub_drain_pcm_sha256: drainPcmSha256,
      stub_drain_pcm_sha256_matches: exactPcmMatch,
      live_samples_after_drain: liveSamplesAfterDrain,
      ring_buffer_complete:
        expectedRingSamples > 0 &&
        ulawAll.length >= expectedRingSamples &&
        (!expectedUlawSha || exactUlawMatch) &&
        (!expectedPcmSha || exactPcmMatch),
      wav_path: wavPath,
    };
  }

  const clip = generateSyntheticClip(8000, meta.drain_duration_ms || 4000, true);

  // Busca el inicio exacto del clip sintetico usando los primeros 32 bytes mu-law.
  const needle = clip.ulawBytes.subarray(0, 32);
  const startOffset = ulawAll.indexOf(needle);

  let matchedSamples = 0;
  let drainUlawSha256 = null;
  let drainPcmSha256 = null;
  let exactUlawMatch = false;
  let exactPcmMatch = false;
  let liveSamplesAfterDrain = 0;
  let firstMismatchIndex = -1;

  if (startOffset >= 0 && startOffset + clip.sampleCount <= ulawAll.length) {
    const sliceUlaw = ulawAll.subarray(startOffset, startOffset + clip.sampleCount);
    const slicePcm = decodeMulawBufferToPcm16Le(sliceUlaw);
    drainUlawSha256 = sha256Hex(sliceUlaw);
    drainPcmSha256 = sha256Hex(slicePcm);
    exactUlawMatch = drainUlawSha256 === clip.ulawSha256;
    exactPcmMatch = drainPcmSha256 === clip.pcmSha256;
    for (let i = 0; i < clip.sampleCount; i++) {
      if (sliceUlaw[i] === clip.ulawBytes[i]) {
        matchedSamples++;
      } else if (firstMismatchIndex < 0) {
        firstMismatchIndex = i;
      }
    }
    liveSamplesAfterDrain = ulawAll.length - (startOffset + clip.sampleCount);
  }

  return {
    codec: "pcmu",
    total_samples_received: ulawAll.length,
    leading_samples_before_clip: startOffset,
    expected_drain_samples: clip.sampleCount,
    matched_drain_samples: matchedSamples,
    first_mismatch_sample_index: firstMismatchIndex,
    expected_drain_ulaw_sha256: clip.ulawSha256,
    stub_drain_ulaw_sha256: drainUlawSha256,
    stub_drain_ulaw_sha256_matches: exactUlawMatch,
    expected_drain_pcm_sha256: clip.pcmSha256,
    stub_drain_pcm_sha256: drainPcmSha256,
    stub_drain_pcm_sha256_matches: exactPcmMatch,
    live_samples_after_drain: liveSamplesAfterDrain,
    wav_path: wavPath,
  };
}

function analyzeOpusStream(orderedPackets, meta, clientBody, rtpStats, sessionDir) {
  const oggBuf = buildOggOpus(orderedPackets, 48000, 1);
  const oggPath = path.join(sessionDir, "received.opus.ogg");
  const wavPath = path.join(sessionDir, "decoded-16k.wav");
  fs.writeFileSync(oggPath, oggBuf);

  let decodedSamples = 0;
  let corrResult = { bestLag: -1, correlation: 0, matchedSamples: 0 };
  let liveSamplesAfterDrain = 0;
  let ffmpegError = null;

  try {
    execFileSync(
      "ffmpeg",
      ["-y", "-loglevel", "error", "-i", oggPath, "-ar", "16000", "-ac", "1", "-c:a", "pcm_s16le", wavPath],
      { timeout: 15000 },
    );
    const wavBuf = fs.readFileSync(wavPath);
    const pcmData = wavBuf.subarray(44);
    decodedSamples = Math.floor(pcmData.length / 2);
    if (meta.clip_sent !== false) {
      const decodedInt16 = new Int16Array(decodedSamples);
      for (let i = 0; i < decodedSamples; i++) {
        decodedInt16[i] = pcmData.readInt16LE(i * 2);
      }
      const clip = generateSyntheticClip(16000, meta.drain_duration_ms || 4000, false);
      corrResult = correlateBestOffset(decodedInt16, clip.samples, 4800);
      if (corrResult.bestLag >= 0) {
        liveSamplesAfterDrain = Math.max(0, decodedSamples - (corrResult.bestLag + clip.sampleCount));
      }
    }
  } catch (err) {
    ffmpegError = err.message;
  }

  if (meta.clip_sent === false) {
    const expectedRingSamples = Math.floor((clientBody?.feeder?.ring_bytes_sent || 0) / 2);
    const expectedLiveSamples = Math.floor((clientBody?.feeder?.live_bytes_sent || 0) / 2);
    const expectedTotalSamples = expectedRingSamples + expectedLiveSamples;
    const ringComplete =
      expectedRingSamples > 0 &&
      decodedSamples >= expectedRingSamples - 320 &&
      rtpStats.seq_gaps === 0 &&
      rtpStats.seq_duplicates === 0;
    return {
      codec: "opus",
      drain_mode: meta.drain_mode || "RING",
      ogg_path: oggPath,
      wav_path: wavPath,
      decoded_total_samples_16k: decodedSamples,
      decoded_duration_ms: Number(((decodedSamples / 16000) * 1000).toFixed(1)),
      expected_ring_samples_16k: expectedRingSamples,
      expected_live_samples_16k: expectedLiveSamples,
      expected_total_samples_16k: expectedTotalSamples,
      ring_buffer_complete: ringComplete,
      ffmpeg_error: ffmpegError,
    };
  }

  return {
    codec: "opus",
    ogg_path: oggPath,
    wav_path: wavPath,
    decoded_total_samples_16k: decodedSamples,
    expected_drain_samples_16k: Math.floor(((meta.drain_duration_ms || 4000) * 16000) / 1000),
    drain_chirp_best_lag_samples: corrResult.bestLag,
    drain_chirp_matched_samples: corrResult.matchedSamples,
    drain_chirp_pearson_correlation: Number(corrResult.correlation.toFixed(4)),
    live_samples_after_drain_16k: liveSamplesAfterDrain,
    ffmpeg_error: ffmpegError,
  };
}

export async function startStubServer({
  host = "127.0.0.1",
  port = 8765,
  sessionTtlMs = DEFAULT_SESSION_TTL_MS,
} = {}) {
  fs.mkdirSync(RECORDINGS_DIR, { recursive: true });
  const sessions = new Map();
  const sweepTimer = setInterval(() => sweepSessions(sessions, sessionTtlMs), 30_000);
  sweepTimer.unref?.();

  const server = http.createServer(async (req, res) => {
    sweepSessions(sessions, sessionTtlMs);
    try {
      if (req.method === "GET" && req.url === "/health") {
        return writeJson(res, 200, { ok: true, active_sessions: sessions.size });
      }

      if (req.method === "POST" && req.url === "/offer") {
        const body = await readJsonBody(req);
        const codec = (body.codec || "opus").toLowerCase();
        const sessionId = `spike_${Date.now()}_${crypto.randomBytes(3).toString("hex")}`;

        const audioCodecs =
          codec === "pcmu"
            ? [
                new RTCRtpCodecParameters({
                  mimeType: "audio/PCMU",
                  clockRate: 8000,
                  channels: 1,
                  payloadType: 0,
                }),
              ]
            : [
                new RTCRtpCodecParameters({
                  mimeType: "audio/opus",
                  clockRate: 48000,
                  channels: 2,
                  payloadType: 111,
                }),
              ];

        const offerChecks = inspectOfferSdp(body.sdp);
        const videoCodecs = [
          new RTCRtpCodecParameters({
            mimeType: "video/H264",
            clockRate: 90000,
            payloadType: 102,
          }),
          new RTCRtpCodecParameters({
            mimeType: "video/VP8",
            clockRate: 90000,
            payloadType: 96,
          }),
        ];

        const pc = new RTCPeerConnection({
          codecs: { audio: audioCodecs, video: videoCodecs },
        });

        const session = {
          id: sessionId,
          codec,
          meta: body,
          offerChecks,
          dataChannel: {
            label: null,
            opened: false,
            messages_received: 0,
            started_event_sent: false,
          },
          pc,
          packets: [],
          createdAtMs: Date.now(),
        };
        sessions.set(sessionId, session);

        pc.ondatachannel = (ev) => {
          const dc = ev.channel;
          session.dataChannel.label = dc.label;
          const onOpen = () => {
            session.dataChannel.opened = true;
            if (dc.label === "oai-events" && !session.dataChannel.started_event_sent) {
              session.dataChannel.started_event_sent = true;
              try {
                dc.send(JSON.stringify({ type: "session.started", session_id: sessionId }));
              } catch {
                // ignore if closed concurrently
              }
            }
          };
          if (dc.readyState === "open") {
            onOpen();
          } else {
            dc.onopen = onOpen;
          }
          dc.onmessage = () => {
            session.dataChannel.messages_received++;
          };
        };

        pc.ontrack = (ev) => {
          const track = ev.track;
          if (track.kind !== "audio") return;
          track.onReceiveRtp.subscribe((rtp) => {
            session.packets.push({
              seq: rtp.header.sequenceNumber,
              timestamp: rtp.header.timestamp,
              payloadType: rtp.header.payloadType,
              marker: rtp.header.marker,
              payloadLen: rtp.payload.length,
              receivedAtMs: performance.now(),
              payload: Buffer.from(rtp.payload),
            });
          });
        };

        await pc.setRemoteDescription({ type: body.type || "offer", sdp: body.sdp });
        const answer = await pc.createAnswer();
        await pc.setLocalDescription(answer);

        if (pc.iceGatheringState !== "complete") {
          await new Promise((resolve) => {
            const timer = setTimeout(resolve, 3000);
            pc.iceGatheringStateChange.subscribe((st) => {
              if (st === "complete") {
                clearTimeout(timer);
                resolve();
              }
            });
          });
        }

        console.log(
          `[stub] sesion=${sessionId} codec=${codec} video=${offerChecks.has_video} dc=${offerChecks.has_datachannel} answer listo`,
        );
        return writeJson(res, 200, {
          session_id: sessionId,
          type: "answer",
          sdp: pc.localDescription.sdp,
          offer_checks: offerChecks,
        });
      }

      if (req.method === "POST" && req.url === "/complete") {
        const body = await readJsonBody(req);
        const session = sessions.get(body.session_id);
        if (!session) {
          return writeJson(res, 404, { error: "session_id no encontrado" });
        }
        // Espera breve para drenar ultimos paquetes RTP en transito.
        await new Promise((r) => setTimeout(r, 150));
        await session.pc.close();
        sessions.delete(session.id);

        const sessionDir = path.join(RECORDINGS_DIR, session.id);
        fs.mkdirSync(sessionDir, { recursive: true });

        const rtpStats = analyzeRtpPackets(session.packets, session.codec);
        const audioAnalysis =
          session.codec === "pcmu"
            ? analyzePcmuStream(rtpStats.ordered, session.meta, body, sessionDir)
            : analyzeOpusStream(rtpStats.ordered, session.meta, body, rtpStats, sessionDir);

        const summary = {
          session_id: session.id,
          codec: session.codec,
          offer_checks: session.offerChecks,
          datachannel: session.dataChannel,
          rtp: {
            packets_received: rtpStats.packets_received,
            unique_packets: rtpStats.unique_packets,
            seq_gaps: rtpStats.seq_gaps,
            seq_duplicates: rtpStats.seq_duplicates,
            out_of_order: rtpStats.out_of_order,
            wall_span_ms: rtpStats.wall_span_ms,
            rtp_timestamp_span: rtpStats.rtp_timestamp_span,
            timestamp_delta_histogram: rtpStats.timestamp_delta_histogram,
            timestamp_jumps: rtpStats.timestamp_jumps,
          },
          audio: audioAnalysis,
        };

        const reportPath = path.join(sessionDir, "report.json");
        fs.writeFileSync(
          reportPath,
          JSON.stringify({ stub: summary, client: body }, null, 2),
          "utf8",
        );
        summary.report_path = reportPath;

        console.log(
          `[stub] sesion=${session.id} completada: packets=${summary.rtp.unique_packets} gaps=${summary.rtp.seq_gaps} dups=${summary.rtp.seq_duplicates}`,
        );
        return writeJson(res, 200, summary);
      }

      writeJson(res, 404, { error: "ruta no encontrada" });
    } catch (err) {
      console.error("[stub] error:", err);
      if (!res.headersSent) {
        writeJson(res, err.statusCode || 500, { error: err.message });
      }
    }
  });

  await new Promise((resolve) => server.listen(port, host, resolve));
  const addr = server.address();
  const actualPort = typeof addr === "object" && addr ? addr.port : port;
  return {
    server,
    port: actualPort,
    lanAddresses: listLanIpv4(),
    close: () =>
      new Promise((resolve) => {
        for (const s of sessions.values()) {
          s.pc.close().catch(() => {});
        }
        sessions.clear();
        clearInterval(sweepTimer);
        server.close(() => resolve());
      }),
  };
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const portArgIdx = process.argv.indexOf("--port");
  const hostArgIdx = process.argv.indexOf("--host");
  const port = portArgIdx >= 0 ? Number(process.argv[portArgIdx + 1]) : 8765;
  if (hostArgIdx >= 0 && !process.argv[hostArgIdx + 1]) {
    console.error("Uso: node server.mjs --host <IP> [--port 8765]");
    process.exit(1);
  }
  const host = hostArgIdx >= 0 ? process.argv[hostArgIdx + 1] : "127.0.0.1";
  const instance = await startStubServer({ host, port });
  console.log(`[stub] escuchando en http://${host}:${instance.port}`);
  if (host === "127.0.0.1" || host === "localhost") {
    console.log("[stub] solo loopback. Para la tablet: node server.mjs --host <IP_LAN>");
  }
  if (host === "0.0.0.0") {
    console.log("[stub] 0.0.0.0 no tiene autenticacion. Mejor --host con la IP de la LAN.");
  }
  for (const ip of instance.lanAddresses) {
    console.log(`[stub] LAN (${ip.iface}): http://${ip.address}:${instance.port}`);
  }
}
