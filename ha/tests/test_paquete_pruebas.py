"""Pruebas del paquete asistente_pruebas: entidades ficticias apagadas al iniciar."""

from __future__ import annotations


import yaml
from homeassistant.core import HomeAssistant
from homeassistant.setup import async_setup_component
from paquetes import paquete

PAQUETE = paquete("asistente_pruebas.yaml")

ENTIDADES = [
    "input_boolean.prueba_luz_living",
    "input_boolean.prueba_luz_cocina",
    "input_boolean.prueba_luz_dormitorio",
    "input_boolean.prueba_computador",
]


async def _setup(hass: HomeAssistant) -> None:
    data = yaml.safe_load(PAQUETE.read_text(encoding="utf-8"))
    assert await async_setup_component(
        hass, "input_boolean", {"input_boolean": data["input_boolean"]}
    )
    await hass.async_block_till_done()


async def test_las_cuatro_entidades_ficticias_arrancan_apagadas(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    for entidad in ENTIDADES:
        assert hass.states.get(entidad) is not None
        assert hass.states.get(entidad).state == "off"


async def test_encender_una_no_toca_a_las_demas(hass: HomeAssistant) -> None:
    await _setup(hass)
    await hass.services.async_call(
        "input_boolean",
        "turn_on",
        {"entity_id": "input_boolean.prueba_luz_cocina"},
        blocking=True,
    )
    await hass.async_block_till_done()
    assert hass.states.get("input_boolean.prueba_luz_cocina").state == "on"
    for entidad in ENTIDADES:
        if entidad != "input_boolean.prueba_luz_cocina":
            assert hass.states.get(entidad).state == "off"


async def test_el_paquete_no_crea_entidades_fuera_de_su_lista(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    await hass.services.async_call(
        "input_boolean",
        "turn_on",
        {"entity_id": "input_boolean.prueba_luz_garage"},
        blocking=True,
    )
    await hass.async_block_till_done()
    assert hass.states.get("input_boolean.prueba_luz_garage") is None
