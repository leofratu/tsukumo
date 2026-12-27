"""Sesión Gemini Live. La clave solo viaja en la cabecera x-goog-api-key."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
import json
import logging
import re
import time
from typing import TYPE_CHECKING, Any

import aiohttp

from .catalogo import Herramienta, herramientas
from .encargos import instrucciones as encargos_instrucciones
from .httpbody import read_body
from .memoria import memoria_instruccion
from .prompt import (
    gemini_addressed,
    gemini_goodbye,
    herramientas_memoria,
    instructions,
    lugar_sin_casa,
)
from .recordatorios import instrucciones as recordatorios_instrucciones
from .tablas import (
    ConfigError,
    _bool,
    _int,
    _secret,
    _service_url,
    _sin_sobrantes,
    _string,
    _table,
    _Tabla,
)
from .voz.contrato import (
    OPEN_POST_TIMEOUT_S,
    PREPARE_RETRY_MAX_S,
    PREPARE_RETRY_START_S,
)

if TYPE_CHECKING:
    from .config import Config

log = logging.getLogger("nucleo.gemini")
# El aviso de la tabla sale con el nombre del cargador de la configuración.
config_log = logging.getLogger("nucleo.config")

_SESSION_ID = re.compile(r"^[A-Za-z0-9._-]{1,128}$")
_ERROR_CODE = re.compile(r"^[A-Za-z0-9._-]{1,64}$")

# Una interacción creada y sin usar sigue sirviendo al menos 30 min en Google;
# 20 min deja margen. Si se vence, se descarta y se prepara otra.
PREPARED_TTL_S = 1200.0
_PREPARE_POLL_S = 1.0

OPEN_MAX_ATTEMPTS = 4


def _valid_session_id(value: object) -> bool:
    if not isinstance(value, str) or _SESSION_ID.fullmatch(value) is None:
        return False
    if value in {".", ".."} or ".." in value:
        return False
    return True


def funcion(herramienta: Herramienta) -> dict:
    return {
        "type": "function",
        "name": herramienta.nombre,
        "description": herramienta.descripcion,
        "parameters": herramienta.parametros,
    }


def interaction_body(config: Config, notas: object = ()) -> dict:
    luces = bool(config.lights)
    casa = config.con_casa
    tools = [funcion(herramienta) for herramienta in herramientas(config)]
    extra = ""
    if config.encargos_enabled:
        extra = encargos_instrucciones(luces, casa)
    if config.recordatorios_enabled:
        extra += recordatorios_instrucciones()
    if config.con_memoria:
        memoria = herramientas_memoria() + memoria_instruccion(notas, config.voz.place, casa)
    else:
        memoria = lugar_sin_casa(config.voz.place)
    if config.voz.google_search:
        tools.append({"type": "google_search"})
    return {
        "model": config.voz.model,
        "store": False,
        "system_instruction": instructions(config.voz.google_search, luces, bool(config.dispositivos), casa)
        + gemini_goodbye(luces, casa)
        + gemini_addressed(luces, casa)
        + memoria
        + extra,
        "tools": tools,
        "generation_config": {
            # Medido el 2026-12-21: con low o medium el modelo se queda en
            # "déjame ver…" y nunca llega function_call; minimal lo entrega
            # enseguida. Por eso el defecto es minimal.
            "thinking_level": config.voz.thinking_level,
            "speech_config": [
                {"voice": config.voz.voice, "language": config.voz.language},
            ],
            "transcription_config": {"language_codes": [config.voz.language]},
        },
    }


@dataclass(frozen=True)
class GeminiConfig:
    """La tabla [gemini] ya validada."""

    key: str = field(repr=False)
    base_url: str
    model: str
    voice: str
    language: str
    place: str
    thinking_level: str
    google_search: bool


_THINKING = frozenset({"minimal", "low", "medium", "high"})


_MODELS = frozenset({"gemini-live-1"})


def _model(table: dict[str, Any]) -> str:
    value = _string(table, "model", "gemini")
    if value not in _MODELS:
        raise ConfigError("gemini.model tiene que ser gemini-live-1")
    return value


def _thinking(table: dict[str, Any]) -> str:
    # Medido el 2026-12-21: con low o medium el modelo se queda en
    # "déjame ver…" y nunca manda function_call; con minimal llega enseguida.
    # Por eso el defecto es minimal; low, medium y high se aceptan con aviso.
    value = table.get("thinking_level", "minimal")
    if not isinstance(value, str) or value not in _THINKING:
        raise ConfigError("gemini.thinking_level tiene que ser minimal, low, medium o high")
    return value


def _place(table: dict[str, Any]) -> str:
    value = table.get("place", "")
    if not isinstance(value, str):
        raise ConfigError("gemini.place tiene que ser texto")
    if any(ord(char) < 0x20 or ord(char) == 0x7F for char in value):
        raise ConfigError("gemini.place no puede tener saltos de línea ni caracteres de control")
    place = value.strip()
    if len(place) > 80:
        raise ConfigError("gemini.place no puede pasar de 80 caracteres")
    return place


def leer_config(raw: _Tabla, idioma: str) -> tuple[GeminiConfig, int]:
    """[gemini] y el [sideband] opcional. Devuelve la tabla y max_seconds."""
    gemini = _Tabla(_table(raw, "gemini"))
    sideband = raw.get("sideband")
    if isinstance(sideband, dict):
        # Gemini no usa estos plazos, pero si la tabla está tiene que ser válida.
        sideband = _Tabla(sideband)
        _int(sideband, "settle_ms", "sideband", minimum=0)
        _int(sideband, "max_wait_ms", "sideband", minimum=0)
        _sin_sobrantes(sideband, "sideband")
    key = _secret(_string(gemini, "key_file", "gemini"), "gemini.key_file")
    base_url = _service_url(gemini, "base_url", "gemini")
    model = _model(gemini)
    voice = _string(gemini, "voice", "gemini")
    language = _string(gemini, "language", "gemini")
    if language.lower() != idioma and not language.lower().startswith(f"{idioma}-"):
        raise ConfigError(
            f"gemini.language tiene que ser {idioma} o empezar con {idioma}- porque live.idioma es {idioma}"
        )
    place = _place(gemini)
    thinking = _thinking(gemini)
    google_search = _bool(gemini, "google_search", "gemini", default=True)
    max_seconds = _int(gemini, "max_seconds", "gemini", minimum=15)
    _sin_sobrantes(gemini, "gemini")
    if thinking in ("low", "medium", "high"):
        config_log.warning(
            "gemini.thinking_level=%s: medido contra la API el 2026-12-21, "
            "con low, medium o high nunca llega function_call; usa minimal",
            thinking,
        )
    voz = GeminiConfig(
        key=key,
        base_url=base_url,
        model=model,
        voice=voice,
        language=language,
        place=place,
        thinking_level=thinking,
        google_search=google_search,
    )
    return voz, max_seconds


@dataclass(frozen=True)
class GeminiHandshake:
    session_id: str | None
    answer_sdp: str | None
    status: int = 0
    error_code: str | None = None


@dataclass(frozen=True)
class _PostResult:
    data: dict | None
    status: int
    error_code: str | None
    error_status: str | None = None
    elapsed_ms: float = 0.0
    content_type: str | None = None
    server: str | None = None
    body_len: int = 0


def _error_field(value: object) -> str | None:
    """Solo valores cortos y seguros: nada del mensaje de Google."""
    if isinstance(value, bool) or not isinstance(value, (int, str)):
        return None
    text = str(value).strip()
    return text if _ERROR_CODE.fullmatch(text) else None


def _error_details(raw: bytes) -> tuple[str | None, str | None]:
    try:
        body = json.loads(raw)
    except (json.JSONDecodeError, UnicodeDecodeError):
        return None, None
    if not isinstance(body, dict):
        return None, None
    error = body.get("error")
    if not isinstance(error, dict):
        return None, None
    return _error_field(error.get("code")), _error_field(error.get("status"))


def _safe_header(value: str | None) -> str | None:
    if value is None:
        return None
    text = "".join(ch if 32 <= ord(ch) < 127 else " " for ch in value)
    text = " ".join(text.split())
    if not text:
        return None
    return text[:80]


class GeminiLiveClient:
    def __init__(
        self,
        session: aiohttp.ClientSession,
        config: Config,
        *,
        post_timeout_s: float = OPEN_POST_TIMEOUT_S,
        notas: Callable[[], object] | None = None,
    ) -> None:
        self._session = session
        self._config = config
        self._post_timeout_s = post_timeout_s
        self._notas = notas

    async def create(self, timeout_s: float | None = None) -> _PostResult:
        notas = self._notas() if self._notas is not None else ()
        return await self._post(
            f"{self._config.voz.base_url}/v1beta/interactions",
            interaction_body(self._config, notas),
            self._headers(),
            timeout_s,
        )

    async def answer(
        self,
        session_id: str,
        offer_sdp: str,
        timeout_s: float | None = None,
        envio: object | None = None,
    ) -> GeminiHandshake:
        """`envio`, un `live.Envio`, queda diciendo si el POST llegó a salir."""
        answered = await self._post(
            f"{self._config.voz.base_url}/v1beta/interactions/{session_id}:webrtc",
            {"offer_sdp": offer_sdp},
            self._headers(),
            timeout_s,
            envio,
        )
        if answered.data is None:
            _log_rejection("SDP", answered)
            return GeminiHandshake(session_id, None, answered.status, answered.error_code)
        answer = answered.data.get("answer_sdp")
        if not isinstance(answer, str) or not answer:
            # Un 200 con JSON válido pero sin answer_sdp es otro rechazo: no
            # hay forma de conectar la tablet con lo que respondió Google.
            _log_rejection("SDP", answered)
            return GeminiHandshake(session_id, None, answered.status, answered.error_code)
        return GeminiHandshake(session_id, answer, answered.status)

    async def open(self, offer_sdp: str, timeout_s: float | None = None) -> GeminiHandshake:
        created = await self.create(timeout_s)
        if created.data is None:
            _log_rejection("creacion", created)
            return GeminiHandshake(None, None, created.status, created.error_code)
        session_id = created.data.get("id")
        if not _valid_session_id(session_id):
            return GeminiHandshake(None, None, created.status, created.error_code)
        return await self.answer(session_id, offer_sdp, timeout_s)

    def _headers(self) -> dict[str, str]:
        return {"x-goog-api-key": self._config.voz.key}

    def _timeout(self, timeout_s: float | None) -> aiohttp.ClientTimeout:
        limit = self._post_timeout_s
        if timeout_s is not None:
            limit = min(limit, max(timeout_s, 0.05))
        return aiohttp.ClientTimeout(total=limit)

    async def _post(
        self,
        url: str,
        payload: dict,
        headers: dict[str, str],
        timeout_s: float | None = None,
        envio: object | None = None,
    ) -> _PostResult:
        loop = asyncio.get_running_loop()
        started = loop.time()
        status = 0
        content_type: str | None = None
        server: str | None = None
        raw = b""
        eof = True
        try:
            async with self._session.post(
                url,
                json=payload,
                headers=headers,
                allow_redirects=False,
                timeout=self._timeout(timeout_s),
                trace_request_ctx=envio,
            ) as response:
                status = response.status
                content_type = _safe_header(response.headers.get("Content-Type"))
                server = _safe_header(response.headers.get("Server"))
                try:
                    raw = await read_body(response)
                    eof = response.content.at_eof()
                except (TimeoutError, aiohttp.ClientError, ValueError):
                    # Llegaron las cabeceras y el cuerpo se cortó: se conserva
                    # el status recibido para poder clasificarlo y reintentar
                    # lo que corresponda.
                    eof = False
        except (TimeoutError, aiohttp.ClientError, ValueError):
            return _PostResult(
                None,
                0,
                None,
                None,
                (loop.time() - started) * 1000.0,
                content_type,
                server,
                len(raw),
            )
        code, error_status = _error_details(raw)
        elapsed_ms = (loop.time() - started) * 1000.0
        if status not in (200, 201) or not eof:
            return _PostResult(
                None,
                status,
                code,
                error_status,
                elapsed_ms,
                content_type,
                server,
                len(raw),
            )
        try:
            data = json.loads(raw)
        except json.JSONDecodeError:
            return _PostResult(
                None,
                status,
                None,
                error_status,
                elapsed_ms,
                content_type,
                server,
                len(raw),
            )
        if not isinstance(data, dict):
            return _PostResult(
                None,
                status,
                None,
                error_status,
                elapsed_ms,
                content_type,
                server,
                len(raw),
            )
        return _PostResult(
            data,
            status,
            None,
            error_status,
            elapsed_ms,
            content_type,
            server,
            len(raw),
        )


def _log_rejection(stage: str, result: _PostResult) -> None:
    if result.status == 0:
        log.info("Google no respondio en la %s: ms=%.0f", stage, result.elapsed_ms)
        return
    log.info(
        "Google rechazo la %s: HTTP %s error.code=%s error.status=%s bytes=%d "
        "content_type=%s server=%s ms=%.0f",
        stage,
        result.status,
        result.error_code or "sin_codigo",
        result.error_status or "sin_status",
        result.body_len,
        result.content_type or "sin_tipo",
        result.server or "sin_server",
        result.elapsed_ms,
    )


@dataclass(frozen=True)
class PreparedInteraction:
    session_id: str
    created: float


class InteractionPreparer:
    """Mantiene como máximo una interacción creada y sin usar.

    `take` la entrega a una sola petición; en cuanto se toma, el bucle prepara
    la siguiente. La vigencia usa un reloj monótono inyectable.
    """

    def __init__(
        self,
        client_factory: Callable[[], GeminiLiveClient],
        *,
        clock: Callable[[], float] = time.monotonic,
        ttl: float = PREPARED_TTL_S,
        retry_start: float = PREPARE_RETRY_START_S,
        retry_max: float = PREPARE_RETRY_MAX_S,
        can_prepare: Callable[[], Awaitable[bool]] | None = None,
        notes_refresh: Callable[[], Awaitable[None]] | None = None,
    ) -> None:
        self._client_factory = client_factory
        self._clock = clock
        self._ttl = ttl
        self._retry_start = retry_start
        self._retry_max = retry_max
        self._can_prepare = can_prepare
        self._notes_refresh = notes_refresh
        self._prepared: PreparedInteraction | None = None
        self._generation = 0
        self._wake = asyncio.Event()
        self._task: asyncio.Task[None] | None = None

    def start(self) -> None:
        if self._task is None:
            self._task = asyncio.create_task(self._loop())

    async def stop(self) -> None:
        task = self._task
        self._task = None
        if task is None:
            return
        task.cancel()
        try:
            await task
        except asyncio.CancelledError:
            pass
        except Exception as exc:  # noqa: BLE001
            log.info("la tarea de preparacion termino con error: %s", type(exc).__name__)

    @property
    def prepared_id(self) -> str | None:
        prepared = self._fresh(self._prepared)
        return prepared.session_id if prepared is not None else None

    def take(self) -> PreparedInteraction | None:
        prepared = self._fresh(self._prepared)
        self._prepared = None
        self._wake.set()
        return prepared

    def discard(self) -> None:
        """Tira la preparada y la que esté en vuelo para armarla con la memoria nueva."""
        self._prepared = None
        self._generation += 1
        self._wake.set()

    def age(self, prepared: PreparedInteraction) -> float:
        return max(0.0, self._clock() - prepared.created)

    def _fresh(self, prepared: PreparedInteraction | None) -> PreparedInteraction | None:
        if prepared is None:
            return None
        if self.age(prepared) >= self._ttl:
            return None
        return prepared

    async def _loop(self) -> None:
        backoff = 0.0
        while True:
            try:
                prepared = self._fresh(self._prepared)
                if prepared is None:
                    if self._prepared is not None:
                        self._prepared = None
                        log.info("interaccion preparada vencida, se descarta")
                    if not await self._budget_allows():
                        backoff = min(max(backoff * 2, self._retry_start), self._retry_max)
                        await asyncio.sleep(backoff)
                        continue
                    if await self._prepare():
                        backoff = 0.0
                        continue
                    backoff = min(max(backoff * 2, self._retry_start), self._retry_max)
                    await asyncio.sleep(backoff)
                    continue
                self._wake.clear()
                remaining = prepared.created + self._ttl - self._clock()
                try:
                    await asyncio.wait_for(self._wake.wait(), timeout=min(max(remaining, 0.0), _PREPARE_POLL_S))
                except TimeoutError:
                    pass
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                log.info("error inesperado al preparar la interaccion: %s", type(exc).__name__)
                backoff = min(max(backoff * 2, self._retry_start), self._retry_max)
                await asyncio.sleep(backoff)

    async def _budget_allows(self) -> bool:
        if self._can_prepare is None:
            return True
        return await self._can_prepare()

    async def _prepare(self) -> bool:
        generation = self._generation
        if self._notes_refresh is not None:
            try:
                await self._notes_refresh()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001 - sin memoria se abre igual
                log.info("no se refresco la memoria: %s", type(exc).__name__)
        try:
            result = await self._client_factory().create()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            log.info("no se pudo preparar la interaccion: %s", type(exc).__name__)
            return False
        if self._generation != generation:
            # La memoria cambió mientras se creaba: se tira sin contar como
            # falla y se prepara otra de inmediato.
            log.info("interaccion preparada descartada por memoria nueva")
            return True
        if result.data is None:
            _log_rejection("preparacion", result)
            return False
        session_id = result.data.get("id")
        if not _valid_session_id(session_id):
            return False
        self._prepared = PreparedInteraction(session_id, self._clock())
        log.info("interaccion preparada")
        return True

