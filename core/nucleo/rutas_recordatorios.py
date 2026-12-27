"""Rutas /v1/recordatorios*: validan HTTP y traducen el resultado del store."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from functools import partial
import json
import logging
from pathlib import Path

import aiohttp
from aiohttp import web

from .devices import device_entry_for_header, load_devices, token_enrolled
from .httpbody import leer_json
from .recordatorios import (
    Desactualizado as RecordatorioDesactualizado,
    HoraInvalida,
    OcurrenciaNoExiste,
    Recordatorios,
    RecordatoriosError,
    YaCancelado as RecordatorioYaCancelado,
)
from .respuestas import _ejecutar_con_candado, _json, _unauthorized

log = logging.getLogger("nucleo")

_RECORDATORIOS_STORE_BUDGET_S = 10.0

# El orden importa: TimeoutError es un OSError y las demás son RecordatoriosError.
_ERRORES: tuple[tuple[type[Exception], int, str], ...] = (
    (TimeoutError, 503, "recordatorios_lentos"),
    (HoraInvalida, 400, "bad_request"),
    (RecordatorioYaCancelado, 409, "cancelado"),
    (RecordatorioDesactualizado, 409, "desactualizado"),
    (OcurrenciaNoExiste, 404, "ocurrencia_not_found"),
    (OSError, 503, "recordatorios_ilegibles"),
    (RecordatoriosError, 503, "recordatorios_ilegibles"),
)
_TRADUCIDAS = tuple(tipo for tipo, _status, _codigo in _ERRORES)


def _registrar_disco(exc: Exception) -> None:
    if isinstance(exc, OSError) and not isinstance(exc, TimeoutError):
        log.warning(
            "recordatorios: no se pudo atender la tablet (%s: %s)", type(exc).__name__, exc
        )


class _FalloConsulta:
    """El fallo de disco vigente de la consulta, que la tablet repite cada 30 s."""

    vigente: tuple[type[Exception], str] | None = None

    def registrar(self, exc: Exception) -> None:
        # Un timeout no es del disco: ni empieza un fallo ni lo corta.
        if not isinstance(exc, OSError) or isinstance(exc, TimeoutError):
            return
        if (type(exc), str(exc)) != self.vigente:
            self.vigente = (type(exc), str(exc))
            _registrar_disco(exc)

    def recuperada(self) -> None:
        if self.vigente is not None:
            self.vigente = None
            log.info("recordatorios: la consulta de la tablet se recuperó")


def _error(exc: Exception) -> web.Response:
    _registrar_disco(exc)
    status, codigo = next(
        (status, codigo) for tipo, status, codigo in _ERRORES if isinstance(exc, tipo)
    )
    cuerpo: dict = {"error": codigo}
    if isinstance(exc, RecordatorioDesactualizado):
        cuerpo["vencimiento"] = exc.vencimiento
        cuerpo["revision"] = exc.revision
    return _json(cuerpo, status=status)


async def _en_almacen(candado: asyncio.Lock, llamada: Callable[[], dict]) -> dict:
    limite = asyncio.get_running_loop().time() + _RECORDATORIOS_STORE_BUDGET_S
    estado, resultado = await _ejecutar_con_candado(candado, limite, llamada)
    if estado != "ok":
        raise TimeoutError
    return resultado


def registrar(
    router: web.UrlDispatcher,
    data_dir: Path,
    store: Recordatorios | None,
    candado: Callable[[], asyncio.Lock],
) -> None:
    router.add_get(
        "/v1/recordatorios",
        partial(lista, data_dir, store, candado, fallo=_FalloConsulta()),
    )
    router.add_post(
        "/v1/recordatorios/{ocurrencia}/visto", partial(visto, data_dir, store, candado)
    )
    router.add_post(
        "/v1/recordatorios/{ocurrencia}/posponer", partial(posponer, data_dir, store, candado)
    )


def _recordatorios_tablet(data_dir: Path, request: web.Request) -> tuple[dict[str, str] | None, web.Response | None]:
    entry = device_entry_for_header(
        request.headers.get("Authorization"),
        load_devices(data_dir),
    )
    if entry is None or not token_enrolled(data_dir, entry["token_sha256"]):
        return None, _unauthorized()
    if entry.get("role", "tablet") != "tablet":
        return None, _json({"error": "forbidden"}, status=403)
    return entry, None

async def lista(
    data_dir: Path,
    store: Recordatorios | None,
    candado: Callable[[], asyncio.Lock],
    request: web.Request,
    *,
    fallo: _FalloConsulta | None = None,
) -> web.Response:
    _entry, rechazo = _recordatorios_tablet(data_dir, request)
    if rechazo is not None:
        return rechazo
    if store is None:
        return _json({"error": "not_found"}, status=404)
    fallo = fallo or _FalloConsulta()
    try:
        # El candado de escritura: la consulta también guarda lo que venció.
        datos = await _en_almacen(candado(), store.proximas)
    except (OSError, RecordatoriosError) as exc:
        fallo.registrar(exc)
        return _error(RecordatoriosError())
    fallo.recuperada()
    return _json(datos)

async def visto(
    data_dir: Path,
    store: Recordatorios | None,
    candado: Callable[[], asyncio.Lock],
    request: web.Request,
) -> web.Response:
    _entry, rechazo = _recordatorios_tablet(data_dir, request)
    if rechazo is not None:
        return rechazo
    if store is None:
        return _json({"error": "not_found"}, status=404)
    try:
        texto = await request.text()
    except Exception:
        return _json({"error": "bad_request"}, status=400)
    if not texto.strip():
        body = None
    else:
        try:
            body = await leer_json(request)
        except (json.JSONDecodeError, ValueError):
            return _json({"error": "bad_request"}, status=400)
    vencimiento = None
    if body is not None:
        if not isinstance(body, dict):
            return _json({"error": "bad_request"}, status=400)
        if "vencimiento" in body:
            valor = body.get("vencimiento")
            if isinstance(valor, bool) or not isinstance(valor, int):
                return _json({"error": "bad_request"}, status=400)
            vencimiento = valor
    try:
        if vencimiento is None:
            llamada = partial(store.visto, request.match_info["ocurrencia"])
        else:
            llamada = partial(
                store.visto,
                request.match_info["ocurrencia"],
                vencimiento=vencimiento,
            )
        ocurrencia = await _en_almacen(candado(), llamada)
    except RecordatorioYaCancelado:
        # El 409 «cancelado» es solo de posponer.
        return _error(RecordatoriosError())
    except _TRADUCIDAS as exc:
        return _error(exc)
    return _json(
        {
            "ocurrencia": ocurrencia["ocurrencia"],
            "estado": ocurrencia["estado"],
            "revision": int(ocurrencia.get("revision", 0)),
        }
    )

async def posponer(
    data_dir: Path,
    store: Recordatorios | None,
    candado: Callable[[], asyncio.Lock],
    request: web.Request,
) -> web.Response:
    _entry, rechazo = _recordatorios_tablet(data_dir, request)
    if rechazo is not None:
        return rechazo
    if store is None:
        return _json({"error": "not_found"}, status=404)
    try:
        body = await leer_json(request)
    except (json.JSONDecodeError, aiohttp.ContentTypeError, ValueError):
        return _json({"error": "bad_request"}, status=400)
    if not isinstance(body, dict):
        return _json({"error": "bad_request"}, status=400)
    tiene_vencimiento = "vencimiento" in body
    tiene_hasta = "hasta" in body
    if tiene_vencimiento != tiene_hasta:
        return _json({"error": "bad_request"}, status=400)
    vencimiento = None
    hasta = None
    minutos = None
    if tiene_vencimiento:
        vencimiento = body.get("vencimiento")
        hasta = body.get("hasta")
        if (
            isinstance(vencimiento, bool)
            or not isinstance(vencimiento, int)
            or isinstance(hasta, bool)
            or not isinstance(hasta, int)
        ):
            return _json({"error": "bad_request"}, status=400)
    else:
        minutos = body.get("minutos")
        if isinstance(minutos, bool) or not isinstance(minutos, int):
            return _json({"error": "bad_request"}, status=400)
    try:
        if tiene_vencimiento:
            llamada = partial(
                store.posponer,
                request.match_info["ocurrencia"],
                None,
                vencimiento=vencimiento,
                hasta=hasta,
            )
        else:
            llamada = partial(
                store.posponer, request.match_info["ocurrencia"], minutos
            )
        ocurrencia = await _en_almacen(candado(), llamada)
    except _TRADUCIDAS as exc:
        return _error(exc)
    return _json(
        {
            "ocurrencia": ocurrencia["ocurrencia"],
            "estado": ocurrencia["estado"],
            "vencimiento": ocurrencia["vencimiento"],
            "revision": int(ocurrencia.get("revision", 0)),
        }
    )
