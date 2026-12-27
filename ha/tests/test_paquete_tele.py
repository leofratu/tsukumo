"""Pruebas del paquete asistente_tele.yaml: botones y limites del televisor."""

from __future__ import annotations

import asyncio

import pytest
import yaml
from freezegun.api import FrozenDateTimeFactory
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import MockConfigEntry, async_fire_time_changed
from paquetes import paquete

PAQUETE = paquete("asistente_tele.yaml")
TELE = "media_player.sala"


def _paquete() -> dict:
    return yaml.safe_load(PAQUETE.read_text(encoding="utf-8"))


class Televisor:
    """Registra las llamadas webOS que recibe el televisor simulado."""

    def __init__(self) -> None:
        self.botones: list[dict] = []
        self.comandos: list[dict] = []
        self.fuentes: list[str] = []

    async def boton(self, call: ServiceCall) -> None:
        self.botones.append(dict(call.data))

    async def comando(self, call: ServiceCall) -> None:
        self.comandos.append(dict(call.data))

    async def fuente(self, call: ServiceCall) -> None:
        self.fuentes.append(call.data["source"])


async def _setup(hass: HomeAssistant) -> Televisor:
    data = _paquete()
    for componente in ("input_boolean", "automation", "script"):
        assert await async_setup_component(
            hass, componente, {componente: data[componente]}
        )
    entry = MockConfigEntry(domain="webostv", title="webostv")
    entry.add_to_hass(hass)
    er.async_get(hass).async_get_or_create(
        "media_player",
        "webostv",
        "tv-sala",
        config_entry=entry,
        suggested_object_id="sala",
    )
    hass.states.async_set(
        TELE, "on", {"friendly_name": "TV sala", "supported_features": 0}
    )
    tele = Televisor()
    hass.services.async_register("webostv", "button", tele.boton)
    hass.services.async_register("webostv", "command", tele.comando)
    hass.services.async_register("media_player", "select_source", tele.fuente)
    return tele


async def _llamar(hass: HomeAssistant, script: str, datos: dict) -> dict:
    respuesta = await hass.services.async_call(
        "script", script, datos, blocking=True, return_response=True
    )
    await hass.async_block_till_done()
    return respuesta


async def test_el_boton_permitido_llega_al_televisor_una_vez(
    hass: HomeAssistant,
) -> None:
    tele = await _setup(hass)
    respuesta = await _llamar(
        hass,
        "asistente_tele_boton",
        {"entidad": TELE, "boton": "ENTER", "veces": 1},
    )

    assert respuesta == {
        "resultado": "listo",
        "boton": "ENTER",
        "pulsaciones": 1,
        "motivo": "",
    }
    assert [boton["button"] for boton in tele.botones] == ["ENTER"]


async def test_un_boton_fuera_de_la_lista_no_sale_del_script(
    hass: HomeAssistant,
) -> None:
    tele = await _setup(hass)
    respuesta = await _llamar(
        hass,
        "asistente_tele_boton",
        {"entidad": TELE, "boton": "POWER"},
    )

    assert tele.botones == []
    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "boton no permitido"


async def test_mas_de_diez_pulsaciones_se_rechazan(hass: HomeAssistant) -> None:
    tele = await _setup(hass)
    respuesta = await _llamar(
        hass,
        "asistente_tele_boton",
        {"entidad": TELE, "boton": "UP", "veces": 11},
    )

    assert tele.botones == []
    assert respuesta["motivo"] == "veces fuera del rango 1 a 10"


async def test_abrir_una_app_elige_la_fuente_existente(hass: HomeAssistant) -> None:
    tele = await _setup(hass)
    hass.states.async_set(
        TELE,
        "on",
        {"friendly_name": "TV sala", "source_list": ["Netflix", "YouTube"]},
    )
    respuesta = await _llamar(
        hass,
        "asistente_tele_abrir",
        {"entidad": TELE, "nombre": "YouTube"},
    )

    assert tele.fuentes == ["YouTube"]
    assert respuesta == {
        "resultado": "listo",
        "fuente": "YouTube",
        "motivo": "",
        "candidatos": [],
    }


async def _abrir_youtube(
    hass: HomeAssistant, datos: dict, *, encendida: bool = True
) -> tuple[Televisor, asyncio.Task]:
    """Lanza el script y vuelve cuando ya pidió abrir la app."""
    tele = await _setup(hass)
    atributos = {"friendly_name": "TV sala", "source": "YouTube"}
    hass.states.async_set(TELE, "on" if encendida else "off", atributos)
    lanzada = asyncio.Event()

    async def comando(call: ServiceCall) -> None:
        await tele.comando(call)
        lanzada.set()

    async def encender(call: ServiceCall) -> None:
        hass.states.async_set(TELE, "on", atributos)

    hass.services.async_register("webostv", "command", comando)
    hass.services.async_register("media_player", "turn_on", encender)
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {"entidad": TELE, "busqueda": "gatitos", **datos},
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    async with asyncio.timeout(5):
        await lanzada.wait()
    for _ in range(50):
        await asyncio.sleep(0)
    return tele, tarea


@pytest.mark.parametrize(
    "datos",
    [{}]
    + [{"espera_perfil": valor} for valor in (None, "abc", True, [5], -1, 21, 0)],
    ids=repr,
)
@pytest.mark.parametrize("encendida", [True, False], ids=["encendida", "apagada"])
async def test_youtube_sin_una_espera_valida_no_pulsa_nada(
    hass: HomeAssistant, datos: dict, encendida: bool
) -> None:
    tele, tarea = await _abrir_youtube(hass, datos, encendida=encendida)

    assert tarea.done()
    assert tarea.result()["resultado"] == "listo"
    assert tele.botones == []


@pytest.mark.parametrize(
    ("espera", "encendida", "segundos"),
    [(1, True, 1), (5, True, 5), ("5", True, 5), (20, True, 20), (5, False, 8)],
)
async def test_youtube_con_espera_pulsa_enter_al_cumplirse(
    hass: HomeAssistant,
    freezer: FrozenDateTimeFactory,
    espera: object,
    encendida: bool,
    segundos: int,
) -> None:
    tele, tarea = await _abrir_youtube(
        hass, {"espera_perfil": espera}, encendida=encendida
    )

    freezer.tick(segundos - 1)
    async_fire_time_changed(hass)
    for _ in range(50):
        await asyncio.sleep(0)
    assert tele.botones == []

    freezer.tick(1.5)
    async_fire_time_changed(hass)
    async with asyncio.timeout(5):
        await tarea
    assert [boton["button"] for boton in tele.botones] == ["ENTER"]
