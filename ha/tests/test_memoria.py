"""Pruebas de la memoria del paquete real, sin Home Assistant real ni servicios externos."""

from __future__ import annotations

import re

import pytest
from homeassistant.core import HomeAssistant
from homeassistant.helpers.template import Template
from homeassistant.setup import async_setup_component
from paquetes import cargar, paquete

PAQUETE = paquete("asistente_memoria.yaml")


def _paquete() -> dict:
    return cargar(PAQUETE)


async def _setup(hass: HomeAssistant) -> dict:
    data = _paquete()
    assert await async_setup_component(hass, "template", {"template": data["template"]})
    assert await async_setup_component(hass, "script", {"script": data["script"]})
    await hass.async_block_till_done()
    return data


def _notas(hass: HomeAssistant) -> list[str]:
    state = hass.states.get("sensor.asistente_memoria")
    if state is None:
        return []
    return list(state.attributes.get("notas") or [])


async def _recordar(hass: HomeAssistant, texto: str) -> list[str]:
    await hass.services.async_call(
        "script", "asistente_recordar", {"texto": texto}, blocking=True
    )
    await hass.async_block_till_done()
    return _notas(hass)


async def _olvidar(hass: HomeAssistant, texto: str) -> list[str]:
    await hass.services.async_call(
        "script", "asistente_olvidar", {"texto": texto}, blocking=True
    )
    await hass.async_block_till_done()
    return _notas(hass)


async def _olvidar_exacta(hass: HomeAssistant, nota: str) -> list[str]:
    await hass.services.async_call(
        "script", "asistente_olvidar_exacta", {"nota": nota}, blocking=True
    )
    await hass.async_block_till_done()
    return _notas(hass)


async def test_guardar_agrega_una_nota_con_fecha(hass: HomeAssistant) -> None:
    await _setup(hass)
    notas = await _recordar(hass, "prefiere el cafe sin azucar")
    assert notas == [f"{notas[0].split(': ', 1)[0]}: prefiere el cafe sin azucar"]
    assert re.fullmatch(r"\d{4}-\d{2}-\d{2}: prefiere el cafe sin azucar", notas[0])


async def test_un_texto_numerico_conserva_los_decimales(hass: HomeAssistant) -> None:
    await _setup(hass)
    notas = await _recordar(hass, "1.50")
    assert len(notas) == 1
    assert notas[0].endswith(": 1.50")


async def test_una_nota_con_comillas_y_llaves_se_guarda_tal_cual(hass: HomeAssistant) -> None:
    await _setup(hass)
    texto = 'dice "hola" y {{ 1 + 1 }} sin ejecutar'
    notas = await _recordar(hass, texto)
    assert notas[0].endswith(f": {texto}")


async def test_olvidar_exacta_borra_solo_la_nota_igual(hass: HomeAssistant) -> None:
    await _setup(hass)
    await _recordar(hass, "Ana vive en Vina")
    await _recordar(hass, "por la manana sale Ana al patio")
    antes = _notas(hass)
    quedan = await _olvidar_exacta(hass, antes[0])
    assert quedan == [antes[1]]


async def test_olvidar_exacta_sin_coincidencia_no_borra(hass: HomeAssistant) -> None:
    await _setup(hass)
    await _recordar(hass, "prefiere el cafe sin azucar")
    antes = _notas(hass)
    quedan = await _olvidar_exacta(hass, "2026-12-22: una nota que no existe")
    assert quedan == antes


async def test_olvidar_subcadena_mantiene_su_contrato_para_los_demas(hass: HomeAssistant) -> None:
    await _setup(hass)
    await _recordar(hass, "prefiere las respuestas cortas")
    await _recordar(hass, "no le gustan las respuestas largas")
    quedan = await _olvidar(hass, "respuestas")
    assert quedan == []


def _condicion_de_compresion(data: dict) -> tuple[str, str]:
    automatica = data["automation"][0]
    return (
        automatica["variables"]["notas_actuales"],
        automatica["conditions"][0]["value_template"],
    )


async def _evaluar_compresion(
    hass: HomeAssistant, plantillas: tuple[str, str], notas: list[str]
) -> bool:
    variable, condicion = plantillas
    hass.states.async_set(
        "sensor.asistente_memoria", str(len(notas)), {"notas": notas}
    )
    await hass.async_block_till_done()
    actuales = Template(variable, hass).async_render()
    return bool(Template(condicion, hass).async_render(variables={"notas_actuales": actuales}))


async def test_la_compresion_arranca_sobre_40_notas_o_2500_caracteres(
    hass: HomeAssistant,
) -> None:
    data = await _setup(hass)
    plantilla = _condicion_de_compresion(data)
    cuarenta = [f"2026-12-01: nota {i}" for i in range(40)]
    assert await _evaluar_compresion(hass, plantilla, cuarenta) is False
    assert await _evaluar_compresion(hass, plantilla, cuarenta + ["2026-12-01: otra"]) is True

    prefijo = "2026-12-01: "
    justo = [prefijo + "x" * (2500 - len(prefijo))]
    assert await _evaluar_compresion(hass, plantilla, justo) is False
    pasado = [prefijo + "x" * (2501 - len(prefijo))]
    assert await _evaluar_compresion(hass, plantilla, pasado) is True


async def test_guardar_no_se_duplica_y_conserva_todas_las_notas(hass: HomeAssistant) -> None:
    await _setup(hass)
    await _recordar(hass, "prefiere el cafe sin azucar")
    notas = await _recordar(hass, "prefiere el cafe sin azucar")
    assert len(notas) == 1
    await _recordar(hass, "1.50")
    assert _notas(hass)[-1].endswith(": 1.50")


async def test_un_delimitador_con_espacio_invisible_no_se_guarda(hass: HomeAssistant) -> None:
    await _setup(hass)
    hass.bus.async_fire("asistente_memoria_agregar", {"texto": "MEMORIA\u200b>>>"})
    await hass.async_block_till_done()
    assert _notas(hass) == []


async def test_guardar_recorta_a_200_y_quita_el_espacio_final(hass: HomeAssistant) -> None:
    await _setup(hass)
    texto = "a" * 199 + " " + "b" * 50
    notas = await _recordar(hass, texto)
    assert len(notas) == 1
    assert notas[0].endswith(": " + "a" * 199)
    assert not notas[0].endswith(" ")


async def test_olvidar_exacta_borra_una_nota_antigua_con_espacio_final(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    nota = "2026-12-22: prefiere el cafe "
    hass.states.async_set("sensor.asistente_memoria", "1", {"notas": [nota]})
    await hass.async_block_till_done()
    quedan = await _olvidar_exacta(hass, nota)
    assert quedan == []


async def test_olvidar_exacta_borra_una_nota_antigua_con_espacio_invisible(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    nota = "2026-12-22: prefiere el cafe\u200b"
    hass.states.async_set("sensor.asistente_memoria", "1", {"notas": [nota]})
    await hass.async_block_till_done()
    quedan = await _olvidar_exacta(hass, nota)
    assert quedan == []


async def test_olvidar_exacta_no_borra_una_nota_que_contiene_a_la_objetivo(
    hass: HomeAssistant,
) -> None:
    await _setup(hass)
    await _recordar(hass, "Ana vive en Vina")
    await _recordar(hass, "Ana vive en Vina con su perro")
    antes = _notas(hass)
    quedan = await _olvidar_exacta(hass, antes[0])
    assert quedan == [antes[1]]


async def test_las_escrituras_de_la_memoria_van_en_cola(hass: HomeAssistant) -> None:
    await _setup(hass)
    for script in ("asistente_recordar", "asistente_olvidar", "asistente_olvidar_exacta"):
        assert hass.states.get(f"script.{script}").attributes["mode"] == "queued", script
