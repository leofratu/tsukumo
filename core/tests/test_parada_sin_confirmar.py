"""Cierre de OpenAI sin confirmar: el cupo se guarda mientras Core sigue, y no frena la parada."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path

import pytest

from nucleo import server as server_module
from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.server import CoreServer
from nucleo.voz import openai as voz_openai

from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, request, write_config

_TOPE_S = 20


async def _abrir(server: CoreServer, token: str) -> int:
    estado, _texto, _ = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    return estado


@pytest.mark.parametrize("ya_en_espera", [False, True], ids=["cierra-al-parar", "ya-esperaba"])
async def test_parar_no_espera_el_resto_de_la_sesion(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, ya_en_espera: bool
) -> None:
    esperando = asyncio.Event()
    esperar = voz_openai._hold

    async def esperar_avisando(core, slot) -> None:
        esperando.set()
        await esperar(core, slot)

    monkeypatch.setattr(voz_openai, "_hold", esperar_avisando)
    # Sin corte de `stop`: si la tarea espera la sesión entera, la parada no termina.
    monkeypatch.setattr(server_module, "_STOP_WAIT_S", 600.0)
    openai = await FakeOpenAI().start()
    openai.ack_close = False
    ha = await FakeHA().start()
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url)
    server = CoreServer(load_config(ruta))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        assert await _abrir(server, token) == 201
        await asyncio.wait_for(openai.ws_ready.wait(), _TOPE_S)
        registro = server._budget.path
        antes = json.loads(registro.read_text(encoding="utf-8"))
        tareas = list(server._tasks)

        if ya_en_espera:
            server._slots[0].close_requested.set()
            await asyncio.wait_for(esperando.wait(), _TOPE_S)
            # Con Core en marcha el cupo sigue tomado: el proveedor puede seguir cobrando.
            assert await _abrir(server, token) == 409
            assert not tareas[0].done()

        await asyncio.wait_for(server.stop(), _TOPE_S)
    finally:
        for tarea in list(server._tasks):
            tarea.cancel()
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert esperando.is_set()
    assert [tarea.cancelled() for tarea in tareas] == [False]
    assert server._slots == []
    assert json.loads(registro.read_text(encoding="utf-8")) == antes
    assert [sesion["status"] for sesion in antes["sessions"]] == ["open"]


async def test_mientras_core_para_el_aparato_retenido_no_abre_otra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    esperando = asyncio.Event()
    esperar = voz_openai._hold

    async def esperar_avisando(core, slot) -> None:
        esperando.set()
        await esperar(core, slot)

    monkeypatch.setattr(voz_openai, "_hold", esperar_avisando)
    openai = await FakeOpenAI().start()
    openai.ack_close = False
    ha = await FakeHA().start()
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url)
    server = CoreServer(load_config(ruta))
    await server.start()
    parada = None
    try:
        retenido = enroll(server.config.data_dir, "tablet")
        activo = enroll(server.config.data_dir, "otra")
        assert await _abrir(server, retenido) == 201
        assert await _abrir(server, activo) == 201
        server._slots[0].close_requested.set()
        await asyncio.wait_for(esperando.wait(), _TOPE_S)
        registro = server._budget.path
        antes = json.loads(registro.read_text(encoding="utf-8"))

        # La otra sesión espera su `session.closed`: Core sigue parando y escuchando.
        parada = asyncio.create_task(server.stop())
        async with asyncio.timeout(_TOPE_S):
            while len(server._slots) > 1:
                await asyncio.sleep(0.01)
        assert [slot.device for slot in server._slots] == ["otra"]
        estado, texto, _ = await request(
            server,
            "POST",
            "/v1/live/session",
            token=retenido,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        despues = json.loads(registro.read_text(encoding="utf-8"))
        assert not parada.done()
        await asyncio.wait_for(parada, _TOPE_S)
    finally:
        if parada is not None:
            parada.cancel()
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert (estado, json.loads(texto)) == (503, {"error": "busy"})
    assert despues == antes
    assert len(openai.requests) == 2
