#!/usr/bin/env python3
"""Extrae negativos precalculados sin pasar el tope de disco.

dinner_party_background ya está abierto: es la variante chica que el
README del dataset documenta (CHiME6 para entrenar y validar, DipCo para
probar). speech_background.zip se abre por grupos mmap. Entran primero
validation y testing, y después entrenamiento hasta dejar el directorio
de datos bajo el tope.

no_speech_background (1 GB comprimido, ~5x al abrir) no entra: junto con
el speech completo se pasa de 7 GB. Si el zip ya está en work/zips, este
script intenta el mismo recorte.
"""

from __future__ import annotations

import os
import shutil
import zipfile
from pathlib import Path

DATA = Path(os.environ.get("JARVIS_WAKEWORD_DATA", "/tmp/orca-worker/jarvis-oye"))
BUDGET = int(os.environ.get("JARVIS_WAKEWORD_BUDGET_BYTES", str(7 * 1024**3)))
# El zip sigue en disco mientras se extrae. La reserva es solo el margen
# para no rozar el tope; los features se generan después de borrar el zip.
RESERVE = int(os.environ.get("JARVIS_WAKEWORD_EXTRACT_RESERVE_BYTES", str(200 * 1024**2)))


def tree_size(path: Path) -> int:
    total = 0
    if not path.exists():
        return 0
    for root, dirs, files in os.walk(path):
        for name in files:
            try:
                total += (Path(root) / name).stat().st_size
            except OSError:
                pass
    return total


def used_bytes() -> int:
    # Cuenta el zip: el directorio no debe pasar el tope ni un instante.
    return tree_size(DATA)


def groups(archive: zipfile.ZipFile) -> dict[str, list[zipfile.ZipInfo]]:
    grouped: dict[str, list[zipfile.ZipInfo]] = {}
    for info in archive.infolist():
        if info.is_dir() or info.filename.startswith("__MACOSX") or ".DS_Store" in info.filename:
            continue
        parts = info.filename.split("/")
        # <set>/<split>/<mmap>/...
        if len(parts) < 3:
            continue
        key = "/".join(parts[:3])
        grouped.setdefault(key, []).append(info)
    return grouped


def extract_group(archive: zipfile.ZipFile, dest: Path, members: list[zipfile.ZipInfo]) -> int:
    wrote = 0
    for info in members:
        target = dest / info.filename
        target.parent.mkdir(parents=True, exist_ok=True)
        with archive.open(info) as source, target.open("wb") as sink:
            shutil.copyfileobj(source, sink)
        wrote += info.file_size
    return wrote


def extract_zip(zip_path: Path) -> None:
    dest = DATA / "work" / "negative_datasets"
    dest.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path) as archive:
        grouped = groups(archive)
        ordered = sorted(
            grouped,
            key=lambda key: (
                0 if ("validation" in key or "testing" in key) else 1,
                key,
            ),
        )
        kept = []
        skipped = []
        deleted = False
        for key in ordered:
            members = grouped[key]
            need = sum(info.file_size for info in members)
            # El zip completo no deja lugar ni para el grupo más chico.
            # Se borra y el descriptor sigue válido hasta cerrar el archivo.
            if not deleted and used_bytes() + need + RESERVE > BUDGET and zip_path.exists():
                zip_path.unlink()
                deleted = True
                print(f"borrado {zip_path.name} para poder extraer; usado {used_bytes() / 1e9:.2f} GB")
            if used_bytes() + need + RESERVE > BUDGET:
                skipped.append((key, need))
                continue
            extract_group(archive, dest, members)
            kept.append((key, need))
            print(f"ok {key} ({need / 1e6:.0f} MB) usado {used_bytes() / 1e9:.2f} GB")
        print(f"grupos guardados: {len(kept)} omitidos: {len(skipped)}")
        for key, need in skipped:
            print(f"omitido {key} ({need / 1e6:.0f} MB)")
        if not deleted and zip_path.exists():
            zip_path.unlink()
            print(f"borrado {zip_path.name}")
    print(f"datos {tree_size(DATA) / 1e9:.2f} GB")


def main() -> None:
    zips = sorted((DATA / "work" / "zips").glob("*.zip"))
    if not zips:
        print("no hay zips en work/zips")
        return
    for zip_path in zips:
        print(f"abriendo {zip_path.name}")
        extract_zip(zip_path)


if __name__ == "__main__":
    main()
