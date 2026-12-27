"""Escritura privada: el archivo nace en 0600 y queda en disco antes del reemplazo."""

from __future__ import annotations

import os
from pathlib import Path


def revisar_migracion(data_dir: Path) -> None:
    """Freno temporal de migración: se borra cuando no queden carpetas viejas."""
    carpeta = Path(os.path.abspath(data_dir))
    if carpeta.name != "nucleo":
        return
    vieja = carpeta.with_name("jarvis-core")
    if not vieja.is_dir():
        return
    if os.path.lexists(carpeta):
        raise ValueError(
            f"server.data_dir: existe la carpeta anterior {vieja} junto a la nueva {carpeta}; "
            "comprueba cuál tiene los datos buenos y retira la anterior antes de arrancar "
            f'(o escribe data_dir = "{vieja}" en la configuración)'
        )
    raise ValueError(
        f"server.data_dir: existe la carpeta anterior {vieja} y no {carpeta}; "
        f"mueve su contenido antes de arrancar (mv {vieja} {carpeta}) o escribe "
        f'data_dir = "{vieja}" en la configuración'
    )


def write_private(path: Path, payload: bytes) -> None:
    revisar_migracion(path.parent)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    fd = os.open(temporary, flags, 0o600)
    try:
        os.fchmod(fd, 0o600)
        with os.fdopen(fd, "wb") as handle:
            handle.write(payload)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
    except Exception:
        try:
            os.unlink(temporary)
        except OSError:
            pass
        raise
    os.chmod(path, 0o600)
