"""Respuestas HTTP y ejecución con candado que usa el servicio."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from decimal import Decimal
import json
import re

from aiohttp import web


async def _ejecutar_con_candado(
    lock: asyncio.Lock,
    limite: float,
    llamada: Callable[[], object],
    al_fallar_tarde: Callable[[BaseException], None] | None = None,
    antes: Callable[[], bool] | None = None,
) -> tuple[str, object]:
    """Corre ``llamada`` en un hilo bajo ``lock`` con un solo plazo.

    Devuelve (estado, resultado) con estado ``ok``, ``no_empezo`` si no alcanzó
    el candado antes del plazo, o ``no_termino`` si el hilo sigue trabajando.
    El candado se suelta solo cuando el hilo termina, también si el cliente
    corta: así no se apilan hilos esperando un disco colgado. Lo que falle
    cuando ya nadie lo espera va a ``al_fallar_tarde``.
    ``antes`` se mira en el bucle, con el candado ya tomado: si dice que no, o
    falla, ``llamada`` no corre; si dice que no, el estado es ``sin_permiso``.
    """
    loop = asyncio.get_running_loop()
    restante = limite - loop.time()
    if restante <= 0:
        return "no_empezo", None
    try:
        await asyncio.wait_for(lock.acquire(), timeout=restante)
    except asyncio.TimeoutError:
        return "no_empezo", None
    restante = limite - loop.time()
    if restante <= 0:
        lock.release()
        return "no_empezo", None
    if antes is not None:
        permitido = False
        try:
            permitido = antes()
        finally:
            if not permitido:
                lock.release()
        if not permitido:
            return "sin_permiso", None
    tarea = asyncio.create_task(asyncio.to_thread(llamada))

    def liberar(terminada: asyncio.Task) -> None:
        try:
            terminada.result()
        except BaseException:
            pass
        lock.release()

    def liberar_tarde(terminada: asyncio.Task) -> None:
        try:
            terminada.result()
        except BaseException as exc:
            if al_fallar_tarde is not None:
                al_fallar_tarde(exc)
        lock.release()

    try:
        # `wait` no cancela la tarea al vencer. Con `shield`, asyncio registra
        # además el mensaje del error tardío, que puede llevar datos.
        hechas, _ = await asyncio.wait({tarea}, timeout=restante)
        if not hechas:
            tarea.add_done_callback(liberar_tarde)
            return "no_termino", None
        resultado = tarea.result()
    except BaseException:
        tarea.add_done_callback(liberar if tarea.done() else liberar_tarde)
        raise
    lock.release()
    return "ok", resultado


def _unauthorized() -> web.Response:
    return web.Response(
        status=401,
        text="unauthorized\n",
        content_type="text/plain",
        charset="utf-8",
        headers={"Cache-Control": "no-store", "Connection": "close"},
    )


def _json(payload: dict, status: int = 200) -> web.Response:
    return web.Response(
        status=status,
        text=_dumps(payload),
        content_type="application/json",
        charset="utf-8",
        headers={"Cache-Control": "no-store"},
    )


def _dumps(payload: dict) -> str:
    def convert(value: object) -> object:
        if isinstance(value, Decimal):
            return {"__decimal__": format(value, ".6f")}
        if isinstance(value, dict):
            return {key: convert(item) for key, item in value.items()}
        if isinstance(value, list):
            return [convert(item) for item in value]
        return value

    raw = json.dumps(convert(payload), ensure_ascii=False)
    rendered = _DECIMAL.sub(r"\1", raw)
    return rendered + "\n"


_DECIMAL = re.compile(r'\{"__decimal__": "(-?\d+\.\d{6})"}')
