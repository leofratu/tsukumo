"""Pruebas del paquete asistente.yaml: contadores, tope y aviso de Control."""

from __future__ import annotations


import pytest
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from paquetes import cargar, paquete

PAQUETE = paquete("asistente.yaml")


def _paquete() -> dict:
    return cargar(PAQUETE)


class Avisos:
    """Captura los avisos que el script manda a notify.asistente_aviso."""

    def __init__(self) -> None:
        self.mensajes: list[str] = []
        self.titulos: list[str] = []

    async def aviso(self, call: ServiceCall) -> None:
        self.titulos.append(call.data["title"])
        self.mensajes.append(call.data["message"])


async def _setup(hass: HomeAssistant) -> Avisos:
    data = _paquete()
    for componente in ("input_boolean", "counter", "input_number", "automation", "script"):
        assert await async_setup_component(
            hass, componente, {componente: data[componente]}
        )
    await hass.async_block_till_done()
    avisos = Avisos()
    hass.services.async_register("notify", "asistente_aviso", avisos.aviso)
    return avisos


@pytest.fixture(autouse=True)
async def _apagar_automatizaciones(hass: HomeAssistant):
    """Apaga las automatizaciones para no dejar temporizadores vivos."""
    yield
    for entity_id in list(hass.states.async_entity_ids("automation")):
        await hass.services.async_call(
            "automation", "turn_off", {"entity_id": entity_id}, blocking=True
        )
    await hass.async_block_till_done()


async def test_el_aviso_de_control_nombra_la_entidad_y_su_estado(
    hass: HomeAssistant,
) -> None:
    avisos = await _setup(hass)
    await hass.services.async_call(
        "script",
        "asistente_aviso",
        {"desenlace": "listo", "objetivos": ["input_boolean.asistente_pasivo"]},
        blocking=True,
    )
    await hass.async_block_till_done()

    assert avisos.titulos == ["Tsukumo"]
    assert len(avisos.mensajes) == 1
    assert avisos.mensajes[0].startswith("Lo mandé, pero no pude confirmarlo")
    assert "Estado ahora: Tsukumo modo pasivo:" in avisos.mensajes[0]


async def test_el_aviso_descarta_objetivos_que_no_son_entity_ids(
    hass: HomeAssistant,
) -> None:
    avisos = await _setup(hass)
    await hass.services.async_call(
        "script",
        "asistente_aviso",
        {
            "desenlace": "error",
            "objetivos": [
                "MALA ENTIDAD",
                "light.sala__doble",
                7,
                "input_boolean.asistente_pasivo",
            ],
        },
        blocking=True,
    )
    await hass.async_block_till_done()

    mensaje = avisos.mensajes[0]
    assert "MALA ENTIDAD" not in mensaje
    assert "light.sala__doble" not in mensaje
    assert "Estado ahora: Tsukumo modo pasivo:" in mensaje


async def test_sin_objetivos_ni_texto_el_aviso_pide_revisar(
    hass: HomeAssistant,
) -> None:
    avisos = await _setup(hass)
    await hass.services.async_call(
        "script", "asistente_aviso", {"desenlace": "listo"}, blocking=True
    )
    await hass.async_block_till_done()

    assert avisos.mensajes == [
        "No pude confirmar si se hizo; revisa antes de repetir."
    ]


async def test_el_modo_pasivo_sigue_deshabilitado_al_iniciar(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    entity_id = er.async_get(hass).async_get_entity_id(
        "automation", "automation", "asistente_pasivo"
    )
    assert entity_id is not None
    estado = hass.states.get(entity_id)
    assert estado is not None
    assert estado.state == "off"
    assert hass.states.get("counter.asistente_hoy").state == "0"
    assert hass.states.get("input_boolean.asistente_inicio_listo").state == "off"
