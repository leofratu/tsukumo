#!/usr/bin/env python3
"""Sintetiza «oye jarvis» y casi-aciertos con Piper, en local.

Voces: todas las españolas publicadas en rhasspy/piper-voices
(es_MX, es_ES y es_AR), incluidos los hablantes de las multihablante.
No usa ningún servicio de voz en línea.

Los wav quedan a 16 kHz, mono, 16 bit, en $JARVIS_WAKEWORD_DATA/work.
Un 10 % de los positivos, repartido por voz, va a heldout_positives y
no entra al entrenamiento.
"""

from __future__ import annotations

import io
import json
import wave
from pathlib import Path

import numpy as np
from piper_tts import PiperVoice, SynthesisConfig
from scipy.signal import resample_poly
from tqdm import tqdm

DATA = Path(
    __import__("os").environ.get(
        "JARVIS_WAKEWORD_DATA", "/tmp/orca-worker/jarvis-oye"
    )
)
VOICES = DATA / "voices"
WORK = DATA / "work"
TRAIN_POS = WORK / "generated_samples"
HOLDOUT_POS = WORK / "heldout_positives"
NEAR = WORK / "generated_nearmiss"
TARGET_RATE = 16000

# Velocidad (length_scale), semilla de ruido del generador y ancho de fonema.
LENGTH_SCALES = (0.70, 0.85, 0.95, 1.00, 1.10, 1.25, 1.40)
NOISE_SCALES = (0.333, 0.667, 1.0)
NOISE_W_SCALES = (0.4, 0.8, 1.2)

POSITIVE_TEXTS = (
    ("oye jarvis", 0.0),
    ("oye, jarvis", 0.0),
    ("oye jarvis,", 0.0),
    ("Oye Jarvis", 0.0),
    ("oye. jarvis", 0.20),
    ("oye. jarvis", 0.40),
)

NEAR_TEXTS = (
    "oye",
    "jarvis",
    "oye javier",
    "hey jarvis",
    "ok google",
    "hola",
    "buenos días",
    "gracias",
    "oye amigo",
    "qué hora es",
    "prende la luz",
    "apaga la tele",
    "cómo estás",
    "no sé",
    "está bien",
    "oye mira",
)
NEAR_LENGTHS = (0.85, 1.0, 1.25)
NEAR_NOISE = (0.667, 1.0)


def voice_paths() -> list[Path]:
    # es_MX primero, después el resto de las voces españolas del árbol.
    paths = sorted(VOICES.glob("*.onnx"))
    mx = [p for p in paths if p.name.startswith("es_MX")]
    rest = [p for p in paths if p not in mx]
    return mx + rest


def speakers_for(voice: PiperVoice) -> list[int | None]:
    count = int(voice.config.num_speakers or 1)
    if count <= 1:
        return [None]
    return list(range(count))


def to_pcm16k(chunks_pcm: np.ndarray, sample_rate: int) -> np.ndarray:
    if sample_rate == TARGET_RATE:
        return chunks_pcm
    # resample_poly trabaja en float. El entero se recupera al final.
    audio = chunks_pcm.astype(np.float32)
    converted = resample_poly(audio, TARGET_RATE, sample_rate)
    return np.clip(np.rint(converted), -32768, 32767).astype(np.int16)


def synthesize_one(voice: PiperVoice, text: str, config: SynthesisConfig) -> np.ndarray:
    buffer = io.BytesIO()
    with wave.open(buffer, "wb") as handle:
        voice.synthesize_wav(text, handle, syn_config=config)
    buffer.seek(0)
    with wave.open(buffer, "rb") as handle:
        rate = handle.getframerate()
        frames = handle.readframes(handle.getnframes())
    if not frames:
        return np.zeros(0, dtype=np.int16)
    pcm = np.frombuffer(frames, dtype=np.int16)
    return to_pcm16k(pcm, rate)


def write_wav(path: Path, pcm: np.ndarray) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(TARGET_RATE)
        handle.writeframes(pcm.tobytes())


def main() -> None:
    voices = voice_paths()
    if not voices:
        raise SystemExit(
            f"no hay voces en {VOICES}: hace falta al menos un .onnx antes de sintetizar"
        )
    TRAIN_POS.mkdir(parents=True, exist_ok=True)
    HOLDOUT_POS.mkdir(parents=True, exist_ok=True)
    NEAR.mkdir(parents=True, exist_ok=True)
    manifest = []
    failures = []

    for model_path in voices:
        try:
            voice = PiperVoice.load(model_path)
        except Exception as exc:  # una voz rota no debe tirar el resto
            failures.append({"voice": model_path.name, "error": str(exc)})
            print(f"FALLO al cargar {model_path.name}: {exc}")
            continue
        voice_id = model_path.stem
        per_voice = 0
        jobs = []
        for speaker in speakers_for(voice):
            for text, pause in POSITIVE_TEXTS:
                for length in LENGTH_SCALES:
                    for noise in NOISE_SCALES:
                        for noise_w in NOISE_W_SCALES:
                            jobs.append((speaker, text, pause, length, noise, noise_w))
        for speaker, text, pause, length, noise, noise_w in tqdm(
            jobs, desc=voice_id
        ):
            config = SynthesisConfig(
                speaker_id=speaker,
                length_scale=length,
                noise_scale=noise,
                noise_w_scale=noise_w,
                sentence_silence=pause,
            )
            try:
                pcm = synthesize_one(voice, text, config)
            except Exception as exc:
                failures.append(
                    {"voice": voice_id, "text": text, "error": str(exc)}
                )
                continue
            rms = float(np.sqrt(np.mean(pcm.astype(np.float32) ** 2))) if pcm.size else 0.0
            if pcm.size < TARGET_RATE // 5 or pcm.size > TARGET_RATE * 6 or rms < 200:
                failures.append(
                    {
                        "voice": voice_id,
                        "text": text,
                        "error": f"clip inutil n={pcm.size} rms={rms:.0f}",
                    }
                )
                continue
            # 10 % de reserva, estable dentro de cada voz.
            held = per_voice % 10 == 0
            folder = HOLDOUT_POS if held else TRAIN_POS
            name = (
                f"{voice_id}_spk{0 if speaker is None else speaker}"
                f"_{per_voice:05d}.wav"
            )
            write_wav(folder / name, pcm)
            manifest.append(
                {
                    "file": str(folder / name),
                    "kind": "positive",
                    "split": "heldout" if held else "train",
                    "voice": voice_id,
                    "speaker": speaker,
                    "text": text,
                    "length_scale": length,
                    "noise_scale": noise,
                    "noise_w_scale": noise_w,
                    "sentence_silence": pause,
                }
            )
            per_voice += 1
        del voice

        # Casi-aciertos con la misma voz. Todos van a entrenamiento.
        voice = PiperVoice.load(model_path)
        near_index = 0
        for speaker in speakers_for(voice):
            for text in NEAR_TEXTS:
                for length in NEAR_LENGTHS:
                    for noise in NEAR_NOISE:
                        config = SynthesisConfig(
                            speaker_id=speaker,
                            length_scale=length,
                            noise_scale=noise,
                            noise_w_scale=0.8,
                            sentence_silence=0.0,
                        )
                        try:
                            pcm = synthesize_one(voice, text, config)
                        except Exception as exc:
                            failures.append(
                                {"voice": voice_id, "text": text, "error": str(exc)}
                            )
                            continue
                        rms = float(np.sqrt(np.mean(pcm.astype(np.float32) ** 2))) if pcm.size else 0.0
                        if pcm.size < TARGET_RATE // 10 or rms < 200:
                            continue
                        name = (
                            f"{voice_id}_spk{0 if speaker is None else speaker}"
                            f"_near_{near_index:05d}.wav"
                        )
                        write_wav(NEAR / name, pcm)
                        manifest.append(
                            {
                                "file": str(NEAR / name),
                                "kind": "nearmiss",
                                "split": "train",
                                "voice": voice_id,
                                "speaker": speaker,
                                "text": text,
                                "length_scale": length,
                                "noise_scale": noise,
                            }
                        )
                        near_index += 1
        del voice

    manifest_path = WORK / "manifest.jsonl"
    with manifest_path.open("w", encoding="utf-8") as handle:
        for row in manifest:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")
    counts = {
        "train_positives": sum(1 for row in manifest if row["split"] == "train" and row["kind"] == "positive"),
        "heldout_positives": sum(1 for row in manifest if row["split"] == "heldout"),
        "nearmiss": sum(1 for row in manifest if row["kind"] == "nearmiss"),
        "failures": failures,
    }
    (WORK / "synth_counts.json").write_text(
        json.dumps(counts, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps({k: counts[k] for k in counts if k != "failures"}, indent=2))
    print(f"fallos: {len(failures)}")


if __name__ == "__main__":
    main()
