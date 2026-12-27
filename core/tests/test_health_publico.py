"""`/v1/health` solo cuenta la configuración a un aparato registrado.

Sin token quedan `ok` y `version`: el vigía de Home Assistant exige los dos.
"""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from nucleo.devices import enroll, revoke
from nucleo.voz.registro import PROVEEDORES

from test_core import request, start_core

PUBLICO = {"ok", "version"}
COMPLETO = PUBLICO | {"provider", "dialect", "idioma", "openai", "gemini", "home_assistant"} | set(PROVEEDORES)


@pytest.mark.parametrize("caso", ["sin_token", "desconocido", "mal_formado", "revocado"])
async def test_sin_un_token_valido_no_cuenta_la_configuracion(tmp_path: Path, caso: str) -> None:
    server, _path = await start_core(tmp_path)
    try:
        token = {"sin_token": None, "desconocido": "ab" * 32, "mal_formado": "x"}.get(caso)
        if caso == "revocado":
            token = enroll(server.config.data_dir, "tablet")
            revoke(server.config.data_dir, "tablet")
        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        assert set(json.loads(body)) == PUBLICO
        assert json.loads(body)["ok"] is True
    finally:
        await server.stop()


@pytest.mark.parametrize("rol", ["tablet", "puente"])
async def test_un_aparato_registrado_recibe_todo(tmp_path: Path, rol: str) -> None:
    server, _path = await start_core(tmp_path)
    try:
        token = enroll(server.config.data_dir, "aparato", role=rol)
        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        assert set(json.loads(body)) == COMPLETO
    finally:
        await server.stop()


async def test_sin_token_no_depende_del_archivo_de_aparatos(tmp_path: Path) -> None:
    server, _path = await start_core(tmp_path)
    try:
        (server.config.data_dir / "devices.json").write_text("{roto", encoding="utf-8")
        status, body, _headers = await request(server, "GET", "/v1/health", token=None)
        assert status == 200
        assert json.loads(body)["ok"] is True
    finally:
        await server.stop()


@pytest.mark.parametrize("rol", ["", "invitado"])
async def test_un_rol_vacio_o_desconocido_no_cuenta_la_configuracion(tmp_path: Path, rol: str) -> None:
    server, _path = await start_core(tmp_path)
    try:
        token = enroll(server.config.data_dir, "aparato")
        archivo = server.config.data_dir / "devices.json"
        guardado = archivo.read_text(encoding="utf-8")
        archivo.write_text(guardado.replace('"tablet"', json.dumps(rol)), encoding="utf-8")
        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        assert set(json.loads(body)) == PUBLICO
    finally:
        await server.stop()
