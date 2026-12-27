import assert from "node:assert/strict";
import { RTCPeerConnection, RTCRtpCodecParameters, MediaStreamTrack, RtpPacket, RtpHeader } from "werift";
import { startStubServer } from "./server.mjs";
import { generateSyntheticClip } from "./audio_analysis.mjs";

// Prueba local loopback WebRTC (PCMU bit-exacto) contra server.mjs en el Mac.
// Verifica negociacion SDP, transporte ICE/DTLS/SRTP, recepcion RTP, conteo de
// muestras, SHA-256 bit a bit de los 4 s y continuidad del traspaso sin huecos.

const stub = await startStubServer({ host: "127.0.0.1", port: 0 });
try {
  const baseUrl = `http://127.0.0.1:${stub.port}`;
  const clip = generateSyntheticClip(8000, 4000, true);
  assert.equal(clip.sampleCount, 32000);

  const pc = new RTCPeerConnection({
    codecs: {
      audio: [
        new RTCRtpCodecParameters({
          mimeType: "audio/PCMU",
          clockRate: 8000,
          channels: 1,
          payloadType: 0,
        }),
      ],
    },
  });

  const track = new MediaStreamTrack({ kind: "audio" });
  pc.addTransceiver(track, { direction: "sendrecv" });

  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  if (pc.iceGatheringState !== "complete") {
    await new Promise((resolve) => {
      const t = setTimeout(resolve, 2000);
      pc.iceGatheringStateChange.subscribe((st) => {
        if (st === "complete") {
          clearTimeout(t);
          resolve();
        }
      });
    });
  }

  const offerResp = await fetch(`${baseUrl}/offer`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      type: "offer",
      sdp: pc.localDescription.sdp,
      codec: "pcmu",
      sample_rate: 8000,
      drain_duration_ms: 4000,
      live_duration_ms: 1000,
      expected_drain_samples: clip.sampleCount,
      expected_drain_sha256: clip.pcmSha256,
      expected_drain_ulaw_sha256: clip.ulawSha256,
    }),
  });
  assert.equal(offerResp.status, 200);
  const answerJson = await offerResp.json();
  await pc.setRemoteDescription({ type: "answer", sdp: answerJson.sdp });

  await new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error("Timeout esperando ICE connected")), 8000);
    pc.connectionStateChange.subscribe((st) => {
      if (st === "connected") {
        clearTimeout(t);
        resolve();
      }
    });
  });

  // Envia 4 s (32 000 muestras = 200 paquetes de 160 muestras) + 1 s simulado en vivo (50 paquetes).
  const packetSamples = 160;
  let seq = 1000;
  let ts = 16000;
  const ssrc = 0x12345678;
  const liveUlaw = Buffer.alloc(8000, 0x7f); // 1 s de silencio/vivo simulado

  const fullUlaw = Buffer.concat([clip.ulawBytes, liveUlaw]);
  const totalPackets = fullUlaw.length / packetSamples;

  for (let i = 0; i < totalPackets; i++) {
    const payload = fullUlaw.subarray(i * packetSamples, (i + 1) * packetSamples);
    const header = new RtpHeader({
      version: 2,
      payloadType: 0,
      sequenceNumber: seq & 0xffff,
      timestamp: ts >>> 0,
      ssrc,
      marker: i === 0,
    });
    track.writeRtp(new RtpPacket(header, payload));
    seq++;
    ts += packetSamples;
    if (i % 25 === 0) {
      await new Promise((r) => setTimeout(r, 5));
    }
  }

  await new Promise((r) => setTimeout(r, 200));

  const completeResp = await fetch(`${baseUrl}/complete`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ session_id: answerJson.session_id }),
  });
  assert.equal(completeResp.status, 200);
  const summary = await completeResp.json();
  await pc.close();

  console.log("SELFTEST SUMMARY:", JSON.stringify(summary, null, 2));

  assert.equal(summary.rtp.unique_packets, 250);
  assert.equal(summary.rtp.seq_gaps, 0);
  assert.equal(summary.rtp.seq_duplicates, 0);
  assert.equal(summary.audio.leading_samples_before_clip, 0);
  assert.equal(summary.audio.matched_drain_samples, 32000);
  assert.equal(summary.audio.stub_drain_ulaw_sha256_matches, true);
  assert.equal(summary.audio.stub_drain_pcm_sha256_matches, true);
  assert.equal(summary.audio.live_samples_after_drain, 8000);

  // Prueba 2 (tarea 1.7): oferta Station con audio sendrecv, video sendonly,
  // canal de datos oai-events y verificacion completa del bufer del anillo.
  const pc17 = new RTCPeerConnection({
    codecs: {
      audio: [
        new RTCRtpCodecParameters({
          mimeType: "audio/PCMU",
          clockRate: 8000,
          channels: 1,
          payloadType: 0,
        }),
      ],
      video: [
        new RTCRtpCodecParameters({
          mimeType: "video/H264",
          clockRate: 90000,
          payloadType: 102,
        }),
      ],
    },
  });

  const dc17 = pc17.createDataChannel("oai-events");
  let startedEvent = null;
  const dcReady = new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error("Timeout esperando oai-events session.started")), 8000);
    dc17.onmessage = (ev) => {
      const parsed = JSON.parse(String(ev.data));
      if (parsed.type === "session.started") {
        startedEvent = parsed;
        clearTimeout(t);
        resolve();
      }
    };
  });

  const audioTrack17 = new MediaStreamTrack({ kind: "audio" });
  pc17.addTransceiver(audioTrack17, { direction: "sendrecv" });
  pc17.addTransceiver("video", { direction: "sendonly" });

  const offer17 = await pc17.createOffer();
  await pc17.setLocalDescription(offer17);
  if (pc17.iceGatheringState !== "complete") {
    await new Promise((resolve) => {
      const t = setTimeout(resolve, 2000);
      pc17.iceGatheringStateChange.subscribe((st) => {
        if (st === "complete") {
          clearTimeout(t);
          resolve();
        }
      });
    });
  }

  // Simula 200 ms pre-roll + 2000 ms de orden en el anillo (2200 ms @ 8 kHz = 17600 muestras).
  const ringClip = generateSyntheticClip(8000, 2200, true);
  assert.equal(ringClip.sampleCount, 17600);

  const offer17Resp = await fetch(`${baseUrl}/offer`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      type: "offer",
      sdp: pc17.localDescription.sdp,
      mode: "station",
      codec: "pcmu",
      sample_rate: 8000,
      drain_mode: "RING",
      clip_sent: false,
      include_video: true,
      pre_roll_ms: 200,
      expected_ring_samples: ringClip.sampleCount,
      expected_ring_ulaw_sha256: ringClip.ulawSha256,
      expected_ring_pcm_sha256: ringClip.pcmSha256,
    }),
  });
  assert.equal(offer17Resp.status, 200);
  const answer17 = await offer17Resp.json();
  assert.equal(answer17.offer_checks.has_audio, true);
  assert.equal(answer17.offer_checks.has_video, true);
  assert.equal(answer17.offer_checks.video_sendonly, true);
  assert.equal(answer17.offer_checks.has_datachannel, true);

  await pc17.setRemoteDescription({ type: "answer", sdp: answer17.sdp });
  await Promise.all([
    new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error("Timeout esperando ICE connected (1.7)")), 8000);
      pc17.connectionStateChange.subscribe((st) => {
        if (st === "connected") {
          clearTimeout(t);
          resolve();
        }
      });
    }),
    dcReady,
  ]);
  assert.equal(startedEvent.session_id, answer17.session_id);

  // Vacia los 2200 ms del anillo + 1000 ms en vivo (160 paquetes de 20 ms).
  const full17 = Buffer.concat([ringClip.ulawBytes, Buffer.alloc(8000, 0x7f)]);
  let seq17 = 2000;
  let ts17 = 32000;
  const ssrc17 = 0x22334455;
  for (let i = 0; i < full17.length / packetSamples; i++) {
    const payload = full17.subarray(i * packetSamples, (i + 1) * packetSamples);
    const header = new RtpHeader({
      version: 2,
      payloadType: 0,
      sequenceNumber: seq17 & 0xffff,
      timestamp: ts17 >>> 0,
      ssrc: ssrc17,
      marker: i === 0,
    });
    audioTrack17.writeRtp(new RtpPacket(header, payload));
    seq17++;
    ts17 += packetSamples;
    if (i % 25 === 0) {
      await new Promise((r) => setTimeout(r, 5));
    }
  }
  await new Promise((r) => setTimeout(r, 200));

  const complete17Resp = await fetch(`${baseUrl}/complete`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      session_id: answer17.session_id,
      feeder: {
        ring_bytes_sent: ringClip.pcmBytes.length,
        ring_sha256: ringClip.pcmSha256,
        ring_ulaw_sha256: ringClip.ulawSha256,
      },
    }),
  });
  assert.equal(complete17Resp.status, 200);
  const summary17 = await complete17Resp.json();
  await pc17.close();

  console.log("SELFTEST 1.7 SUMMARY:", JSON.stringify(summary17, null, 2));
  assert.equal(summary17.offer_checks.has_audio, true);
  assert.equal(summary17.offer_checks.has_video, true);
  assert.equal(summary17.offer_checks.video_sendonly, true);
  assert.equal(summary17.offer_checks.has_datachannel, true);
  assert.equal(summary17.datachannel.label, "oai-events");
  assert.equal(summary17.datachannel.opened, true);
  assert.equal(summary17.datachannel.started_event_sent, true);
  assert.equal(summary17.rtp.unique_packets, 160);
  assert.equal(summary17.rtp.seq_gaps, 0);
  assert.equal(summary17.rtp.seq_duplicates, 0);
  assert.equal(summary17.audio.matched_drain_samples, 17600);
  assert.equal(summary17.audio.stub_drain_ulaw_sha256_matches, true);
  assert.equal(summary17.audio.stub_drain_pcm_sha256_matches, true);
  assert.equal(summary17.audio.ring_buffer_complete, true);
  assert.equal(summary17.audio.live_samples_after_drain, 8000);

  const huge = await fetch(`${baseUrl}/offer`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: "x".repeat(1024 * 1024 + 8),
  });
  assert.equal(huge.status, 413);
  console.log("SELFTEST OK");
} finally {
  await stub.close();
}
