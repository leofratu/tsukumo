"""Lectura de las tablas del TOML: los tipos y los mensajes comunes."""

from __future__ import annotations

from collections.abc import Mapping
import difflib
import ipaddress
import os
from pathlib import Path
import stat
from typing import Any
import unicodedata
from urllib.parse import SplitResult, urlsplit

import yarl


class ConfigError(ValueError):
    """La configuración o un archivo de secreto no se puede usar."""


class _Tabla(dict):
    """Anota las claves que el código consulta: esas son las válidas."""

    def __init__(self, datos: dict[str, Any]) -> None:
        super().__init__(datos)
        self.leidas: set[str] = set()

    def get(self, key: str, default: Any = None) -> Any:
        self.leidas.add(key)
        return super().get(key, default)

    def __getitem__(self, key: str) -> Any:
        self.leidas.add(key)
        return super().__getitem__(key)

    def __contains__(self, key: object) -> bool:
        self.leidas.add(str(key))
        return super().__contains__(key)


def _sin_sobrantes(
    tabla: _Tabla, nombre: str, validas: set[str] | None = None, de_otro_tipo: Mapping[str, str] | None = None
) -> None:
    """`de_otro_tipo` dice, para cada clave que aquí no vale, para qué tipo sí."""
    de_otro_tipo = de_otro_tipo or {}
    validas = tabla.leidas if validas is None else validas
    for key in tabla:
        if key in validas or key in de_otro_tipo:
            continue
        parecida = difflib.get_close_matches(key, sorted(validas), n=1)
        pista = f' (¿querías "{parecida[0]}"?)' if parecida else ""
        ajenas = "".join(f"; {nombre}.{otra} solo vale para {para}" for otra, para in de_otro_tipo.items())
        raise ConfigError(
            f'{nombre}: clave desconocida "{key}"{pista}; claves válidas: {", ".join(sorted(validas))}{ajenas}'
        )


def _table(raw: dict[str, Any], name: str) -> dict[str, Any]:
    value = raw.get(name)
    if not isinstance(value, dict):
        raise ConfigError(f"falta la tabla {name}")
    return value


def _string(table: dict[str, Any], key: str, section: str) -> str:
    value = table.get(key)
    if not isinstance(value, str) or not value.strip():
        raise ConfigError(f"{section}.{key} tiene que ser texto")
    return value.strip()


def _int(table: dict[str, Any], key: str, section: str, *, minimum: int) -> int:
    value = table.get(key)
    if isinstance(value, bool) or not isinstance(value, int) or value < minimum:
        raise ConfigError(f"{section}.{key} tiene que ser un entero >= {minimum}")
    return value


def _bool(table: dict[str, Any], key: str, section: str, *, default: bool) -> bool:
    if key not in table:
        return default
    value = table[key]
    if not isinstance(value, bool):
        raise ConfigError(f"{section}.{key} tiene que ser true o false")
    return value


def _service_url(table: dict[str, Any], key: str, section: str) -> str:
    raw = _string(table, key, section).rstrip("/")
    parts = _partes_url(raw)
    # Fuera del `except`: el error de `urlsplit` puede llevar la clave de la URL.
    if parts is None:
        raise ConfigError(
            f"{section}.{key} tiene que tener un host y un puerto de 1 a 65535 válidos,"
            " como https://host:8123 o https://[::1]:8123"
        )
    if parts.scheme == "https" and parts.netloc:
        return raw
    if parts.scheme == "http" and _loopback(parts.hostname):
        return raw
    raise ConfigError(f"{section}.{key} tiene que ser https o http en loopback")


def _partes_url(raw: str) -> SplitResult | None:
    """None si no se puede conectar: sin host, puerto imposible o algo que aiohttp rechaza."""
    try:
        parts = urlsplit(raw)
        if parts.netloc:
            if not parts.hostname or parts.port == 0:
                return None
            yarl.URL(raw)  # el análisis que hará aiohttp
    except ValueError:
        return None
    return parts


def _loopback(host: str | None) -> bool:
    if not host:
        return False
    if host.lower() == "localhost":
        return True
    try:
        return ipaddress.ip_address(host.split("%", 1)[0]).is_loopback
    except ValueError:
        return False


def _parece_ruta(escrito: str) -> bool:
    return escrito.startswith(("/", "~", "./", "../"))


def _sin_nul(escrito: str, clave: str) -> None:
    """Con un NUL, `os` lanza `ValueError`; el mensaje no repite el valor."""
    if "\x00" in escrito:
        motivo = "la ruta tiene un carácter NUL"
        raise ConfigError(f"{clave}: {motivo}" if clave else motivo)


def _carpeta(escrito: str, clave: str) -> Path:
    """Una carpeta que Core puede crear: sin forma de ruta solo vale si ya existe.

    Así una clave pegada por error no acaba de nombre de carpeta ni en un mensaje.
    """
    _sin_nul(escrito, clave)
    path = Path(os.path.expanduser(escrito))
    if not _parece_ruta(escrito):
        if not os.path.isdir(path):
            raise ConfigError(
                f"{clave}: el valor no parece una ruta; una carpeta que todavía no existe"
                " se escribe completa o con ./"
            )
    elif str(path).startswith("~"):
        raise ConfigError(f"{clave}: no existe el usuario de la ruta: {escrito}")
    return path


def _secret(escrito: str | Path, clave: str = "") -> str:
    """`escrito` es el valor del TOML y `clave`, su `tabla.clave`.

    La ruta solo se muestra si se ve como una: ahí puede haber una clave pegada por error.
    """
    _sin_nul(str(escrito), clave)
    path = Path(escrito)  # la de los mensajes: como se escribió
    # `os.path` deja igual un usuario que no existe; `Path.expanduser` lanzaría.
    real = Path(os.path.expanduser(escrito))
    se_ve_ruta = _parece_ruta(str(escrito))

    def oculto(motivo: str) -> ConfigError:
        aviso = "el valor no parece una ruta: ahí va la ruta de un archivo, no la clave misma"
        return ConfigError(f"{clave}: {motivo}; {aviso}" if clave else f"{motivo}; {aviso}")

    def inaccesible(motivo: str) -> ConfigError:
        if not se_ve_ruta:
            return oculto(motivo)
        return ConfigError(f"{clave}: {motivo}: {path}" if clave else motivo)

    def mal_contenido(problema: str) -> ConfigError:
        if not se_ve_ruta:
            return oculto(f"el archivo de secreto {problema}")
        mensaje = f"el archivo de secreto {path} {problema}"
        return ConfigError(f"{clave}: {mensaje}" if clave else mensaje)

    # Los errores se lanzan fuera del `except`: el original lleva el valor escrito o el
    # contenido del archivo, y quedaría colgado en `__context__`.
    info = text = None
    utf8 = True
    try:
        info = real.stat()
    except OSError:
        pass
    if info is None:
        raise inaccesible("no se pudo leer un archivo de secreto")
    if not stat.S_ISREG(info.st_mode):
        raise inaccesible("un archivo de secreto tiene que ser un archivo regular")
    mode = info.st_mode & 0o777
    if mode not in (0o600, 0o400):
        raise inaccesible("un archivo de secreto tiene que ser 0600 o 0400")
    try:
        text = real.read_text(encoding="utf-8").strip()
    except OSError:
        pass
    except UnicodeDecodeError:
        utf8 = False
    if not utf8:
        raise mal_contenido("no es UTF-8")
    if text is None:
        raise inaccesible("no se pudo leer un archivo de secreto")
    if not text or "\n" in text or "\r" in text:
        raise inaccesible("un archivo de secreto tiene que ser una sola línea")
    if any(unicodedata.category(char) == "Cc" for char in text):
        raise mal_contenido("tiene un carácter de control")
    return text
