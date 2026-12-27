"""Quita secretos de cualquier registro, venga del logger que venga."""

from __future__ import annotations

import logging
import traceback
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from .config import Config


_secrets: list[str] = []
_original_factory = logging.getLogRecordFactory()
_installed = False


def _scrub(value: object) -> object:
    if isinstance(value, str):
        text = value
    else:
        text = str(value)
        if not any(secret in text for secret in _secrets):
            return value
    for secret in _secrets:
        if secret in text:
            text = text.replace(secret, "[redacted]")
    return text


def _factory(*args: object, **kwargs: object) -> logging.LogRecord:
    record = _original_factory(*args, **kwargs)
    record.msg = _scrub(record.msg)
    if isinstance(record.args, tuple):
        record.args = tuple(_scrub(arg) for arg in record.args)
    elif isinstance(record.args, dict):
        record.args = {key: _scrub(item) for key, item in record.args.items()}
    if record.exc_info:
        record.exc_text = str(_scrub("".join(traceback.format_exception(*record.exc_info))))
        record.exc_info = None
    if record.stack_info:
        record.stack_info = str(_scrub(record.stack_info))
    return record


def install(secrets: list[str]) -> None:
    global _installed
    _secrets.clear()
    _secrets.extend(secret for secret in secrets if isinstance(secret, str) and len(secret) >= 8)
    if not _installed:
        logging.setLogRecordFactory(_factory)
        _installed = True
    for name in ("aiohttp", "aiohttp.access", "aiohttp.client", "aiohttp.web", "aiohttp.ws"):
        logging.getLogger(name).setLevel(logging.CRITICAL)


def leaks(value: str | None, config: Config) -> bool:
    """Si lo que vuelve del proveedor trae uno de los secretos de Core."""
    if not isinstance(value, str):
        return False
    return any(secret and secret in value for secret in (config.voz.key, config.ha_token))
