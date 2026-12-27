"""Sesión GPT-Live y sideband. La clave solo viaja en la cabecera Authorization."""

from __future__ import annotations

import asyncio
import contextlib
from dataclasses import dataclass, field
import json
import logging
import re
from typing import TYPE_CHECKING, Any
import uuid
from urllib.parse import urlsplit, urlunsplit

import aiohttp

from .devices import MiradaSesion, token_enrolled
from .httpbody import read_body
from .idiomas import textos
from .luz import aplicar_luz, interpretar
from .luz import frases as luz_frases
from .prompt import instructions
from .tablas import (
    ConfigError,
    _int,
    _secret,
    _service_url,
    _sin_sobrantes,
    _string,
    _table,
    _Tabla,
)

if TYPE_CHECKING:
    from .config import Config

log = logging.getLogger("nucleo.live")

_ALLOWED_SERVER_EVENTS = (
    {"type": "session.started"},
    {"type": "session.closed"},
    {"type": "session.output_transcript.delta"},
)
_SESSION_ID = re.compile(r"^[A-Za-z0-9_-]{1,128}$")
_MAX_DELTAS = 128
_MAX_SEEN = 512
_POLL_S = 0.2
_TOKEN_CHECK_S = 1.5
_CLOSE_WAIT_S = 10.0
_WS_HEARTBEAT_S = 20.0
_REPLAY_GAP_S = 3.0
_CREATE_TIMEOUT_S = 20.0

_STOP = object()
_DEAD = object()


@dataclass(frozen=True)
class Frases:
    """Lo que el sideband responde sin llegar a la luz."""

    sin_pedido: str
    sin_herramienta: str
    no_entendido: str


def frases() -> Frases:
    return textos().voz["openai"]


@dataclass(frozen=True)
class OpenAiConfig:
    """Las tablas [openai] y [sideband] ya validadas."""

    key: str = field(repr=False)
    base_url: str
    voice: str
    attach_backoff_ms: tuple[int, ...]
    settle_ms: int
    max_wait_ms: int


_VOICES = frozenset({"luciernaga", "destello"})


def _voice(table: dict[str, Any]) -> str:
    voice = _string(table, "voice", "openai")
    if voice not in _VOICES:
        raise ConfigError("openai.voice tiene que ser luciernaga o destello")
    return voice


def _backoff(table: dict[str, Any]) -> tuple[int, ...]:
    value = table.get("attach_backoff_ms")
    if not isinstance(value, list) or not value:
        raise ConfigError("openai.attach_backoff_ms tiene que ser una lista")
    waits: list[int] = []
    for item in value:
        if isinstance(item, bool) or not isinstance(item, int) or item < 0:
            raise ConfigError("openai.attach_backoff_ms tiene que ser enteros >= 0")
        waits.append(item)
    return tuple(waits)


def leer_config(raw: _Tabla, idioma: str) -> tuple[OpenAiConfig, int]:
    """[openai] y [sideband]. Devuelve las tablas y max_seconds; el idioma no le importa."""
    openai = _Tabla(_table(raw, "openai"))
    sideband = _Tabla(_table(raw, "sideband"))
    key = _secret(_string(openai, "key_file", "openai"), "openai.key_file")
    base_url = _service_url(openai, "base_url", "openai")
    voice = _voice(openai)
    max_seconds = _int(openai, "max_seconds", "openai", minimum=15)
    backoff = _backoff(openai)
    settle_ms = _int(sideband, "settle_ms", "sideband", minimum=0)
    max_wait_ms = _int(sideband, "max_wait_ms", "sideband", minimum=0)
    _sin_sobrantes(openai, "openai")
    _sin_sobrantes(sideband, "sideband")
    voz = OpenAiConfig(
        key=key,
        base_url=base_url,
        voice=voice,
        attach_backoff_ms=backoff,
        settle_ms=settle_ms,
        max_wait_ms=max_wait_ms,
    )
    return voz, max_seconds


@dataclass(frozen=True)
class CreatedSession:
    session_id: str
    answer_sdp: str


@dataclass
class Envio:
    """Qué se sabe del POST que crea la sesión. Ante la duda, pudo abrirla."""

    salio: bool = True
    rechazado: bool = False

    @property
    def pudo_abrir(self) -> bool:
        return self.salio and not self.rechazado


def traza_de_envio() -> aiohttp.TraceConfig:
    """Anota en el `Envio` de la petición si llegó a salir."""

    async def al_empezar(_session, contexto, _params) -> None:
        if isinstance(contexto.trace_request_ctx, Envio):
            contexto.trace_request_ctx.salio = False

    async def al_salir(_session, contexto, _params) -> None:
        if isinstance(contexto.trace_request_ctx, Envio):
            contexto.trace_request_ctx.salio = True

    traza = aiohttp.TraceConfig()
    traza.on_request_start.append(al_empezar)
    traza.on_request_headers_sent.append(al_salir)
    return traza


def session_body(config: Config, offer_sdp: str) -> dict:
    return {
        "session": {
            "model": "gpt-live-1.2",
            "instructions": instructions(google_search=False, luces=bool(config.lights), casa=config.con_casa),
            "store": False,
            "audio": {"output": {"voice": config.voz.voice}},
            "delegation": {"type": "client"},
            "client": {
                "data_channel": {
                    "allowed_client_events": [],
                    "allowed_server_events": [dict(item) for item in _ALLOWED_SERVER_EVENTS],
                }
            },
        },
        "transport": {"type": "webrtc", "sdp": offer_sdp},
    }


def attach_url(base_url: str, session_id: str) -> str:
    if not isinstance(session_id, str) or _SESSION_ID.fullmatch(session_id) is None:
        raise ValueError("session_id inválido")
    parts = urlsplit(base_url)
    scheme = "wss" if parts.scheme == "https" else "ws"
    path = f"/v1/live/sessions/{session_id}/attach"
    return urlunsplit((scheme, parts.netloc, path, "", ""))


def bound_deltas(items: list[dict]) -> list[dict]:
    if len(items) <= _MAX_DELTAS:
        return list(items)
    return list(items[-_MAX_DELTAS:])


class LiveClient:
    def __init__(self, session: aiohttp.ClientSession, config: Config) -> None:
        self._session = session
        self._config = config

    async def create(self, offer_sdp: str, envio: Envio | None = None) -> CreatedSession | None:
        """None si no hay sesión utilizable; `envio` dice si pudo abrirse igual."""
        envio = envio or Envio()
        try:
            async with self._session.post(
                f"{self._config.voz.base_url}/v1/live/sessions",
                json=session_body(self._config, offer_sdp),
                headers=self._auth(),
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=_CREATE_TIMEOUT_S),
                trace_request_ctx=envio,
            ) as response:
                envio.rechazado = 400 <= response.status < 500
                raw = await read_body(response)
                if response.status != 201 or not response.content.at_eof():
                    return None
        except aiohttp.InvalidURL:
            # Se rechaza antes de la traza: nunca salió.
            envio.salio = False
            return None
        except (TimeoutError, aiohttp.ClientError, ValueError):
            return None
        try:
            data = json.loads(raw)
            session_id = data["session"]["id"]
            answer = data["transport"]["sdp"]
        except (KeyError, TypeError, ValueError, json.JSONDecodeError):
            return None
        if not isinstance(session_id, str) or not isinstance(answer, str):
            return None
        if not session_id or not answer:
            return None
        return CreatedSession(session_id=session_id, answer_sdp=answer)

    async def attach(self, session_id: str) -> aiohttp.ClientWebSocketResponse | None:
        try:
            url = attach_url(self._config.voz.base_url, session_id)
        except ValueError:
            return None
        waits = self._config.voz.attach_backoff_ms
        attempts = 1 + len(waits)
        for attempt in range(attempts):
            if attempt:
                await asyncio.sleep(waits[attempt - 1] / 1000)
            # `stop` pudo cerrar la conexión saliente: `ws_connect` lanzaría
            # RuntimeError. No hay ningún await entre esta mirada y la suya.
            if getattr(self._session, "closed", False):
                return None
            try:
                return await self.connect_once(session_id)
            except aiohttp.WSServerHandshakeError as exc:
                if exc.status != 503 or attempt == attempts - 1:
                    return None
            except (TimeoutError, aiohttp.ClientError):
                return None
        return None

    async def connect_once(self, session_id: str) -> aiohttp.ClientWebSocketResponse | None:
        try:
            url = attach_url(self._config.voz.base_url, session_id)
        except ValueError:
            return None
        try:
            return await self._session.ws_connect(
                url,
                headers=self._auth(),
                heartbeat=_WS_HEARTBEAT_S,
            )
        except aiohttp.WSServerHandshakeError:
            raise
        except (TimeoutError, aiohttp.ClientError):
            return None

    def _auth(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self._config.voz.key}"}


async def run_sideband(
    ws: aiohttp.ClientWebSocketResponse,
    *,
    ha: object,
    config: Config,
    device_name: str,
    control_entity: str,
    token_sha256: str | None = None,
    close_requested: asyncio.Event | None = None,
    reconnect=None,
    mirada: MiradaSesion | None = None,
) -> bool:
    del device_name
    sockets = [ws]
    try:
        return await _serve(
            sockets,
            ha=ha,
            config=config,
            control_entity=control_entity,
            token_sha256=token_sha256,
            close_requested=close_requested,
            reconnect=reconnect,
            mirada=mirada or MiradaSesion(),
        )
    except Exception:
        log.exception("el sideband se cortó")
        return False
    finally:
        await _close_quietly(sockets[0])


async def _serve(
    sockets: list,
    *,
    ha: object,
    config: Config,
    control_entity: str,
    token_sha256: str | None,
    close_requested: asyncio.Event | None,
    reconnect,
    mirada: MiradaSesion,
) -> bool:
    deltas: list[dict] = []
    seen: set[str] = set()
    seen_order: list[str] = []
    queued: list[dict] = []
    last_consumed = -1
    loop = asyncio.get_running_loop()
    started = loop.time()
    next_token_check = started + _TOKEN_CHECK_S
    while True:
        ws = sockets[0]
        if _deadline_or_stop(config, close_requested, started, loop):
            return await request_session_close(ws)
        now = loop.time()
        if now >= next_token_check:
            next_token_check = now + _TOKEN_CHECK_S
            if _token_revoked(config, token_sha256, mirada):
                return await request_session_close(ws)
        if queued:
            event = queued.pop(0)
            if not _remember(seen, seen_order, event):
                continue
        else:
            message = await _poll(ws, _poll_timeout(config, started, loop), close_requested)
            if message is None:
                continue
            if message is _STOP:
                return await request_session_close(ws)
            if _socket_dead(message):
                outcome = await _recover(sockets, reconnect, config)
                if outcome == "resume":
                    continue
                return outcome == "closed"
            event = _event_from(message)
            if event is None:
                continue
            if not _remember(seen, seen_order, event):
                continue
        kind = event.get("type")
        if kind == "session.closed":
            return True
        if kind == "session.input_transcript.delta":
            deltas.append(event)
            deltas[:] = bound_deltas(deltas)
            continue
        if kind != "session.delegation.created":
            continue
        if _deadline_or_stop(config, close_requested, started, loop) or _token_revoked(
            config, token_sha256, mirada
        ):
            return await request_session_close(sockets[0])
        delegation = event.get("delegation")
        delegation_id = delegation.get("id") if isinstance(delegation, dict) else None
        if not isinstance(delegation_id, str) or not delegation_id:
            continue
        await _send(
            sockets[0],
            {
                "type": "session.thinking.append",
                "event_id": _event_id("think"),
                "delegation_id": delegation_id,
                "content": "",
            },
        )
        offset = _millis(event.get("offset_ms"), 0)
        if config.voz.settle_ms > 0:
            extra = await _settle(
                sockets[0],
                deltas,
                seen,
                seen_order,
                config,
                close_requested,
            )
            if extra is _DEAD:
                outcome = await _recover(sockets, reconnect, config)
                if outcome == "closed":
                    return True
                if outcome != "resume":
                    return False
            else:
                queued.extend(extra)
                if any(item.get("type") == "session.closed" for item in queued):
                    return True
                if _deadline_or_stop(config, close_requested, started, loop) or _token_revoked(
                    config, token_sha256, mirada
                ):
                    return await request_session_close(sockets[0])
        if _deadline_or_stop(config, close_requested, started, loop) or _token_revoked(
            config, token_sha256, mirada
        ):
            return await request_session_close(sockets[0])
        text = _turn(deltas, offset, last_consumed)
        last_consumed = offset
        deltas[:] = _discard(deltas, offset)
        closed = await _race_handle(
            sockets,
            ha,
            text,
            delegation_id,
            control_entity,
            config,
            close_requested,
            started,
            token_sha256,
            mirada,
        )
        if closed is not None:
            return closed


async def _settle(
    ws: aiohttp.ClientWebSocketResponse,
    deltas: list[dict],
    seen: set[str],
    seen_order: list[str],
    config: Config,
    close_requested: asyncio.Event | None,
) -> list[dict]:
    queued: list[dict] = []
    loop = asyncio.get_running_loop()
    deadline = loop.time() + (config.voz.max_wait_ms / 1000)
    quiet = config.voz.settle_ms / 1000
    last = loop.time()
    while True:
        if close_requested is not None and close_requested.is_set():
            return queued
        now = loop.time()
        remaining = min(quiet - (now - last), deadline - now)
        if remaining <= 0:
            return queued
        try:
            message = await ws.receive(timeout=min(_POLL_S, max(0.05, remaining)))
        except TimeoutError:
            continue
        except Exception:
            return _DEAD
        if _socket_dead(message):
            return _DEAD
        event = _event_from(message)
        if event is None:
            continue
        event_id = event.get("event_id")
        if isinstance(event_id, str) and event_id in seen:
            continue
        if event.get("type") == "session.input_transcript.delta":
            _remember(seen, seen_order, event)
            deltas.append(event)
            deltas[:] = bound_deltas(deltas)
            last = loop.time()
            continue
        queued.append(event)


def _turn(deltas: list[dict], offset_ms: int, last_consumed_ms: int) -> str:
    chosen: list[tuple[int, int, str]] = []
    for event in deltas:
        delta = event.get("delta")
        if not isinstance(delta, str):
            continue
        start = _millis(event.get("start_ms"), 0)
        end = _millis(event.get("end_ms"), start)
        if start < offset_ms and end > last_consumed_ms:
            chosen.append((start, end, delta))
    chosen.sort()
    return "".join(part for _start, _end, part in chosen).strip()


def _discard(deltas: list[dict], offset_ms: int) -> list[dict]:
    kept: list[dict] = []
    for event in deltas:
        if _millis(event.get("start_ms"), 0) >= offset_ms:
            kept.append(event)
    return kept


async def _handle(
    ws: aiohttp.ClientWebSocketResponse,
    ha: object,
    text: str,
    delegation_id: str,
    control_entity: str,
    config: Config,
    token_sha256: str | None = None,
    mirada: MiradaSesion | None = None,
) -> None:
    inscrita: bool | None = True

    async def still_allowed() -> bool:
        # Para actuar en la casa no basta con que no conste revocado.
        nonlocal inscrita
        if token_sha256 is not None:
            inscrita = (mirada or MiradaSesion()).inscrita(
                config.data_dir, token_sha256, token_enrolled
            )
        return inscrita is True

    if not text:
        spoken = frases().sin_pedido
    else:
        parsed = interpretar(text)
        if not config.lights:
            spoken = frases().sin_herramienta
        elif parsed is None:
            spoken = frases().no_entendido
        else:
            area, estado = parsed
            result = await aplicar_luz(
                ha,
                area,
                estado,
                lights=config.lights,
                control_entity=control_entity,
                confirm_seconds=config.confirm_seconds,
                before_command=still_allowed,
            )
            if result is not None:
                spoken = result.spoken
            elif inscrita is None:
                spoken = luz_frases().no_enviada
            else:
                return
    await _send(
        ws,
        {
            "type": "session.commentary.append",
            "event_id": _event_id("say"),
            "delegation_id": delegation_id,
            "content": spoken,
        },
    )


async def request_session_close(
    ws: aiohttp.ClientWebSocketResponse,
    *,
    wait_s: float = _CLOSE_WAIT_S,
) -> bool:
    if getattr(ws, "closed", True):
        return False
    try:
        await ws.send_json({"type": "session.close", "event_id": _event_id("close")})
    except Exception:
        log.exception("no se pudo pedir el cierre de la sesión")
        return False
    loop = asyncio.get_running_loop()
    deadline = loop.time() + wait_s
    while loop.time() < deadline:
        try:
            message = await ws.receive(timeout=min(1.0, max(0.05, deadline - loop.time())))
        except TimeoutError:
            continue
        except Exception:
            return False
        if _socket_dead(message):
            return False
        event = _event_from(message)
        if event is not None and event.get("type") == "session.closed":
            return True
    return False


async def _recover(sockets: list, reconnect, config: Config) -> str:
    # Por debajo de 3 s se reanuda y el replay se deduplica por event_id.
    # Por encima se pierde historia, así que solo se manda session.close.
    if reconnect is None:
        return "dead"
    loop = asyncio.get_running_loop()
    noticed = loop.time()
    waits = config.voz.attach_backoff_ms
    attempts = 1 + len(waits)
    new_socket = None
    for attempt in range(attempts):
        if attempt:
            await asyncio.sleep(waits[attempt - 1] / 1000)
        try:
            candidate = await reconnect()
        except Exception:
            log.exception("no se pudo readjuntar el sideband")
            candidate = None
        if candidate is not None:
            new_socket = candidate
            break
    if new_socket is None:
        return "dead"
    gap = loop.time() - noticed
    old = sockets[0]
    sockets[0] = new_socket
    await _close_quietly(old)
    if gap > _REPLAY_GAP_S:
        confirmed = await request_session_close(new_socket)
        return "closed" if confirmed else "dead"
    return "resume"


async def _race_handle(
    sockets: list,
    ha: object,
    text: str,
    delegation_id: str,
    control_entity: str,
    config: Config,
    close_requested: asyncio.Event | None,
    started: float,
    token_sha256: str | None,
    mirada: MiradaSesion | None = None,
) -> bool | None:
    mirada = mirada or MiradaSesion()
    tool = asyncio.create_task(
        _handle(
            sockets[0], ha, text, delegation_id, control_entity, config, token_sha256, mirada
        )
    )
    watch = asyncio.create_task(
        _until_stop(config, close_requested, started, token_sha256, mirada)
    )
    try:
        done, _pending = await asyncio.wait({tool, watch}, return_when=asyncio.FIRST_COMPLETED)
    except asyncio.CancelledError:
        tool.cancel()
        watch.cancel()
        raise
    loop = asyncio.get_running_loop()
    stop = watch in done and (
        tool not in done
        or _deadline_or_stop(config, close_requested, started, loop)
        or _token_revoked(config, token_sha256, mirada)
    )
    if not stop:
        watch.cancel()
        with contextlib.suppress(asyncio.CancelledError):
            await watch
        tool.result()
        return None
    tool.cancel()
    with contextlib.suppress(asyncio.CancelledError):
        await tool
    return await request_session_close(sockets[0])


async def _until_stop(
    config: Config,
    close_requested: asyncio.Event | None,
    started: float,
    token_sha256: str | None,
    mirada: MiradaSesion | None = None,
) -> None:
    mirada = mirada or MiradaSesion()
    loop = asyncio.get_running_loop()
    next_token_check = loop.time()
    while not _deadline_or_stop(config, close_requested, started, loop):
        now = loop.time()
        if now >= next_token_check:
            next_token_check = now + _TOKEN_CHECK_S
            if _token_revoked(config, token_sha256, mirada):
                return
        await asyncio.sleep(0.05)


async def _close_quietly(ws: aiohttp.ClientWebSocketResponse) -> None:
    if getattr(ws, "closed", True):
        return
    try:
        await ws.close()
    except Exception:
        log.exception("no se pudo cerrar el socket del sideband")


async def _poll(
    ws: aiohttp.ClientWebSocketResponse,
    timeout: float,
    close_requested: asyncio.Event | None,
):
    if close_requested is not None and close_requested.is_set():
        return _STOP
    try:
        message = await ws.receive(timeout=timeout)
    except TimeoutError:
        return None
    if close_requested is not None and close_requested.is_set():
        return _STOP
    return message


async def _send(ws: aiohttp.ClientWebSocketResponse, payload: dict) -> None:
    # Con el socket cerrándose no se lanza: el bucle lo lee muerto y sigue como
    # en cualquier corte (lee el `session.closed` pendiente o reconecta).
    with contextlib.suppress(ConnectionResetError):
        await ws.send_json(payload)


def _deadline_or_stop(
    config: Config,
    close_requested: asyncio.Event | None,
    started: float,
    loop: asyncio.AbstractEventLoop,
) -> bool:
    if close_requested is not None and close_requested.is_set():
        return True
    return loop.time() >= started + config.max_seconds


def _token_revoked(
    config: Config, token_sha256: str | None, mirada: MiradaSesion | None = None
) -> bool:
    if token_sha256 is None:
        return False
    return (mirada or MiradaSesion()).revocada(config.data_dir, token_sha256, token_enrolled)


def _poll_timeout(config: Config, started: float, loop: asyncio.AbstractEventLoop) -> float:
    remaining = started + config.max_seconds - loop.time()
    if remaining <= 0:
        return 0.05
    return min(_POLL_S, max(0.05, remaining))


def _remember(seen: set[str], seen_order: list[str], event: dict) -> bool:
    event_id = event.get("event_id")
    if not isinstance(event_id, str):
        return True
    if event_id in seen:
        return False
    seen.add(event_id)
    seen_order.append(event_id)
    while len(seen_order) > _MAX_SEEN:
        oldest = seen_order.pop(0)
        seen.discard(oldest)
    return True


def _event_from(message: object) -> dict | None:
    if getattr(message, "type", None) != aiohttp.WSMsgType.TEXT:
        return None
    try:
        event = json.loads(message.data)
    except json.JSONDecodeError:
        return None
    if not isinstance(event, dict):
        return None
    return event


def _socket_dead(message: object) -> bool:
    return getattr(message, "type", None) in (
        aiohttp.WSMsgType.CLOSE,
        aiohttp.WSMsgType.CLOSING,
        aiohttp.WSMsgType.CLOSED,
        aiohttp.WSMsgType.ERROR,
    )


def _millis(value: object, default: int) -> int:
    if isinstance(value, bool) or not isinstance(value, int):
        return default
    return value


def _event_id(prefix: str) -> str:
    return f"{prefix}_{uuid.uuid4().hex}"
