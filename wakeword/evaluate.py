#!/usr/bin/env python3
"""Puntúa wavs con el mismo frontal y la misma ventana que la app.

Entrada int8 [1, 3, 40], salida uint8. Cada 3 cuadros de 10 ms corre el
modelo. La detección usa la media de las últimas 5 probabilidades, igual
que WakeWordDecision(windowSize=5).

Informa la tasa de rechazo en los positivos sintéticos reservados, el pico
del wav en $JARVIS_WAKE_NEGATIVE_WAV, y los wav del dueño si ya están en
$JARVIS_WAKEWORD_DATA/owner (oye-*.wav trae la frase, neg-*.wav no).
Esos wav no se usan para entrenar.

Además parte cada wav del dueño en tomas por energía. De cada toma da el
pico de la media móvil de 5 y si la decisión de la app (ventana 5,
refractario de 2 s) dispara a 0,97, 0,98 y 0,99.
"""

from __future__ import annotations

import json
import os
import wave
from pathlib import Path

import numpy as np
from pymicro_features import MicroFrontend

DATA = Path(os.environ.get("JARVIS_WAKEWORD_DATA", "/tmp/orca-worker/jarvis-oye"))
OWNER = DATA / "owner"
NEGATIVE_ENV = "JARVIS_WAKE_NEGATIVE_WAV"
MODEL = DATA / "work" / "trained_models" / "oye_jarvis" / "tflite_stream_state_internal_quant" / "stream_state_internal_quant.tflite"
STRIDE = 3
WINDOW = 5
TARGET_RATE = 16000
# WakeWordModel.samplesPerInference: el modelo come 3 cuadros de 160 muestras.
SAMPLES_PER_INFERENCE = STRIDE * 160
# WakeWordDecision.DEFAULT_REFRACTORY_SAMPLES: 2 s a 16 kHz.
REFRACTORY_SAMPLES = 2 * TARGET_RATE
FRAME_S = 0.02
MERGE_GAP_S = 0.40
MIN_UTTERANCE_S = 0.40
# En oye-2-far los segundos 1 a 5 son ruido de manipular el teléfono.
HANDLING_UNTIL_S = 6.0
# La probabilidad sube después de que la energía de la frase ya bajó.
SCORE_TAIL_S = 1.25


def require_negative_wav() -> Path:
    """Ruta del wav negativo. Hace falta en la evaluación completa."""
    raw = os.environ.get(NEGATIVE_ENV, "").strip()
    if not raw:
        raise SystemExit(
            f"{NEGATIVE_ENV} no está definida. "
            "Hace falta la ruta del wav negativo para esta evaluación."
        )
    path = Path(raw)
    if not path.is_file():
        raise SystemExit(f"{NEGATIVE_ENV} no es un archivo: {path}")
    return path


def load_pcm(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as handle:
        rate = handle.getframerate()
        channels = handle.getnchannels()
        width = handle.getsampwidth()
        frames = handle.readframes(handle.getnframes())
    if width != 2:
        raise ValueError(f"{path} no es PCM 16 bit")
    pcm = np.frombuffer(frames, dtype=np.int16)
    if channels > 1:
        pcm = pcm.reshape(-1, channels).mean(axis=1).astype(np.int16)
    if rate != TARGET_RATE:
        # Import tardío: evaluar no exige scipy si el wav ya está a 16 kHz.
        from scipy.signal import resample_poly

        audio = resample_poly(pcm.astype(np.float32), TARGET_RATE, rate)
        pcm = np.clip(np.rint(audio), -32768, 32767).astype(np.int16)
    return pcm


def with_stream_context(pcm: np.ndarray) -> np.ndarray:
    """Antepone silencio para que la frase quede al final, como en el entrenamiento.

    El modelo ve la frase al final de una ventana de ~3 s. Un wav corto, solo
    con las dos palabras, no llena ese contexto y la probabilidad se queda
    baja aunque la frase esté. La app siempre tiene audio antes.
    """
    lead = np.zeros(TARGET_RATE * 2, dtype=np.int16)
    tail = np.zeros(int(TARGET_RATE * 0.4), dtype=np.int16)
    return np.concatenate([lead, pcm, tail])


def interpreter(model_path: Path):
    try:
        from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        from tensorflow.lite import Interpreter
    engine = Interpreter(model_path=str(model_path))
    engine.allocate_tensors()
    return engine


def stream_probabilities(model_path: Path, pcm: np.ndarray) -> tuple[list[float], list[float]]:
    """Probabilidad de cada inferencia y el segundo de audio en que sale."""
    engine = interpreter(model_path)
    input_detail = engine.get_input_details()[0]
    output_detail = engine.get_output_details()[0]
    scale, zero = input_detail["quantization"]
    out_scale, out_zero = output_detail["quantization"]
    frontend = MicroFrontend()
    pending = []
    probabilities: list[float] = []
    times: list[float] = []
    audio = pcm.tobytes()
    offset = 0
    chunk = 320  # 10 ms a 16 kHz, 16 bit
    while offset + chunk <= len(audio):
        produced = frontend.process_samples(audio[offset : offset + chunk])
        offset += produced.samples_read * 2
        if not produced.features:
            continue
        frame = np.asarray(produced.features, dtype=np.float32).reshape(-1, 40)
        pending.append(frame)
        stacked = np.concatenate(pending, axis=0)
        if stacked.shape[0] < STRIDE:
            continue
        pending.clear()
        # El frontal a veces entrega más de un cuadro. El modelo come de a 3
        # y el resto queda para la siguiente invocación, como el buffer de la app.
        used = 0
        while stacked.shape[0] - used >= STRIDE:
            window = stacked[used : used + STRIDE][None, :, :]
            used += STRIDE
            quantized = np.clip(np.rint(window / scale + zero), -128, 127).astype(np.int8)
            engine.set_tensor(input_detail["index"], quantized)
            engine.invoke()
            raw = engine.get_tensor(output_detail["index"]).astype(np.float32)
            probabilities.append(float((raw.reshape(-1)[0] - out_zero) * out_scale))
            times.append((offset / 2) / TARGET_RATE)
        if used < stacked.shape[0]:
            pending.append(stacked[used:])
    return probabilities, times


def window_averages(probabilities: list[float]) -> np.ndarray:
    series = np.asarray(probabilities, dtype=np.float32)
    if series.size == 0:
        return series
    if series.size < WINDOW:
        return np.asarray([float(series.mean())], dtype=np.float32)
    return np.convolve(series, np.ones(WINDOW, dtype=np.float32) / WINDOW, mode="valid")


def sliding_peaks(model_path: Path, pcm: np.ndarray) -> dict:
    probabilities, _times = stream_probabilities(model_path, pcm)
    if not probabilities:
        return {"peak": 0.0, "windows": 0, "detected_at": {}}
    moving = window_averages(probabilities)
    peak = float(moving.max())
    peaks = {}
    for cutoff in (0.5, 0.8, 0.9, 0.95, 0.97, 0.99):
        peaks[f"{cutoff:.2f}"] = bool(peak >= cutoff)
    return {"peak": peak, "windows": int(moving.size), "detected_at": peaks}


def decision_fire_indices(probabilities: list[float], threshold: float) -> list[int]:
    """Misma regla que WakeWordDecision(ventana 5, refractario 32000 muestras).

    Cada probabilidad descuenta SAMPLES_PER_INFERENCE (480), que es lo que
    WakeWordModel.accept pasa a la decisión. Mientras queda refractario la
    probabilidad se tira, igual que accept().
    """
    fires: list[int] = []
    window: list[float] = []
    refractory = 0
    for index, probability in enumerate(probabilities):
        if refractory > 0:
            refractory = max(0, refractory - SAMPLES_PER_INFERENCE)
            continue
        if len(window) == WINDOW:
            del window[0]
        window.append(float(probability))
        if len(window) < WINDOW:
            continue
        average = sum(window) / WINDOW
        if average >= threshold:
            fires.append(index)
            window.clear()
            refractory = REFRACTORY_SAMPLES
    return fires


def check_decision_replica() -> None:
    """El segundo disparo cae 72 inferencias después del primero (2,16 s)."""
    fires = decision_fire_indices([0.99] * 200, 0.9)
    if fires[:2] != [4, 76]:
        raise RuntimeError(f"la réplica de WakeWordDecision no cuadra: {fires[:4]}")


def segment_utterances(pcm: np.ndarray) -> list[dict]:
    """Corta por energía: une huecos cortos y descarta clics de menos de 0,4 s."""
    frame = int(TARGET_RATE * FRAME_S)
    if len(pcm) < frame:
        return []
    count = 1 + (len(pcm) - frame) // frame
    rms = np.empty(count, dtype=np.float32)
    for index in range(count):
        piece = pcm[index * frame : index * frame + frame].astype(np.float32)
        rms[index] = np.sqrt(np.mean(piece * piece) + 1e-8)
    floor = float(np.percentile(rms, 20))
    threshold = max(floor * 5.0, 80.0)
    active = rms >= threshold
    max_gap = int(round(MERGE_GAP_S / FRAME_S))
    min_len = int(round(MIN_UTTERANCE_S / FRAME_S))
    filled = active.copy()
    index = 0
    while index < len(filled):
        if filled[index]:
            index += 1
            continue
        end = index
        while end < len(filled) and not filled[end]:
            end += 1
        if index > 0 and filled[index - 1] and end < len(filled) and (end - index) <= max_gap:
            filled[index:end] = True
        index = end
    segments = []
    index = 0
    while index < len(filled):
        if not filled[index]:
            index += 1
            continue
        end = index
        while end < len(filled) and filled[end]:
            end += 1
        if end - index >= min_len:
            segments.append(
                {
                    "start": round(index * FRAME_S, 2),
                    "end": round(end * FRAME_S, 2),
                    "rms_peak": float(rms[index:end].max()),
                }
            )
        index = end
    return segments


def classify_segment(filename: str, segment: dict, median_long_peak: float) -> str:
    duration = segment["end"] - segment["start"]
    if filename.startswith("oye-"):
        if filename == "oye-2-far.wav" and segment["start"] < HANDLING_UNTIL_S:
            return "handling"
        # Un clic suave al final de oye-1 no es una de las ocho frases.
        if duration < 0.70 and segment["rms_peak"] < 0.40 * median_long_peak:
            return "ruido"
        return "oye"
    return "negativo"


def peak_in_range(
    averages: np.ndarray,
    times: list[float],
    start: float,
    end: float,
) -> float:
    if averages.size == 0 or not times:
        return 0.0
    offset = WINDOW - 1 if len(times) >= WINDOW else 0
    best = 0.0
    for index, value in enumerate(averages):
        when = times[min(index + offset, len(times) - 1)]
        if start <= when < end:
            best = max(best, float(value))
    return best


def owner_utterances(model_path: Path = MODEL) -> dict:
    """Una fila por toma del dueño, con el pico de ventana 5 y la decisión real."""
    check_decision_replica()
    rows = []
    cutoffs = (0.97, 0.98, 0.99)
    if not OWNER.is_dir():
        return {"rows": rows, "counts": {}}
    for path in sorted(OWNER.glob("*.wav")):
        pcm = load_pcm(path)
        probabilities, times = stream_probabilities(model_path, pcm)
        averages = window_averages(probabilities)
        fire_indexes = {
            f"{cutoff:.2f}": decision_fire_indices(probabilities, cutoff) for cutoff in cutoffs
        }
        segments = segment_utterances(pcm)
        long_peaks = [
            segment["rms_peak"]
            for segment in segments
            if segment["end"] - segment["start"] >= 0.70
        ]
        median_long = float(np.median(long_peaks)) if long_peaks else 0.0
        for index, segment in enumerate(segments):
            following = segments[index + 1]["start"] if index + 1 < len(segments) else segment["end"] + 1.0
            tail = min(SCORE_TAIL_S, max(0.0, following - segment["end"] - 0.05))
            score_end = segment["end"] + tail
            role = classify_segment(path.name, segment, median_long)
            fires = {}
            n_fires = {}
            for key, indexes in fire_indexes.items():
                hits = [
                    hit for hit in indexes if segment["start"] <= times[hit] < score_end
                ]
                fires[key] = bool(hits)
                n_fires[key] = len(hits)
            rows.append(
                {
                    "file": path.name,
                    "start": segment["start"],
                    "end": segment["end"],
                    "score_end": round(score_end, 3),
                    "role": role,
                    "rms_peak": round(segment["rms_peak"], 1),
                    "peak": round(peak_in_range(averages, times, segment["start"], score_end), 4),
                    "fires": fires,
                    "n_fires": n_fires,
                }
            )
        file_rows = [row for row in rows if row["file"] == path.name and row["end"] is not None]
        oye_ranges = [
            (row["start"], row["score_end"]) for row in file_rows if row["role"] == "oye"
        ]
        for key, indexes in fire_indexes.items():
            for hit in indexes:
                when = times[hit]
                if any(start <= when < end for start, end in oye_ranges):
                    continue
                covered = any(
                    row["start"] <= when < row["score_end"] for row in file_rows if row["role"] != "oye"
                )
                if covered:
                    continue
                rows.append(
                    {
                        "file": path.name,
                        "start": round(when, 2),
                        "end": None,
                        "score_end": None,
                        "role": "fuera",
                        "rms_peak": None,
                        "peak": None,
                        "fires": {name: name == key for name in (f"{cutoff:.2f}" for cutoff in cutoffs)},
                        "n_fires": {
                            name: 1 if name == key else 0
                            for name in (f"{cutoff:.2f}" for cutoff in cutoffs)
                        },
                    }
                )
    targets = [row for row in rows if row["role"] == "oye"]
    # Eventos de la decisión que no caen en una toma «oye» (ruido, tele, hey).
    false_fires = {
        f"{cutoff:.2f}": sum(
            row["n_fires"][f"{cutoff:.2f}"] for row in rows if row["role"] != "oye"
        )
        for cutoff in cutoffs
    }
    counts = {
        "targets": len(targets),
        "detected": {
            f"{cutoff:.2f}": sum(1 for row in targets if row["fires"][f"{cutoff:.2f}"])
            for cutoff in cutoffs
        },
        "false_fires": false_fires,
    }
    return {"rows": rows, "counts": counts}


def print_utterance_table(report: dict) -> None:
    print("file start-end role peak fire@0.97 fire@0.98 fire@0.99")
    for row in report["rows"]:
        span = (
            f"{row['start']:.2f}-{row['end']:.2f}"
            if row["end"] is not None
            else f"{row['start']}"
        )
        peak = "" if row["peak"] is None else f"{row['peak']:.3f}"
        flags = " ".join("si" if row["fires"][key] else "no" for key in ("0.97", "0.98", "0.99"))
        print(f"{row['file']} {span} {row['role']} {peak} {flags}")
    counts = report["counts"]
    detected = counts.get("detected", {})
    false_fires = counts.get("false_fires", {})
    print(
        "counts "
        f"targets={counts.get('targets', 0)} "
        f"detected@0.97={detected.get('0.97')} "
        f"detected@0.98={detected.get('0.98')} "
        f"detected@0.99={detected.get('0.99')} "
        f"false@0.97={false_fires.get('0.97')} "
        f"false@0.98={false_fires.get('0.98')} "
        f"false@0.99={false_fires.get('0.99')}"
    )


def rate(rows: list[dict], cutoff: str) -> dict:
    if not rows:
        return {"n": 0, "rejected": None}
    rejected = sum(1 for row in rows if not row["detected_at"][cutoff])
    return {"n": len(rows), "rejected": rejected, "false_reject_rate": rejected / len(rows)}


def main() -> None:
    owner_only = bool(os.environ.get("JARVIS_WAKEWORD_OWNER_ONLY"))
    negative = None if owner_only else require_negative_wav()
    report = owner_utterances()
    print_utterance_table(report)
    utterance_path = DATA / "work" / "utterance_report.json"
    utterance_path.parent.mkdir(parents=True, exist_ok=True)
    utterance_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    if negative is None:
        return
    cutoff_report = DATA / "work" / "trained_models" / "oye_jarvis" / "tflite_stream_state_internal_quant" / "tflite_streaming_roc.txt"
    roc = cutoff_report.read_text() if cutoff_report.exists() else ""
    heldout = sorted((DATA / "work" / "heldout_positives").glob("*.wav"))
    rows = []
    for path in heldout:
        scored = sliding_peaks(MODEL, with_stream_context(load_pcm(path)))
        scored["file"] = path.name
        rows.append(scored)
    summary = {
        "heldout_n": len(rows),
        "heldout_peak_mean": float(np.mean([row["peak"] for row in rows])) if rows else None,
        "heldout_peak_min": float(np.min([row["peak"] for row in rows])) if rows else None,
        "false_reject": {cutoff: rate(rows, cutoff) for cutoff in ("0.50", "0.80", "0.90", "0.95", "0.97", "0.99")},
    }
    extras = {}
    extras[negative.name] = sliding_peaks(MODEL, with_stream_context(load_pcm(negative)))
    if OWNER.is_dir():
        for path in sorted(OWNER.glob("*.wav")):
            extras[path.name] = sliding_peaks(MODEL, with_stream_context(load_pcm(path)))
    summary["files"] = extras
    summary["utterances"] = report
    summary["roc_streaming"] = roc
    out = DATA / "work" / "eval_summary.json"
    out.write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({k: summary[k] for k in summary if k != "roc_streaming"}, indent=2))


if __name__ == "__main__":
    main()
