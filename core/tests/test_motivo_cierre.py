"""El `close` de una sesión dice por qué la cerró Core, cuando lo sabe.

El vencimiento y la parada con Gemini se comprueban por SSE en `test_contratos.py`.
"""

from __future__ import annotations

import asyncio
import json
from dataclasses import replace
from pathlib import Path

import pytest
from nucleo.config import load_config
from nucleo.devices import enroll, revoke
from nucleo.server import CoreServer

from test_contratos import Mundo, _cargar
from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, write_config
from test_server_rutas_y_herramientas import _digest


def _escuchar(server: CoreServer, token: str) -> asyncio.Queue[bytes]:
    cola: asyncio.Queue[bytes] = asyncio.Queue()
    server._subscribers.setdefault(_digest(token), []).append(cola)
    return cola


async def _datos(cola: asyncio.Queue[bytes]) -> dict:
    # Sin `session.closed`, Core espera 10 s antes de avisar.
    bloque = await asyncio.wait_for(cola.get(), 20)
    return json.loads(bloque.decode().split("data: ", 1)[1])


@pytest.mark.parametrize(
    ("causa", "confirma", "esperado"),
    [
        ("vencida", True, "expired"),
        ("vencida", False, "expired"),
        ("revocada", True, "revoked"),
        ("revocada", False, "revoked"),
        ("detenido", True, "core_stopped"),
        ("la_app", True, None),
        ("el_proveedor", True, None),
    ],
)
async def test_openai_dice_por_que_cierra(
    tmp_path: Path, causa: str, confirma: bool, esperado: str | None
) -> None:
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    openai.ack_close = confirma
    ruta = write_config(
        tmp_path,
        openai_base_url=openai.url,
        ha_url=ha.url,
    )
    config = load_config(ruta)
    if causa == "vencida":
        # El mínimo del archivo son 15 s; aquí basta con uno.
        config = replace(config, max_seconds=1)
    server = CoreServer(config)
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        cola = _escuchar(server, token)
        mundo = Mundo(tmp_path)
        mundo.server = server
        estado, texto = await mundo.pedir(
            "POST", "/v1/live/session", token, {"mode": "station", "offer_sdp": OFFER_AUDIO}
        )
        assert estado == 201, texto
        await asyncio.wait_for(openai.ws_ready.wait(), 10)
        if causa == "revocada":
            revoke(server.config.data_dir, "tablet")
        elif causa == "detenido":
            await server.stop()
        elif causa == "la_app":
            identificador = json.loads(texto)["session_id"]
            await mundo.pedir("POST", f"/v1/live/session/{identificador}/close", token)
        elif causa == "el_proveedor":
            await openai.send({"type": "session.closed", "reason": "otra"})

        datos = await _datos(cola)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert datos == ({"type": "close"} if esperado is None else {"type": "close", "reason": esperado})


async def test_gemini_dice_que_el_token_fue_revocado(tmp_path: Path) -> None:
    mundo = Mundo(tmp_path)
    try:
        await mundo.abrir()
        token = mundo.token()
        cola = _escuchar(mundo.server, token)
        estado, texto = await mundo.pedir(
            "POST", "/v1/live/session", token, _cargar("app/sesion")["peticion"]
        )
        assert estado == 201, texto
        revoke(mundo.server.config.data_dir, "tablet")

        datos = await _datos(cola)
    finally:
        await mundo.cerrar()

    assert datos == {"type": "close", "reason": "revoked"}


_BASURA = "contenido-que-no-va-al-registro"


def _cerrar_con_lista_ilegible(server: CoreServer) -> tuple:
    """Pide el cierre y daña la lista de aparatos antes de que Core la mire.

    No hay ningún `await` entre las dos cosas, así que la primera lectura
    posterior es la que busca el motivo.
    """
    lista = server.config.data_dir / "devices.json"
    original = lista.read_bytes()
    slot = server._slots[0]
    slot.close_requested.set()
    lista.write_text(_BASURA)
    return slot, lambda: lista.write_bytes(original)


def _estados_anotados(server: CoreServer) -> list[str]:
    gasto = json.loads(server.config.budget_path.read_text(encoding="utf-8"))
    return [sesion["status"] for sesion in gasto["sessions"]]


def _comprobar_registro(caplog: pytest.LogCaptureFixture) -> None:
    assert "no se pudo leer la lista de aparatos" in caplog.text
    assert _BASURA not in caplog.text


@pytest.mark.parametrize("confirma", [True, False])
async def test_openai_cierra_aunque_no_pueda_leer_los_aparatos(
    tmp_path: Path, caplog: pytest.LogCaptureFixture, confirma: bool
) -> None:
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    openai.ack_close = confirma
    config = load_config(write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url))
    # Más que los 10 s que Core espera un `session.closed`: queda tramo que retener.
    server = CoreServer(replace(config, max_seconds=15))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        cola = _escuchar(server, token)
        mundo = Mundo(tmp_path)
        mundo.server = server
        pedido = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
        assert estado == 201, texto
        await asyncio.wait_for(openai.ws_ready.wait(), 10)
        slot, restaurar = _cerrar_con_lista_ilegible(server)

        datos = await _datos(cola)
        restaurar()
        if confirma:
            await asyncio.wait_for(slot.done.wait(), 10)
            anotado = _estados_anotados(server)
        siguiente, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert datos == {"type": "close"}
    if confirma:
        assert anotado == ["closed"]
        assert siguiente == 201, texto
    else:
        assert siguiente == 409, texto
    _comprobar_registro(caplog)


async def test_gemini_anota_el_cierre_aunque_no_pueda_leer_los_aparatos(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    mundo = Mundo(tmp_path)
    try:
        await mundo.abrir()
        token = mundo.token()
        cola = _escuchar(mundo.server, token)
        pedido = _cargar("app/sesion")["peticion"]
        estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
        assert estado == 201, texto
        slot, restaurar = _cerrar_con_lista_ilegible(mundo.server)

        datos = await _datos(cola)
        await asyncio.wait_for(slot.done.wait(), 10)
        restaurar()
        anotado = _estados_anotados(mundo.server)
        siguiente, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
    finally:
        await mundo.cerrar()

    assert datos == {"type": "close"}
    assert anotado == ["closed"]
    assert siguiente == 201, texto
    _comprobar_registro(caplog)
