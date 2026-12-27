"""Tabla método × respuesta del cliente de Home Assistant."""

from __future__ import annotations

import asyncio
import json

import aiohttp
import pytest
from aiohttp import web

from nucleo.ha import MAX_RESPUESTA, HomeAssistant, _MarcaEnvio

from cuerpo_ha import CuerpoEnPartes

GRANDE = "x" * 2_000_000


def _cortada() -> Exception:
    return aiohttp.ClientPayloadError("cortada")


class _Respuesta(CuerpoEnPartes):
    def __init__(self, status: int, cuerpo: str | BaseException) -> None:
        self.status = status
        self.cuerpo = cuerpo

    async def json(self):
        if isinstance(self.cuerpo, BaseException):
            raise self.cuerpo
        return json.loads(self.cuerpo)

    async def __aenter__(self):
        return self

    async def __aexit__(self, *exc) -> bool:
        return False


class _Sesion:
    def __init__(self, resultado: _Respuesta | BaseException, envio: _MarcaEnvio) -> None:
        self.resultado = resultado
        self.envio = envio
        self.pedidos: list[tuple[str, str, dict]] = []
        self.marca_al_enviar: tuple[bool, bool] | None = None

    def _pedir(self, metodo: str, url: str, kwargs: dict):
        self.pedidos.append((metodo, url, kwargs))
        self.marca_al_enviar = (self.envio.sent, self.envio.sin_respuesta)
        if isinstance(self.resultado, BaseException):
            raise self.resultado
        return self.resultado

    def get(self, url: str, **kwargs):
        return self._pedir("GET", url, kwargs)

    def post(self, url: str, **kwargs):
        return self._pedir("POST", url, kwargs)


def _cliente(sesion: _Sesion) -> HomeAssistant:
    return HomeAssistant(
        sesion,
        "http://ha.invalid/",
        "token",
        "input_boolean.control",
        5.0,
        {"light.sala", "climate.sala"},
        services={("climate", "set_temperature")},
        scripts={"aire"},
    )


LLAMADAS = {
    "get_state": lambda c, e, t: c.get_state("light.sala", timeout_s=t),
    "read": lambda c, e, t: c.read("light.sala", timeout_s=t),
    "memoria": lambda c, e, t: c.memoria(timeout_s=t),
    "memoria_script": lambda c, e, t: c.memoria_script(
        "asistente_recordar", "nota", timeout_s=t, envio=e
    ),
    "aviso": lambda c, e, t: c.aviso_recordatorio("aviso", timeout_s=t, envio=e),
    "turn": lambda c, e, t: c.turn("light.sala", True, timeout_s=t),
    "service": lambda c, e, t: c.service(
        "climate", "set_temperature", {"entity_id": "climate.sala"}, timeout_s=t, envio=e
    ),
    "script": lambda c, e, t: c.script("aire", {"entidad": "climate.sala"}, timeout_s=t, envio=e),
}

LECTURAS = ("get_state", "read", "memoria")
CON_MARCA = ("memoria_script", "aviso", "service", "script")
CON_RESPUESTA = ("aviso", "script")

# Lo que devuelve cada método cuando falla.
FALLO = {
    "get_state": None,
    "read": None,
    "memoria": None,
    "memoria_script": False,
    "aviso": False,
    "turn": False,
    "service": False,
    "script": None,
}

OK = json.dumps(
    {
        "state": "on",
        "attributes": {"notas": ["una", 2]},
        "service_response": {"entregado": True},
    }
)
EXITO = {
    "get_state": "on",
    "read": {"state": "on", "attributes": {"notas": ["una", 2]}},
    "memoria": ["una"],
    "memoria_script": True,
    "aviso": True,
    "turn": True,
    "service": True,
    "script": {"entregado": True},
}

# Un 404 al leer el estado: la entidad no existe, así que no responde.
NO_EXISTE = {"get_state": "unavailable", "read": {"state": "unavailable", "attributes": {}}}

# Un 200 cuyo cuerpo no se entiende solo lo notan los métodos que lo leen.
SIN_CUERPO = {"memoria_script": True, "turn": True, "service": True}

# caso: (resultado del envío, marca final de quien la lleva)
NO_LLEGO = (False, False)
SIN_RESPUESTA = (True, True)
SALIO = (True, False)


def _casos_de_fallo():
    return {
        "401": lambda: _Respuesta(401, OK),
        "404": lambda: _Respuesta(404, OK),
        "500": lambda: _Respuesta(500, OK),
        "302": lambda: _Respuesta(302, OK),
        "201": lambda: _Respuesta(201, OK),
    }


def _casos_de_envio():
    return {
        "sin_conexion": (lambda: aiohttp.ClientConnectorError(None, OSError(1, "no")), NO_LLEGO),
        "plazo_de_conexion": (lambda: aiohttp.ConnectionTimeoutError(), NO_LLEGO),
        "plazo_total": (lambda: TimeoutError(), SIN_RESPUESTA),
        "desconectado": (lambda: aiohttp.ServerDisconnectedError(), SIN_RESPUESTA),
    }


def _casos_de_cuerpo():
    return {
        "json_invalido": lambda: "{no",
        "cortada": _cortada,
        "plazo_leyendo": TimeoutError,
        "lista": lambda: "[1]",
        "nulo": lambda: "null",
        "sin_campos": lambda: "{}",
    }


async def _correr(metodo: str, resultado, timeout_s: float | None = None):
    envio = _MarcaEnvio()
    sesion = _Sesion(resultado, envio)
    valor = await LLAMADAS[metodo](_cliente(sesion), envio, timeout_s)
    return valor, envio, sesion


def _marca(metodo: str, envio: _MarcaEnvio, esperada: tuple[bool, bool]) -> None:
    if metodo not in CON_MARCA:
        esperada = (False, False)
    assert (envio.sent, envio.sin_respuesta) == esperada


@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_exito(metodo: str) -> None:
    valor, envio, sesion = await _correr(metodo, _Respuesta(200, OK))
    assert valor == EXITO[metodo]
    _marca(metodo, envio, SALIO)
    assert sesion.marca_al_enviar == (metodo in CON_MARCA, False)


@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_respuesta_grande_se_acepta(metodo: str) -> None:
    cuerpo = json.dumps(
        {
            "state": "on",
            "attributes": {"notas": [GRANDE]},
            "service_response": {"entregado": True, "relleno": GRANDE},
        }
    )
    valor, envio, _ = await _correr(metodo, _Respuesta(200, cuerpo))
    esperado = {
        **EXITO,
        "read": {"state": "on", "attributes": {"notas": [GRANDE]}},
        "memoria": [GRANDE],
        "script": {"entregado": True, "relleno": GRANDE},
    }
    assert valor == esperado[metodo]
    _marca(metodo, envio, SALIO)


@pytest.mark.parametrize("caso", _casos_de_fallo())
@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_estado_distinto_de_200(metodo: str, caso: str) -> None:
    valor, envio, _ = await _correr(metodo, _casos_de_fallo()[caso]())
    if caso == "404" and metodo in NO_EXISTE:
        assert valor == NO_EXISTE[metodo]
    else:
        assert valor is FALLO[metodo]
    _marca(metodo, envio, SALIO)


@pytest.mark.parametrize("caso", _casos_de_envio())
@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_fallo_al_enviar(metodo: str, caso: str) -> None:
    error, marca = _casos_de_envio()[caso]
    valor, envio, sesion = await _correr(metodo, error())
    assert len(sesion.pedidos) == 1
    assert valor is FALLO[metodo]
    _marca(metodo, envio, marca)


@pytest.mark.parametrize("caso", _casos_de_cuerpo())
@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_cuerpo_de_un_200(metodo: str, caso: str) -> None:
    valor, envio, _ = await _correr(metodo, _Respuesta(200, _casos_de_cuerpo()[caso]()))
    assert valor is SIN_CUERPO.get(metodo, FALLO[metodo])
    _marca(metodo, envio, SIN_RESPUESTA if metodo in CON_RESPUESTA else SALIO)


@pytest.mark.parametrize("respuesta", [[1], "sí", None])
@pytest.mark.parametrize("metodo", CON_RESPUESTA)
async def test_service_response_que_no_es_objeto(metodo: str, respuesta: object) -> None:
    cuerpo = json.dumps({"service_response": respuesta})
    valor, envio, _ = await _correr(metodo, _Respuesta(200, cuerpo))
    assert valor is FALLO[metodo]
    _marca(metodo, envio, SIN_RESPUESTA)


@pytest.mark.parametrize("respuesta", [{}, {"entregado": False}, {"entregado": "true"}])
async def test_aviso_sin_confirmacion(respuesta: dict) -> None:
    cuerpo = json.dumps({"service_response": respuesta})
    valor, envio, _ = await _correr("aviso", _Respuesta(200, cuerpo))
    assert valor is False
    _marca("aviso", envio, SIN_RESPUESTA)
    valor, envio, _ = await _correr("script", _Respuesta(200, cuerpo))
    assert valor == respuesta
    _marca("script", envio, SALIO)


@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_value_error_al_enviar(metodo: str) -> None:
    """Las órdenes sin cuerpo de respuesta no lo traducen: sale hacia quien llama."""
    envio = _MarcaEnvio()
    sesion = _Sesion(ValueError("cabecera"), envio)
    llamada = LLAMADAS[metodo](_cliente(sesion), envio, None)
    if metodo in SIN_CUERPO:
        with pytest.raises(ValueError):
            await llamada
        _marca(metodo, envio, SALIO)
    else:
        assert await llamada is FALLO[metodo]
        _marca(metodo, envio, SIN_RESPUESTA)


@pytest.mark.parametrize("donde", ["enviando", "leyendo"])
@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_cancelacion_se_propaga(metodo: str, donde: str) -> None:
    if donde == "leyendo" and metodo in SIN_CUERPO:
        resultado: object = asyncio.CancelledError()
    elif donde == "leyendo":
        resultado = _Respuesta(200, asyncio.CancelledError())
    else:
        resultado = asyncio.CancelledError()
    envio = _MarcaEnvio()
    with pytest.raises(asyncio.CancelledError):
        await LLAMADAS[metodo](_cliente(_Sesion(resultado, envio)), envio, None)
    _marca(metodo, envio, SALIO)


RUTAS = {
    "get_state": ("GET", "states/light.sala", {}),
    "read": ("GET", "states/light.sala", {}),
    "memoria": ("GET", "states/sensor.asistente_memoria", {}),
    "memoria_script": ("POST", "services/script/asistente_recordar", {"json": {"texto": "nota"}}),
    "aviso": (
        "POST",
        "services/script/asistente_recordatorio_aviso",
        {"json": {"mensaje": "aviso"}, "params": {"return_response": ""}},
    ),
    "turn": ("POST", "services/light/turn_on", {"json": {"entity_id": "light.sala"}}),
    "service": (
        "POST",
        "services/climate/set_temperature",
        {"json": {"entity_id": "climate.sala"}},
    ),
    "script": (
        "POST",
        "services/script/aire",
        {"json": {"entidad": "climate.sala"}, "params": {"return_response": ""}},
    ),
}


@pytest.mark.parametrize("pedido", [None, 2.0, 60.0, 0.0])
@pytest.mark.parametrize("metodo", LLAMADAS)
async def test_pedido_y_plazo(metodo: str, pedido: float | None) -> None:
    _, _, sesion = await _correr(metodo, _Respuesta(200, OK), pedido)
    verbo, ruta, extra = RUTAS[metodo]
    ((hecho, url, kwargs),) = sesion.pedidos
    assert (hecho, url) == (verbo, f"http://ha.invalid/api/{ruta}")
    plazo = kwargs.pop("timeout")
    assert kwargs == {
        "headers": {"Authorization": "Bearer token"},
        "allow_redirects": False,
        **extra,
    }
    total = {None: 5.0, 2.0: 2.0, 60.0: 60.0 if metodo in CON_RESPUESTA else 5.0, 0.0: 0.001}
    conexion = {None: 3.0, 2.0: 1.6, 60.0: 3.0, 0.0: 0.0008}
    assert plazo.total == total[pedido]
    assert plazo.connect == pytest.approx(conexion[pedido])


@pytest.mark.parametrize("llamada", ["get", "post"])
async def test_una_respuesta_demasiado_grande_es_como_una_ilegible(llamada: str) -> None:
    gigante = json.dumps({"state": "on", "service_response": {}, "relleno": "x" * MAX_RESPUESTA})

    async def responder(_request: web.Request) -> web.Response:
        return web.Response(body=gigante.encode(), content_type="application/json")

    app = web.Application()
    app.router.add_route("*", "/{ruta:.*}", responder)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 0).start()
    envio = _MarcaEnvio()
    try:
        async with aiohttp.ClientSession() as sesion:
            cliente = HomeAssistant(
                sesion,
                f"http://127.0.0.1:{runner.addresses[0][1]}",
                "token",
                "input_boolean.control",
                30.0,
                {"light.sala"},
                scripts={"aire"},
            )
            if llamada == "get":
                assert await cliente.read("light.sala") is None
            else:
                assert await cliente.script("aire", {"entidad": "light.sala"}, envio=envio) is None
                assert (envio.sent, envio.sin_respuesta) == (True, True)
    finally:
        await runner.cleanup()


@pytest.mark.parametrize(
    ("charset", "codec"),
    [(None, "utf-8"), ("latin-1", "latin-1"), ("no-existe", "utf-8")],
)
async def test_json_con_sufijo_se_lee_con_su_charset_o_utf8(charset: str | None, codec: str) -> None:
    cuerpo = json.dumps({"state": "señal"}, ensure_ascii=False).encode(codec)
    tipo = "application/vnd.ejemplo+json" + (f"; charset={charset}" if charset else "")

    async def responder(_request: web.Request) -> web.Response:
        return web.Response(body=cuerpo, headers={"Content-Type": tipo})

    app = web.Application()
    app.router.add_get("/{ruta:.*}", responder)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 0).start()
    try:
        async with aiohttp.ClientSession() as sesion:
            cliente = HomeAssistant(
                sesion,
                f"http://127.0.0.1:{runner.addresses[0][1]}",
                "token",
                "input_boolean.control",
                30.0,
                {"light.sala"},
            )
            assert await cliente.get_state("light.sala") == "señal"
    finally:
        await runner.cleanup()


async def test_un_200_que_no_se_declara_json_no_se_lee() -> None:
    async def responder(_request: web.Request) -> web.Response:
        return web.Response(body=b'{"state": "on"}', content_type="text/plain")

    app = web.Application()
    app.router.add_get("/{ruta:.*}", responder)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 0).start()
    try:
        async with aiohttp.ClientSession() as sesion:
            cliente = HomeAssistant(
                sesion,
                f"http://127.0.0.1:{runner.addresses[0][1]}",
                "token",
                "input_boolean.control",
                30.0,
                {"light.sala"},
            )
            assert await cliente.get_state("light.sala") is None
    finally:
        await runner.cleanup()


@pytest.mark.parametrize("charset", ["hex", "rot13"])
@pytest.mark.parametrize("llamada", ["get", "post"])
async def test_un_charset_que_no_es_de_texto_es_como_una_respuesta_ilegible(llamada: str, charset: str) -> None:
    async def responder(_request: web.Request) -> web.Response:
        return web.Response(body=b"7b7d", headers={"Content-Type": f"application/json; charset={charset}"})

    app = web.Application()
    app.router.add_route("*", "/{ruta:.*}", responder)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 0).start()
    envio = _MarcaEnvio()
    try:
        async with aiohttp.ClientSession() as sesion:
            cliente = HomeAssistant(
                sesion,
                f"http://127.0.0.1:{runner.addresses[0][1]}",
                "token",
                "input_boolean.control",
                30.0,
                {"light.sala"},
                scripts={"aire"},
            )
            if llamada == "get":
                assert await cliente.read("light.sala") is None
            else:
                assert await cliente.script("aire", {"entidad": "light.sala"}, envio=envio) is None
                assert (envio.sent, envio.sin_respuesta) == (True, True)
    finally:
        await runner.cleanup()
