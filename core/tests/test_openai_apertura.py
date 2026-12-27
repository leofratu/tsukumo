"""Cupo y reserva al abrir con OpenAI: error, cancelación y `stop`.

Regla: la reserva vuelve solo si nunca salió el POST que crea la sesión o si
OpenAI lo rechazó con un 4xx; ante la duda se cobra y se anota. Sin el id en la
app el cupo queda libre. Las fallas de disco y de `stop` se alcanzan
hoy; la espera en `reserve` y `remaining` la pone el freno (no suspenden).
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from decimal import Decimal
import json
from pathlib import Path

import aiohttp
from aiohttp import web
import pytest

from nucleo import live
from nucleo.budget import session_cost
from nucleo.config import load_config
from nucleo.devices import enroll, revoke
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, seed_budget, start_core
from test_gemini import wait_until
from test_gemini_cancelacion import Compuerta, Libro, _app, _detener

COSTO = session_cost(OFFER_AUDIO, 120)
# Gasto de antes: sin él, devolver dos veces no se ve (el saldo no baja de cero).
PREVIO = Decimal("0.500000")


class OpenAIFrenado(FakeOpenAI):
    """Puede dejar colgado el POST de creación o el primer attach."""

    def __init__(self) -> None:
        super().__init__()
        self.colgar: str | None = None
        self.cortar_red = False
        self.cuerpo_anidado = False
        self.cortar_cuerpo = False
        self.colgado = asyncio.Event()
        self.soltar = asyncio.Event()

    async def _colgar_si(self, etapa: str) -> None:
        if self.colgar == etapa:
            self.colgar = None
            self.colgado.set()
            await self.soltar.wait()

    async def _create(self, request: web.Request) -> web.Response:
        await self._colgar_si("creacion")
        if self.cuerpo_anidado:
            return web.Response(status=201, body=b"[" * 900_000)
        respuesta = await super()._create(request)
        if self.cortar_cuerpo:
            return await _a_medias(request, respuesta.status)
        if self.cortar_red:
            assert request.transport is not None
            request.transport.close()
        return respuesta

    async def _attach(self, request: web.Request) -> web.StreamResponse:
        await self._colgar_si("attach")
        return await super()._attach(request)


async def _a_medias(request: web.Request, status: int) -> web.StreamResponse:
    """Manda el estado y corta antes de terminar el cuerpo."""
    respuesta = web.StreamResponse(status=status)
    respuesta.content_length = 100
    await respuesta.prepare(request)
    await respuesta.write(b"{")
    assert request.transport is not None
    request.transport.close()
    return respuesta


@dataclass
class Caso:
    server: CoreServer
    fake: OpenAIFrenado
    libro: Libro
    token: str
    parada: asyncio.Task | None = None


@pytest.fixture
async def caso(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    libro = Libro(monkeypatch)
    fake = await OpenAIFrenado().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url)
    montado = Caso(server, fake, libro, enroll(load_config(path).data_dir, "tablet"))
    yield montado
    fake.soltar.set()
    for freno in libro.frenos:
        freno.soltar.set()
    if montado.parada is not None:
        await montado.parada
    await server.stop()
    await fake.stop()


def _comprobar_dinero(caso: Caso, *, enviado: bool) -> None:
    datos = json.loads((caso.server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
    esperado = COSTO if enviado else Decimal(0)
    assert Decimal(datos["day_spent_usd"]) == esperado
    assert Decimal(datos["total_spent_usd"]) == esperado


def _cierres(caso: Caso) -> int:
    return sum(item.get("type") == "session.close" for item in caso.fake.received)


@pytest.mark.parametrize("corte", ["disco", "cancelada"])
async def test_si_no_se_lee_el_saldo_el_cupo_queda_libre(caso: Caso, corte: str) -> None:
    if corte == "disco":
        caso.libro.fallas.add("remaining")
        assert await _app(caso) == (500, None)
    else:
        freno = caso.libro.frenar("remaining")
        app = asyncio.create_task(_app(caso))
        await freno.llego.wait()
        caso.libro.atencion[0].cancel()
        assert await app == ("cortada", None)
    # La sesión se abrió en OpenAI: se cobra y se le pide el cierre.
    _comprobar_dinero(caso, enviado=True)
    assert await _app(caso) == (201, None)
    await wait_until(lambda: _cierres(caso) == 1)


async def test_detener_mientras_se_lee_el_saldo_responde_y_conserva_la_reserva(caso: Caso) -> None:
    freno = caso.libro.frenar("remaining")
    app = asyncio.create_task(_app(caso))
    await freno.llego.wait()
    await _detener(caso)
    freno.soltar.set()
    assert await app == (201, None)
    await asyncio.wait_for(caso.parada, timeout=3.0)
    _comprobar_dinero(caso, enviado=True)


async def test_detener_antes_de_pedir_la_conexion_devuelve_la_reserva(caso: Caso) -> None:
    freno = caso.libro.frenar("reserve")
    app = asyncio.create_task(_app(caso))
    await freno.llego.wait()
    await _detener(caso)
    freno.soltar.set()
    assert await app == (500, None)
    await asyncio.wait_for(caso.parada, timeout=3.0)
    assert caso.fake.requests == []
    _comprobar_dinero(caso, enviado=False)


@pytest.mark.parametrize("etapa", ["creacion", "attach"])
async def test_cancelar_con_openai_en_vuelo_conserva_la_reserva(caso: Caso, etapa: str) -> None:
    caso.fake.colgar = etapa
    app = asyncio.create_task(_app(caso))
    await asyncio.wait_for(caso.fake.colgado.wait(), 10)
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    _comprobar_dinero(caso, enviado=True)
    caso.fake.soltar.set()
    caso.libro.atencion.clear()
    status, _error = await _app(caso)
    assert status == 201


def _gasto_previo(caso: Caso) -> None:
    seed_budget(caso.server.config.data_dir / "budget.json", str(PREVIO), str(PREVIO))


def _comprobar_creacion(caso: Caso, *, cobrada: bool) -> None:
    datos = json.loads((caso.server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
    esperado = PREVIO + COSTO if cobrada else PREVIO
    assert Decimal(datos["day_spent_usd"]) == esperado
    assert Decimal(datos["total_spent_usd"]) == esperado
    anotado = [(item["status"], Decimal(item["charged_usd"])) for item in datos["sessions"]]
    assert anotado == ([("create_unknown", COSTO)] if cobrada else [])


class Conexion:
    """Frena la conexión saliente hacia OpenAI antes de que salga nada."""

    def __init__(self, caso: Caso, monkeypatch: pytest.MonkeyPatch) -> None:
        self.freno = Compuerta()
        real = aiohttp.TCPConnector.connect

        async def conectar(connector, req, *args, **kwargs):
            if str(req.url).startswith(caso.fake.url):
                await self.freno.pasar()
            return await real(connector, req, *args, **kwargs)

        monkeypatch.setattr(aiohttp.TCPConnector, "connect", conectar)


@pytest.mark.parametrize("corte", ["500", "503", "302", "201_roto", "red", "plazo"])
async def test_sin_saber_si_openai_abrio_se_cobra_y_se_anota(
    caso: Caso, monkeypatch: pytest.MonkeyPatch, corte: str
) -> None:
    _gasto_previo(caso)
    if corte == "201_roto":
        caso.fake.answer = ""
    elif corte == "red":
        caso.fake.cortar_red = True
    elif corte == "plazo":
        monkeypatch.setattr(live, "_CREATE_TIMEOUT_S", 0.2)
        caso.fake.colgar = "creacion"
    else:
        caso.fake.fail_status = int(corte)
    assert await _app(caso) == (502, "upstream")
    _comprobar_creacion(caso, cobrada=True)


@pytest.mark.parametrize("status", [400, 401, 429])
async def test_un_4xx_devuelve_la_reserva_una_vez(caso: Caso, status: int) -> None:
    _gasto_previo(caso)
    caso.fake.fail_status = status
    assert await _app(caso) == (502, "upstream")
    _comprobar_creacion(caso, cobrada=False)


@pytest.mark.parametrize("error", [aiohttp.ConnectionTimeoutError, TimeoutError, OSError])
async def test_sin_conexion_devuelve_la_reserva_una_vez(
    caso: Caso, monkeypatch: pytest.MonkeyPatch, error: type[Exception]
) -> None:
    _gasto_previo(caso)
    real = aiohttp.TCPConnector.connect

    async def sin_red(connector, req, *args, **kwargs):
        if str(req.url).startswith(caso.fake.url):
            if error is OSError:
                raise aiohttp.ClientConnectorError(req.connection_key, OSError("sin red"))
            raise error()
        return await real(connector, req, *args, **kwargs)

    monkeypatch.setattr(aiohttp.TCPConnector, "connect", sin_red)
    assert await _app(caso) == (502, "upstream")
    assert caso.fake.requests == []
    _comprobar_creacion(caso, cobrada=False)


async def test_detener_con_la_creacion_en_vuelo_cobra_y_anota(caso: Caso) -> None:
    _gasto_previo(caso)
    caso.fake.colgar = "creacion"
    app = asyncio.create_task(_app(caso))
    await asyncio.wait_for(caso.fake.colgado.wait(), 10)
    await _detener(caso)
    assert await app == (502, "upstream")
    _comprobar_creacion(caso, cobrada=True)


async def test_detener_mientras_conecta_devuelve_la_reserva(
    caso: Caso, monkeypatch: pytest.MonkeyPatch
) -> None:
    _gasto_previo(caso)
    conexion = Conexion(caso, monkeypatch)
    app = asyncio.create_task(_app(caso))
    await conexion.freno.llego.wait()
    await _detener(caso)
    conexion.freno.soltar.set()
    assert await app == (502, "upstream")
    assert caso.fake.requests == []
    _comprobar_creacion(caso, cobrada=False)


@pytest.mark.parametrize("enviado", [True, False])
async def test_cancelar_la_creacion_cobra_solo_si_salio(
    caso: Caso, monkeypatch: pytest.MonkeyPatch, enviado: bool
) -> None:
    _gasto_previo(caso)
    if enviado:
        caso.fake.colgar = "creacion"
        llego = caso.fake.colgado
    else:
        llego = Conexion(caso, monkeypatch).freno.llego
    app = asyncio.create_task(_app(caso))
    await llego.wait()
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    _comprobar_creacion(caso, cobrada=enviado)


async def test_revocar_mientras_la_luz_lee_el_estado_no_manda_la_orden(tmp_path: Path) -> None:
    fake = await OpenAIFrenado().start()
    ha = await FakeHA().start()
    ha.gate = asyncio.Event()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
        caso = Caso(server, fake, None, token)
        assert await _app(caso) == (201, None)
        await fake.send(
            {
                "type": "session.input_transcript.delta",
                "event_id": "in1",
                "delta": "apaga la luz del living",
                "start_ms": 0,
                "end_ms": 1000,
            }
        )
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del1",
                "offset_ms": 1000,
                "delegation": {"id": "item_luz"},
            }
        )
        await wait_until(lambda: ("GET", "input_boolean.asistente_control") in ha.calls)
        revoke(server.config.data_dir, "tablet")
        ha.gate.set()
        await wait_until(lambda: _cierres(caso) == 1)
        assert not any(call[0] == "POST" for call in ha.calls)
        assert not any(item.get("type") == "session.commentary.append" for item in fake.received)
    finally:
        ha.gate.set()
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_con_la_conexion_cerrada_y_aun_puesta_devuelve_una_vez(
    caso: Caso, monkeypatch: pytest.MonkeyPatch
) -> None:
    # `stop` ya cerró la conexión saliente y todavía no la soltó.
    _gasto_previo(caso)
    freno = caso.libro.frenar("reserve")
    app = asyncio.create_task(_app(caso))
    await freno.llego.wait()
    cerrando = Compuerta()
    real = aiohttp.ClientSession.close

    async def cerrar(sesion) -> None:
        await real(sesion)
        if not cerrando.llego.is_set():
            await cerrando.pasar()

    monkeypatch.setattr(aiohttp.ClientSession, "close", cerrar)
    caso.parada = asyncio.create_task(caso.server.stop())
    await cerrando.llego.wait()
    freno.soltar.set()
    try:
        assert await app == (500, None)
    finally:
        cerrando.soltar.set()
    assert caso.fake.requests == []
    _comprobar_creacion(caso, cobrada=False)


def _comprobar_attach_fallido(caso: Caso) -> None:
    datos = json.loads((caso.server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
    assert Decimal(datos["day_spent_usd"]) == PREVIO + COSTO
    assert Decimal(datos["total_spent_usd"]) == PREVIO + COSTO
    anotado = [(item["status"], Decimal(item["charged_usd"])) for item in datos["sessions"]]
    assert anotado == [("attach_failed", COSTO)]


@pytest.mark.parametrize("espera", ["antes_del_attach", "entre_reintentos"])
async def test_detener_antes_de_conectar_el_attach_lo_anota_como_fallido(
    caso: Caso, monkeypatch: pytest.MonkeyPatch, espera: str
) -> None:
    _gasto_previo(caso)
    freno = Compuerta()
    caso.libro.frenos.append(freno)
    if espera == "antes_del_attach":
        real_attach = live.LiveClient.attach

        async def attach(cliente, session_id):
            await freno.pasar()
            return await real_attach(cliente, session_id)

        monkeypatch.setattr(live.LiveClient, "attach", attach)
    else:
        caso.fake.attach_503s = 1
        real_connect = live.LiveClient.connect_once

        async def connect_once(cliente, session_id):
            try:
                return await real_connect(cliente, session_id)
            except aiohttp.WSServerHandshakeError:
                await freno.pasar()
                raise

        monkeypatch.setattr(live.LiveClient, "connect_once", connect_once)
    app = asyncio.create_task(_app(caso))
    await freno.llego.wait()
    await _detener(caso)
    freno.soltar.set()
    assert await app == (502, "sideband")
    _comprobar_attach_fallido(caso)


async def test_cancelar_el_attach_lo_anota_una_vez_como_fallido(caso: Caso) -> None:
    _gasto_previo(caso)
    caso.fake.colgar = "attach"
    app = asyncio.create_task(_app(caso))
    await asyncio.wait_for(caso.fake.colgado.wait(), 10)
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    _comprobar_attach_fallido(caso)


@pytest.mark.parametrize("veces", [1, 2])
@pytest.mark.parametrize("salida", ["remember", "remaining"])
async def test_cancelar_el_cierre_pedido_igual_cierra_el_socket(
    caso: Caso, monkeypatch: pytest.MonkeyPatch, salida: str, veces: int
) -> None:
    sockets: list[aiohttp.ClientWebSocketResponse] = []
    real_attach = live.LiveClient.attach

    async def attach(cliente, session_id):
        sockets.append(await real_attach(cliente, session_id))
        return sockets[-1]

    monkeypatch.setattr(live.LiveClient, "attach", attach)
    # Sin respuesta al `session.close`, la cancelación llega durante la espera.
    caso.fake.ack_close = False
    caso.libro.fallas.add(salida)
    app = asyncio.create_task(_app(caso))
    await wait_until(lambda: _cierres(caso) == 1)
    cierre = Compuerta()
    caso.libro.frenos.append(cierre)
    if veces == 2:
        real_close = aiohttp.ClientWebSocketResponse.close

        async def close(socket, **kwargs):
            if socket is sockets[0] and not cierre.llego.is_set():
                await cierre.pasar()
            return await real_close(socket, **kwargs)

        monkeypatch.setattr(aiohttp.ClientWebSocketResponse, "close", close)
    caso.libro.atencion[0].cancel()
    if veces == 2:
        await cierre.llego.wait()
        caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    cierre.soltar.set()
    await wait_until(lambda: sockets[0].closed)


async def test_un_201_que_rompe_la_lectura_del_json_se_cobra_y_se_anota_una_vez(
    caso: Caso,
) -> None:
    # Tan anidado que `json.loads` lanza RecursionError.
    _gasto_previo(caso)
    caso.fake.cuerpo_anidado = True
    assert await _app(caso) == (500, None)
    _comprobar_creacion(caso, cobrada=True)


@pytest.mark.parametrize("etapa", ["creacion", "attach"])
async def test_una_segunda_cancelacion_no_pierde_el_asiento(caso: Caso, etapa: str) -> None:
    _gasto_previo(caso)
    caso.fake.colgar = etapa
    app = asyncio.create_task(_app(caso))
    await asyncio.wait_for(caso.fake.colgado.wait(), 10)
    libro_ocupado = caso.libro.frenar("remember")
    caso.libro.atencion[0].cancel()
    await libro_ocupado.llego.wait()
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    libro_ocupado.soltar.set()
    datos = caso.server.config.data_dir / "budget.json"
    await wait_until(lambda: json.loads(datos.read_text(encoding="utf-8"))["sessions"])
    if etapa == "creacion":
        _comprobar_creacion(caso, cobrada=True)
    else:
        _comprobar_attach_fallido(caso)


async def test_un_4xx_con_el_cuerpo_cortado_devuelve_la_reserva(caso: Caso) -> None:
    _gasto_previo(caso)
    caso.fake.fail_status = 400
    caso.fake.cortar_cuerpo = True
    assert await _app(caso) == (502, "upstream")
    _comprobar_creacion(caso, cobrada=False)


async def test_un_attach_que_lanza_otra_excepcion_se_anota_como_fallido(
    caso: Caso, monkeypatch: pytest.MonkeyPatch
) -> None:
    async def attach(_cliente, _session_id):
        raise RuntimeError("se rompió al conectar")

    monkeypatch.setattr(live.LiveClient, "attach", attach)
    _gasto_previo(caso)
    assert await _app(caso) == (500, None)
    _comprobar_attach_fallido(caso)
