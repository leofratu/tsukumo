"""Tabla de códigos HTTP y cuerpos de cada ruta `/v1/puente/*`."""

from __future__ import annotations

import json
import logging
from pathlib import Path

import pytest

from nucleo.devices import enroll
from nucleo.encargos import (
    Corrupto,
    EstadoInvalido,
    IntentoInvalido,
    NoExiste,
    ResumenInvalido,
    TransicionInvalida,
)
from test_core import request as core_request
from test_encargos import _server_con_encargos

TOMAR = ("POST", "/v1/puente/tomar")
REPORTAR = ("POST", "/v1/puente/encargos/aaaaaaaa")
ESTADO = ("GET", "/v1/puente/encargos/aaaaaaaa")
RUTAS = (TOMAR, REPORTAR, ESTADO)
CUERPO = {"estado": "trabajando", "intento": 1}


class _Falla:
    def __init__(self, error: Exception) -> None:
        self.error = error

    def _lanzar(self, *_args: object, **_kwargs: object) -> None:
        raise self.error

    tomar = reportar = estado_puente = _lanzar


async def _pedir(server, ruta, token, cuerpo=CUERPO):
    metodo, camino = ruta
    estado, body, _h = await core_request(
        server, metodo, camino, token=token,
        json_body=cuerpo if ruta == REPORTAR else None,
    )
    return estado, body


@pytest.mark.parametrize("ruta", RUTAS)
async def test_sin_token_o_con_otro_rol_responde_401(tmp_path: Path, ruta) -> None:
    server, tablet, _puente = await _server_con_encargos(tmp_path)
    try:
        for token in (None, tablet):
            estado, body = await _pedir(server, ruta, token)
            assert (estado, body) == (401, "unauthorized\n")
    finally:
        await server.stop()


@pytest.mark.parametrize("ruta", RUTAS)
async def test_sin_almacen_responde_404(tmp_path: Path, ruta) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    server._encargos = None
    try:
        estado, body = await _pedir(server, ruta, puente)
        assert (estado, json.loads(body)) == (404, {"error": "not_found"})
    finally:
        await server.stop()


@pytest.mark.parametrize(
    "cuerpo",
    [
        None,
        [],
        {"intento": 1},
        {"estado": "trabajando"},
        {"estado": "trabajando", "intento": True},
        {"estado": "trabajando", "intento": 1, "reportante": "otro"},
        {"estado": "trabajando", "intento": 1, "dudoso": "si"},
    ],
)
async def test_un_cuerpo_invalido_responde_400(tmp_path: Path, cuerpo) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    try:
        estado, body = await _pedir(server, REPORTAR, puente, cuerpo)
        assert (estado, json.loads(body)) == (400, {"error": "bad_request"})
    finally:
        await server.stop()


ILEGIBLE = (503, "encargos_ilegibles")


@pytest.mark.parametrize(
    "ruta, error, esperado",
    [
        *[
            (ruta, error, ILEGIBLE)
            for ruta in RUTAS
            for error in (
                Corrupto("x"),
                PermissionError("x"),
                UnicodeEncodeError("utf-8", "x", 0, 1, "x"),
            )
        ],
        (REPORTAR, NoExiste("x"), (404, "encargo_not_found")),
        (REPORTAR, EstadoInvalido("x"), (400, "bad_request")),
        (REPORTAR, ResumenInvalido("x"), (400, "bad_request")),
        (REPORTAR, IntentoInvalido("x"), (409, "intento_anterior")),
        (REPORTAR, TransicionInvalida("x"), (409, "conflict")),
        (ESTADO, NoExiste("x"), (404, "encargo_not_found")),
    ],
)
async def test_cada_error_del_almacen_tiene_su_codigo(
    tmp_path: Path, caplog: pytest.LogCaptureFixture, ruta, error, esperado
) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    server._encargos = _Falla(error)
    try:
        caplog.clear()
        estado, body = await _pedir(server, ruta, puente)
        assert (estado, json.loads(body)) == (esperado[0], {"error": esperado[1]})
        assert not [r for r in caplog.records if r.levelno >= logging.ERROR]
    finally:
        await server.stop()


@pytest.mark.parametrize("ruta", RUTAS)
async def test_un_error_ajeno_al_almacen_responde_500(tmp_path: Path, ruta) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    server._encargos = _Falla(RuntimeError("x"))
    try:
        estado, _body = await _pedir(server, ruta, puente)
        assert estado == 500
    finally:
        await server.stop()


@pytest.mark.parametrize(
    "extra",
    [
        {"session_ref": "ref-1"},
        {"orca_session_id": "ref-1"},
        {"session_ref": "ref-1", "orca_session_id": "ref-1"},
        {"session_ref": "ref-1", "orca_session_id": None},
        {"session_ref": None, "orca_session_id": "ref-1"},
    ],
)
async def test_la_referencia_de_sesion_vale_con_cualquiera_de_los_dos_nombres(
    tmp_path: Path, extra: dict
) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    try:
        encargo, _ = server._encargos.encargar("tarea con referencia de sesión")
        estado, body, _h = await core_request(
            server,
            "POST",
            f"/v1/puente/encargos/{encargo['id']}",
            token=puente,
            json_body={"estado": "listo", "intento": 0, **extra},
        )
        assert estado == 200, body
        assert json.loads(body)["orca_session_id"] == "ref-1"
    finally:
        await server.stop()


@pytest.mark.parametrize(
    "extra",
    [
        {"session_ref": "ref-1", "orca_session_id": "ref-2"},
        {"session_ref": "", "orca_session_id": "ref-2"},
        {"session_ref": 7},
    ],
)
async def test_referencias_distintas_o_que_no_son_texto_responden_400_sin_guardar(
    tmp_path: Path, extra: dict
) -> None:
    server, _tablet, puente = await _server_con_encargos(tmp_path)
    try:
        encargo, _ = server._encargos.encargar("tarea con referencia de sesión")
        estado, body, _h = await core_request(
            server,
            "POST",
            f"/v1/puente/encargos/{encargo['id']}",
            token=puente,
            json_body={"estado": "listo", "intento": 0, **extra},
        )
        assert (estado, json.loads(body)) == (400, {"error": "bad_request"})
        assert server._encargos.obtener(encargo["id"])["estado"] == "en_espera"
    finally:
        await server.stop()
