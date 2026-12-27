"""Lo que responden `/health`, `/tool` y `/renew` según el proveedor de voz."""

from __future__ import annotations

import json
from pathlib import Path

from nucleo import __version__
from nucleo.devices import enroll
from nucleo.server import CoreServer
from nucleo.voz.registro import PROVEEDORES

from test_core import OFFER_AUDIO, FakeOpenAI, request, start_core
from test_gemini import FakeGemini, _gemini_server

NO_ENCONTRADO = (404, '{"error": "not_found"}\n')
SIN_REGISTRO = (401, "unauthorized\n")
HERRAMIENTA = {"call_id": "c1", "name": "no_existe", "arguments": {}}
RECHAZO = '{"result": "No tengo esa herramienta.", "is_error": true}\n'


async def _openai_server(tmp: Path) -> tuple[CoreServer, str, FakeOpenAI]:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp, openai_base_url=fake.url)
    return server, enroll(server.config.data_dir, "tablet"), fake


async def _abrir(server: CoreServer, token: str) -> dict:
    status, body, _headers = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    assert status == 201, body
    return json.loads(body)


async def _post(server: CoreServer, session_id: str, accion: str, token: str | None, cuerpo: dict):
    status, body, _headers = await request(
        server,
        "POST",
        f"/v1/live/session/{session_id}/{accion}",
        token=token,
        json_body=cuerpo,
    )
    return status, body


async def _salud(server: CoreServer, token: str) -> dict:
    status, body, _headers = await request(server, "GET", "/v1/health", token=token)
    assert status == 200
    return json.loads(body)


async def test_gemini_responde_salud_herramientas_y_renovacion(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    try:
        assert await _salud(server, token) == {
            # Otro proveedor registrado no está activo: sin clave.
            **dict.fromkeys(PROVEEDORES, "missing"),
            "ok": True,
            "version": __version__,
            "provider": "gemini",
            "dialect": "gemini",
            "idioma": "es",
            "openai": "missing",
            "gemini": "configured",
            "home_assistant": "configured",
        }
        sesion = await _abrir(server, token)
        assert sesion["provider"] == "gemini"
        assert sesion["dialect"] == "gemini"
        assert sesion["renewable"] is True
        propia = sesion["session_id"]

        assert await _post(server, propia, "tool", None, HERRAMIENTA) == SIN_REGISTRO
        assert await _post(server, "ajena", "tool", token, HERRAMIENTA) == NO_ENCONTRADO
        status, body = await _post(server, propia, "tool", token, HERRAMIENTA)
        assert status == 200
        assert body == RECHAZO

        assert await _post(server, propia, "renew", None, {}) == SIN_REGISTRO
        assert await _post(server, "ajena", "renew", token, {}) == NO_ENCONTRADO
        assert await _post(server, propia, "renew", token, {}) == (200, '{"max_seconds": 120}\n')
    finally:
        await server.stop()
        await fake.stop()


async def test_openai_no_tiene_herramientas_de_la_app_ni_renovacion(tmp_path: Path) -> None:
    server, token, fake = await _openai_server(tmp_path)
    try:
        assert await _salud(server, token) == {
            # Otro proveedor registrado no está activo: sin clave.
            **dict.fromkeys(PROVEEDORES, "missing"),
            "ok": True,
            "version": __version__,
            "provider": "openai",
            "dialect": "openai",
            "idioma": "es",
            "openai": "configured",
            "gemini": "missing",
            "home_assistant": "configured",
        }
        sesion = await _abrir(server, token)
        assert sesion["provider"] == "openai"
        assert sesion["dialect"] == "openai"
        assert "renewable" not in sesion
        propia = sesion["session_id"]

        # Ni con la sesión propia; sin token, 401 como con el otro proveedor.
        for accion, cuerpo in (("tool", HERRAMIENTA), ("renew", {})):
            assert await _post(server, propia, accion, token, cuerpo) == NO_ENCONTRADO
            assert await _post(server, propia, accion, None, cuerpo) == SIN_REGISTRO
    finally:
        await server.stop()
        await fake.stop()


async def test_openai_no_prepara_sesion_al_arrancar(tmp_path: Path) -> None:
    server, _token, fake = await _openai_server(tmp_path)
    try:
        assert server._preparer is None
        assert server._memoria is None
    finally:
        await server.stop()
        await fake.stop()
