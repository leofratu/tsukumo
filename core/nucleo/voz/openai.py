"""OpenAI en Core: crear la sesión, adjuntar el sideband y atenderlo.

Experimental: solo luces. La reserva se toma antes de llamar a OpenAI y vuelve
solo si no pudo abrir la sesión. El protocolo está en `nucleo/live.py`.
"""

from __future__ import annotations

import asyncio
from decimal import Decimal
import functools
import logging
from typing import TYPE_CHECKING

import aiohttp
from aiohttp import web

from ..budget import _has_video
from ..ha import HomeAssistant
from ..live import Envio, LiveClient, request_session_close, run_sideband
from ..redact import leaks as _leaks
from ..respuestas import _json

if TYPE_CHECKING:
    from ..server import CoreServer, _Slot

log = logging.getLogger("nucleo")


async def _open_openai(
    core: CoreServer,
    slot: _Slot,
    device: str,
    offer: str,
    _request: web.Request,
) -> web.Response:
    cost = core._proveedor.costo(offer, core.config.max_seconds)
    day_key = await core._budget.reserve(cost)
    if day_key is None:
        return _json({"error": "budget"}, status=402)
    try:
        outbound = core._require_outbound()
        if outbound.closed:
            # `stop` la está cerrando: el POST no puede salir.
            raise RuntimeError("la conexión saliente está cerrada")
    except RuntimeError:
        await core._release_budget(cost, day_key)
        raise
    live = LiveClient(outbound, core.config)
    envio = Envio()
    fallida = functools.partial(
        _settle_failed_create, core, envio, cost, day_key, device, offer
    )
    try:
        created = await live.create(offer, envio)
    except BaseException:
        # También lo que `create` no sabe leer: ante la duda, se anota.
        await asyncio.shield(fallida())
        raise
    if created is None:
        await asyncio.shield(fallida())
        return _json({"error": "upstream"}, status=502)
    if _leaks(created.answer_sdp, core.config) or _leaks(created.session_id, core.config):
        safe_id = created.session_id if not _leaks(created.session_id, core.config) else "redacted"
        await core._budget.remember(
            session_id=safe_id,
            device=device,
            cost=cost,
            max_seconds=core.config.max_seconds,
            video=_has_video(offer),
            status="rejected",
        )
        return _json({"error": "upstream"}, status=502)
    attach_fallido = functools.partial(
        core._budget.remember,
        session_id=created.session_id,
        device=device,
        cost=cost,
        max_seconds=core.config.max_seconds,
        video=_has_video(offer),
        status="attach_failed",
    )
    try:
        socket = await live.attach(created.session_id)
    except BaseException:
        await asyncio.shield(attach_fallido())
        raise
    if socket is None:
        await attach_fallido()
        return _json({"error": "sideband"}, status=502)
    try:
        await core._budget.remember(
            session_id=created.session_id,
            device=device,
            cost=cost,
            max_seconds=core.config.max_seconds,
            video=_has_video(offer),
            status="open",
        )
    except Exception:
        log.exception("no se pudo registrar la sesión")
        try:
            await request_session_close(socket, wait_s=1.0)
        finally:
            await asyncio.shield(_close_ws(socket))
        return _json({"error": "budget"}, status=500)
    try:
        remaining = await core._budget.remaining()
    except BaseException:
        # La app no llega a conocer el id: se pide el cierre y `_session`
        # libera el cupo. La reserva ya quedó anotada.
        try:
            await request_session_close(socket, wait_s=1.0)
        finally:
            await asyncio.shield(_close_ws(socket))
        raise
    slot.session_id = created.session_id
    slot.socket = socket
    ha = HomeAssistant(
        outbound,
        core.config.ha_url,
        core.config.ha_token,
        core.config.control_flag_entity,
        core.config.ha_timeout_s,
        core.config.lights.values(),
    )
    task = asyncio.create_task(core._proveedor.atender(core, slot, socket, ha))
    core._tasks.add(task)
    task.add_done_callback(core._tasks.discard)
    log.info("sesion creada %s", created.session_id)
    return _json(
        {
            "session_id": created.session_id,
            "answer_sdp": created.answer_sdp,
            "max_seconds": core.config.max_seconds,
            "budget_remaining_usd": remaining,
            "provider": "openai",
            "dialect": core._proveedor.capacidades.dialecto,
            "idioma": core.config.idioma,
        },
        status=201,
    )


async def _settle_failed_create(
    core: CoreServer, envio: Envio, cost: Decimal, day_key: str, device: str, offer: str
) -> None:
    """La reserva vuelve solo si OpenAI no pudo abrir la sesión."""
    if not envio.pudo_abrir:
        await core._release_budget(cost, day_key)
        return
    await core._budget.remember(
        session_id="unknown",
        device=device,
        cost=cost,
        max_seconds=core.config.max_seconds,
        video=_has_video(offer),
        status="create_unknown",
    )


async def _run_slot(
    core: CoreServer,
    slot: _Slot,
    socket: aiohttp.ClientWebSocketResponse,
    ha: HomeAssistant,
) -> None:
    confirmed = False
    avisada = False
    try:
        confirmed = await run_sideband(
            socket,
            ha=ha,
            config=core.config,
            device_name=slot.device,
            control_entity=core.config.control_flag_entity,
            token_sha256=slot.token_sha256,
            close_requested=slot.close_requested,
            mirada=slot.mirada,
            reconnect=_reconnect(core, slot),
        )
        if confirmed:
            await core._record_close(slot)
        else:
            core._publish(slot.token_sha256, "close", core._motivo_cierre(slot))
            avisada = True
            await _hold(core, slot)
    finally:
        slot.socket = None
        # `stop` puede cancelar mientras se espera `session.closed`: el aviso sale igual.
        if confirmed or (core._detenido and not avisada):
            core._publish(slot.token_sha256, "close", core._motivo_cierre(slot))
        core._retire_now(slot)


def _reconnect(core: CoreServer, slot: _Slot):
    session_id = slot.session_id

    async def reconnect():
        if not session_id or core._outbound is None:
            return None
        return await LiveClient(core._outbound, core.config).connect_once(session_id)

    return reconnect


async def _hold(core: CoreServer, slot: _Slot) -> None:
    """Guarda el cupo mientras el proveedor pueda seguir cobrando la sesión sin cerrar.

    Sin cierre confirmado no se abre otra hasta que venza. Al parar Core no hay
    otra que abrir: no se espera, y el registro queda abierto.
    """
    loop = asyncio.get_running_loop()
    deadline = slot.started + core.config.max_seconds
    while loop.time() < deadline and not core._detenido:
        remaining = deadline - loop.time()
        if remaining <= 0:
            break
        await asyncio.sleep(min(0.1, remaining))


async def _close_ws(socket: aiohttp.ClientWebSocketResponse) -> None:
    if getattr(socket, "closed", True):
        return
    try:
        await socket.close()
    except Exception:
        log.exception("no se pudo cerrar el socket del sideband")
