"""Cobertura de las ramas de live, gemini_live, ha y httpbody."""

from __future__ import annotations

import asyncio
import json
from dataclasses import fields, replace
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace

import aiohttp
import pytest

from nucleo import live
from nucleo.config import Config
from nucleo.gemini_live import (
    GeminiConfig,
    GeminiLiveClient,
    InteractionPreparer,
    _error_details,
    _PostResult,
    _safe_header,
    interaction_body,
)
from nucleo.ha import HomeAssistant, _connect_timeout, _MarcaEnvio
from nucleo.httpbody import read_body
from nucleo.live import (
    LiveClient,
    OpenAiConfig,
    attach_url,
    bound_deltas,
    request_session_close,
    run_sideband,
)


_OPENAI = OpenAiConfig(
    key="clave",
    base_url="http://127.0.0.1:9",
    voice="voz",
    attach_backoff_ms=(0,),
    settle_ms=0,
    max_wait_ms=0,
)
_GEMINI = GeminiConfig(
    key="clave-gemini",
    base_url="http://127.0.0.1:9",
    model="modelo",
    voice="voz",
    language="es-MX",
    place="casa",
    thinking_level="minimal",
    google_search=False,
)


def _config(voz: OpenAiConfig | GeminiConfig = _OPENAI, **cambios) -> Config:
    base = dict(
        host="127.0.0.1",
        port=0,
        data_dir=Path("/tmp"),
        heartbeat_ms=1000,
        max_seconds=120,
        ha_url="http://127.0.0.1:9",
        ha_token="token",
        control_flag_entity="switch.jarvis",
        ha_timeout_s=5.0,
        day_limit_usd=Decimal("2"),
        total_limit_usd=Decimal("50"),
        timezone="UTC",
        lights={"sala": "light.sala"},
    )
    de_voz = {f.name for f in fields(voz)}
    base["voz"] = replace(voz, **{k: cambios.pop(k) for k in list(cambios) if k in de_voz})
    base.update(cambios)
    return Config(**base)


def _config_gemini(**cambios) -> Config:
    return _config(_GEMINI, **cambios)


class _Cuerpo:
    def __init__(self, datos: bytes = b"", trozos: list | None = None, eof: bool = True) -> None:
        self.datos = datos
        self.trozos = list(trozos) if trozos is not None else ([datos] if datos else [])
        self.eof = eof

    async def read(self, n: int) -> bytes:
        if not self.trozos:
            return b""
        trozo = self.trozos.pop(0)
        if isinstance(trozo, Exception):
            raise trozo
        if len(trozo) > n:
            self.trozos.insert(0, trozo[n:])
            return trozo[:n]
        return trozo

    async def iter_chunked(self, n: int):
        while trozo := await self.read(n):
            yield trozo

    def at_eof(self) -> bool:
        return self.eof and not self.trozos


class _Respuesta:
    content_type = "application/json"

    def __init__(
        self,
        status: int = 200,
        datos: bytes = b"",
        *,
        trozos: list | None = None,
        headers: dict | None = None,
        eof: bool = True,
        json_value: object = None,
        json_error: Exception | None = None,
    ) -> None:
        self.status = status
        self.datos = datos
        self.headers = headers or {}
        if json_error is not None:
            trozos = [json_error]
        cuerpo = datos if json_value is None else json.dumps(json_value).encode()
        self.content = _Cuerpo(cuerpo, trozos, eof)
        self._json_value = json_value
        self._json_error = json_error

    def get_encoding(self) -> str:
        return "utf-8"

    async def json(self):
        if self._json_error is not None:
            raise self._json_error
        if self._json_value is not None:
            return self._json_value
        return json.loads(self.datos)

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc) -> bool:
        return False


class _Sesion:
    def __init__(
        self,
        *,
        respuesta: _Respuesta | None = None,
        error: Exception | None = None,
        ws=None,
        ws_error: Exception | None = None,
    ) -> None:
        self._respuesta = respuesta or _Respuesta()
        self._error = error
        self._ws = ws
        self._ws_error = ws_error
        self.pedidos: list[tuple] = []

    def _responder(self, metodo: str, *args, **kwargs):
        self.pedidos.append((metodo, args, kwargs))
        if self._error is not None:
            raise self._error
        return self._respuesta

    def get(self, *args, **kwargs):
        return self._responder("get", *args, **kwargs)

    def post(self, *args, **kwargs):
        return self._responder("post", *args, **kwargs)

    async def ws_connect(self, *args, **kwargs):
        self.pedidos.append(("ws", args, kwargs))
        if self._ws_error is not None:
            raise self._ws_error
        return self._ws


class _Retraso:
    def __init__(self, segundos: float, mensaje) -> None:
        self.segundos = segundos
        self.mensaje = mensaje


class _Socket:
    def __init__(
        self,
        mensajes: list | None = None,
        *,
        closed: bool = False,
        send_error: Exception | None = None,
        close_error: Exception | None = None,
        al_recibir=None,
        error_al_agotar: Exception | None = None,
        ack_close: bool = False,
    ) -> None:
        self.mensajes = list(mensajes or [])
        self.closed = closed
        self.send_error = send_error
        self.close_error = close_error
        self.al_recibir = al_recibir
        self.error_al_agotar = error_al_agotar
        self.ack_close = ack_close
        self.enviados: list[dict] = []

    async def receive(self, timeout=None):
        if self.al_recibir is not None:
            self.al_recibir(self)
        if self.mensajes:
            item = self.mensajes.pop(0)
            if isinstance(item, _Retraso):
                await asyncio.sleep(item.segundos)
                return item.mensaje
            return item
        if self.error_al_agotar is not None:
            raise self.error_al_agotar
        raise TimeoutError

    async def send_json(self, payload):
        if self.send_error is not None:
            raise self.send_error
        self.enviados.append(payload)
        if self.ack_close and payload.get("type") == "session.close":
            self.mensajes.append(_mensaje({"type": "session.closed"}))

    async def close(self):
        if self.close_error is not None:
            raise self.close_error
        self.closed = True


def _mensaje(evento: dict):
    return aiohttp.WSMessage(aiohttp.WSMsgType.TEXT, json.dumps(evento), None)


async def test_read_body_corta_al_llegar_al_tope() -> None:
    respuesta = _Respuesta(datos=b"", trozos=[b"12345"])
    assert await read_body(respuesta, limit=5) == b"12345"
    assert respuesta.content.at_eof() is True


async def test_create_ignora_error_de_red() -> None:
    cliente = LiveClient(_Sesion(error=aiohttp.ClientError("sin red")), _config())
    assert await cliente.create("v=0") is None


async def test_create_rechaza_json_sin_sesion() -> None:
    respuesta = _Respuesta(201, b'{"transport": {"sdp": "a"}}')
    cliente = LiveClient(_Sesion(respuesta=respuesta), _config())
    assert await cliente.create("v=0") is None


async def test_create_rechaza_cuerpo_que_no_es_json() -> None:
    respuesta = _Respuesta(201, b"no es json")
    cliente = LiveClient(_Sesion(respuesta=respuesta), _config())
    assert await cliente.create("v=0") is None


async def test_create_rechaza_sesion_que_no_es_texto() -> None:
    respuesta = _Respuesta(201, b'{"session": {"id": 5}, "transport": {"sdp": "a"}}')
    cliente = LiveClient(_Sesion(respuesta=respuesta), _config())
    assert await cliente.create("v=0") is None


async def test_create_rechaza_sesion_vacia() -> None:
    respuesta = _Respuesta(201, b'{"session": {"id": ""}, "transport": {"sdp": "a"}}')
    cliente = LiveClient(_Sesion(respuesta=respuesta), _config())
    assert await cliente.create("v=0") is None


async def test_attach_rechaza_session_id_invalido() -> None:
    sesion = _Sesion()
    assert await LiveClient(sesion, _config()).attach("no/valido") is None
    assert sesion.pedidos == []


async def test_attach_devuelve_none_ante_error_de_red() -> None:
    sesion = _Sesion(ws_error=aiohttp.ClientError("sin red"))
    assert await LiveClient(sesion, _config(attach_backoff_ms=())).attach("ok") is None


async def test_attach_devuelve_none_tras_503_repetido() -> None:
    sesion = _Sesion(ws_error=aiohttp.WSServerHandshakeError(None, (), status=503))
    assert await LiveClient(sesion, _config(attach_backoff_ms=())).attach("ok") is None


async def test_connect_once_rechaza_session_id_invalido() -> None:
    assert await LiveClient(_Sesion(), _config()).connect_once("a/b") is None


async def test_connect_once_devuelve_none_ante_error_de_red() -> None:
    sesion = _Sesion(ws_error=aiohttp.ClientError("sin red"))
    assert await LiveClient(sesion, _config()).connect_once("ok") is None


async def test_sideband_ignora_eventos_que_no_son_pedido() -> None:
    socket = _Socket(
        [
            aiohttp.WSMessage(aiohttp.WSMsgType.TEXT, b"{no", None),
            _mensaje({"type": "session.started"}),
            _mensaje({"type": "session.delegation.created", "delegation": {}}),
            _mensaje({"type": "session.closed"}),
        ]
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(),
        device_name="tablet",
        control_entity="switch.jarvis",
    )
    assert resultado is True


async def test_sideband_cierra_cuando_se_pide_durante_la_espera() -> None:
    cierre = asyncio.Event()

    def pedir(_socket) -> None:
        cierre.set()

    socket = _Socket(
        [_mensaje({"type": "session.started"}), _mensaje({"type": "session.closed"})],
        al_recibir=pedir,
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(),
        device_name="tablet",
        control_entity="switch.jarvis",
        close_requested=cierre,
    )
    assert resultado is True
    assert socket.enviados[0]["type"] == "session.close"


async def test_poll_corta_sin_esperar_si_ya_se_pidio_cerrar() -> None:
    cierre = asyncio.Event()
    cierre.set()
    assert await live._poll(_Socket(), 0.1, cierre) is live._STOP


async def test_sideband_descarta_eventos_repetidos_del_settle() -> None:
    delegacion = _mensaje(
        {
            "type": "session.delegation.created",
            "delegation": {"id": "d1"},
            "offset_ms": 0,
            "event_id": "e0",
        }
    )
    repetido = {"type": "session.output_transcript.delta", "event_id": "x"}
    socket = _Socket(
        [
            delegacion,
            _mensaje({"type": "session.started", "event_id": "e0"}),
            _mensaje(repetido),
            _mensaje(repetido),
            _Retraso(0.2, _mensaje({"type": "session.closed"})),
        ]
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(settle_ms=100, max_wait_ms=20),
        device_name="tablet",
        control_entity="switch.jarvis",
    )
    assert resultado is True
    assert [item["type"] for item in socket.enviados] == ["session.thinking.append"]


async def test_sideband_cierra_si_el_settle_ya_vio_el_cierre() -> None:
    delegacion = _mensaje(
        {"type": "session.delegation.created", "delegation": {"id": "d1"}, "offset_ms": 0}
    )
    socket = _Socket(
        [
            delegacion,
            _mensaje({"type": "session.started"}),
            _mensaje({"type": "session.closed"}),
        ]
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(settle_ms=100, max_wait_ms=100),
        device_name="tablet",
        control_entity="switch.jarvis",
    )
    assert resultado is True
    assert [item["type"] for item in socket.enviados] == ["session.thinking.append"]


async def test_sideband_cierra_si_el_plazo_vence_tras_el_settle(monkeypatch) -> None:
    delegacion = _mensaje(
        {"type": "session.delegation.created", "delegation": {"id": "d1"}, "offset_ms": 0}
    )
    loop = asyncio.get_running_loop()
    reloj = [loop.time()]
    monkeypatch.setattr(loop, "time", lambda: reloj[0])

    def vencer_en_el_settle(socket: _Socket) -> None:
        if socket.enviados:
            reloj[0] += 1.0

    socket = _Socket([delegacion], ack_close=True, al_recibir=vencer_en_el_settle)
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(max_seconds=0.02, settle_ms=100, max_wait_ms=50),
        device_name="tablet",
        control_entity="switch.jarvis",
    )
    assert resultado is True
    assert socket.enviados[0]["type"] == "session.thinking.append"
    assert socket.enviados[-1]["type"] == "session.close"


async def test_sideband_reanuda_tras_settle_muerto() -> None:
    delegacion = _mensaje(
        {"type": "session.delegation.created", "delegation": {"id": "d1"}, "offset_ms": 0}
    )
    viejo = _Socket([delegacion], error_al_agotar=RuntimeError("cortado"))
    nuevo = _Socket([_mensaje({"type": "session.closed"})])

    async def reconnect():
        return nuevo

    resultado = await run_sideband(
        viejo,
        ha=object(),
        config=_config(settle_ms=100, max_wait_ms=20),
        device_name="tablet",
        control_entity="switch.jarvis",
        reconnect=reconnect,
    )
    assert resultado is True
    assert viejo.closed is True
    assert [item["type"] for item in nuevo.enviados] == ["session.commentary.append"]


async def test_sideband_cierra_tras_settle_muerto_con_replay_vencido(monkeypatch) -> None:
    monkeypatch.setattr(live, "_REPLAY_GAP_S", -1.0)
    delegacion = _mensaje(
        {"type": "session.delegation.created", "delegation": {"id": "d1"}, "offset_ms": 0}
    )
    viejo = _Socket([delegacion], error_al_agotar=RuntimeError("cortado"))
    nuevo = _Socket([_mensaje({"type": "session.closed"})])

    async def reconnect():
        return nuevo

    resultado = await run_sideband(
        viejo,
        ha=object(),
        config=_config(settle_ms=100, max_wait_ms=20),
        device_name="tablet",
        control_entity="switch.jarvis",
        reconnect=reconnect,
    )
    assert resultado is True
    assert nuevo.enviados[0]["type"] == "session.close"


async def test_settle_corta_si_ya_se_pidio_cerrar() -> None:
    cierre = asyncio.Event()
    cierre.set()
    assert await live._settle(_Socket(), [], set(), [], _config(), cierre) == []


async def test_settle_ignora_mensajes_que_no_son_evento() -> None:
    socket = _Socket([aiohttp.WSMessage(aiohttp.WSMsgType.TEXT, b"[]", None)])
    assert await live._settle(socket, [], set(), [], _config(settle_ms=5, max_wait_ms=5), None) == []


async def test_settle_devuelve_dead_ante_error_del_socket() -> None:
    socket = _Socket(error_al_agotar=RuntimeError("cortado"))
    assert await live._settle(socket, [], set(), [], _config(settle_ms=50, max_wait_ms=5), None) is live._DEAD


async def test_recover_sin_reconnect_devuelve_dead() -> None:
    assert await live._recover([_Socket()], None, _config()) == "dead"


def test_attach_url_rechaza_caracteres_peligrosos() -> None:
    assert attach_url("https://x", "abc_1-2") == "wss://x/v1/live/sessions/abc_1-2/attach"


def test_bound_deltas_recorta_al_maximo() -> None:
    items = [{"n": i} for i in range(live._MAX_DELTAS + 5)]
    assert bound_deltas(items) == items[-live._MAX_DELTAS:]


async def test_request_close_sin_socket_abierto() -> None:
    assert await request_session_close(_Socket(closed=True)) is False


async def test_request_close_devuelve_false_si_no_se_puede_enviar() -> None:
    assert await request_session_close(_Socket(send_error=RuntimeError("x"))) is False


async def test_request_close_devuelve_false_si_no_llega_confirmacion() -> None:
    assert await request_session_close(_Socket(), wait_s=0.01) is False


async def test_request_close_devuelve_false_ante_error_de_lectura() -> None:
    assert await request_session_close(_Socket(error_al_agotar=RuntimeError("x")), wait_s=0.5) is False


async def test_request_close_devuelve_false_si_el_socket_muere() -> None:
    socket = _Socket([aiohttp.WSMessage(aiohttp.WSMsgType.CLOSE, None, None)])
    assert await request_session_close(socket) is False


async def test_close_quietly_ignora_error_al_cerrar() -> None:
    socket = _Socket(close_error=RuntimeError("x"))
    await live._close_quietly(socket)
    assert socket.closed is False


async def test_token_revoked_sin_token_no_revoca() -> None:
    assert live._token_revoked(_config(), None) is False


def test_poll_timeout_usa_el_minimo_agotado() -> None:
    loop = asyncio.new_event_loop()
    try:
        assert live._poll_timeout(_config(max_seconds=4), loop.time() - 10, loop) == 0.05
    finally:
        loop.close()


def test_remember_descarta_al_pasar_el_tope() -> None:
    seen: set[str] = set()
    order: list[str] = []
    for i in range(live._MAX_SEEN + 1):
        assert live._remember(seen, order, {"event_id": f"e{i}"}) is True
    assert len(seen) == live._MAX_SEEN
    assert "e0" not in seen


def test_remember_acepta_eventos_sin_id_texto() -> None:
    seen: set[str] = set()
    order: list[str] = []
    assert live._remember(seen, order, {"event_id": 7}) is True
    assert seen == set()


def test_event_from_ignora_binario_y_json_invalido() -> None:
    assert live._event_from(aiohttp.WSMessage(aiohttp.WSMsgType.BINARY, b"{}", None)) is None
    assert live._event_from(aiohttp.WSMessage(aiohttp.WSMsgType.TEXT, b"{no", None)) is None
    assert live._event_from(aiohttp.WSMessage(aiohttp.WSMsgType.TEXT, b"[]", None)) is None


def test_millis_rechaza_bool_y_texto() -> None:
    assert live._millis(True, 9) == 9
    assert live._millis("5", 9) == 9
    assert live._millis(5, 9) == 5


async def test_turn_ignora_deltas_sin_texto() -> None:
    assert live._turn([{"delta": 3, "start_ms": 0, "end_ms": 10}], 10, 0) == ""


async def test_handle_avisa_si_no_entiende_el_pedido() -> None:
    socket = _Socket()
    await live._handle(socket, object(), "hola qué tal", "d1", "switch.jarvis", _config())
    assert socket.enviados[0]["content"] == "No entendí un pedido de luz."


async def test_race_handle_propaga_la_cancelacion() -> None:
    bloqueo = asyncio.Event()

    class _SocketBloqueado(_Socket):
        async def send_json(self, payload):
            await bloqueo.wait()

    loop = asyncio.get_running_loop()
    tarea = asyncio.create_task(
        live._race_handle(
            [_SocketBloqueado()],
            object(),
            "",
            "d1",
            "switch.jarvis",
            _config(),
            None,
            loop.time(),
            None,
        )
    )
    await asyncio.sleep(0)
    tarea.cancel()
    with pytest.raises(asyncio.CancelledError):
        await tarea


async def test_post_rechaza_cuerpo_json_que_no_es_objeto() -> None:
    cliente = GeminiLiveClient(_Sesion(respuesta=_Respuesta(200, b"[]")), _config_gemini())
    resultado = await cliente.create()
    assert resultado.data is None
    assert resultado.status == 200


async def test_open_devuelve_handshake_sin_sesion_si_falla_la_creacion() -> None:
    cliente = GeminiLiveClient(_Sesion(respuesta=_Respuesta(500, b'{"error": {"code": 500}}')), _config_gemini())
    handshake = await cliente.open("v=0")
    assert handshake.session_id is None
    assert handshake.status == 500


def test_error_details_ignora_cuerpos_que_no_son_objeto() -> None:
    assert _error_details(b"[1, 2]") == (None, None)
    assert _error_details(b'{"error": {"code": 500, "status": "INTERNAL"}}') == ("500", "INTERNAL")


def test_safe_header_descarta_valores_vacios() -> None:
    assert _safe_header(None) is None
    assert _safe_header("  \t ") is None
    assert _safe_header("Servidor\x00Real") == "Servidor Real"


def test_interaction_body_incluye_recordatorios() -> None:
    body = interaction_body(_config_gemini(recordatorios_enabled=True, encargos_enabled=False))
    nombres = [tool.get("name") for tool in body["tools"]]
    assert "crear_recordatorio" in nombres
    assert "recordatorio" in body["system_instruction"]


def test_interaction_body_sin_recordatorios_no_los_ofrece() -> None:
    body = interaction_body(_config_gemini(recordatorios_enabled=False))
    nombres = [tool.get("name") for tool in body["tools"]]
    assert "crear_recordatorio" not in nombres


async def test_preparer_start_no_duplica_la_tarea() -> None:
    preparador = InteractionPreparer(lambda: None)
    preparador.start()
    tarea = preparador._task
    preparador.start()
    assert preparador._task is tarea
    await preparador.stop()


async def test_preparer_descarta_sesion_con_id_invalido() -> None:
    class _Cliente:
        async def create(self):
            return _PostResult({"id": ".."}, 200, None)

    preparador = InteractionPreparer(lambda: _Cliente(), clock=lambda: 0.0)
    assert await preparador._prepare() is False
    assert preparador.prepared_id is None


def _ha(sesion, **cambios) -> HomeAssistant:
    base = dict(
        session=sesion,
        base_url="http://ha",
        token="token",
        control_entity="switch.jarvis",
        timeout_s=5.0,
        allowed={"light.sala", "switch.ventilador"},
        services={("light", "turn_on")},
        scripts={"script_fiesta"},
    )
    base.update(cambios)
    return HomeAssistant(**base)


def test_connect_timeout_sin_total_usa_tres() -> None:
    assert _connect_timeout(None) == 3.0


async def test_read_rechaza_cuerpo_que_no_es_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[])))
    assert await ha.read("light.sala") is None


async def test_read_rechaza_estado_que_no_es_texto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value={"state": 5})))
    assert await ha.read("light.sala") is None


async def test_memoria_rechaza_cuerpo_que_no_es_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[])))
    assert await ha.memoria() is None


async def test_memoria_rechaza_attributes_que_no_es_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value={"attributes": []})))
    assert await ha.memoria() is None


async def test_memoria_rechaza_notas_que_no_son_lista() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value={"attributes": {"notas": "x"}})))
    assert await ha.memoria() is None


async def test_memoria_script_rechaza_texto_vacio() -> None:
    ha = _ha(_Sesion())
    assert await ha.memoria_script("asistente_recordar", "   ") is False


async def test_memoria_script_sin_red_marca_no_enviado() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.memoria_script("asistente_recordar", "nota", envio=envio) is False
    assert envio.sent is False


async def test_memoria_script_sin_red_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.memoria_script("asistente_recordar", "nota") is False


async def test_memoria_script_sin_respuesta_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.memoria_script("asistente_recordar", "nota") is False


async def test_memoria_script_sin_respuesta_marca_dudas() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.memoria_script("asistente_recordar", "nota", envio=envio) is False
    assert envio.sin_respuesta is True


async def test_aviso_recordatorio_rechaza_mensaje_vacio() -> None:
    ha = _ha(_Sesion())
    assert await ha.aviso_recordatorio(" ") is False


async def test_aviso_recordatorio_sin_red_marca_no_enviado() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.aviso_recordatorio("aviso", envio=envio) is False
    assert envio.sent is False


async def test_aviso_recordatorio_sin_red_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.aviso_recordatorio("aviso") is False


async def test_aviso_recordatorio_sin_respuesta_marca_dudas() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.aviso_recordatorio("aviso", envio=envio) is False
    assert envio.sin_respuesta is True


async def test_aviso_recordatorio_sin_respuesta_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.aviso_recordatorio("aviso") is False


async def test_aviso_recordatorio_rechaza_confirmacion_ajena_sin_marca() -> None:
    respuesta = _Respuesta(200, json_value={"service_response": {"entregado": False}})
    ha = _ha(_Sesion(respuesta=respuesta))
    assert await ha.aviso_recordatorio("aviso") is False


async def test_aviso_recordatorio_rechaza_payload_no_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[1])))
    assert await ha.aviso_recordatorio("aviso") is False


async def test_aviso_recordatorio_rechaza_payload_no_objeto_con_marca() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[1])))
    assert await ha.aviso_recordatorio("aviso", envio=envio) is False
    assert envio.sin_respuesta is True


async def test_aviso_recordatorio_rechaza_confirmacion_ajena() -> None:
    envio = _MarcaEnvio()
    respuesta = _Respuesta(200, json_value={"service_response": {"entregado": False}})
    ha = _ha(_Sesion(respuesta=respuesta))
    assert await ha.aviso_recordatorio("aviso", envio=envio) is False
    assert envio.sin_respuesta is True


async def test_service_sin_red_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.service("light", "turn_on", {"entity_id": "light.sala"}) is False


async def test_service_sin_red_con_marca() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.service("light", "turn_on", {"entity_id": "light.sala"}, envio=envio) is False
    assert envio.sent is False


async def test_service_sin_respuesta_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.service("light", "turn_on", {"entity_id": "light.sala"}) is False


async def test_service_sin_respuesta_con_marca() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.service("light", "turn_on", {"entity_id": "light.sala"}, envio=envio) is False
    assert envio.sin_respuesta is True


async def test_script_sin_red_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientConnectorError(None, OSError("x"))))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}) is None


async def test_script_sin_respuesta_sin_marca() -> None:
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}) is None


async def test_script_sin_respuesta_con_marca() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(error=aiohttp.ClientError("cortado")))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}, envio=envio) is None
    assert envio.sin_respuesta is True


async def test_script_rechaza_payload_no_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[1])))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}) is None


async def test_script_rechaza_payload_no_objeto_con_marca() -> None:
    envio = _MarcaEnvio()
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value=[1])))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}, envio=envio) is None
    assert envio.sin_respuesta is True


async def test_script_rechaza_respuesta_sin_objeto() -> None:
    ha = _ha(_Sesion(respuesta=_Respuesta(200, json_value={"service_response": []})))
    assert await ha.script("script_fiesta", {"entidad": "light.sala"}) is None


def test_call_timeout_con_total_cero_usa_minimo() -> None:
    ha = _ha(_Sesion())
    assert ha._call_timeout(0).total == 0.001


async def test_attach_devuelve_none_si_connect_once_lanza_error_de_red(monkeypatch) -> None:
    cliente = LiveClient(_Sesion(), _config(attach_backoff_ms=(0,)))

    async def _rompe(_session_id):
        raise aiohttp.ClientError("sin red")

    monkeypatch.setattr(cliente, "connect_once", _rompe)
    assert await cliente.attach("ok") is None


async def test_sideband_descarta_el_segundo_evento_encolado_repetido(monkeypatch) -> None:
    delegacion = _mensaje(
        {"type": "session.delegation.created", "delegation": {"id": "d1"}, "offset_ms": 0}
    )
    repetido = _mensaje({"type": "session.started", "event_id": "q1"})
    loop = asyncio.get_running_loop()
    reloj = [loop.time()]
    monkeypatch.setattr(loop, "time", lambda: reloj[0])

    def pasar_el_tiempo_sin_mensajes(socket: _Socket) -> None:
        if not socket.mensajes:
            contestado = any(m["type"] == "session.commentary.append" for m in socket.enviados)
            reloj[0] += 1.0 if contestado else 0.06

    socket = _Socket(
        [delegacion, repetido, repetido], ack_close=True, al_recibir=pasar_el_tiempo_sin_mensajes
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(max_seconds=0.15, settle_ms=50, max_wait_ms=50),
        device_name="tablet",
        control_entity="switch.jarvis",
    )
    assert resultado is True
    assert [item["type"] for item in socket.enviados] == [
        "session.thinking.append",
        "session.commentary.append",
        "session.close",
    ]


async def test_sideband_cierra_si_se_pide_cerrar_al_avisar_pensando() -> None:
    cierre = asyncio.Event()

    class _SocketQuePideCierre(_Socket):
        async def send_json(self, payload):
            await super().send_json(payload)
            if payload.get("type") == "session.thinking.append":
                cierre.set()

    socket = _SocketQuePideCierre(
        [_mensaje({"type": "session.delegation.created", "delegation": {"id": "d1"}})],
        ack_close=True,
    )
    resultado = await run_sideband(
        socket,
        ha=object(),
        config=_config(settle_ms=0),
        device_name="tablet",
        control_entity="switch.jarvis",
        close_requested=cierre,
    )
    assert resultado is True
    assert [item["type"] for item in socket.enviados] == [
        "session.thinking.append",
        "session.close",
    ]


async def test_post_devuelve_el_status_si_el_cuerpo_200_no_es_json() -> None:
    cliente = GeminiLiveClient(_Sesion(respuesta=_Respuesta(200, b"{no")), _config_gemini())
    resultado = await cliente.create()
    assert resultado.data is None
    assert resultado.status == 200


async def test_preparer_stop_traga_el_error_de_la_tarea() -> None:
    async def _falla() -> None:
        raise RuntimeError("boom")

    preparador = InteractionPreparer(lambda: None)
    preparador._task = asyncio.create_task(_falla())
    await asyncio.sleep(0)
    await preparador.stop()
    assert preparador._task is None


async def test_preparer_prepara_aunque_falle_el_refresco_de_memoria() -> None:
    class _Cliente:
        async def create(self):
            return _PostResult({"id": "v1_ok"}, 200, None)

    async def _refresco_roto() -> None:
        raise ValueError("sin memoria")

    preparador = InteractionPreparer(
        lambda: _Cliente(), clock=lambda: 0.0, notes_refresh=_refresco_roto
    )
    assert await preparador._prepare() is True
    assert preparador.prepared_id == "v1_ok"


async def test_preparer_devuelve_false_si_crear_lanza() -> None:
    class _Cliente:
        async def create(self):
            raise RuntimeError("sin red")

    preparador = InteractionPreparer(lambda: _Cliente(), clock=lambda: 0.0)
    assert await preparador._prepare() is False
    assert preparador.prepared_id is None


async def test_attach_reintenta_tras_503_y_devuelve_el_socket() -> None:
    socket = _Socket()

    class _SesionQueSeRecupera(_Sesion):
        def __init__(self) -> None:
            super().__init__(ws=socket)
            self.intentos = 0

        async def ws_connect(self, *args, **kwargs):
            self.intentos += 1
            if self.intentos == 1:
                raise aiohttp.WSServerHandshakeError(None, (), status=503)
            return socket

    sesion = _SesionQueSeRecupera()
    assert await LiveClient(sesion, _config(attach_backoff_ms=(0,))).attach("ok") is socket
    assert sesion.intentos == 2


async def test_la_espera_de_una_herramienta_lee_el_token_espaciado_y_corta_al_revocar(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    revocado_en = 3.02
    ahora = 0.0
    lecturas: list[float] = []

    def inscrito(_data_dir, _digest) -> bool:
        lecturas.append(ahora)
        return ahora < revocado_en

    async def avanzar(segundos: float) -> None:
        nonlocal ahora
        ahora += segundos
        assert ahora < 10.0, "la revocación no cortó la espera"

    reloj = SimpleNamespace(time=lambda: ahora)
    monkeypatch.setattr(live, "token_enrolled", inscrito)
    monkeypatch.setattr(live, "asyncio", SimpleNamespace(get_running_loop=lambda: reloj, sleep=avanzar))
    try:
        await live._until_stop(_config(), None, 0.0, "a" * 64)
    finally:
        monkeypatch.undo()

    intervalo = live._TOKEN_CHECK_S
    assert revocado_en <= ahora <= revocado_en + intervalo + 0.05 + 1e-6
    assert all(intervalo - 1e-6 <= b - a <= intervalo + 0.05 + 1e-6 for a, b in zip(lecturas, lecturas[1:]))
