"""OpenAI: si el canal lateral se corta con una orden a medias, sigue como cualquier corte."""

from __future__ import annotations

import asyncio
from pathlib import Path

from aiohttp import web
from aiohttp.client_proto import ResponseHandler
import pytest

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, request, start_core
from test_gemini import wait_until

ORDEN = [
    {
        "type": "session.input_transcript.delta",
        "event_id": "in1",
        "delta": "apaga la luz del living",
        "start_ms": 0,
        "end_ms": 1800,
    },
    {
        "type": "session.delegation.created",
        "event_id": "del1",
        "offset_ms": 1800,
        "delegation": {"id": "item_luz"},
    },
]


class OpenAIQueCorta(FakeOpenAI):
    """Puede tirar la conexión del sideband sin esperar a que Core lea."""

    async def _attach(self, request_: web.Request) -> web.StreamResponse:
        self.conexion = request_.transport
        return await super()._attach(request_)


class HAQueConfirmaTarde(FakeHA):
    """Recibe la orden y no deja confirmarla hasta `soltar`."""

    def __init__(self) -> None:
        super().__init__()
        self.confirmando = asyncio.Event()
        self.soltar = asyncio.Event()

    async def _state(self, request_: web.Request) -> web.Response:
        if request_.match_info["entity_id"] in self.posted:
            self.confirmando.set()
            await self.soltar.wait()
        return await super()._state(request_)


async def _abrir(server: CoreServer, token: str) -> int:
    estado, _texto, _ = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    return estado


def _ordenes(ha: FakeHA) -> int:
    return sum(call[0] == "POST" for call in ha.calls)


@pytest.fixture
async def montaje(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    # Avisa cuando Core ya vio caer la conexión del WebSocket, no antes.
    caida = asyncio.Event()
    real = ResponseHandler.connection_lost

    def connection_lost(protocolo, exc) -> None:
        era_websocket = protocolo.upgraded
        real(protocolo, exc)
        if era_websocket:
            caida.set()

    monkeypatch.setattr(ResponseHandler, "connection_lost", connection_lost)
    openai = await OpenAIQueCorta().start()
    ha = await HAQueConfirmaTarde().start()
    server, path = await start_core(tmp_path, openai_base_url=openai.url, ha_url=ha.url)
    token = enroll(load_config(path).data_dir, "tablet")
    try:
        assert await _abrir(server, token) == 201
        yield server, token, openai, ha, caida
    finally:
        ha.soltar.set()
        await server.stop()
        await openai.stop()
        await ha.stop()


async def _cortar_a_mitad(openai: OpenAIQueCorta, ha: HAQueConfirmaTarde, caida, *antes: dict) -> None:
    for evento in ORDEN:
        await openai.send(evento)
    await asyncio.wait_for(ha.confirmando.wait(), 10)
    for evento in antes:
        await openai.send(evento)
    openai.conexion.close()
    await asyncio.wait_for(caida.wait(), 10)
    ha.soltar.set()


async def test_un_corte_a_mitad_de_la_orden_reconecta_y_no_la_repite(montaje) -> None:
    server, token, openai, ha, caida = montaje
    # El proveedor repite lo ya enviado al readjuntar.
    openai.replay = list(ORDEN)
    await _cortar_a_mitad(openai, ha, caida)
    await wait_until(lambda: openai.attach_count == 2)
    # Va detrás de la repetición: cuando Core lo lee, ya la leyó entera.
    await openai.send({"type": "session.closed", "event_id": "fin"})
    await wait_until(lambda: server._slots == [])
    assert _ordenes(ha) == 1
    assert openai.attach_count == 2


async def test_un_cierre_confirmado_a_mitad_de_la_orden_libera_el_cupo(montaje) -> None:
    server, token, openai, ha, caida = montaje
    await _cortar_a_mitad(openai, ha, caida, {"type": "session.closed", "event_id": "fin"})
    await wait_until(lambda: server._slots == [] or openai.attach_count > 1)
    assert await _abrir(server, token) == 201
    assert _ordenes(ha) == 1
