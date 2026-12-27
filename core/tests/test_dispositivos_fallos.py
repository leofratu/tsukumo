"""Fallos por tipo de aparato: frase, `ok` y cuántas llamadas recibe Home Assistant."""

from __future__ import annotations

import asyncio
import dataclasses

import aiohttp
from aiohttp import web
import pytest

from nucleo.dispositivos import CONTROL_ENTITY as CONTROL
from nucleo.dispositivos import DEDUP_S, Casa, Dispositivo, SessionState, ejecutar, presupuesto
from nucleo.ha import HomeAssistant
from nucleo.luz import aplicar_luz
from nucleo.tipos import TIPOS
from nucleo.tipos.contrato import Accion

UNCONFIRMED = "Lo mandé, pero no pude confirmarlo."


def state(value: str, **attributes) -> dict:
    return {"state": value, "attributes": attributes}


class Link:
    """Home Assistant falso a nivel de cliente, con el detalle de qué pasó con el envío.

    `modo` dice qué contesta HA o si ni siquiera hubo respuesta:
    `ok`, `error`, `sin_respuesta` o `no_enviado`. `mutar` decide si un `ok`
    además cambia el estado leído.
    """

    def __init__(self, modo: str = "ok", *, mutar: bool = True) -> None:
        self.modo = modo
        self.mutar = mutar
        self.data: dict[str, dict] = {CONTROL: state("on")}
        self.calls: list[tuple] = []

    async def read(self, entity: str, timeout_s: float | None = None) -> dict | None:
        self.calls.append(("read", entity))
        return self.data.get(entity)

    async def service(self, domain: str, service: str, data: dict, timeout_s: float | None = None, envio=None):
        self.calls.append(("service", domain, service))
        return self._answer(envio, data.get("entity_id"), domain, service, data)

    async def script(self, name: str, data: dict, timeout_s: float | None = None, envio=None):
        self.calls.append(("script", name))
        answer = self._answer(envio, data.get("entidad"), "script", name, data)
        return {"resultado": "listo"} if answer else None

    def _answer(self, envio, entity, domain, service, data) -> bool:
        if self.modo == "no_enviado":
            return False
        if envio is not None:
            envio.sent = True
        if self.modo == "sin_respuesta":
            if envio is not None:
                envio.sin_respuesta = True
            return False
        if self.modo == "error":
            return False
        if self.mutar:
            self._apply(entity, domain, service, data)
        return True

    def _apply(self, entity, domain, service, data) -> None:
        if entity is None:
            return
        if domain == "switch":
            self.data[entity] = state("on" if service == "turn_on" else "off")
        elif domain == "climate" and service == "set_temperature":
            self.data[entity] = state(self.data[entity]["state"], **self.data[entity]["attributes"])
            self.data[entity]["attributes"]["temperature"] = data["temperature"]
        elif domain == "climate" and service == "turn_on":
            self.data[entity] = state("heat", **self.data[entity]["attributes"])
        elif domain == "valve":
            self.data[entity] = state("open" if service == "open_valve" else "closed")
        elif domain == "select":
            self.data[entity] = state(data["option"], **self.data[entity]["attributes"])
        elif domain == "automation":
            self.data[entity] = state("on" if service == "turn_on" else "off")
        elif domain == "media_player" and service == "volume_set":
            attributes = dict(self.data[entity]["attributes"])
            attributes["volume_level"] = data["volume_level"]
            self.data[entity] = state(self.data[entity]["state"], **attributes)

    def enviadas(self) -> int:
        return len([call for call in self.calls if call[0] in ("service", "script")])


DEVICES = {
    "interruptor": ("sala", "switch.sala", "encender", None, state("off")),
    "clima": (
        "clima",
        "climate.clima",
        "temperatura",
        "22",
        state("heat", temperature=20.0, min_temp=10.0, max_temp=30.0),
    ),
    "riego": ("riego", "valve.riego", "abrir", None, state("closed")),
    "opcion": ("opcion", "select.opcion", "elegir", "uno", state("dos", options=["uno", "dos"])),
    "boton": ("boton", "button.boton", "pulsar", None, state("on")),
    "sensor": ("sensor", "sensor.sensor", "estado", None, state("21", unit_of_measurement="°C")),
    "parlante": ("parlante", "media_player.parlante", "volumen", "30", state("playing")),
    "tele": ("tele", "media_player.sala", "boton", "ENTER", state("on")),
    "automatizacion": ("automatizacion", "automation.automatizacion", "activar", None, state("off")),
}


def devices() -> dict[str, Dispositivo]:
    return {nombre: Dispositivo(nombre, tipo, entidad) for tipo, (nombre, entidad, *_r) in DEVICES.items()}


_SIN_ARG = object()


async def correr(tipo: str, accion=_SIN_ARG, valor=_SIN_ARG, *, link: Link, state_session=None, now=None):
    nombre, entidad, accion_tipo, valor_tipo, base = DEVICES[tipo]
    link.data.setdefault(entidad, base)
    return await ejecutar(
        link,
        nombre,
        accion_tipo if accion is _SIN_ARG else accion,
        valor_tipo if valor is _SIN_ARG else valor,
        devices=devices(),
        state=state_session,
        now=now,
    )


# --- aparato no disponible ---------------------------------------------------


@pytest.mark.parametrize("tipo", list(DEVICES))
async def test_aparato_no_disponible(tipo: str) -> None:
    link = Link()
    nombre, entidad, *_r = DEVICES[tipo]
    link.data[entidad] = state("unavailable")
    accion = "estado" if tipo == "tele" else DEVICES[tipo][2]
    result = await correr(tipo, accion=accion, link=link)
    assert result is not None and result.ok is False
    expected = "La tele no responde." if tipo == "tele" else f"{nombre} no responde."
    assert result.spoken == expected
    assert link.enviadas() == 0


# --- valor inválido o ausente ------------------------------------------------


@pytest.mark.parametrize(
    ("tipo", "accion", "valor", "frase"),
    [
        ("clima", "temperatura", "99", "La temperatura de clima tiene que estar entre 10 y 30."),
        ("clima", "temperatura", None, "Falta la temperatura de clima."),
        ("opcion", "elegir", "tres", "opcion no tiene esa opción."),
        ("opcion", "elegir", None, "opcion no tiene esa opción."),
        ("parlante", "volumen", "101", "El volumen va de 0 a 100."),
        ("parlante", "volumen", None, "El volumen va de 0 a 100."),
        ("tele", "pantalla", "tal vez", "Para la pantalla usa apagar o encender."),
        ("tele", "abrir", None, "Falta el valor para tele."),
        ("tele", "youtube", "  ", "Falta el valor para tele."),
    ],
)
async def test_valor_invalido_o_ausente(tipo: str, accion: str, valor: str | None, frase: str) -> None:
    link = Link()
    result = await correr(tipo, accion=accion, valor=valor, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == frase
    assert link.enviadas() == 0


# --- acción que ese tipo no admite -------------------------------------------


@pytest.mark.parametrize("tipo", list(DEVICES))
async def test_accion_que_el_tipo_no_admite(tipo: str) -> None:
    link = Link()
    nombre = DEVICES[tipo][0]
    result = await correr(tipo, accion="ordenar_pizza", valor=None, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == f"No puedo hacer esa acción con {nombre}."
    assert link.calls == []


# --- HA responde con error ---------------------------------------------------


FAIL_HA_ERROR = {
    "interruptor": "No pude cambiar sala.",
    "clima": "No pude cambiar clima.",
    "riego": "No pude cambiar riego.",
    "opcion": "No pude cambiar opcion.",
    "boton": "No pude pulsar boton.",
    "parlante": "No pude cambiar parlante.",
    "tele": "No pude pulsar ese botón.",
    "automatizacion": "No pude activar automatizacion.",
}


@pytest.mark.parametrize("tipo", list(FAIL_HA_ERROR))
async def test_ha_responde_error(tipo: str) -> None:
    link = Link("error")
    result = await correr(tipo, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == FAIL_HA_ERROR[tipo]
    assert link.enviadas() == 1


# --- sin respuesta después de mandar -----------------------------------------


@pytest.mark.parametrize("tipo", list(FAIL_HA_ERROR))
async def test_sin_respuesta_despues_de_mandar(tipo: str) -> None:
    link = Link("sin_respuesta")
    result = await correr(tipo, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == UNCONFIRMED
    assert link.enviadas() == 1


# --- ni se mandó -------------------------------------------------------------


@pytest.mark.parametrize("tipo", list(FAIL_HA_ERROR))
async def test_ni_se_mando_no_dice_lo_mande(tipo: str) -> None:
    link = Link("no_enviado")
    result = await correr(tipo, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == FAIL_HA_ERROR[tipo]
    assert link.enviadas() == 1


# --- mandado pero el estado no cambia ----------------------------------------


@pytest.mark.parametrize("tipo", ["interruptor", "clima", "riego", "opcion", "parlante", "automatizacion"])
async def test_mandado_pero_el_estado_no_cambia(tipo: str) -> None:
    link = Link("ok", mutar=False)
    result = await correr(tipo, link=link)
    assert result is not None and result.ok is False
    assert result.spoken == UNCONFIRMED
    assert link.enviadas() == 1


# --- qué se recuerda en recent -----------------------------------------------


@pytest.mark.parametrize(
    ("tipo", "modo", "se_recuerda"),
    [
        ("boton", "error", True),
        ("boton", "sin_respuesta", True),
        ("boton", "no_enviado", False),
        ("tele", "error", True),
        ("tele", "sin_respuesta", True),
        ("tele", "no_enviado", False),
    ],
)
async def test_recent_segun_lo_que_paso_con_el_envio(tipo: str, modo: str, se_recuerda: bool) -> None:
    link = Link(modo)
    session = SessionState()
    clock = [0.0]
    extra = {"accion": "subir_volumen", "valor": None} if tipo == "tele" else {}
    result = await correr(tipo, link=link, state_session=session, now=lambda: clock[0], **extra)
    assert result is not None and result.ok is False
    key = ("tele", "subir_volumen", "") if tipo == "tele" else ("boton", "pulsar", "")
    assert (key in session.recent) is se_recuerda

    clock[0] = DEDUP_S / 2
    again = await correr(tipo, link=link, state_session=session, now=lambda: clock[0], **extra)
    assert again is not None
    assert link.enviadas() == (1 if se_recuerda else 2)


# --- la capa de Home Assistant distingue qué pasó con el envío ---------------


class Marca:
    def __init__(self) -> None:
        self.sent = False
        self.sin_respuesta = False


class _SesionQueFalla:
    def __init__(self, error: BaseException) -> None:
        self.error = error

    def post(self, *args, **kwargs):
        raise self.error


def _cliente(session, url: str = "http://127.0.0.1:9/", *, timeout: float = 5) -> HomeAssistant:
    return HomeAssistant(
        session,
        url,
        "token",
        CONTROL,
        timeout,
        [CONTROL, "switch.sala", "button.boton", "media_player.sala"],
        services={("switch", "turn_on"), ("climate", "set_temperature"), ("button", "press")},
        scripts={"asistente_tele_boton"},
    )


async def test_ha_no_marca_enviado_si_la_lista_cerrada_lo_rechaza() -> None:
    cliente = _cliente(_SesionQueFalla(AssertionError("no debió llamar")))
    marca = Marca()
    assert await cliente.service("switch", "turn_off", {"entity_id": "switch.sala"}, envio=marca) is False
    assert await cliente.service("switch", "turn_on", {"entity_id": "switch.otra"}, envio=marca) is False
    assert await cliente.script("script.prohibido", {"entidad": "media_player.sala"}, envio=marca) is None
    assert marca.sent is False and marca.sin_respuesta is False


async def _mandar(cliente: HomeAssistant, canal: str, marca: Marca):
    if canal == "service":
        return await cliente.service("switch", "turn_on", {"entity_id": "switch.sala"}, envio=marca)
    return await cliente.script("asistente_tele_boton", {"entidad": "media_player.sala"}, envio=marca)


@pytest.mark.parametrize("canal", ["service", "script"])
@pytest.mark.parametrize(
    "error",
    [
        aiohttp.ClientConnectorError(None, OSError("sin ruta")),
        aiohttp.ConnectionTimeoutError(),
    ],
    ids=["conexion-no-establecida", "timeout-de-conexion"],
)
async def test_ha_no_marca_enviado_si_no_llego_a_conectar(canal: str, error) -> None:
    cliente = _cliente(_SesionQueFalla(error))
    marca = Marca()
    await _mandar(cliente, canal, marca)
    assert marca.sent is False and marca.sin_respuesta is False


@pytest.mark.parametrize("canal", ["service", "script"])
@pytest.mark.parametrize(
    "error",
    [asyncio.TimeoutError(), aiohttp.ServerDisconnectedError()],
    ids=["sin-respuesta-por-timeout", "conexion-cortada"],
)
async def test_ha_marca_enviado_y_sin_respuesta_si_se_corto(canal: str, error) -> None:
    cliente = _cliente(_SesionQueFalla(error))
    marca = Marca()
    await _mandar(cliente, canal, marca)
    assert marca.sent is True and marca.sin_respuesta is True


class _Servidor:
    def __init__(self) -> None:
        self.status = 200
        self.service_response: object = {"resultado": "listo"}
        self.runner: web.AppRunner | None = None
        self.url = ""

    async def start(self) -> _Servidor:
        app = web.Application()
        app.router.add_get("/api/states/{entity_id}", self._state)
        app.router.add_post("/api/services/{domain}/{service}", self._service)
        self.runner = web.AppRunner(app, access_log=None)
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{self.runner.addresses[0][1]}"
        return self

    async def stop(self) -> None:
        if self.runner is not None:
            await self.runner.cleanup()

    async def _state(self, request: web.Request) -> web.Response:
        return web.json_response({"entity_id": request.match_info["entity_id"], "state": "on", "attributes": {}})

    async def _service(self, request: web.Request) -> web.Response:
        if self.status != 200:
            return web.Response(status=self.status)
        if request.match_info["domain"] == "script":
            return web.json_response({"service_response": self.service_response})
        return web.json_response([])


async def test_ha_marca_enviado_pero_error_cuando_ha_responde_error() -> None:
    servidor = await _Servidor().start()
    servidor.status = 500
    try:
        async with aiohttp.ClientSession() as session:
            cliente = _cliente(session, servidor.url)
            marca = Marca()
            assert await cliente.service("switch", "turn_on", {"entity_id": "switch.sala"}, envio=marca) is False
            assert marca.sent is True and marca.sin_respuesta is False
            marca = Marca()
            assert await cliente.script("asistente_tele_boton", {"entidad": "media_player.sala"}, envio=marca) is None
            assert marca.sent is True and marca.sin_respuesta is False
    finally:
        await servidor.stop()


async def test_ha_marca_sin_respuesta_si_el_script_contesta_ilegible() -> None:
    servidor = await _Servidor().start()
    servidor.service_response = "no es un diccionario"
    try:
        async with aiohttp.ClientSession() as session:
            cliente = _cliente(session, servidor.url)
            marca = Marca()
            assert await cliente.script("asistente_tele_boton", {"entidad": "media_player.sala"}, envio=marca) is None
            assert marca.sent is True and marca.sin_respuesta is True
    finally:
        await servidor.stop()


class _SocketTlsColgado:
    """Acepta TCP pero nunca completa el handshake TLS: la conexión se cuelga."""

    def __init__(self) -> None:
        self._server: asyncio.base_events.Server | None = None
        self._liberar = asyncio.Event()
        self.url = ""

    async def start(self) -> _SocketTlsColgado:
        self._server = await asyncio.start_server(self._handle, "127.0.0.1", 0)
        port = self._server.sockets[0].getsockname()[1]
        self.url = f"https://127.0.0.1:{port}"
        return self

    async def _handle(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            await self._liberar.wait()
        finally:
            writer.close()

    async def stop(self) -> None:
        self._liberar.set()
        if self._server is not None:
            self._server.close()
            await self._server.wait_closed()


@pytest.mark.parametrize("canal", ["service", "script"])
@pytest.mark.parametrize("timeout_s", [None, 0.5], ids=["presupuesto-por-defecto", "timeout-explicito"])
async def test_ha_conexion_colgada_no_marca_enviado(canal: str, timeout_s: float | None) -> None:
    servidor = await _SocketTlsColgado().start()
    try:
        async with aiohttp.ClientSession() as session:
            cliente = _cliente(session, servidor.url, timeout=0.5)
            marca = Marca()
            inicio = asyncio.get_running_loop().time()
            if canal == "service":
                enviado = await cliente.service(
                    "button", "press", {"entity_id": "button.boton"}, timeout_s=timeout_s, envio=marca
                )
            else:
                enviado = await cliente.script(
                    "asistente_tele_boton", {"entidad": "media_player.sala"}, timeout_s=timeout_s, envio=marca
                )
            tardo = asyncio.get_running_loop().time() - inicio
    finally:
        await servidor.stop()
    assert enviado is False or enviado is None
    assert marca.sent is False and marca.sin_respuesta is False
    assert tardo < 1.0


class _ServidorColgado:
    """Recibe el POST y no contesta, para poder cancelar con la orden ya enviada."""

    def __init__(self) -> None:
        self.runner: web.AppRunner | None = None
        self.url = ""
        self.posts = 0
        self.recibido = asyncio.Event()
        self._liberar = asyncio.Event()

    async def start(self) -> _ServidorColgado:
        app = web.Application()
        app.router.add_get("/api/states/{entity_id}", self._state)
        app.router.add_post("/api/services/{domain}/{service}", self._service)
        self.runner = web.AppRunner(app, access_log=None)
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{self.runner.addresses[0][1]}"
        return self

    async def stop(self) -> None:
        self._liberar.set()
        if self.runner is not None:
            await self.runner.cleanup()

    async def _state(self, request: web.Request) -> web.Response:
        return web.json_response({"state": "on", "attributes": {}})

    async def _service(self, request: web.Request) -> web.Response:
        self.posts += 1
        self.recibido.set()
        await self._liberar.wait()
        return web.json_response([])


async def test_cancelar_despues_de_mandar_no_duplica_la_orden() -> None:
    servidor = await _ServidorColgado().start()
    try:
        async with aiohttp.ClientSession() as session:
            cliente = _cliente(session, servidor.url)
            session_state = SessionState()
            orden = asyncio.create_task(
                ejecutar(cliente, "boton", "pulsar", None, devices=devices(), state=session_state)
            )
            await asyncio.wait_for(servidor.recibido.wait(), timeout=2)
            orden.cancel()
            with pytest.raises(asyncio.CancelledError):
                await orden
            key = ("boton", "pulsar", "")
            assert key in session_state.recent
            assert session_state.recent[key][1].enviada is True
            otra_vez = await ejecutar(cliente, "boton", "pulsar", None, devices=devices(), state=session_state)
            assert otra_vez is not None and otra_vez.ok is False
            assert otra_vez.spoken == UNCONFIRMED
            assert servidor.posts == 1
    finally:
        await servidor.stop()


async def test_una_accion_declarada_lectura_no_manda(monkeypatch) -> None:
    """La guarda mira la declaración del tipo, no solo el nombre `estado`."""
    tipo = TIPOS["interruptor"]
    acciones = {**tipo.acciones, "mirar": Accion(lectura=True)}
    monkeypatch.setitem(TIPOS, "interruptor", dataclasses.replace(tipo, acciones=acciones))
    disp = Dispositivo("sala", "interruptor", "switch.sala")
    deadline = asyncio.get_running_loop().time() + 5.0
    link = Link(mutar=False)

    lectura = Casa(link, disp, "mirar", deadline=deadline)
    assert await lectura.servicio("switch", "turn_on") is False
    assert link.enviadas() == 0

    orden = Casa(link, disp, "encender", deadline=deadline)
    assert await orden.servicio("switch", "turn_on") is True
    assert link.enviadas() == 1


def test_el_clima_tiene_15_segundos() -> None:
    assert presupuesto("clima") == 15.0


@pytest.mark.parametrize("valor", ["off", "standby"])
async def test_clima_de_solo_envio_apagado(valor: str) -> None:
    link = Link()
    link.data["climate.aire"] = state(valor, temperature=20)
    devices = {"aire": Dispositivo("aire", "clima", "climate.aire", opciones={"solo_envio": True})}

    result = await ejecutar(link, "aire", "estado", devices=devices)

    assert result is not None and result.ok is True
    assert result.spoken == "Lo último que le mandé a aire fue apagar; no puedo confirmar que siga así."


@pytest.mark.parametrize("confirmar", [frozenset(), frozenset({"abrir"})])
async def test_una_entidad_que_no_existe_no_responde(confirmar: frozenset) -> None:
    """HA contesta 404: no es lo mismo que no haber podido leer."""
    pedidos: list[str] = []

    async def estados(request: web.Request) -> web.Response:
        entidad = request.match_info["entity_id"]
        if entidad == CONTROL:
            return web.json_response(state("on"))
        return web.Response(status=404)

    async def otro(request: web.Request) -> web.Response:
        pedidos.append(request.path)
        return web.json_response({})

    app = web.Application()
    app.router.add_get("/api/states/{entity_id}", estados)
    app.router.add_post("/{ruta:.*}", otro)
    runner = web.AppRunner(app)
    await runner.setup()
    await web.TCPSite(runner, "127.0.0.1", 0).start()
    try:
        async with aiohttp.ClientSession() as session:
            ha = HomeAssistant(
                session,
                f"http://127.0.0.1:{runner.addresses[0][1]}",
                "token",
                CONTROL,
                5.0,
                {"valve.patio"},
            )
            devices = {"riego": Dispositivo("riego", "riego", "valve.patio", confirmar=confirmar)}
            result = await ejecutar(ha, "riego", "abrir", devices=devices)
    finally:
        await runner.cleanup()

    assert result is not None and result.ok is False and result.spoken == "riego no responde."
    assert pedidos == []


@pytest.mark.parametrize("modo,dicho", [("heat", "calor"), ("heat_cool", "frío y calor")])
async def test_al_cambiar_el_modo_se_dice_en_castellano(modo: str, dicho: str) -> None:
    link = Link()
    link.data["climate.aire"] = state("cool", hvac_modes=["off", "cool", modo])

    def cambia(entity, domain, service, data) -> None:
        link.data[entity] = state(data["hvac_mode"], hvac_modes=["off", "cool", modo])

    link._apply = cambia
    devices = {"aire": Dispositivo("aire", "clima", "climate.aire")}

    result = await ejecutar(link, "aire", "modo", modo, devices=devices)

    assert result is not None and result.spoken == f"Listo, puse aire en modo {dicho}."


async def test_riego_en_un_estado_desconocido_dice_que_no_se_sabe() -> None:
    link = Link()
    link.data["valve.patio"] = state("raro")
    devices = {"riego": Dispositivo("riego", "riego", "valve.patio")}

    result = await ejecutar(link, "riego", "estado", devices=devices)

    assert result is not None and result.spoken == "No sé en qué estado está riego."


async def test_la_accion_que_no_se_puede_dice_el_nombre_sin_guion_bajo() -> None:
    devices = {"luz_patio": Dispositivo("luz_patio", "interruptor", "switch.patio")}

    result = await ejecutar(Link(), "luz_patio", "abrir", devices=devices)

    assert result is not None and result.spoken == "No puedo hacer esa acción con luz patio."


async def test_una_pieza_fuera_de_la_lista_se_dice_sin_guion_bajo() -> None:
    class Luces:
        async def get_state(self, entity_id: str, timeout_s: float | None = None) -> str:
            return "on" if entity_id == CONTROL else "unavailable"

        async def turn(self, entity_id: str, on: bool, timeout_s: float | None = None) -> bool:
            raise AssertionError("no debía mandar")

    result = await aplicar_luz(Luces(), "sala_estar", "on", lights={"sala_estar": "light.sala"})

    assert result is not None and result.spoken == "La luz de sala estar no responde."
