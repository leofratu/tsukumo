"""Tabla de códigos y cuerpos de las rutas /v1/recordatorios*, por HTTP."""

from __future__ import annotations

import json
from pathlib import Path

from nucleo.devices import enroll
from nucleo.recordatorios import (
    Desactualizado,
    HoraInvalida,
    OcurrenciaNoExiste,
    RecordatoriosError,
    YaCancelado,
)
from test_core import request, start_core

_LISTA = ("GET", "/v1/recordatorios", None)
_VISTO = ("POST", "/v1/recordatorios/o1/visto", None)
_POSPONER = ("POST", "/v1/recordatorios/o1/posponer", {"minutos": 5})
_RUTAS = {"proximas": _LISTA, "visto": _VISTO, "posponer": _POSPONER}

_ILEGIBLES = (503, {"error": "recordatorios_ilegibles"})
_LENTOS = (503, {"error": "recordatorios_lentos"})
_MALO = (400, {"error": "bad_request"})
_AUSENTE = (404, {"error": "ocurrencia_not_found"})
_VIEJO = (409, {"error": "desactualizado", "vencimiento": 123, "revision": 4})

# (método del store, excepción que lanza, código y cuerpo)
_TABLA = [
    ("proximas", OSError(), _ILEGIBLES),
    ("proximas", RecordatoriosError(), _ILEGIBLES),
    ("proximas", TimeoutError(), _ILEGIBLES),
    ("visto", TimeoutError(), _LENTOS),
    ("visto", HoraInvalida(), _MALO),
    ("visto", Desactualizado(123, 4), _VIEJO),
    ("visto", OcurrenciaNoExiste(), _AUSENTE),
    ("visto", OSError(), _ILEGIBLES),
    ("visto", RecordatoriosError(), _ILEGIBLES),
    ("visto", YaCancelado(), _ILEGIBLES),
    ("posponer", TimeoutError(), _LENTOS),
    ("posponer", HoraInvalida(), _MALO),
    ("posponer", YaCancelado(), (409, {"error": "cancelado"})),
    ("posponer", Desactualizado(123, 4), _VIEJO),
    ("posponer", OcurrenciaNoExiste(), _AUSENTE),
    ("posponer", OSError(), _ILEGIBLES),
    ("posponer", RecordatoriosError(), _ILEGIBLES),
]


def _lanza(error: Exception):
    def llamada(*_args, **_kwargs):
        raise error

    return llamada


async def test_tabla_de_codigos_por_ruta(tmp_path: Path) -> None:
    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        tablet = enroll(server.config.data_dir, "tablet")
        puente = enroll(server.config.data_dir, "puente", role="puente")

        for metodo, ruta, cuerpo in _RUTAS.values():
            for token, esperado in ((None, 401), ("0" * 43, 401), (puente, 403)):
                estado, texto, _ = await request(
                    server, metodo, ruta, token=token, json_body=cuerpo
                )
                assert estado == esperado, (ruta, token)
                if esperado == 403:
                    assert json.loads(texto) == {"error": "forbidden"}

        for nombre, error, (codigo, esperado) in _TABLA:
            metodo, ruta, cuerpo = _RUTAS[nombre]
            setattr(store, nombre, _lanza(error))
            estado, texto, _ = await request(
                server, metodo, ruta, token=tablet, json_body=cuerpo
            )
            delattr(store, nombre)
            assert (estado, json.loads(texto)) == (codigo, esperado), (nombre, error)
    finally:
        await server.stop()
