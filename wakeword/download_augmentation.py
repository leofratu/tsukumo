#!/usr/bin/env python3
"""Descarga reverberación y ruido de fondo de la receta, en variante chica.

- Impulsos: davidscripka/MIT_environmental_impulse_responses (el cuaderno).
- Música: mchl914/fma_xsmall (fma_xs.zip, el zip chico que nombra el cuaderno).
  Se convierten como mucho 250 pistas a 16 kHz y se borra el zip y los mp3.

El cuaderno también pide un tar de AudioSet (bal_train09.tar). Ese archivo
ya no está: el dataset publicó parquet de ~680 MB por fragmento, y pasar
uno entero a wav no cabe en el tope de 7 GB. El ruido de color de la
aumentación cubre el hueco junto con FMA.
"""

from __future__ import annotations

import json
import os
import shutil
import subprocess
import zipfile
from pathlib import Path
from urllib.parse import quote
from urllib.request import urlopen, urlretrieve

from tqdm import tqdm

DATA = Path(os.environ.get("JARVIS_WAKEWORD_DATA", "/tmp/orca-worker/jarvis-oye"))
WORK = DATA / "work"
# main resuelto el 2026-12-19. No había caché local de Hugging Face.
FMA_REVISION = "bfef24fd1e1334e4631b917c98e0dbc3dd653ab2"
RIR_REVISION = "b824a1ef2821f112fda0b9cb26e4278c62b425bb"
FMA_URL = (
    "https://huggingface.co/datasets/mchl914/fma_xsmall/resolve/"
    f"{FMA_REVISION}/fma_xs.zip"
)
RIR_API = (
    "https://huggingface.co/api/datasets/"
    "davidscripka/MIT_environmental_impulse_responses/revision/"
    f"{RIR_REVISION}"
)
RIR_BASE = (
    "https://huggingface.co/datasets/davidscripka/"
    "MIT_environmental_impulse_responses/resolve/"
    f"{RIR_REVISION}/"
)
MAX_FMA_CLIPS = 250


def download_rirs() -> None:
    """Baja los wav a 16 kHz que ya publica el dataset del cuaderno.

    El dataset publica esos wav ya a 16 kHz. Bajarlos por HTTP evita
    decodificar el split con `datasets` y tolera cortes del CDN.
    """
    output = WORK / "mit_rirs"
    output.mkdir(parents=True, exist_ok=True)
    with urlopen(RIR_API, timeout=60) as response:
        meta = json.load(response)
    names = [
        item["rfilename"]
        for item in meta.get("siblings", [])
        if item.get("rfilename", "").startswith("16khz/")
        and item["rfilename"].endswith(".wav")
    ]
    if not names:
        raise SystemExit("el dataset de RIR no listó wavs en 16khz/")
    pending = []
    for name in names:
        dest = output / Path(name).name
        if dest.exists() and dest.stat().st_size > 0:
            continue
        pending.append((name, dest))
    for name, dest in tqdm(pending, desc="rir"):
        url = RIR_BASE + quote(name)
        last_error = None
        for _attempt in range(4):
            try:
                urlretrieve(url, dest)
                last_error = None
                break
            except Exception as exc:  # cortes del CDN; el archivo a medias se reintenta
                last_error = exc
                dest.unlink(missing_ok=True)
        if last_error is not None:
            raise SystemExit(f"no se pudo bajar {name}: {last_error}")
    print(f"RIRs: {len(list(output.glob('*.wav')))}")


def tree_bytes(path: Path) -> int:
    total = 0
    if not path.exists():
        return 0
    for root, dirs, files in os.walk(path):
        for name in files:
            try:
                total += (Path(root) / name).stat().st_size
            except OSError:
                continue
    return total


def download_fma() -> None:
    output = WORK / "fma_16k"
    if len(list(output.glob("*.wav"))) >= 50:
        print(f"FMA ya presente en {output}")
        return
    # El zip de voz de fondo sigue en disco. No abrir FMA si el árbol
    # ya está cerca del tope de 7 GB.
    used = tree_bytes(DATA)
    if used > 6_500_000_000:
        raise SystemExit(f"disco de trabajo en {used} bytes; no cabe fma_xs ahora")
    output.mkdir(parents=True, exist_ok=True)
    zip_path = WORK / "fma_xs.zip"
    raw = WORK / "fma_raw"
    if not zip_path.exists():
        print("descargando fma_xs.zip")
        urlretrieve(FMA_URL, zip_path)
    if raw.exists():
        shutil.rmtree(raw)
    raw.mkdir()
    with zipfile.ZipFile(zip_path) as archive:
        archive.extractall(raw)
    mp3s = sorted(raw.rglob("*.mp3"))[:MAX_FMA_CLIPS]
    print(f"convirtiendo {len(mp3s)} mp3")
    for index, mp3 in enumerate(tqdm(mp3s, desc="fma")):
        dest = output / f"{index:04d}.wav"
        subprocess.run(
            [
                "ffmpeg",
                "-y",
                "-v",
                "error",
                "-i",
                str(mp3),
                "-ac",
                "1",
                "-ar",
                "16000",
                "-t",
                "30",
                str(dest),
            ],
            check=True,
        )
    zip_path.unlink(missing_ok=True)
    shutil.rmtree(raw, ignore_errors=True)
    print(f"FMA wavs: {len(list(output.glob('*.wav')))}")


def main() -> None:
    download_rirs()
    download_fma()


if __name__ == "__main__":
    main()
