"""Servicio HTTPS de Core."""

from __future__ import annotations

import asyncio
from collections import OrderedDict
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from decimal import Decimal
import ipaddress
import json
import logging
import sys
import time
from typing import Any

import aiohttp
from aiohttp import web

from . import __version__, rutas_recordatorios
from .avisos import Avisos
from .budget import Budget
from .config import Config
from .devices import (
    REVOKE_POLL_S,
    ROLES,
    MiradaSesion,
    device_entry_for_header,
    load_devices,
    token_enrolled,
)
from .dispositivos import (
    SessionState,
    scripts as scripts_dispositivo,
    servicios as servicios_dispositivo,
)
from .encargos import Encargos, _SUSTITUTO
from .ha import HomeAssistant
from .httpbody import leer_json
from .herramientas import Herramientas
from .live import traza_de_envio
from .memoria import Memoria
from .memoria_casa import MemoriaCasa
from .memoria_local import MemoriaLocal
from .redact import install as install_redactor
from .recordatorios import Recordatorios
from .respuestas import _json, _unauthorized
from .rutas_puente import RutasPuente
from .tlsutil import load_or_create, load_pair, pin_of_certificate
from .voz.contrato import (
    OPEN_ATTEMPT_MIN_S,
    OPEN_DEADLINE_S,
    OPEN_POST_TIMEOUT_S,
    OPEN_RETRY_DELAYS,
    PREPARE_RETRY_MAX_S,
    PREPARE_RETRY_START_S,
    Proveedor,
)
from .voz.registro import PROVEEDORES

log = logging.getLogger("nucleo")

_MAX_OFFER_CHARS = 65536
_SESSIONS_PER_MINUTE = 6
_RATE_WINDOW_S = 60.0
_STOP_WAIT_S = 5.0
_CLOSE_HTTP_S = 10.0
_MAX_TOOL_NAME = 64
_CLIENT_POLL_S = 0.05


@dataclass
class _Slot:
    device: str
    token_sha256: str
    started: float
    expires_at: float = 0.0
    max_seconds_total: int = 0
    close_requested: asyncio.Event = field(default_factory=asyncio.Event)
    done: asyncio.Event = field(default_factory=asyncio.Event)
    session_id: str | None = None
    finished: bool = False
    socket: aiohttp.ClientWebSocketResponse | None = None
    tool_results: OrderedDict[str, dict] = field(default_factory=OrderedDict)
    tool_locks: dict[str, asyncio.Lock] = field(default_factory=dict)
    renew_lock: asyncio.Lock = field(default_factory=asyncio.Lock)
    device_state: SessionState = field(default_factory=SessionState)
    mirada: MiradaSesion = field(default_factory=MiradaSesion)


class CoreServer:
    def __init__(
        self,
        config: Config,
        *,
        clock: Callable[[], float] = time.monotonic,
        prepare_retry_start: float = PREPARE_RETRY_START_S,
        prepare_retry_max: float = PREPARE_RETRY_MAX_S,
        open_deadline_s: float = OPEN_DEADLINE_S,
        open_post_timeout_s: float = OPEN_POST_TIMEOUT_S,
        open_retry_delays: tuple[float, ...] = OPEN_RETRY_DELAYS,
        open_attempt_min_s: float = OPEN_ATTEMPT_MIN_S,
    ) -> None:
        self.config = config
        self.pin = ""
        self.url = ""
        self._clock = clock
        self._prepare_retry_start = prepare_retry_start
        self._prepare_retry_max = prepare_retry_max
        self._open_deadline_s = open_deadline_s
        self._open_post_timeout_s = open_post_timeout_s
        self._open_retry_delays = open_retry_delays
        self._open_attempt_min_s = open_attempt_min_s
        self._runner: web.AppRunner | None = None
        self._outbound: aiohttp.ClientSession | None = None
        self._preparer: Any = None
        self._memoria: Memoria | None = None
        self._detenido = False
        self._memoria_local: MemoriaLocal | None = None
        if config.memoria_local:
            self._memoria_local = MemoriaLocal(config.data_dir, timezone=config.timezone)
        self._memoria_casa = MemoriaCasa(
            home_assistant=lambda: self._almacen_memoria(),
            memoria=lambda: self._memoria,
            preparador=lambda: self._preparer,
            detenido=lambda: self._detenido,
        )
        self._tasks: set[asyncio.Task[None]] = set()
        self._slots: list[_Slot] = []
        self._attempts: dict[str, list[float]] = {}
        self._encargos: Encargos | None = None
        if config.encargos_enabled:
            self._encargos = Encargos(
                config.data_dir,
                timezone=config.timezone,
                por_dia=config.encargos_por_dia,
                activos=config.encargos_activos,
                texto_min=config.encargos_texto_min,
                texto_max=config.encargos_texto_max,
                avisar=config.con_casa and config.encargos_avisos,
            )
        self._subscribers: dict[str, list[asyncio.Queue[bytes]]] = {}
        self._gate = asyncio.Lock()
        self._rutas_puente = RutasPuente(
            self._identity_role, lambda: self._encargos, config.idioma
        )
        self._recordatorios: Recordatorios | None = None
        if config.recordatorios_enabled:
            self._recordatorios = Recordatorios(
                config.data_dir,
                timezone=config.timezone,
                max_activos=config.recordatorios_max_activos,
                texto_max=config.recordatorios_texto_max,
            )
        self._avisos = Avisos(
            config,
            lambda: self._recordatorios,
            lambda: self._home_assistant(),
            encargos=lambda: self._encargos,
        )
        self._herramientas = Herramientas(
            lambda: self.config,
            encargos=lambda: self._encargos,
            recordatorios=lambda: self._recordatorios,
            memoria_casa=self._memoria_casa,
            casa=lambda: self._home_assistant(),
            permitido=lambda slot: self._tool_allowed(slot),
        )
        self._budget = Budget(
            config.budget_path,
            config.day_limit_usd,
            config.total_limit_usd,
            config.timezone,
        )

    @property
    def _proveedor(self) -> Proveedor:
        return PROVEEDORES[self.config.live_provider]

    def _nombres_de_voz(self) -> dict[str, str]:
        """Quién presta la voz, cómo se habla con él y en qué idioma: lo que la app necesita."""
        return {
            "provider": self.config.live_provider,
            "dialect": self._proveedor.capacidades.dialecto,
            "idioma": self.config.idioma,
        }

    async def start(self) -> None:
        install_redactor(
            [
                secret
                for secret in (self.config.voz.key, self.config.ha_token)
                if secret
            ]
        )
        host = assert_host(self.config.host)
        cert_path, key_path = load_or_create(self.config.data_dir, host)
        context, certificate = load_pair(cert_path, key_path)
        self.pin = pin_of_certificate(certificate)
        self._outbound = aiohttp.ClientSession(
            cookie_jar=aiohttp.DummyCookieJar(),
            timeout=aiohttp.ClientTimeout(total=20),
            trace_configs=[traza_de_envio()],
        )
        app = web.Application(client_max_size=96 * 1024)
        app.router.add_get("/v1/health", self._health)
        app.router.add_get("/v1/live/events", self._events)
        app.router.add_post("/v1/live/session", self._session)
        app.router.add_post("/v1/live/session/{session_id}/close", self._close)
        app.router.add_post("/v1/live/session/{session_id}/renew", self._renew)
        app.router.add_post("/v1/live/session/{session_id}/tool", self._tool)
        if self.config.encargos_enabled:
            self._rutas_puente.registrar(app.router)
        if self.config.recordatorios_enabled:
            rutas_recordatorios.registrar(
                app.router,
                self.config.data_dir,
                self._recordatorios,
                self._herramientas.candado_recordatorios,
            )
        self._runner = web.AppRunner(app, access_log=None)
        try:
            await self._runner.setup()
            site = web.TCPSite(self._runner, host, self.config.port, ssl_context=context)
            await site.start()
        except BaseException:
            runner, self._runner = self._runner, None
            if runner is not None:
                await runner.cleanup()
            outbound, self._outbound = self._outbound, None
            if outbound is not None:
                await outbound.close()
            raise
        bound_port = self._runner.addresses[0][1]
        self.url = f"https://{_format_host(host)}:{bound_port}"
        sys.stdout.write(f"pin={self.pin}\nurl={self.url}\nport={bound_port}\nlistening=1\n")
        sys.stdout.flush()
        capacidades = self._proveedor.capacidades
        if capacidades.herramientas == "app" and self.config.con_memoria:
            self._memoria = Memoria(self._almacen_memoria)
        if capacidades.preparada:
            self._preparer = self._proveedor.preparar(self)
            self._preparer.start()
        self._avisos.arrancar()

    async def stop(self) -> None:
        self._detenido = True
        await self._avisos.parar()
        await self._memoria_casa.parar()
        if self._preparer is not None:
            await self._preparer.stop()
            self._preparer = None
        self._memoria = None
        for slot in self._slots:
            slot.close_requested.set()
        if self._tasks:
            pending = list(self._tasks)
            try:
                await asyncio.wait_for(
                    asyncio.gather(*pending, return_exceptions=True),
                    timeout=_STOP_WAIT_S,
                )
            except TimeoutError:
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
        self._tasks.clear()
        if self._outbound is not None:
            await self._outbound.close()
            self._outbound = None
        if self._runner is not None:
            await self._runner.cleanup()
            self._runner = None

    async def _health(self, request: web.Request) -> web.Response:
        # Sin token quedan `ok` y `version`: el vigía de Home Assistant exige los dos.
        publico = {"ok": True, "version": __version__}
        header = request.headers.get("Authorization")
        data_dir = self.config.data_dir
        entry = None
        if header is not None:
            entry = device_entry_for_header(header, load_devices(data_dir))
        if entry is None or entry.get("role", "tablet") not in ROLES:
            return _json(publico)
        return _json(
            {
                **publico,
                **self._nombres_de_voz(),
                **{nombre: _key_status(self.config.clave_de(nombre)) for nombre in PROVEEDORES},
                "home_assistant": _key_status(self.config.ha_token),
            }
        )

    async def _events(self, request: web.Request) -> web.StreamResponse:
        identity = self._identity(request)
        if identity is None:
            return _unauthorized()
        _name, digest = identity
        queue: asyncio.Queue[bytes] = asyncio.Queue()
        self._subscribers.setdefault(digest, []).append(queue)
        response = web.StreamResponse(
            status=200,
            headers={
                "Content-Type": "text/event-stream; charset=utf-8",
                "Cache-Control": "no-cache, no-transform",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )
        await response.prepare(request)
        loop = asyncio.get_running_loop()
        next_heartbeat = loop.time()
        # Abrir exigió leer la lista (`_identity`); ya abierto, solo corta una lectura buena.
        mirada = MiradaSesion()
        try:
            if not mirada.revocada(self.config.data_dir, digest, token_enrolled):
                await response.write(_sse("voice", **self._nombres_de_voz()))
            while True:
                if mirada.revocada(self.config.data_dir, digest, token_enrolled):
                    await response.write(_sse("close", reason="revoked"))
                    break
                # Al parar, el stream sigue solo hasta mandar el `close` de sus sesiones.
                if (
                    self._detenido
                    and queue.empty()
                    and not any(slot.token_sha256 == digest for slot in self._slots)
                ):
                    break
                now = loop.time()
                if now >= next_heartbeat:
                    await response.write(b": heartbeat\n\n")
                    next_heartbeat = now + self.config.heartbeat_ms / 1000
                # wait_for cancela esta tarea y aiohttp no reanuda el stream.
                timeout = min(REVOKE_POLL_S, max(0.05, next_heartbeat - loop.time()))
                try:
                    item = await _queue_get(queue, timeout)
                except TimeoutError:
                    continue
                await response.write(item)
        except (asyncio.CancelledError, ConnectionError, RuntimeError):
            pass
        finally:
            subscribers = self._subscribers.get(digest, [])
            if queue in subscribers:
                subscribers.remove(queue)
            if not self._subscribers.get(digest):
                self._subscribers.pop(digest, None)
        return response

    async def _session(self, request: web.Request) -> web.Response:
        identity = self._identity(request)
        if identity is None:
            return _unauthorized()
        device, digest = identity
        try:
            body = await leer_json(request)
        except (json.JSONDecodeError, aiohttp.ContentTypeError, ValueError):
            return _json({"error": "bad_request"}, status=400)
        if not isinstance(body, dict):
            return _json({"error": "bad_request"}, status=400)
        offer = body.get("offer_sdp")
        mode = body.get("mode")
        if mode != "station" or not isinstance(offer, str) or not _valid_offer(offer):
            return _json({"error": "bad_request"}, status=400)
        if "provider" in body and body.get("provider") != self.config.live_provider:
            return _json({"error": "provider_mismatch", **self._nombres_de_voz()}, status=409)
        loop = asyncio.get_running_loop()
        async with self._gate:
            # Sin await hasta `_admit`: lo admitido antes de parar ya está en `_slots` y recibe el aviso.
            if self._detenido:
                return _json({"error": "busy"}, status=503)
            admitted, slot = self._admit(device, digest, loop.time())
        if admitted == 429:
            return _json({"error": "rate"}, status=429)
        if admitted == 409 or slot is None:
            return _json({"error": "busy"}, status=409)
        try:
            return await self._open_session(slot, device, offer, request)
        finally:
            if slot.session_id is None:
                # La parada cortó una apertura en vuelo: sin tarea que la atienda, el aviso sale de aquí.
                if self._detenido:
                    self._publish(digest, "close", self._motivo_cierre(slot))
                self._retire_now(slot)
            elif _client_gone(request):
                log.info(
                    "el cliente cerro la conexion al abrir; se retira la sesion %s",
                    slot.session_id,
                )
                self._retire_now(slot)

    async def _open_session(
        self,
        slot: _Slot,
        device: str,
        offer: str,
        request: web.Request,
    ) -> web.Response:
        return await self._proveedor.abrir(self, slot, device, offer, request)

    async def _await_or_gone(
        self,
        call: Callable[[], Awaitable[object]],
        request: web.Request,
    ) -> tuple[object | None, bool]:
        """Espera un POST al proveedor y lo cancela si el cliente se va antes.

        Sirve igual para la creación, para el :webrtc de una preparada y para
        el de una interacción nueva.
        """
        post = asyncio.ensure_future(call())
        try:
            while True:
                done, _pending = await asyncio.wait({post}, timeout=_CLIENT_POLL_S)
                if post in done:
                    return post.result(), False
                if _client_gone(request):
                    post.cancel()
                    # `wait` absorbe el CancelledError del POST y deja pasar
                    # el de esta tarea: no se traga la cancelación propia.
                    await asyncio.wait({post})
                    return None, True
        finally:
            if not post.done():
                post.cancel()

    def _se_fue(self, request: web.Request) -> bool:
        """Si la app ya cortó la conexión; para el proveedor de voz."""
        return _client_gone(request)

    async def _pause_or_gone(self, delay: float, request: web.Request) -> bool:
        """Duerme la pausa entre intentos, cortándola si el cliente se fue."""
        loop = asyncio.get_running_loop()
        until = loop.time() + delay
        while True:
            left = until - loop.time()
            if left <= 0:
                break
            await asyncio.sleep(min(_CLIENT_POLL_S, left))
            if _client_gone(request):
                return True
        return _client_gone(request)

    async def _record_close(self, slot: _Slot) -> None:
        if slot.session_id is None:
            return
        try:
            await self._budget.close(slot.session_id)
        except Exception:
            # El registro queda abierto y se conserva; el cupo se libera igual.
            log.exception("no se pudo anotar el cierre de la sesión")

    async def _tool(self, request: web.Request) -> web.Response:
        identity = self._identity(request)
        if identity is None:
            return _unauthorized()
        _device, digest = identity
        if self._proveedor.capacidades.herramientas != "app":
            return _json({"error": "not_found"}, status=404)
        try:
            body = await leer_json(request)
        except (json.JSONDecodeError, aiohttp.ContentTypeError, ValueError):
            return _json({"error": "bad_request"}, status=400)
        parsed = _tool_request(body)
        if isinstance(parsed, web.Response):
            return parsed
        call_id, name, arguments = parsed
        slot = self._owned_slot(request.match_info["session_id"], digest)
        if slot is None:
            return _json({"error": "not_found"}, status=404)
        return await self._herramientas.ejecutar(slot, call_id, name, arguments)

    def _identity_role(self, request: web.Request, role: str) -> dict[str, str] | None:
        entry = device_entry_for_header(
            request.headers.get("Authorization"),
            load_devices(self.config.data_dir),
        )
        if entry is None:
            return None
        if entry.get("role", "tablet") != role:
            return None
        if not token_enrolled(self.config.data_dir, entry["token_sha256"]):
            return None
        return entry

    def _tool_allowed(self, slot: _Slot) -> bool:
        if slot.finished or slot.close_requested.is_set():
            return False
        if not token_enrolled(self.config.data_dir, slot.token_sha256):
            slot.close_requested.set()
            return False
        loop = asyncio.get_running_loop()
        if loop.time() >= self._slot_expires_at(slot):
            return False
        return True

    def _slot_expires_at(self, slot: _Slot) -> float:
        if slot.expires_at > 0:
            return slot.expires_at
        return slot.started + self.config.max_seconds

    def _notas_memoria(self) -> list[str]:
        memoria = self._memoria
        return memoria.notas if memoria is not None else []

    def _almacen_memoria(self) -> HomeAssistant | MemoriaLocal:
        """Dónde viven las notas: el almacén local o Home Assistant."""
        if self._memoria_local is not None:
            return self._memoria_local
        return self._home_assistant()

    def _home_assistant(self) -> HomeAssistant:
        allow_entities = list(self.config.lights.values())
        services: set[tuple[str, str]] = {
            ("light", "turn_on"),
            ("light", "turn_off"),
            ("switch", "turn_on"),
            ("switch", "turn_off"),
        }
        scripts: set[str] = set()
        for device in self.config.dispositivos.values():
            allow_entities.append(device.entidad)
            services |= servicios_dispositivo(device.tipo)
            scripts |= scripts_dispositivo(device.tipo)
        return HomeAssistant(
            self._require_outbound(),
            self.config.ha_url,
            self.config.ha_token,
            self.config.control_flag_entity,
            self.config.ha_timeout_s,
            allow_entities,
            services=services,
            scripts=scripts,
        )

    def _owned_slot(self, session_id: str, digest: str) -> _Slot | None:
        for item in self._slots:
            if item.session_id == session_id and item.token_sha256 == digest and not item.finished:
                return item
        return None

    def _retire_now(self, slot: _Slot) -> None:
        slot.close_requested.set()
        slot.finished = True
        if slot.session_id is not None:
            log.info("sesion cerrada %s", slot.session_id)
        slot.done.set()
        self._slots = [item for item in self._slots if item is not slot]

    async def _renew(self, request: web.Request) -> web.Response:
        identity = self._identity(request)
        if identity is None:
            return _unauthorized()
        _device, digest = identity
        if not self._proveedor.capacidades.renovable:
            return _json({"error": "not_found"}, status=404)
        try:
            body = await leer_json(request)
        except (json.JSONDecodeError, aiohttp.ContentTypeError, ValueError):
            return _json({"error": "bad_request"}, status=400)
        if not isinstance(body, dict):
            return _json({"error": "bad_request"}, status=400)
        session_id = request.match_info["session_id"]
        slot = self._owned_slot(session_id, digest)
        if slot is None:
            return _json({"error": "not_found"}, status=404)
        return await self._proveedor.renovar(self, slot, session_id)

    async def _close(self, request: web.Request) -> web.Response:
        identity = self._identity(request)
        if identity is None:
            return _unauthorized()
        _name, digest = identity
        session_id = request.match_info["session_id"]
        slot = next(
            (
                item
                for item in self._slots
                if item.session_id == session_id and item.token_sha256 == digest and not item.finished
            ),
            None,
        )
        if slot is None:
            return web.Response(status=202, text="", headers={"Cache-Control": "no-store"})
        slot.close_requested.set()
        try:
            await asyncio.wait_for(slot.done.wait(), timeout=_CLOSE_HTTP_S)
        except TimeoutError:
            pass
        return web.Response(status=202, text="", headers={"Cache-Control": "no-store"})

    def _admit(self, device: str, digest: str, now: float) -> tuple[int | None, _Slot | None]:
        self._prune_attempts(now)
        recent = [stamp for stamp in self._attempts.get(digest, []) if now - stamp < _RATE_WINDOW_S]
        if len(recent) >= _SESSIONS_PER_MINUTE:
            self._attempts[digest] = recent
            return 429, None
        recent.append(now)
        self._attempts[digest] = recent
        if any(slot.device == device and not slot.finished for slot in self._slots):
            return 409, None
        slot = _Slot(
            device=device,
            token_sha256=digest,
            started=now,
            expires_at=now + self.config.max_seconds,
            max_seconds_total=self.config.max_seconds,
        )
        self._slots.append(slot)
        return None, slot

    def _prune_attempts(self, now: float) -> None:
        for key, stamps in list(self._attempts.items()):
            fresh = [stamp for stamp in stamps if now - stamp < _RATE_WINDOW_S]
            if fresh:
                self._attempts[key] = fresh
            else:
                del self._attempts[key]

    def _identity(self, request: web.Request) -> tuple[str, str] | None:
        entry = device_entry_for_header(
            request.headers.get("Authorization"),
            load_devices(self.config.data_dir),
        )
        if entry is None or entry.get("role", "tablet") != "tablet":
            return None
        digest = entry["token_sha256"]
        if not token_enrolled(self.config.data_dir, digest):
            return None
        return entry["name"], digest

    def _motivo_cierre(self, slot: _Slot) -> str | None:
        """Por qué Core cierra la sesión; None si no es cosa suya."""
        # La mirada no lanza: aquí no se puede, porque el cierre viene detrás.
        if slot.mirada.revocada(self.config.data_dir, slot.token_sha256, token_enrolled):
            return "revoked"
        if self._detenido:
            return "core_stopped"
        if asyncio.get_running_loop().time() >= slot.expires_at:
            return "expired"
        return None

    def _publish(self, token_sha256: str, name: str, reason: str | None = None) -> None:
        payload = _sse(name, **({"reason": reason} if reason else {}))
        for queue in list(self._subscribers.get(token_sha256, ())):
            queue.put_nowait(payload)

    def _require_outbound(self) -> aiohttp.ClientSession:
        if self._outbound is None:
            raise RuntimeError("el servidor no está iniciado")
        return self._outbound

    async def _release_budget(self, cost: Decimal, day_key: str) -> None:
        # Si se cancela la tarea que abre (`stop`), shield deja que la
        # liberación termine para no perder la reserva.
        await asyncio.shield(self._budget.release(cost, day_key))

    async def _budget_allows_session(self) -> bool:
        # Solo mira: abrir una sesión reserva este mismo costo.
        cost = self._proveedor.costo("", self.config.max_seconds)
        return await self._budget.remaining() >= cost


def assert_host(host: str) -> str:
    if not isinstance(host, str) or not host or host != host.strip():
        raise ValueError("el host tiene que ser una IP literal")
    try:
        address = ipaddress.ip_address(host.split("%", 1)[0])
    except ValueError as exc:
        raise ValueError("el host tiene que ser una IP literal") from exc
    if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped is not None:
        address = address.ipv4_mapped
    if address.is_unspecified:
        raise ValueError("no se escucha en todas las interfaces; pasa una sola dirección con --host")
    return host


def _format_host(host: str) -> str:
    return f"[{host}]" if ":" in host else host


def _valid_offer(offer: str) -> bool:
    if len(offer) > _MAX_OFFER_CHARS or not offer.startswith("v=0"):
        return False
    return any(line.startswith("m=audio") for line in offer.splitlines())


def _client_gone(request: web.Request) -> bool:
    transport = request.transport
    return transport is None or transport.is_closing()


def _tool_request(body: object) -> tuple[str, str, dict] | web.Response:
    if not isinstance(body, dict):
        return _json({"error": "bad_request"}, status=400)
    call_id = body.get("call_id")
    name = body.get("name")
    arguments = body.get("arguments")
    if isinstance(call_id, str):
        call_id = call_id.strip()
    if isinstance(name, str):
        name = name.strip()
    if (
        not isinstance(call_id, str)
        or not call_id
        or len(call_id) > 128
        or any(ord(ch) < 32 for ch in call_id)
        # Un sustituto suelto no se puede guardar en UTF-8.
        or _SUSTITUTO.search(call_id)
    ):
        return _json({"error": "bad_request"}, status=400)
    if not isinstance(name, str) or not name or len(name) > _MAX_TOOL_NAME or any(ord(ch) < 32 for ch in name):
        return _json({"error": "bad_request"}, status=400)
    if not isinstance(arguments, dict):
        return _json({"error": "bad_request"}, status=400)
    # Opcional: la app dice si la persona habló desde la llamada anterior con la
    # misma orden. Va fuera de `arguments`, que los escribe el modelo.
    hubo_voz = body.get("hubo_voz")
    if hubo_voz is not None and not isinstance(hubo_voz, bool):
        return _json({"error": "bad_request"}, status=400)
    if hubo_voz is False and arguments.get("confirmado") is True:
        # Nadie habló: el «sí» lo puso el modelo, así que se vuelve a preguntar.
        arguments = {**arguments, "confirmado": False}
    return call_id, name, arguments


def _key_status(secret: str) -> str:
    return "configured" if secret else "missing"


async def _queue_get(queue: asyncio.Queue[bytes], timeout: float) -> bytes:
    getter = asyncio.create_task(queue.get())
    try:
        done, _pending = await asyncio.wait({getter}, timeout=timeout)
    except asyncio.CancelledError:
        getter.cancel()
        raise
    if getter not in done:
        getter.cancel()
        try:
            await getter
        except asyncio.CancelledError:
            pass
        raise TimeoutError
    return getter.result()


def _sse(name: str, **campos: str) -> bytes:
    payload = {"type": name, **campos}
    data = json.dumps(payload, separators=(",", ":"))
    return f"event: {name}\ndata: {data}\n\n".encode("utf-8")
