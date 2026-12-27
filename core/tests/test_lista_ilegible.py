"""Con `devices.json` ilegible no se entra ni se renueva, y lo abierto sigue."""

from __future__ import annotations

import asyncio
import json
from dataclasses import replace
from pathlib import Path
from types import ModuleType

import aiohttp
import pytest
from nucleo import live
from nucleo import server as server_module
from nucleo.config import load_config
from nucleo.devices import enroll, revoke
from nucleo.ha import HomeAssistant
from nucleo.server import CoreServer
from nucleo.voz import gemini as gemini_module

from test_contratos import Mundo, _cargar
from test_parada_eventos import _escuchar as _leer_stream
from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, write_config
from test_motivo_cierre import _BASURA, _datos, _escuchar, _estados_anotados
from test_server_rutas_y_herramientas import _digest

_AVISO = "no se pudo leer la lista de aparatos"


class _Miradas:
    """Cuenta las lecturas de la lista y permite esperar a las siguientes."""

    def __init__(self, monkeypatch: pytest.MonkeyPatch, modulo: ModuleType) -> None:
        self.total = 0
        self._nueva = asyncio.Event()
        original = modulo.token_enrolled

        def leer(data_dir: Path, digest: str) -> bool:
            self.total += 1
            self._nueva.set()
            return original(data_dir, digest)

        monkeypatch.setattr(modulo, "token_enrolled", leer)

    async def esperar(self, cuantas: int) -> None:
        meta = self.total + cuantas
        while self.total < meta:
            self._nueva.clear()
            await asyncio.wait_for(self._nueva.wait(), 5)


def _danar(server: CoreServer):
    lista = server.config.data_dir / "devices.json"
    original = lista.read_bytes()
    lista.write_text(_BASURA)
    return lambda: lista.write_bytes(original)


def _comprobar_un_aviso(caplog: pytest.LogCaptureFixture) -> None:
    avisos = [r for r in caplog.records if _AVISO in r.getMessage()]
    assert len(avisos) == 1
    assert avisos[0].exc_info is None
    assert _BASURA not in caplog.text


async def _abrir_gemini(mundo: Mundo):
    await mundo.abrir()
    token = mundo.token()
    cola = _escuchar(mundo.server, token)
    pedido = _cargar("app/sesion")["peticion"]
    estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
    assert estado == 201, texto
    return token, cola, mundo.server._slots[0]


async def test_gemini_abierta_sigue_y_la_revocacion_vuelve_a_cortar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    monkeypatch.setattr(gemini_module, "REVOKE_POLL_S", 0.05)
    miradas = _Miradas(monkeypatch, gemini_module)
    mundo = Mundo(tmp_path)
    try:
        _token, cola, slot = await _abrir_gemini(mundo)
        restaurar = _danar(mundo.server)
        await miradas.esperar(3)
        assert slot.finished is False
        assert cola.empty()
        restaurar()
        revoke(mundo.server.config.data_dir, "tablet")

        datos = await _datos(cola)
        await asyncio.wait_for(slot.done.wait(), 10)
        anotado = _estados_anotados(mundo.server)
    finally:
        await mundo.cerrar()

    assert datos == {"type": "close", "reason": "revoked"}
    assert anotado == ["closed"]
    _comprobar_un_aviso(caplog)


async def test_gemini_vence_con_la_lista_ilegible(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    monkeypatch.setattr(gemini_module, "REVOKE_POLL_S", 0.05)
    miradas = _Miradas(monkeypatch, gemini_module)
    mundo = Mundo(tmp_path)
    try:
        token, cola, slot = await _abrir_gemini(mundo)
        restaurar = _danar(mundo.server)
        await miradas.esperar(2)
        slot.expires_at = asyncio.get_running_loop().time()

        datos = await _datos(cola)
        await asyncio.wait_for(slot.done.wait(), 10)
        anotado = _estados_anotados(mundo.server)
        restaurar()
        pedido = _cargar("app/sesion")["peticion"]
        siguiente, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
    finally:
        await mundo.cerrar()

    assert datos == {"type": "close", "reason": "expired"}
    assert anotado == ["closed"]
    assert siguiente == 201, texto
    _comprobar_un_aviso(caplog)


@pytest.mark.parametrize("donde", ["entrada", "gate"])
async def test_gemini_no_renueva_ni_cobra_sin_leer_la_lista(
    tmp_path: Path, donde: str
) -> None:
    mundo = Mundo(tmp_path)
    try:
        _token, _cola, slot = await _abrir_gemini(mundo)
        server = mundo.server
        slot.expires_at = asyncio.get_running_loop().time() + 1
        vence = slot.expires_at
        gasto = server.config.budget_path.read_bytes()
        candado = slot.renew_lock if donde == "entrada" else server._budget._lock
        await candado.acquire()
        renovacion = asyncio.create_task(gemini_module._renew(server, slot, slot.session_id))
        await asyncio.sleep(0)
        restaurar = _danar(server)
        candado.release()
        with pytest.raises(ValueError):
            await renovacion
        assert server.config.budget_path.read_bytes() == gasto
        assert slot.expires_at == vence
        assert slot.close_requested.is_set() is False
        restaurar()
    finally:
        await mundo.cerrar()


@pytest.mark.parametrize("delegando", [False, True])
async def test_openai_abierta_sigue_y_la_revocacion_vuelve_a_cortar(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    delegando: bool,
) -> None:
    monkeypatch.setattr(live, "_TOKEN_CHECK_S", 0.05)
    miradas = _Miradas(monkeypatch, live)
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    openai.ack_close = True
    config = load_config(write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url))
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
        slot = server._slots[0]
        restaurar = _danar(server)
        if delegando:
            await openai.send(
                {
                    "type": "session.delegation.created",
                    "event_id": "e1",
                    "offset_ms": 0,
                    "delegation": {"id": "d1"},
                }
            )
        await miradas.esperar(4)
        assert slot.finished is False
        assert cola.empty()
        restaurar()
        revoke(server.config.data_dir, "tablet")

        datos = await _datos(cola)
        await asyncio.wait_for(slot.done.wait(), 10)
        anotado = _estados_anotados(server)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert datos == {"type": "close", "reason": "revoked"}
    assert anotado == ["closed"]
    _comprobar_un_aviso(caplog)


async def test_openai_no_corta_la_herramienta_en_curso(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    monkeypatch.setattr(live, "_TOKEN_CHECK_S", 0.05)
    miradas = _Miradas(monkeypatch, live)
    (tmp_path / "devices.json").write_text(_BASURA)
    config = replace(load_config(write_config(tmp_path)), data_dir=tmp_path)
    soltar = asyncio.Event()
    dichos: list[dict] = []

    class Socket:
        closed = False

        async def send_json(self, payload: dict) -> None:
            await soltar.wait()
            dichos.append(payload)

    loop = asyncio.get_running_loop()
    carrera = asyncio.create_task(
        live._race_handle(
            [Socket()], object(), "", "d1", "input_boolean.control", config, None,
            loop.time(), "a" * 64,
        )
    )
    await miradas.esperar(3)
    soltar.set()

    assert await asyncio.wait_for(carrera, 5) is None
    assert [dicho["type"] for dicho in dichos] == ["session.commentary.append"]
    _comprobar_un_aviso(caplog)


async def _hasta(condicion) -> None:
    async with asyncio.timeout(10):
        while not condicion():
            await asyncio.sleep(0.01)


async def test_el_stream_abierto_sigue_con_la_lista_ilegible(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(server_module, "REVOKE_POLL_S", 0.05)
    miradas = _Miradas(monkeypatch, server_module)
    mundo = Mundo(tmp_path)
    lectura = None
    try:
        await mundo.abrir()
        token = mundo.token()
        recibido: list[bytes] = []
        abierto = asyncio.Event()
        lectura = asyncio.create_task(_leer_stream(mundo.server, token, recibido, abierto))
        await asyncio.wait_for(abierto.wait(), 10)
        pedido = _cargar("app/sesion")["peticion"]
        estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
        assert estado == 201, texto
        slot = mundo.server._slots[0]

        restaurar = _danar(mundo.server)
        await miradas.esperar(3)
        assert not lectura.done()
        slot.expires_at = asyncio.get_running_loop().time()
        await _hasta(lambda: b'data: {"type":"close","reason":"expired"}\n' in recibido)

        restaurar()
        revoke(mundo.server.config.data_dir, "tablet")
        await asyncio.wait_for(asyncio.shield(lectura), 10)
    finally:
        if lectura is not None:
            lectura.cancel()
        await mundo.cerrar()

    assert b'data: {"type":"close","reason":"revoked"}\n' in recibido


async def _pedir_luz(openai: FakeOpenAI, turno: int) -> None:
    await openai.send(
        {
            "type": "session.input_transcript.delta",
            "event_id": f"in{turno}",
            "delta": "apaga la luz del living",
            "start_ms": turno * 1000,
            "end_ms": turno * 1000 + 900,
        }
    )
    await openai.send(
        {
            "type": "session.delegation.created",
            "event_id": f"del{turno}",
            "offset_ms": turno * 1000 + 900,
            "delegation": {"id": f"d{turno}"},
        }
    )


def _dichos(openai: FakeOpenAI) -> list[str]:
    return [m["content"] for m in openai.received if m["type"] == "session.commentary.append"]


def _ordenes(ha: FakeHA) -> list[tuple]:
    return [llamada for llamada in ha.calls if llamada[0] == "POST"]


async def test_openai_con_la_lista_ilegible_no_manda_ordenes_a_la_casa(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    openai.ack_close = True
    config = load_config(write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url))
    server = CoreServer(replace(config, max_seconds=15))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        mundo = Mundo(tmp_path)
        mundo.server = server
        pedido = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
        assert estado == 201, texto
        await asyncio.wait_for(openai.ws_ready.wait(), 10)
        slot = server._slots[0]

        restaurar = _danar(server)
        await _pedir_luz(openai, 1)
        await _hasta(lambda: _dichos(openai))
        assert _dichos(openai) == ["No pude cambiar la luz."]
        assert _ordenes(ha) == []
        assert slot.finished is False

        restaurar()
        await _pedir_luz(openai, 2)
        await _hasta(lambda: len(_dichos(openai)) == 2)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert _ordenes(ha) == [("POST", "switch", "turn_off", "switch.ejemplo_living")]
    _comprobar_un_aviso(caplog)


async def test_openai_anota_una_sola_vez_la_clase_del_error_y_nada_mas(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    monkeypatch.setattr(live, "_TOKEN_CHECK_S", 0.05)
    miradas = _Miradas(monkeypatch, live)
    openai = await FakeOpenAI().start()
    ha = await FakeHA().start()
    openai.ack_close = True
    config = load_config(write_config(tmp_path, openai_base_url=openai.url, ha_url=ha.url))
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
        _danar(server)
        await miradas.esperar(2)
        # Al parar, el motivo del cierre vuelve a mirar la lista.
        await server.stop()
        datos = await _datos(cola)
    finally:
        await server.stop()
        await openai.stop()
        await ha.stop()

    assert datos == {"type": "close", "reason": "core_stopped"}
    _comprobar_un_aviso(caplog)
    [aviso] = [r for r in caplog.records if _AVISO in r.getMessage()]
    assert aviso.getMessage() == (
        "no se pudo leer la lista de aparatos de una sesión abierta: JSONDecodeError"
    )


@pytest.mark.parametrize("causa", ["ilegible", "revocado"])
async def test_openai_solo_ordena_con_el_token_en_una_lista_legible(
    tmp_path: Path, causa: str
) -> None:
    ha = await FakeHA().start()
    config = load_config(write_config(tmp_path, ha_url=ha.url))
    token = enroll(config.data_dir, "tablet")
    if causa == "revocado":
        revoke(config.data_dir, "tablet")
    else:
        (config.data_dir / "devices.json").write_text(_BASURA)
    dichos: list[str] = []

    class Socket:
        async def send_json(self, payload: dict) -> None:
            dichos.append(payload["content"])

    # Sin la vigilancia de `_race_handle`: aquí solo autoriza `still_allowed`.
    async with aiohttp.ClientSession() as sesion:
        try:
            await live._handle(
                Socket(),
                HomeAssistant(
                    sesion,
                    config.ha_url,
                    config.ha_token,
                    config.control_flag_entity,
                    config.ha_timeout_s,
                    config.lights.values(),
                ),
                "apaga la luz del living",
                "d1",
                config.control_flag_entity,
                config,
                _digest(token),
            )
        finally:
            await ha.stop()

    assert ha.calls, "tiene que haber llegado hasta la orden"
    assert _ordenes(ha) == []
    assert dichos == (["No pude cambiar la luz."] if causa == "ilegible" else [])
