"""Un POST que no llegó a salir hacia el proveedor devuelve la reserva."""

from __future__ import annotations

from dataclasses import replace
from decimal import Decimal
import json
from pathlib import Path

import aiohttp
import pytest

from nucleo.devices import enroll
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, FakeOpenAI, request, start_core
from test_gemini import FakeGemini
from test_gemini_apertura import _without_preparer_start, _start


async def _abrir(server: CoreServer, token: str) -> int:
    estado, _texto, _ = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    return estado


def _libro(server: CoreServer) -> dict:
    return json.loads(server.config.budget_path.read_text(encoding="utf-8"))


def _nada_cobrado(server: CoreServer) -> None:
    libro = _libro(server)
    assert Decimal(libro["day_spent_usd"]) == 0
    assert Decimal(libro["total_spent_usd"]) == 0
    assert libro["sessions"] == []


def _sin_salida(monkeypatch: pytest.MonkeyPatch, error: str, *, desde: int = 1) -> None:
    """Desde el `:webrtc` número `desde`, la conexión falla antes de enviar nada."""
    real = aiohttp.TCPConnector.connect
    vistos = 0

    async def connect(connector, req, *args, **kwargs):
        nonlocal vistos
        if str(req.url).endswith(":webrtc"):
            vistos += 1
            if vistos >= desde:
                tipo = getattr(aiohttp, error)
                raise tipo(req.connection_key, OSError("sin salida"))
        return await real(connector, req, *args, **kwargs)

    monkeypatch.setattr(aiohttp.TCPConnector, "connect", connect)


@pytest.mark.parametrize(
    "base_url",
    ["https://api.example:99999", "http://127.0.0.1:1", "https://no-existe.invalid"],
    ids=["url-invalida", "conexion-rechazada", "dns"],
)
async def test_openai_devuelve_la_reserva_si_el_post_no_salio(tmp_path: Path, base_url: str) -> None:
    server, _path = await start_core(tmp_path)
    try:
        # La configuración ya rechaza una URL así; aquí se prueba la contabilidad.
        server.config = replace(server.config, voz=replace(server.config.voz, base_url=base_url))
        token = enroll(server.config.data_dir, "tablet")
        assert await _abrir(server, token) == 502
        _nada_cobrado(server)
    finally:
        await server.stop()


@pytest.mark.parametrize("error", ["ClientConnectorError", "ClientConnectorDNSError"])
@pytest.mark.parametrize("preparada", [False, True], ids=["nueva", "preparada"])
async def test_gemini_devuelve_la_reserva_si_el_webrtc_no_salio(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, preparada: bool, error: str
) -> None:
    fake = await FakeGemini().start()
    abrir = _start if preparada else _without_preparer_start
    server, token = await abrir(tmp_path, fake)
    try:
        _sin_salida(monkeypatch, error)
        assert await _abrir(server, token) == 502
        _nada_cobrado(server)
    finally:
        await server.stop()
        await fake.stop()


async def test_gemini_cobra_si_un_webrtc_anterior_si_salio(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path, fake)
    fake.ids = ["enviada", "sin_salir"]
    fake.webrtc_failures = 1
    try:
        _sin_salida(monkeypatch, "ClientConnectorError", desde=2)
        assert await _abrir(server, token) == 502
        libro = _libro(server)
        assert Decimal(libro["day_spent_usd"]) > 0
        assert [(s["session_id"], s["status"]) for s in libro["sessions"]] == [
            ("enviada", "webrtc_failed")
        ]
    finally:
        await server.stop()
        await fake.stop()
