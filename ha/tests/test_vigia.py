"""Pruebas del paquete asistente_vigia: sensor de salud y avisos de caida."""

from __future__ import annotations

import asyncio
import copy
import enum
import pathlib
import re
import sys
import types
from datetime import UTC, datetime, timedelta

import aiohttp
import pytest
import yaml
from homeassistant.const import (
    ATTR_DEVICE_ID,
    ATTR_MANUFACTURER,
    ATTR_MODEL,
    CONF_WEBHOOK_ID,
)
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers.template import Template
from homeassistant.setup import async_setup_component
from multidict import CIMultiDict
from paquetes import cargar, paquete
from pytest_homeassistant_custom_component.common import (
    MockConfigEntry,
    async_fire_time_changed,
)


# La integracion mobile_app importa cloud, camera y conversation al cargarse.
# Esas integraciones opcionales arrastran dependencias que el entorno de
# pruebas de este repositorio no instala; para probar solo el push se
# reemplazan por modulos vacios antes de importar mobile_app.
def _stub_si_falta(nombre: str, **atributos) -> None:
    if nombre in sys.modules:
        return
    modulo = types.ModuleType(nombre)
    for clave, valor in atributos.items():
        setattr(modulo, clave, valor)
    sys.modules[nombre] = modulo
    padre, _, hijo = nombre.rpartition(".")
    setattr(sys.modules[padre], hijo, modulo)


class _CloudNotAvailable(Exception):
    pass


class _CloudConnectionState:
    CLOUD_CONNECTED = 1
    CLOUD_DISCONNECTED = 2


class _CameraEntityFeature(enum.Flag):
    STREAM = 1


_sin_efecto = lambda *args, **kwargs: None  # noqa: E731
_sin_desuscribir = lambda *args, **kwargs: (lambda: None)  # noqa: E731
_stub_si_falta(
    "homeassistant.components.cloud",
    CloudNotAvailable=_CloudNotAvailable,
    CloudConnectionState=_CloudConnectionState,
    async_is_logged_in=lambda hass: False,
    async_active_subscription=lambda hass: False,
    async_is_connected=lambda hass: False,
    async_listen_cloudhook_change=_sin_desuscribir,
    async_listen_connection_change=_sin_desuscribir,
    async_create_cloud_hook=_sin_efecto,
    async_delete_cloudhook=_sin_efecto,
    async_get_or_create_cloudhook=_sin_efecto,
    async_remote_ui_url=lambda hass: None,
)
_stub_si_falta(
    "homeassistant.components.camera",
    CameraEntityFeature=_CameraEntityFeature,
    async_request_stream=_sin_efecto,
)
_stub_si_falta(
    "homeassistant.components.conversation",
    async_converse=_sin_efecto,
)

from homeassistant.components.mobile_app.const import (  # noqa: E402
    ATTR_APP_DATA,
    ATTR_APP_ID,
    ATTR_APP_VERSION,
    ATTR_DEVICE_NAME,
    ATTR_OS_VERSION,
    ATTR_PUSH_TOKEN,
    ATTR_PUSH_URL,
    CONF_USER_ID,
)

HA_DIR = pathlib.Path(__file__).resolve().parents[1]
PACKAGE = cargar(paquete("asistente_vigia.yaml"))

SENSOR = "binary_sensor.asistente_core"
CAIDO = "binary_sensor.asistente_core_caido"
FLAG = "input_boolean.asistente_vigia_caida_avisada"
NOTIFY = "notify.iphone"
SERVICIO_VIEJO = "mobile_app_iphone"


def _rest_config() -> dict:
    assert isinstance(PACKAGE["rest"], list)
    assert len(PACKAGE["rest"]) == 1
    return PACKAGE["rest"][0]


def _binary_sensor_config() -> dict:
    sensores = _rest_config()["binary_sensor"]
    assert len(sensores) == 1
    return sensores[0]


def _caida_config() -> dict:
    assert isinstance(PACKAGE["template"], list)
    assert len(PACKAGE["template"]) == 1
    sensores = PACKAGE["template"][0]["binary_sensor"]
    assert len(sensores) == 1
    return sensores[0]


def _render(hass: HomeAssistant, value_json: object) -> str:
    plantilla = Template(_binary_sensor_config()["value_template"], hass)
    return str(plantilla.async_render({"value_json": value_json}))


def test_el_sensor_consulta_core_cada_minuto_sin_verificar_el_certificado() -> None:
    rest = _rest_config()
    assert rest["resource"].startswith("https://")
    assert rest["resource"].endswith(":8443/v1/health")
    assert not re.search(r"\d{1,3}(\.\d{1,3}){3}", rest["resource"])
    assert rest["verify_ssl"] is False
    assert rest["scan_interval"] == 60
    assert rest["timeout"] <= 10
    sensor = _binary_sensor_config()
    assert sensor["device_class"] == "connectivity"


def test_el_sensor_de_caida_agrupa_todos_los_estados_malos() -> None:
    sensor = _caida_config()
    assert sensor["state"].strip() == (
        "{{ not is_state('binary_sensor.asistente_core', 'on') }}"
    )
    assert sensor["delay_on"] == "00:03:00"
    assert sensor["delay_off"] == "00:02:00"


@pytest.mark.parametrize(
    ("respuesta", "esperado"),
    [
        ({"ok": True, "version": "0.1.0"}, "on"),
        ({"ok": True, "version": "0.1.0", "provider": "openai"}, "on"),
        ({"ok": True}, ""),
        ({"ok": False, "version": "0.1.0"}, ""),
        ({"ok": "true", "version": "0.1.0"}, ""),
        ({"version": "0.1.0"}, ""),
        ({}, ""),
    ],
)
def test_la_plantilla_solo_acepta_la_respuesta_esperada(
    hass: HomeAssistant, respuesta: dict, esperado: str
) -> None:
    assert _render(hass, respuesta) == esperado


class _RespuestaOk:
    status = 200
    charset = None
    headers = CIMultiDict({"Content-Type": "application/json"})

    async def text(self, encoding: str | None = None) -> str:  # noqa: ARG002
        return '{"ok": true, "version": "0.1.0"}'

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):  # noqa: ANN002
        return False


async def test_el_nombre_del_sensor_rest_genera_binary_sensor_asistente_core(
    hass: HomeAssistant, monkeypatch
) -> None:
    monkeypatch.setattr(
        aiohttp.ClientSession, "request", lambda *a, **k: _RespuestaOk()
    )
    assert await async_setup_component(
        hass, "rest", {"rest": copy.deepcopy(PACKAGE["rest"])}
    )
    await hass.async_block_till_done()

    estado = hass.states.get(SENSOR)
    assert estado is not None
    assert estado.state == "on"

    coordinator = hass.data["rest"]["coordinator"][0]
    await coordinator.async_shutdown()


async def test_el_rest_real_no_crea_la_entidad_si_core_falla_al_arrancar(
    hass: HomeAssistant, monkeypatch
) -> None:
    def _falla(*args, **kwargs):  # noqa: ANN002, ANN003
        raise aiohttp.ClientConnectionError("Core caido")

    monkeypatch.setattr(aiohttp.ClientSession, "request", _falla)
    assert await async_setup_component(
        hass, "rest", {"rest": copy.deepcopy(PACKAGE["rest"])}
    )
    await hass.async_block_till_done()

    assert hass.states.get(SENSOR) is None

    coordinator = hass.data["rest"]["coordinator"][0]
    await coordinator.async_shutdown()


class _Respuesta:
    def __init__(self, status: int = 200, payload: dict | None = None) -> None:
        self.status = status
        self._payload = payload or {}

    async def json(self) -> dict:
        return self._payload


class _Aviso:
    """Aviso entregado, con la misma forma que usaba el notificador falso."""

    def __init__(self, data: dict) -> None:
        self.data = data


class Push:
    """Simula el POST del push de la app movil y puede fallar a voluntad."""

    def __init__(self) -> None:
        self.fallo: str | None = None
        self.intentos = 0
        self.entregadas: list[_Aviso] = []

    def romper(self, tipo: str = "500") -> None:
        self.fallo = tipo

    def recuperar(self) -> None:
        self.fallo = None

    async def recibir(self, url, json=None):  # noqa: ANN001
        self.intentos += 1
        tipo = self.fallo
        if tipo == "timeout":
            raise TimeoutError("timeout simulado")
        if tipo == "500":
            return _Respuesta(500, {"errorMessage": "fallo simulado"})
        if tipo == "429":
            return _Respuesta(429, {"message": "demasiadas peticiones"})
        self.entregadas.append(_Aviso(json or {}))
        return _Respuesta(200, {"ok": True})


_PUSH_ACTUAL: Push | None = None


@pytest.fixture(autouse=True)
def _push(monkeypatch):
    """Instala el POST simulado antes de cada prueba."""
    global _PUSH_ACTUAL
    push = Push()

    async def _post(session, url, json=None, **kwargs):  # noqa: ANN001, ANN003
        return await push.recibir(url, json)

    monkeypatch.setattr(aiohttp.ClientSession, "post", _post)
    _PUSH_ACTUAL = push
    yield push
    _PUSH_ACTUAL = None


async def _mobile_app(hass: HomeAssistant) -> None:
    assert await async_setup_component(hass, "mobile_app", {})
    await hass.async_block_till_done()
    entry = MockConfigEntry(
        domain="mobile_app",
        data={
            CONF_WEBHOOK_ID: "webhook_prueba",
            CONF_USER_ID: "usuario_prueba",
            ATTR_DEVICE_ID: "dispositivo_prueba",
            ATTR_DEVICE_NAME: "iPhone",
            ATTR_MANUFACTURER: "Apple",
            ATTR_MODEL: "iPhone",
            ATTR_OS_VERSION: "17.0",
            ATTR_APP_ID: "io.homeassistant.companion",
            ATTR_APP_VERSION: "2024.1",
            ATTR_APP_DATA: {
                ATTR_PUSH_TOKEN: "token_prueba",
                ATTR_PUSH_URL: "https://push.example/api",
            },
        },
        version=1,
    )
    entry.add_to_hass(hass)
    assert await hass.config_entries.async_setup(entry.entry_id)
    await hass.async_block_till_done()
    assert hass.states.get(NOTIFY) is not None
    assert hass.services.has_service("notify", SERVICIO_VIEJO)


async def _setup(
    hass: HomeAssistant,
    fuente: str | None,
    avisada: str = "off",
    flag: bool = True,
) -> Push:
    push = _PUSH_ACTUAL
    assert push is not None
    await _mobile_app(hass)

    await async_setup_component(
        hass,
        "input_boolean",
        {"input_boolean": copy.deepcopy(PACKAGE["input_boolean"])},
    )
    await hass.async_block_till_done()
    if flag:
        hass.states.async_set(FLAG, avisada)
    else:
        hass.states.async_remove(FLAG)
    if fuente is not None:
        hass.states.async_set(SENSOR, fuente)
    assert await async_setup_component(
        hass, "template", {"template": copy.deepcopy(PACKAGE["template"])}
    )
    await async_setup_component(
        hass, "automation", {"automation": copy.deepcopy(PACKAGE["automation"])}
    )
    await hass.async_block_till_done()
    return push


async def _flush(hass: HomeAssistant) -> None:
    for _ in range(20):
        await asyncio.sleep(0)


@pytest.fixture(autouse=True)
def _reloj_lejos_del_cambio_de_minuto(request) -> None:
    """Arranca el reloj congelado en el segundo 10.

    async_fire_time_changed dispara medio segundo por delante del reloj. Si la
    prueba parte cerca de un cambio de minuto, el patron de cada minuto se
    reprograma dos minutos despues y el reintento no llega.
    """
    if "freezer" in request.fixturenames:
        ahora = datetime.now(UTC).replace(second=10, microsecond=0)
        request.getfixturevalue("freezer").move_to(ahora + timedelta(minutes=1))


@pytest.fixture(autouse=True)
async def _apagar_automatizacion(hass: HomeAssistant):
    yield
    entidad = "automation.asistente_avisar_si_core_no_responde"
    if hass.states.get(entidad) is not None:
        await hass.services.async_call(
            "automation",
            "turn_off",
            {"entity_id": entidad},
            blocking=True,
        )
        await hass.async_block_till_done()


async def _avanzar(hass: HomeAssistant, freezer, **delta) -> None:
    freezer.tick(timedelta(**delta))
    async_fire_time_changed(hass)
    await _flush(hass)


async def _preparar_off(hass: HomeAssistant, freezer) -> None:
    """Deja el sensor de caida en off con la fuente sana."""
    await _avanzar(hass, freezer, minutes=2, seconds=1)


def _mensajes(avisos: list) -> list[str]:
    return [aviso.data["message"] for aviso in avisos]



async def test_el_sensor_de_caida_se_enciende_tras_tres_minutos(
    hass: HomeAssistant, freezer
) -> None:
    await _setup(hass, None)
    assert hass.states.get(CAIDO).state == "unknown"

    await _avanzar(hass, freezer, minutes=2, seconds=59)
    assert hass.states.get(CAIDO).state == "unknown"

    await _avanzar(hass, freezer, seconds=2)
    assert hass.states.get(CAIDO).state == "on"


async def test_ausente_y_luego_off_a_los_60_s_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, seconds=60)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 1
    assert "Tsukumo no responde" in notificador.entregadas[0].data["message"]


async def test_unavailable_y_luego_off_a_los_60_s_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "unavailable")
    await _avanzar(hass, freezer, seconds=60)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 1
    assert "Tsukumo no responde" in notificador.entregadas[0].data["message"]


async def test_arrancar_con_core_caido_avisa_sin_hora(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "unavailable")
    await _avanzar(hass, freezer, minutes=3, seconds=1)

    assert len(notificador.entregadas) == 1
    assert (
        notificador.entregadas[0].data["message"]
        == "Tsukumo no responde desde hace al menos 3 minutos."
    )


async def test_flag_unavailable_no_avisa_la_vuelta(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(FLAG, "unavailable")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=10)
    assert len(notificador.entregadas) == 1


@pytest.mark.parametrize("estado", ["unknown", "unavailable", None])
async def test_flag_ausente_o_no_valido_no_genera_aviso(
    hass: HomeAssistant, freezer, estado: str | None
) -> None:
    notificador = await _setup(
        hass,
        None,
        avisada=estado or "off",
        flag=estado is not None,
    )
    await _avanzar(hass, freezer, minutes=3, seconds=1)

    assert notificador.intentos == 0
    assert notificador.entregadas == []


async def test_una_caida_larga_avisa_una_sola_vez_y_luego_la_vuelta(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on")
    await _preparar_off(hass, freezer)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    await _avanzar(hass, freezer, minutes=10)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 2
    assert _mensajes(notificador.entregadas)[0] == (
        "Tsukumo no responde desde hace al menos 3 minutos."
    )
    assert _mensajes(notificador.entregadas)[1] == "Tsukumo volvió."

    await _avanzar(hass, freezer, minutes=10)
    assert len(notificador.entregadas) == 2


async def test_un_despliegue_de_menos_de_un_minuto_no_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on")
    await _preparar_off(hass, freezer)

    hass.states.async_set(SENSOR, "unavailable")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, seconds=30)
    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=5)

    assert notificador.entregadas == []


async def test_una_caida_que_termina_justo_antes_de_avisar_no_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=2, seconds=59)

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=10)

    assert notificador.entregadas == []


async def test_una_vuelta_que_se_corta_antes_de_dos_minutos_no_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1, seconds=59)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=10)

    assert len(notificador.entregadas) == 1


async def test_core_alternando_no_genera_avisos_falsos(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    hass.states.async_set(SENSOR, "unavailable")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=10)

    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 2
    assert "Tsukumo volvió" in _mensajes(notificador.entregadas)[1]


async def test_limite_justo_antes_de_tres_minutos_no_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on")
    await _preparar_off(hass, freezer)
    hass.states.async_set(SENSOR, "off")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=2, seconds=59)
    assert notificador.entregadas == []

    await _avanzar(hass, freezer, seconds=2)
    assert len(notificador.entregadas) == 1


async def test_limite_justo_antes_de_dos_minutos_no_avisa_la_vuelta(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1, seconds=59)
    assert len(notificador.entregadas) == 1

    await _avanzar(hass, freezer, seconds=2)
    assert len(notificador.entregadas) == 2


async def test_si_falla_el_aviso_de_caida_reintenta_al_minuto_siguiente(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    notificador.romper()

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "off"
    intentos_fallidos = notificador.intentos

    notificador.recuperar()
    await _avanzar(hass, freezer, minutes=1)
    assert notificador.intentos > intentos_fallidos
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"


async def test_si_falla_el_aviso_de_vuelta_reintenta_al_minuto_siguiente(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    notificador.romper()
    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"
    intentos_fallidos = notificador.intentos

    notificador.recuperar()
    await _avanzar(hass, freezer, minutes=1)
    assert notificador.intentos > intentos_fallidos
    assert len(notificador.entregadas) == 2
    assert "Tsukumo volvió" in notificador.entregadas[1].data["message"]
    assert hass.states.get(FLAG).state == "off"


@pytest.mark.parametrize("fallo", ["500", "429", "timeout"])
async def test_el_push_de_caida_falla_el_flag_queda_off_y_se_reintenta(
    hass: HomeAssistant, freezer, fallo: str
) -> None:
    notificador = await _setup(hass, None)
    notificador.romper(fallo)

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert notificador.intentos >= 1
    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "off"
    intentos_fallidos = notificador.intentos

    notificador.recuperar()
    await _avanzar(hass, freezer, minutes=1)
    assert notificador.intentos > intentos_fallidos
    assert len(notificador.entregadas) == 1
    assert notificador.entregadas[0].data["message"] == (
        "Tsukumo no responde desde hace al menos 3 minutos."
    )
    assert hass.states.get(FLAG).state == "on"


@pytest.mark.parametrize("fallo", ["500", "429", "timeout"])
async def test_el_push_de_vuelta_falla_el_flag_queda_on_y_se_reintenta(
    hass: HomeAssistant, freezer, fallo: str
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    notificador.romper(fallo)
    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert notificador.intentos >= 2
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"
    intentos_fallidos = notificador.intentos

    notificador.recuperar()
    await _avanzar(hass, freezer, minutes=1)
    assert notificador.intentos > intentos_fallidos
    assert len(notificador.entregadas) == 2
    assert notificador.entregadas[1].data["message"] == "Tsukumo volvió."
    assert hass.states.get(FLAG).state == "off"


async def test_el_servicio_viejo_se_traga_el_fallo_del_push(
    hass: HomeAssistant,
) -> None:
    await _mobile_app(hass)
    notificador = _PUSH_ACTUAL
    assert notificador is not None
    notificador.romper("500")

    await hass.services.async_call(
        "notify", SERVICIO_VIEJO, {"message": "prueba"}, blocking=True
    )
    assert notificador.intentos == 1
    assert notificador.entregadas == []

    with pytest.raises(HomeAssistantError):
        await hass.services.async_call(
            "notify",
            "send_message",
            {"entity_id": NOTIFY, "message": "prueba"},
            blocking=True,
        )


async def test_un_notify_lento_no_duplica_el_aviso(
    hass: HomeAssistant, freezer
) -> None:
    await _setup(hass, None)
    liberar = asyncio.Event()
    intentos = 0

    async def _lento(call) -> None:  # noqa: ANN001
        nonlocal intentos
        intentos += 1
        await liberar.wait()

    hass.services.async_register("notify", "send_message", _lento)

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert intentos == 1
    assert hass.states.get(FLAG).state == "off"

    await _avanzar(hass, freezer, minutes=1)
    assert intentos == 1

    liberar.set()
    await _flush(hass)
    assert hass.states.get(FLAG).state == "on"

    await _avanzar(hass, freezer, minutes=1)
    assert intentos == 1


async def test_reiniciar_ha_con_flag_on_y_core_caido_no_repite(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "unavailable", avisada="on")
    await _avanzar(hass, freezer, minutes=10)

    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "on"


async def test_reiniciar_ha_con_flag_on_y_core_sano_avisa_la_vuelta(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on", avisada="on")

    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 1
    assert "Tsukumo volvió" in notificador.entregadas[0].data["message"]
    assert hass.states.get(FLAG).state == "off"


async def test_recargar_template_no_duplica_el_aviso(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1

    config_dir = pathlib.Path(hass.config.config_dir)
    (config_dir / "configuration.yaml").write_text(
        yaml.safe_dump({"template": PACKAGE["template"]}), encoding="utf-8"
    )
    await hass.services.async_call("template", "reload", blocking=True)
    await _flush(hass)

    assert hass.states.get(CAIDO) is not None
    await _avanzar(hass, freezer, minutes=10)
    assert len(notificador.entregadas) == 1


@pytest.mark.parametrize("estado", [None, "unavailable"])
async def test_si_falta_la_entidad_del_telefono_la_caida_espera_y_luego_avisa(
    hass: HomeAssistant, freezer, estado: str | None
) -> None:
    notificador = await _setup(hass, None)
    if estado is None:
        hass.states.async_remove(NOTIFY)
        await _flush(hass)
        assert hass.states.get(NOTIFY) is None
    else:
        hass.states.async_set(NOTIFY, estado)
    await hass.async_block_till_done()
    assert notificador.intentos == 0

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert notificador.intentos == 0
    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "off"

    hass.states.async_set(NOTIFY, "unknown")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    assert len(notificador.entregadas) == 1
    assert "Tsukumo no responde" in notificador.entregadas[0].data["message"]
    assert hass.states.get(FLAG).state == "on"


@pytest.mark.parametrize("estado", [None, "unavailable"])
async def test_si_falta_la_entidad_del_telefono_la_vuelta_espera_y_luego_avisa(
    hass: HomeAssistant, freezer, estado: str | None
) -> None:
    notificador = await _setup(hass, None)
    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"

    if estado is None:
        hass.states.async_remove(NOTIFY)
    else:
        hass.states.async_set(NOTIFY, estado)
    await hass.async_block_till_done()

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=2, seconds=1)
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"

    hass.states.async_set(NOTIFY, "unknown")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    assert len(notificador.entregadas) == 2
    assert "Tsukumo volvió" in notificador.entregadas[1].data["message"]
    assert hass.states.get(FLAG).state == "off"


async def test_la_entidad_del_telefono_en_unknown_si_recibe_el_aviso(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, None)
    hass.states.async_set(NOTIFY, "unknown")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=3, seconds=1)
    assert len(notificador.entregadas) == 1
    assert hass.states.get(FLAG).state == "on"


async def test_h2_sensor_restaurado_en_on_con_core_sano_no_avisa(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on")
    hass.states.async_set(CAIDO, "on")
    hass.states.async_set(FLAG, "off")
    await hass.async_block_till_done()

    await _avanzar(hass, freezer, minutes=10)
    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "off"


async def test_h3_con_core_caido_no_avisa_la_vuelta_hasta_que_responda(
    hass: HomeAssistant, freezer
) -> None:
    notificador = await _setup(hass, "on")
    await _preparar_off(hass, freezer)

    hass.states.async_set(SENSOR, "off")
    hass.states.async_set(FLAG, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=2)
    assert notificador.entregadas == []
    assert hass.states.get(FLAG).state == "on"

    hass.states.async_set(SENSOR, "on")
    await hass.async_block_till_done()
    await _avanzar(hass, freezer, minutes=1)
    assert len(notificador.entregadas) == 1
    assert "Tsukumo volvió" in notificador.entregadas[0].data["message"]
    assert hass.states.get(FLAG).state == "off"


async def test_el_nombre_del_rest_es_el_que_genera_binary_sensor_asistente_core() -> None:
    from homeassistant.util import slugify

    assert slugify(_binary_sensor_config()["name"]) == "asistente_core"
