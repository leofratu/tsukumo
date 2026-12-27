"""Al parar Core, cada `/events` abierto termina solo y entrega antes su `close`."""

from __future__ import annotations

import asyncio
from dataclasses import replace
import json
from pathlib import Path

import aiohttp
from aiohttp import web
import pytest

from nucleo import server as server_module
from nucleo.avisos import Avisos
from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.server import CoreServer
from nucleo.voz import openai as voz_openai

from test_contratos import Mundo, _cargar
from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, request, ssl_context, write_config

_TOPE_S = 20


async def _escuchar(server: CoreServer, token: str, recibido: list[bytes], abierto: asyncio.Event) -> None:
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=None)) as sesion:
        async with sesion.get(
            f"{server.url}/v1/live/events",
            headers={"Authorization": f"Bearer {token}"},
            ssl=ssl_context(),
        ) as respuesta:
            assert respuesta.status == 200
            abierto.set()
            async for linea in respuesta.content:
                recibido.append(linea)


def _latidos(recibido: list[bytes]) -> int:
    return sum(linea.startswith(b": heartbeat") for linea in recibido)


async def _parar_escuchando(server: CoreServer, token: str) -> tuple[list[bytes], bool]:
    """Para Core con un `/events` abierto: lo recibido y si acabó antes de `cleanup`."""
    recibido: list[bytes] = []
    abierto = asyncio.Event()
    lectura = asyncio.create_task(_escuchar(server, token, recibido, abierto))
    await asyncio.wait_for(abierto.wait(), _TOPE_S)
    antes_de_cleanup: list[bool] = []
    parar_avisos = Avisos.parar
    cleanup = web.AppRunner.cleanup

    async def parar_tras_dos_latidos(avisos: Avisos) -> None:
        # Core ya está parando y las sesiones aún no publican su `close`: el
        # stream da al menos una vuelta más antes de que lo hagan.
        previos = _latidos(recibido)
        async with asyncio.timeout(_TOPE_S):
            while _latidos(recibido) < previos + 2 and not lectura.done():
                await asyncio.sleep(0.01)
        await parar_avisos(avisos)

    async def cleanup_mirando(runner: web.AppRunner) -> None:
        terminadas, _ = await asyncio.wait([lectura], timeout=_TOPE_S)
        antes_de_cleanup.append(bool(terminadas))
        if not terminadas:
            lectura.cancel()
        await cleanup(runner)

    with pytest.MonkeyPatch.context() as parche:
        parche.setattr(Avisos, "parar", parar_tras_dos_latidos)
        parche.setattr(web.AppRunner, "cleanup", cleanup_mirando)
        await server.stop()
    return recibido, antes_de_cleanup == [True]


def _cierres(recibido: list[bytes]) -> list[bytes]:
    voz, *resto = [linea.strip() for linea in recibido if linea.startswith(b"data: ")]
    assert voz.startswith(b'data: {"type":"voice",')
    return resto


_CIERRE = [b'data: {"type":"close","reason":"core_stopped"}']


@pytest.mark.parametrize("con_sesion", [False, True])
async def test_parar_con_gemini_termina_el_stream(tmp_path: Path, con_sesion: bool) -> None:
    mundo = Mundo(tmp_path)
    try:
        await mundo.abrir()
        mundo.server.config = replace(mundo.server.config, heartbeat_ms=200)
        token = mundo.token()
        if con_sesion:
            estado, texto = await mundo.pedir(
                "POST", "/v1/live/session", token, _cargar("app/sesion")["peticion"]
            )
            assert estado == 201, texto

        recibido, solo = await _parar_escuchando(mundo.server, token)
    finally:
        await mundo.cerrar()

    assert solo
    assert _cierres(recibido) == (_CIERRE if con_sesion else [])


@pytest.mark.parametrize("con_sesion", [False, True])
async def test_parar_con_openai_termina_el_stream(tmp_path: Path, con_sesion: bool) -> None:
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url, heartbeat_ms=200)
    server = CoreServer(load_config(ruta))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        if con_sesion:
            estado, texto, _ = await request(
                server,
                "POST",
                "/v1/live/session",
                token=token,
                json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
            )
            assert estado == 201, texto
            await asyncio.wait_for(openai.ws_ready.wait(), 10)

        recibido, solo = await _parar_escuchando(server, token)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert solo
    assert _cierres(recibido) == (_CIERRE if con_sesion else [])


async def _pedir_sesion(server: CoreServer, token: str) -> tuple[int, str]:
    estado, texto, _ = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        timeout_s=_TOPE_S,
    )
    return estado, texto


async def test_abrir_mientras_core_para_se_rechaza_sin_reservar_ni_llamar(tmp_path: Path) -> None:
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server = CoreServer(load_config(write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url)))
    await server.start()
    respuestas: list[tuple[int, str]] = []
    parar_avisos = Avisos.parar
    try:
        token = enroll(server.config.data_dir, "tablet")

        async def pedir_al_parar(avisos: Avisos) -> None:
            respuestas.append(await _pedir_sesion(server, token))
            await parar_avisos(avisos)

        with pytest.MonkeyPatch.context() as parche:
            parche.setattr(Avisos, "parar", pedir_al_parar)
            await asyncio.wait_for(server.stop(), _TOPE_S)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert [(estado, json.loads(texto)) for estado, texto in respuestas] == [(503, {"error": "busy"})]
    assert openai.requests == []
    assert not server.config.budget_path.exists()


class _OpenAIRetenido(FakeOpenAI):
    """No contesta la creación hasta que la prueba la suelta."""

    def __init__(self) -> None:
        super().__init__()
        self.llego = asyncio.Event()
        self.soltar = asyncio.Event()

    async def _create(self, peticion: web.Request) -> web.Response:
        self.llego.set()
        await self.soltar.wait()
        return await super()._create(peticion)


async def test_una_apertura_en_vuelo_al_parar_recibe_el_cierre(tmp_path: Path) -> None:
    openai = await _OpenAIRetenido().start()
    ha = await FakeHA().start()
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url, heartbeat_ms=200)
    server = CoreServer(load_config(ruta))
    await server.start()
    apertura = None
    try:
        token = enroll(server.config.data_dir, "tablet")
        apertura = asyncio.create_task(_pedir_sesion(server, token))
        await asyncio.wait_for(openai.llego.wait(), _TOPE_S)

        recibido, solo = await _parar_escuchando(server, token)
        estado, _texto = await apertura
    finally:
        openai.soltar.set()
        if apertura is not None:
            apertura.cancel()
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert solo
    assert estado != 201
    assert _cierres(recibido) == _CIERRE
    # El POST salió: la reserva sigue y queda anotada.
    gasto = json.loads(server.config.budget_path.read_text(encoding="utf-8"))
    assert [sesion["status"] for sesion in gasto["sessions"]] == ["create_unknown"]


async def test_parar_con_openai_sin_confirmar_entrega_el_cierre(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    # `stop` cancela la tarea antes de que venza la espera de `session.closed`.
    monkeypatch.setattr(server_module, "_STOP_WAIT_S", 0.3)
    openai = await FakeOpenAI().start()
    openai.ack_close = False
    ha = await FakeHA().start()
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url, heartbeat_ms=200)
    server = CoreServer(load_config(ruta))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        estado, texto = await _pedir_sesion(server, token)
        assert estado == 201, texto
        await asyncio.wait_for(openai.ws_ready.wait(), 10)

        recibido, solo = await _parar_escuchando(server, token)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert solo
    assert _cierres(recibido) == _CIERRE
    # Sin confirmar no se da por cerrada: la reserva queda anotada.
    gasto = json.loads(server.config.budget_path.read_text(encoding="utf-8"))
    assert [sesion["status"] for sesion in gasto["sessions"]] == ["open"]


async def test_parar_entrega_lo_que_queda_en_cola_aunque_no_quede_sesion(tmp_path: Path) -> None:
    mundo = Mundo(tmp_path)
    lectura = None
    try:
        await mundo.abrir()
        server = mundo.server
        token = mundo.token()
        recibido: list[bytes] = []
        abierto = asyncio.Event()
        lectura = asyncio.create_task(_escuchar(server, token, recibido, abierto))
        await asyncio.wait_for(abierto.wait(), _TOPE_S)
        digest = next(iter(server._subscribers))
        _, slot = server._admit("otro", digest, asyncio.get_running_loop().time())

        # Sin ningún await: el stream despierta con los dos avisos en cola y sin sesión.
        server._detenido = True
        server._publish(digest, "close", "core_stopped")
        server._publish(digest, "close", "expired")
        server._retire_now(slot)
        await asyncio.wait_for(lectura, _TOPE_S)
    finally:
        if lectura is not None:
            lectura.cancel()
        await mundo.cerrar()

    assert _cierres(recibido) == [*_CIERRE, b'data: {"type":"close","reason":"expired"}']


class _CandadoMirado(asyncio.Lock):
    def __init__(self) -> None:
        super().__init__()
        self.pedido = asyncio.Event()

    async def acquire(self) -> bool:
        self.pedido.set()
        return await super().acquire()


async def test_parar_con_la_renovacion_reteniendo_el_candado_entrega_un_cierre(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(server_module, "_STOP_WAIT_S", 0.3)
    mundo = Mundo(tmp_path)
    lectura = None
    try:
        await mundo.abrir()
        token = mundo.token()
        estado, texto = await mundo.pedir("POST", "/v1/live/session", token, _cargar("app/sesion")["peticion"])
        assert estado == 201, texto
        recibido: list[bytes] = []
        abierto = asyncio.Event()
        lectura = asyncio.create_task(_escuchar(mundo.server, token, recibido, abierto))
        await asyncio.wait_for(abierto.wait(), _TOPE_S)
        slot = mundo.server._slots[0]
        candado = _CandadoMirado()
        await candado.acquire()
        candado.pedido.clear()
        slot.renew_lock = candado
        slot.expires_at = asyncio.get_running_loop().time()
        await asyncio.wait_for(candado.pedido.wait(), _TOPE_S)

        await asyncio.wait_for(mundo.server.stop(), _TOPE_S)
        await asyncio.wait_for(lectura, _TOPE_S)
    finally:
        if lectura is not None:
            lectura.cancel()
        await mundo.cerrar()

    assert _cierres(recibido) == _CIERRE
    assert slot.finished


async def test_parar_con_el_aparato_retenido_no_repite_el_cierre(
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
    ruta = write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url, heartbeat_ms=200)
    server = CoreServer(load_config(ruta))
    await server.start()
    lectura = None
    try:
        token = enroll(server.config.data_dir, "tablet")
        estado, texto = await _pedir_sesion(server, token)
        assert estado == 201, texto
        await asyncio.wait_for(openai.ws_ready.wait(), _TOPE_S)
        recibido: list[bytes] = []
        abierto = asyncio.Event()
        lectura = asyncio.create_task(_escuchar(server, token, recibido, abierto))
        await asyncio.wait_for(abierto.wait(), _TOPE_S)
        server._slots[0].close_requested.set()
        await asyncio.wait_for(esperando.wait(), _TOPE_S)

        await asyncio.wait_for(server.stop(), _TOPE_S)
        await asyncio.wait_for(lectura, _TOPE_S)
    finally:
        if lectura is not None:
            lectura.cancel()
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert _cierres(recibido) == [b'data: {"type":"close"}']
