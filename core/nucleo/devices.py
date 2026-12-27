"""Enrolamiento. En disco solo queda el SHA-256 de los 32 bytes del token.

El token no expira: sigue válido hasta que se revoca.
"""

from __future__ import annotations

from collections.abc import Callable
import hashlib
import hmac
import json
import logging
from pathlib import Path
import secrets

from .fsutil import revisar_migracion, write_private

log = logging.getLogger("nucleo")

ROLES = frozenset({"tablet", "puente"})

# Cada cuánto una sesión o un stream abierto vuelve a mirar si el token sigue.
REVOKE_POLL_S = 1.0


def enroll(data_dir: Path, name: str, role: str = "tablet") -> str:
    revisar_migracion(data_dir)
    device_name = _name(name)
    device_role = _role_para_enrolar(role)
    devices = load_devices(data_dir)
    if any(device["name"] == device_name for device in devices):
        raise ValueError(f"ya existe un dispositivo llamado {device_name}")
    token = secrets.token_hex(32)
    digest = hashlib.sha256(bytes.fromhex(token)).hexdigest()
    devices.append({"name": device_name, "token_sha256": digest, "role": device_role})
    save_devices(data_dir, devices)
    return token


def revoke(data_dir: Path, name: str) -> None:
    revisar_migracion(data_dir)
    device_name = _name(name)
    devices = load_devices(data_dir)
    kept = [device for device in devices if device["name"] != device_name]
    if len(kept) == len(devices):
        raise ValueError(f"no existe {device_name}")
    save_devices(data_dir, kept)


def load_devices(data_dir: Path) -> list[dict[str, str]]:
    path = Path(data_dir) / "devices.json"
    if not path.is_file():
        return []
    parsed = json.loads(path.read_text(encoding="utf-8"))
    devices = parsed.get("devices")
    if not isinstance(devices, list):
        raise ValueError("devices.json inválido")
    clean: list[dict[str, str]] = []
    for device in devices:
        if not isinstance(device, dict):
            continue
        device_name = device.get("name")
        digest = device.get("token_sha256")
        if isinstance(device_name, str) and isinstance(digest, str):
            clean.append(
                {
                    "name": device_name,
                    "token_sha256": digest,
                    "role": _role_guardado(device.get("role")),
                }
            )
    return clean


def save_devices(data_dir: Path, devices: list[dict[str, str]]) -> None:
    path = Path(data_dir) / "devices.json"
    payload = (json.dumps({"devices": devices}, indent=2) + "\n").encode("utf-8")
    write_private(path, payload)


def device_entry_for_header(
    header: str | None, devices: list[dict[str, str]]
) -> dict[str, str] | None:
    digest = _bearer_digest(header)
    if digest is None:
        return None
    for device in devices:
        try:
            stored = bytes.fromhex(device["token_sha256"])
        except ValueError:
            continue
        if len(stored) == len(digest) and hmac.compare_digest(digest, stored):
            return device
    return None


def token_enrolled(data_dir: Path, token_sha256: str) -> bool:
    if not isinstance(token_sha256, str) or len(token_sha256) != 64:
        return False
    try:
        wanted = bytes.fromhex(token_sha256)
    except ValueError:
        return False
    if len(wanted) != 32:
        return False
    for device in load_devices(data_dir):
        try:
            stored = bytes.fromhex(device["token_sha256"])
        except ValueError:
            continue
        if len(stored) == len(wanted) and hmac.compare_digest(wanted, stored):
            return True
    return False


class MiradaSesion:
    """La mirada al token de una sesión ya abierta.

    Con la lista ilegible la sesión sigue: solo una lectura buena la corta.
    Actuar en la casa exige leerla (`inscrita` es `True`).
    Entrar y renovar no pasan por aquí; exigen leerla.
    """

    def __init__(self) -> None:
        self._avisada = False

    def revocada(
        self,
        data_dir: Path,
        token_sha256: str,
        inscrito: Callable[[Path, str], bool],
    ) -> bool:
        return self.inscrita(data_dir, token_sha256, inscrito) is False

    def inscrita(
        self,
        data_dir: Path,
        token_sha256: str,
        inscrito: Callable[[Path, str], bool],
    ) -> bool | None:
        """`None` si la lista no se pudo leer."""
        try:
            return inscrito(data_dir, token_sha256)
        except Exception as exc:
            # Sin mensaje ni traza: podrían llevar contenido del archivo.
            if not self._avisada:
                self._avisada = True
                log.error(
                    "no se pudo leer la lista de aparatos de una sesión abierta: %s",
                    type(exc).__name__,
                )
            return None


def _bearer_digest(header: str | None) -> bytes | None:
    if not header:
        return None
    prefix = "Bearer "
    if not header.startswith(prefix):
        return None
    token = header[len(prefix) :]
    if len(token) != 64 or any(char not in "0123456789abcdef" for char in token):
        return None
    return hashlib.sha256(bytes.fromhex(token)).digest()


def _role_para_enrolar(role: object) -> str:
    if not isinstance(role, str) or role not in ROLES:
        raise ValueError("rol desconocido")
    return role


def _role_guardado(role: object) -> str:
    """Solo un rol ausente es tablet. Vacío, de otro tipo o desconocido no da acceso."""
    if role is None:
        return "tablet"
    if isinstance(role, str):
        return role
    return ""


def _name(name: str) -> str:
    if not isinstance(name, str):
        raise ValueError("falta el nombre del dispositivo")
    device_name = name.strip()
    if not device_name or "\n" in name or "\r" in name:
        raise ValueError("falta el nombre del dispositivo")
    return device_name
