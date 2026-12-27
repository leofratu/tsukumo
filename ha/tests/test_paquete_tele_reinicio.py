"""Pruebas del paquete asistente_tele_reinicio: apagar, esperar y encender."""

from __future__ import annotations

import asyncio
from datetime import timedelta

import yaml
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import (
    MockConfigEntry,
    async_fire_time_changed,
)
from paquetes import paquete

PAQUETE = paquete("asistente_tele_reinicio.yaml")
TELE = "media_player.sala"


class Televisor:
    """Enciende y apaga el estado simulado."""

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass
        self.apagados = 0
        self.encendidos = 0

    async def apagar(self, call: ServiceCall) -> None:
        self.apagados += 1
        self.hass.states.async_set(TELE, "off", {"friendly_name": "TV sala"})

    async def encender(self, call: ServiceCall) -> None:
        self.encendidos += 1
        self.hass.states.async_set(TELE, "on", {"friendly_name": "TV sala"})


async def _setup(hass: HomeAssistant) -> Televisor:
    data = yaml.safe_load(PAQUETE.read_text(encoding="utf-8"))
    assert await async_setup_component(hass, "script", {"script": data["script"]})
    entry = MockConfigEntry(domain="webostv", title="webostv")
    entry.add_to_hass(hass)
    registro = er.async_get(hass)
    registro.async_get_or_create(
        "media_player",
        "webostv",
        "tv-sala",
        config_entry=entry,
        suggested_object_id="sala",
    )
    registro.async_get_or_create(
        "media_player", "otra", "tv-otra", suggested_object_id="otra"
    )
    hass.states.async_set(TELE, "on", {"friendly_name": "TV sala"})
    hass.states.async_set("media_player.otra", "on", {"friendly_name": "Otra"})
    await hass.async_block_till_done()
    tele = Televisor(hass)
    hass.services.async_register("media_player", "turn_off", tele.apagar)
    hass.services.async_register("media_player", "turn_on", tele.encender)
    return tele


async def _avanzar(hass: HomeAssistant, freezer, segundos: int) -> None:
    freezer.tick(timedelta(seconds=segundos))
    async_fire_time_changed(hass)
    await hass.async_block_till_done()


async def test_el_reinicio_apaga_espera_y_vuelve_a_encender(
    hass: HomeAssistant, freezer
) -> None:
    tele = await _setup(hass)
    tarea = asyncio.create_task(
        hass.services.async_call(
            "script",
            "tele_reiniciar",
            {"entidad": TELE},
            blocking=True,
            return_response=True,
        )
    )
    await hass.async_block_till_done()
    assert tele.apagados == 1
    assert hass.states.get(TELE).state == "off"

    await _avanzar(hass, freezer, 8)
    respuesta = await tarea

    assert tele.encendidos >= 1
    assert respuesta == {"prendida": True}
    assert hass.states.get(TELE).state == "on"


async def test_una_entidad_que_no_es_webos_no_se_reinicia(
    hass: HomeAssistant, freezer
) -> None:
    tele = await _setup(hass)
    respuesta = await hass.services.async_call(
        "script",
        "tele_reiniciar",
        {"entidad": "media_player.otra"},
        blocking=True,
        return_response=True,
    )

    assert tele.apagados == 0
    assert tele.encendidos == 0
    assert respuesta == {"prendida": False}
    assert hass.states.get("media_player.otra").state == "on"


async def _correr(hass: HomeAssistant, freezer, segundos: int) -> None:
    """Avanza el reloj y deja correr al script, que vive en la tarea del llamador.

    async_block_till_done no sirve aquí: no lo espera tras un delay y se queda
    esperándolo cuando está en un wait_template.
    """
    freezer.tick(timedelta(seconds=segundos))
    async_fire_time_changed(hass)
    for _ in range(100):
        await asyncio.sleep(0)


def _reiniciar(hass: HomeAssistant) -> asyncio.Task:
    return asyncio.create_task(
        hass.services.async_call(
            "script",
            "tele_reiniciar",
            {"entidad": TELE},
            blocking=True,
            return_response=True,
        )
    )


async def test_no_vuelve_a_encender_antes_de_ocho_segundos(
    hass: HomeAssistant, freezer
) -> None:
    tele = await _setup(hass)
    tarea = _reiniciar(hass)
    await hass.async_block_till_done()

    await _correr(hass, freezer, 7)
    assert tele.encendidos == 0

    await _correr(hass, freezer, 1)
    await tarea
    assert tele.encendidos == 1


async def test_si_no_enciende_lo_intenta_quince_veces(
    hass: HomeAssistant, freezer
) -> None:
    tele = await _setup(hass)

    async def sin_efecto(call: ServiceCall) -> None:
        tele.encendidos += 1

    hass.services.async_register("media_player", "turn_on", sin_efecto)
    tarea = _reiniciar(hass)
    await hass.async_block_till_done()

    # La espera inicial, quince intentos de 4 s y la espera final de 8 s.
    for segundos in [8, *[4] * 15, 8]:
        await _correr(hass, freezer, segundos)

    assert tele.encendidos == 15
    assert tarea.done()
    assert tarea.result() == {"prendida": False}
