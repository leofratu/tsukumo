"""Gemini en Core: abrir con reintentos, la sesión preparada, renovar y atender.

La reserva se toma antes de llamar a Google y vuelve solo si nunca salió un
`:webrtc`: ni se intentó, o la conexión falló antes de enviarlo.
"""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
import logging
from typing import TYPE_CHECKING

from aiohttp import web

from ..budget import _has_video
from ..devices import REVOKE_POLL_S, token_enrolled
from ..gemini_live import (
    OPEN_MAX_ATTEMPTS,
    GeminiHandshake,
    GeminiLiveClient,
    InteractionPreparer,
    _log_rejection,
    _valid_session_id,
)
from ..live import Envio
from ..redact import leaks
from ..respuestas import _json

if TYPE_CHECKING:
    from ..server import CoreServer, _Slot

log = logging.getLogger("nucleo")


@dataclass
class _Opening:
    """Estado de la apertura que sobrevive a la cancelación."""

    sent_webrtc: bool = False
    gone: bool = False
    webrtc_session_id: str | None = None


async def _open_gemini(
    core: CoreServer,
    slot: _Slot,
    device: str,
    offer: str,
    request: web.Request,
) -> web.Response:
    cost = core._proveedor.costo(offer, core.config.max_seconds)
    day_key = await core._budget.reserve(cost)
    if day_key is None:
        return _json({"error": "budget"}, status=402)
    loop = asyncio.get_running_loop()
    opened_at = loop.time()
    deadline = opened_at + core._open_deadline_s
    prepared = core._preparer.take() if core._preparer is not None else None
    attempts = 0
    opening = _Opening()
    resolved = False
    handshake = GeminiHandshake(None, None)
    try:
        client = GeminiLiveClient(
            core._require_outbound(),
            core.config,
            post_timeout_s=core._open_post_timeout_s,
            notas=core._notas_memoria,
        )
        while attempts < OPEN_MAX_ATTEMPTS:
            if core._se_fue(request):
                opening.gone = True
                break
            left = deadline - loop.time()
            if left < core._open_attempt_min_s:
                break
            attempts += 1
            started = loop.time()
            if prepared is not None:
                used = prepared
                prepared = None
                answered, gone = await core._await_or_gone(
                    _envio_webrtc(
                        core, client, opening, used.session_id, offer, deadline - started
                    ),
                    request,
                )
                if gone:
                    if opening.sent_webrtc:
                        log.info(
                            "el cliente se fue con la preparada en vuelo; "
                            "se cancela y se conserva la reserva"
                        )
                    else:
                        # Cancelado mientras conectaba: el POST no salió.
                        log.info("el cliente se fue con la preparada en vuelo; se cancela antes de que salga")
                    opening.gone = True
                    handshake = GeminiHandshake(used.session_id, None)
                    retry = False
                elif answered is None:
                    break
                else:
                    handshake = answered
                    _log_attempt(
                        attempts, "webrtc_preparada", handshake.status, started
                    )
                    if handshake.answer_sdp is not None:
                        log.info(
                            "se uso la interaccion preparada edad=%.0fs",
                            core._preparer.age(used) if core._preparer is not None else 0.0,
                        )
                        break
                    # La preparada pudo estar vencida o ya usada: además de
                    # 5xx (salvo 504) se reintenta con 4xx. El 429 no.
                    log.info("la interaccion preparada fallo en webrtc, se descarta")
                    retry = _retry_webrtc(handshake.status, prepared=True)
            else:
                handshake, retry = await _open_fresh(
                    core,
                    client,
                    offer,
                    deadline,
                    attempts,
                    request,
                    opening,
                )
                if handshake.answer_sdp is not None:
                    break
            if opening.gone:
                break
            if not retry or attempts >= OPEN_MAX_ATTEMPTS:
                break
            delay = _retry_delay(core, attempts)
            left = deadline - loop.time()
            if left > 0 and delay > 0:
                if await core._pause_or_gone(min(delay, left), request):
                    opening.gone = True
                    break
            if core._se_fue(request):
                opening.gone = True
                break
            if core._detenido:
                # `stop` cierra la conexión saliente: no hay otro intento.
                break
        log.info(
            "apertura terminada intentos=%d ms=%.0f resultado=%s",
            attempts,
            (loop.time() - opened_at) * 1000.0,
            "ok" if handshake.answer_sdp is not None else "error",
        )
        if not opening.sent_webrtc:
            # El cliente se fue antes de cualquier :webrtc, o no quedó el
            # mínimo por intento: no hay sesión que pueda haber abierto
            # Google, así que se devuelve la reserva. `resolved` se marca
            # antes para que una cancelación durante la devolución no la
            # haga dos veces en el finally.
            if opening.gone:
                log.info("el cliente se fue antes del webrtc; se devuelve la reserva")
            resolved = True
            await core._release_budget(cost, day_key)
            if handshake.status == 429:
                return _json({"error": "provider_quota"}, status=429)
            return _json({"error": "upstream"}, status=502)
        # Una creación posterior al :webrtc puede fallar sin id; el
        # registro y la comprobación de fugas usan el id del último
        # :webrtc enviado.
        session_id = opening.webrtc_session_id or handshake.session_id
        leaked = leaks(session_id, core.config) or (
            handshake.answer_sdp is not None and leaks(handshake.answer_sdp, core.config)
        )
        if leaked or handshake.answer_sdp is None:
            safe_id = (
                session_id
                if not leaks(session_id, core.config)
                else "redacted"
            )
            if safe_id is None:
                safe_id = "redacted"
            await core._budget.remember(
                session_id=safe_id,
                device=device,
                cost=cost,
                max_seconds=core.config.max_seconds,
                video=_has_video(offer),
                status="rejected" if leaked else "webrtc_failed",
            )
            resolved = True
            if handshake.status == 429:
                return _json({"error": "provider_quota"}, status=429)
            return _json({"error": "upstream"}, status=502)
        try:
            await core._budget.remember(
                session_id=handshake.session_id,
                device=device,
                cost=cost,
                max_seconds=core.config.max_seconds,
                video=_has_video(offer),
                status="open",
            )
        except Exception:
            log.exception("no se pudo registrar la sesión")
            resolved = True
            return _json({"error": "budget"}, status=500)
        resolved = True
        # Si leer el saldo falla, la app no recibe el id: el slot sigue sin
        # sesión y `_session` libera el cupo. La reserva ya quedó anotada.
        remaining = await core._budget.remaining()
        slot.session_id = handshake.session_id
        task = asyncio.create_task(core._proveedor.atender(core, slot))
        core._tasks.add(task)
        task.add_done_callback(core._tasks.discard)
        log.info("sesion creada %s", handshake.session_id)
        return _json(
            {
                "session_id": handshake.session_id,
                "answer_sdp": handshake.answer_sdp,
                "max_seconds": core.config.max_seconds,
                "budget_remaining_usd": remaining,
                "provider": "gemini",
                "dialect": core._proveedor.capacidades.dialecto,
                "renewable": True,
                "idioma": core.config.idioma,
            },
            status=201,
        )
    finally:
        # Si la tarea se cancela (parada del servidor) antes de resolver la reserva y sin ningún :webrtc enviado, se
        # devuelve. Con un :webrtc en vuelo no se toca.
        if not resolved and not opening.sent_webrtc:
            await core._release_budget(cost, day_key)


async def _open_fresh(
    core: CoreServer,
    client: GeminiLiveClient,
    offer: str,
    deadline: float,
    attempt: int,
    request: web.Request,
    opening: _Opening,
) -> tuple[GeminiHandshake, bool]:
    loop = asyncio.get_running_loop()
    started = loop.time()
    created, gone = await core._await_or_gone(
        lambda: client.create(timeout_s=deadline - started),
        request,
    )
    if gone or created is None:
        log.info("el cliente se fue durante la creacion; se cancela y se libera")
        opening.gone = True
        return GeminiHandshake(None, None), False
    _log_attempt(attempt, "creacion", created.status, started)
    if created.data is None:
        _log_rejection("creacion", created)
        handshake = GeminiHandshake(None, None, created.status, created.error_code)
        # La creación se puede repetir con otra interacción: un 5xx o un
        # 200/201 con cuerpo inutilizable. Con status 0 (tiempo o red), un
        # 4xx o un 429 no se sabe o no corresponde insistir.
        retry = created.status in (200, 201) or 500 <= created.status <= 599
        return handshake, retry
    session_id = created.data.get("id")
    if not _valid_session_id(session_id):
        _log_rejection("creacion", created)
        handshake = GeminiHandshake(None, None, created.status, created.error_code)
        return handshake, True
    if core._se_fue(request):
        log.info("el cliente se fue entre la creacion y el webrtc; no se envia")
        opening.gone = True
        return GeminiHandshake(session_id, None), False
    left = deadline - loop.time()
    if left < core._open_attempt_min_s:
        log.info(
            "sin el minimo por intento para el webrtc (quedan %.2fs); "
            "se descarta la interaccion",
            max(left, 0.0),
        )
        return GeminiHandshake(session_id, None), False
    started = loop.time()
    answered, gone = await core._await_or_gone(
        _envio_webrtc(core, client, opening, session_id, offer, deadline - started),
        request,
    )
    if gone:
        if opening.sent_webrtc:
            log.info(
                "el cliente se fue con el webrtc en vuelo; "
                "se cancela y se conserva la reserva"
            )
        else:
            # Cancelado mientras conectaba: el POST no salió.
            log.info("el cliente se fue con el webrtc en vuelo; se cancela antes de que salga")
        opening.gone = True
        return GeminiHandshake(session_id, None), False
    if answered is None:
        return GeminiHandshake(session_id, None), False
    _log_attempt(attempt, "webrtc", answered.status, started)
    # Después de una interacción nueva solo se repiten los 5xx salvo el
    # 504 (ambiguo: Google pudo haber abierto la sesión). Un 4xx, el 429,
    # el status 0 y el 200 de cuerpo inválido no se repiten.
    return answered, _retry_webrtc(answered.status)


def _envio_webrtc(
    core: CoreServer,
    client: GeminiLiveClient,
    opening: _Opening,
    session_id: str,
    offer: str,
    timeout_s: float,
) -> Callable[[], Awaitable[GeminiHandshake | None]]:
    """El `:webrtc`, que solo cuenta como enviado si puede salir.

    Devuelve None si `stop` cerró la conexión saliente antes.
    """

    async def enviar() -> GeminiHandshake | None:
        # Entre la mirada, la marca y el POST no hay ningún await: `stop` no
        # se cuela. La marca va antes del POST porque, si la tarea se
        # cancela con él en vuelo, Google pudo haber abierto la sesión.
        if core._outbound is None or core._outbound.closed:
            return None
        antes = opening.sent_webrtc, opening.webrtc_session_id
        opening.sent_webrtc = True
        opening.webrtc_session_id = session_id
        envio = Envio()
        try:
            return await client.answer(session_id, offer, timeout_s=timeout_s, envio=envio)
        finally:
            # DNS o conexión rechazada: no salió y la marca vuelve atrás.
            if not envio.salio:
                opening.sent_webrtc, opening.webrtc_session_id = antes

    return enviar


def _retry_delay(core: CoreServer, attempts: int) -> float:
    if not core._open_retry_delays:
        return 0.0
    index = min(attempts - 1, len(core._open_retry_delays) - 1)
    return core._open_retry_delays[index]


def _log_attempt(attempt: int, stage: str, status: int, started: float) -> None:
    loop = asyncio.get_running_loop()
    log.info(
        "apertura intento=%d etapa=%s status=%s ms=%.0f",
        attempt,
        stage,
        status,
        (loop.time() - started) * 1000.0,
    )


async def _run_gemini_slot(core: CoreServer, slot: _Slot) -> None:
    try:
        try:
            await _wait_gemini(core, slot)
        finally:
            # `stop` puede cancelar mientras una renovación retiene el
            # candado: el aviso sale igual.
            core._publish(slot.token_sha256, "close", core._motivo_cierre(slot))
        # Sin cierre conocido: Core se está parando, o `_session` la retiró
        # porque la app se fue sin recibir el id.
        if not core._detenido and not slot.finished:
            await core._record_close(slot)
    finally:
        core._retire_now(slot)


async def _wait_gemini(core: CoreServer, slot: _Slot) -> None:
    loop = asyncio.get_running_loop()
    next_check = loop.time()
    while True:
        if slot.close_requested.is_set():
            return
        now = loop.time()
        if now >= next_check:
            if slot.mirada.revocada(core.config.data_dir, slot.token_sha256, token_enrolled):
                slot.close_requested.set()
                return
            next_check = now + REVOKE_POLL_S
        remaining = slot.expires_at - loop.time()
        if remaining <= 0:
            # La renovación y el vencimiento se turnan el lock: si el
            # tramo se extendió mientras tanto, la sesión sigue viva.
            async with slot.renew_lock:
                if slot.close_requested.is_set():
                    return
                if loop.time() < slot.expires_at:
                    continue
                return
        await asyncio.sleep(min(0.05, remaining))


async def _renew(core: CoreServer, slot: _Slot, session_id: str) -> web.Response:
    loop = asyncio.get_running_loop()
    async with slot.renew_lock:
        if slot.finished or slot.close_requested.is_set():
            return _json({"error": "not_found"}, status=404)
        if not token_enrolled(core.config.data_dir, slot.token_sha256):
            slot.close_requested.set()
            return _json({"error": "not_found"}, status=404)
        if loop.time() >= slot.expires_at:
            return _json({"error": "expired"}, status=409)
        if slot.expires_at - loop.time() > core.config.max_seconds / 2:
            return _json({"max_seconds": slot.max_seconds_total})
        cost = core._proveedor.costo_renovacion(core.config.max_seconds)
        new_total = slot.max_seconds_total + core.config.max_seconds

        def gate() -> str:
            if slot.finished or slot.close_requested.is_set():
                return "closed"
            if not token_enrolled(core.config.data_dir, slot.token_sha256):
                slot.close_requested.set()
                return "closed"
            if loop.time() >= slot.expires_at:
                return "expired"
            return "open"

        def commit() -> None:
            slot.expires_at += core.config.max_seconds
            slot.max_seconds_total += core.config.max_seconds

        outcome = await core._budget.renew(
            session_id=session_id,
            cost=cost,
            max_seconds=new_total,
            gate=gate,
            commit=commit,
        )
        if outcome == "budget":
            return _json({"error": "budget"}, status=402)
        if outcome == "expired":
            return _json({"error": "expired"}, status=409)
        if outcome != "ok":
            return _json({"error": "not_found"}, status=404)
        log.info(
            "sesion renovada %s max_seconds=%s",
            session_id,
            slot.max_seconds_total,
        )
        return _json({"max_seconds": slot.max_seconds_total})


def preparar(core: CoreServer) -> InteractionPreparer:
    """La interacción creada de antemano; el servidor la arranca y la para."""
    return InteractionPreparer(
        lambda: GeminiLiveClient(
            core._require_outbound(),
            core.config,
            notas=core._notas_memoria,
        ),
        clock=core._clock,
        retry_start=core._prepare_retry_start,
        retry_max=core._prepare_retry_max,
        can_prepare=core._budget_allows_session,
        notes_refresh=core._memoria.refrescar if core._memoria is not None else None,
    )


def _retry_webrtc(status: int, *, prepared: bool = False) -> bool:
    """Un :webrtc se repite con 5xx salvo el 504 ambiguo.

    La preparada además se repite con 4xx (pudo estar vencida o ya usada).
    """
    if status in (429, 504):
        return False
    if 500 <= status <= 599:
        return True
    return prepared and status >= 400
