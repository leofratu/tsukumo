"""Pruebas del paquete asistente_volumen: ajuste verificado del volumen."""

from __future__ import annotations


import yaml
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import MockConfigEntry
from paquetes import paquete

PAQUETE = paquete("asistente_volumen.yaml")
TELE = "media_player.sala"


class Televisor:
    """Aplica los cambios de volumen al estado simulado."""

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass
        self.volumenes: list[float] = []

    async def volumen(self, call: ServiceCall) -> None:
        nivel = float(call.data["volume_level"])
        self.volumenes.append(nivel)
        self.hass.states.async_set(
            TELE, "on", {"friendly_name": "TV sala", "volume_level": nivel}
        )


async def _setup(hass: HomeAssistant, volumen: float = 0.5) -> Televisor:
    data = yaml.safe_load(PAQUETE.read_text(encoding="utf-8"))
    assert await async_setup_component(hass, "script", {"script": data["script"]})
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
        TELE, "on", {"friendly_name": "TV sala", "volume_level": volumen}
    )
    await hass.async_block_till_done()
    tele = Televisor(hass)
    hass.services.async_register("media_player", "volume_set", tele.volumen)
    return tele


async def _volumen(hass: HomeAssistant, **datos) -> dict:
    respuesta = await hass.services.async_call(
        "script", "asistente_volumen", datos, blocking=True, return_response=True
    )
    await hass.async_block_till_done()
    return respuesta


async def test_un_nivel_absoluto_se_escribe_y_se_verifica(
    hass: HomeAssistant,
) -> None:
    tele = await _setup(hass)
    respuesta = await _volumen(hass, entidad=TELE, nivel=40)

    assert tele.volumenes == [0.4]
    assert respuesta["resultado"] == "listo"
    assert respuesta["nivel"] == 40
    assert respuesta["objetivo"] == 40
    assert respuesta["motivo"] == "ok"


async def test_un_cambio_relativo_parte_del_nivel_real(hass: HomeAssistant) -> None:
    tele = await _setup(hass, volumen=0.5)
    respuesta = await _volumen(hass, entidad=TELE, cambio=-10)

    assert tele.volumenes == [0.4]
    assert respuesta["resultado"] == "listo"
    assert respuesta["objetivo"] == 40


async def test_un_nivel_que_no_es_numero_se_rechaza_sin_tocar_el_televisor(
    hass: HomeAssistant,
) -> None:
    tele = await _setup(hass)
    respuesta = await _volumen(hass, entidad=TELE, nivel="alto")

    assert tele.volumenes == []
    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "entrada_invalida"
