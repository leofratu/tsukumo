"""Rutas HTTP que usa el puente de encargos: `/v1/puente/*`."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
import json

import aiohttp
from aiohttp import web

from .encargos import (
    Corrupto,
    Encargos,
    EstadoInvalido,
    IntentoInvalido,
    NoExiste,
    ResumenInvalido,
    TransicionInvalida,
)
from .httpbody import leer_json
from .respuestas import _ejecutar_con_candado, _json, _unauthorized

_ENCARGOS_STORE_BUDGET_S = 10.0
# Cada ruta solo ve las excepciones que puede lanzar su llamada al almacén.
_ERRORES: dict[type[Exception], tuple[int, str]] = {
    Corrupto: (503, "encargos_ilegibles"),
    OSError: (503, "encargos_ilegibles"),
    UnicodeEncodeError: (503, "encargos_ilegibles"),
    NoExiste: (404, "encargo_not_found"),
    EstadoInvalido: (400, "bad_request"),
    IntentoInvalido: (409, "intento_anterior"),
    TransicionInvalida: (409, "conflict"),
    ResumenInvalido: (400, "bad_request"),
}


def _error(excepcion: Exception) -> web.Response:
    status, codigo = next(
        respuesta for clase, respuesta in _ERRORES.items() if isinstance(excepcion, clase)
    )
    return _json({"error": codigo}, status=status)


class RutasPuente:
    """Valida cada petición del puente y la lleva al almacén de encargos."""

    def __init__(
        self,
        identidad: Callable[[web.Request, str], dict[str, str] | None],
        encargos: Callable[[], Encargos | None],
        idioma: str,
    ) -> None:
        self._identidad = identidad
        self._encargos = encargos
        self._idioma = idioma
        self._lock: asyncio.Lock | None = None

    def registrar(self, router: web.UrlDispatcher) -> None:
        router.add_post("/v1/puente/tomar", self.tomar)
        router.add_post("/v1/puente/encargos/{encargo_id}", self.reportar)
        router.add_get("/v1/puente/encargos/{encargo_id}", self.estado)

    def _candado(self) -> asyncio.Lock:
        if self._lock is None:
            self._lock = asyncio.Lock()
        return self._lock

    async def tomar(self, request: web.Request) -> web.Response:
        if self._identidad(request, "puente") is None:
            return _unauthorized()
        store = self._encargos()
        if store is None:
            return _json({"error": "not_found"}, status=404)
        loop = asyncio.get_running_loop()
        limite = loop.time() + _ENCARGOS_STORE_BUDGET_S
        try:
            estado, encargo = await _ejecutar_con_candado(
                self._candado(),
                limite,
                lambda: store.tomar(vence=limite),
            )
        except tuple(_ERRORES) as excepcion:
            return _error(excepcion)
        if estado != "ok":
            return _json({"error": "encargos_lentos"}, status=503)
        if encargo is None:
            return web.Response(status=204)
        return _json(
            {
                "id": encargo["id"],
                "texto": encargo["texto"],
                "intento": encargo["intento"],
                "creado": encargo["creado"],
                "idioma": self._idioma,
            }
        )

    async def reportar(self, request: web.Request) -> web.Response:
        if self._identidad(request, "puente") is None:
            return _unauthorized()
        store = self._encargos()
        if store is None:
            return _json({"error": "not_found"}, status=404)
        try:
            body = await leer_json(request)
        except (json.JSONDecodeError, aiohttp.ContentTypeError, ValueError):
            return _json({"error": "bad_request"}, status=400)
        if not isinstance(body, dict):
            return _json({"error": "bad_request"}, status=400)
        estado = body.get("estado")
        resumen = body.get("resumen", "")
        intento = body.get("intento")
        # `session_ref` es el nombre neutro de `orca_session_id`; null es no mandarlo.
        sesion = body.get("orca_session_id")
        referencia = body.get("session_ref")
        if referencia is not None:
            if sesion is not None and sesion != referencia:
                return _json({"error": "bad_request"}, status=400)
            sesion = referencia
        reportante = body.get("reportante", "puente")
        dudoso = body.get("dudoso", False)
        if not isinstance(estado, str) or not (isinstance(intento, int) and not isinstance(intento, bool)):
            return _json({"error": "bad_request"}, status=400)
        if reportante not in ("puente", "chat") or not isinstance(dudoso, bool):
            return _json({"error": "bad_request"}, status=400)
        loop = asyncio.get_running_loop()
        limite = loop.time() + _ENCARGOS_STORE_BUDGET_S
        try:
            camino, encargo = await _ejecutar_con_candado(
                self._candado(),
                limite,
                lambda: store.reportar(
                    request.match_info["encargo_id"],
                    estado,
                    resumen=resumen,
                    orca_session_id=sesion,
                    intento=intento,
                    reportante=reportante,
                    dudoso=dudoso,
                ),
            )
        except tuple(_ERRORES) as excepcion:
            return _error(excepcion)
        if camino != "ok":
            return _json({"error": "encargos_lentos"}, status=503)
        return _json(encargo)

    async def estado(self, request: web.Request) -> web.Response:
        if self._identidad(request, "puente") is None:
            return _unauthorized()
        store = self._encargos()
        if store is None:
            return _json({"error": "not_found"}, status=404)
        loop = asyncio.get_running_loop()
        limite = loop.time() + _ENCARGOS_STORE_BUDGET_S
        try:
            camino, encargo = await _ejecutar_con_candado(
                self._candado(),
                limite,
                lambda: store.estado_puente(request.match_info["encargo_id"]),
            )
        except tuple(_ERRORES) as excepcion:
            return _error(excepcion)
        if camino != "ok":
            return _json({"error": "encargos_lentos"}, status=503)
        return _json(encargo)
