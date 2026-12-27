"""Pruebas del paquete asistente_recordatorios: aviso al teléfono desde Core."""

from __future__ import annotations

import pathlib

import pytest
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import HomeAssistantError
from homeassistant.setup import async_setup_component
from paquetes import cargar, paquete

HA_DIR = pathlib.Path(__file__).resolve().parents[1]
PACKAGE = cargar(paquete("asistente_recordatorios.yaml"))
SCRIPT = "asistente_recordatorio_aviso"
TELEFONO = "notify.iphone"


def _script() -> dict:
    assert isinstance(PACKAGE["script"], dict)
    return PACKAGE["script"][SCRIPT]


def _pasos_con_accion(script: dict) -> list[dict]:
    return [paso for paso in script["sequence"] if "action" in paso]


async def _montar(hass: HomeAssistant, enviar) -> None:
    hass.services.async_register("notify", "send_message", enviar)
    assert await async_setup_component(hass, "http", {})
    assert await async_setup_component(hass, "api", {})
    assert await async_setup_component(hass, "script", {"script": PACKAGE["script"]})


def test_el_destino_vive_en_un_solo_lugar_del_paquete() -> None:
    texto = (paquete("asistente_recordatorios.yaml")).read_text(encoding="utf-8")
    assert texto.count("telefono: !secret asistente_telefono") == 1
    acciones = [
        paso
        for paso in _script()["sequence"]
        if paso.get("action") == "notify.send_message"
    ]
    assert len(acciones) == 1


def test_el_script_solo_recibe_el_mensaje_y_duda_si_falta_el_telefono() -> None:
    script = _script()
    assert list(script["fields"]) == ["mensaje"]
    acciones = _pasos_con_accion(script)
    assert acciones[0]["action"] == "notify.send_message"
    assert acciones[0]["target"]["entity_id"] == "{{ telefono }}"
    assert acciones[0]["data"]["message"] == "{{ mensaje }}"
    condiciones = script["sequence"][1]
    assert "unavailable" in condiciones["if"][0]["value_template"]


def test_la_respuesta_de_entrega_va_despues_del_notify() -> None:
    script = _script()
    acciones = _pasos_con_accion(script)
    assert acciones[0]["action"] == "notify.send_message"
    positivos = [
        paso for paso in script["sequence"] if "stop" in paso and "error" not in paso
    ]
    assert positivos, "el script debe devolver una respuesta explícita de entrega"
    assert "response_variable" in positivos[0]
    indice_notify = script["sequence"].index(acciones[0])
    indice_respuesta = script["sequence"].index(positivos[0])
    assert indice_respuesta > indice_notify
    # La respuesta se arma con `entregado: true` y no con una cadena vacía.
    texto = (paquete("asistente_recordatorios.yaml")).read_text(encoding="utf-8")
    assert "entregado: true" in texto


async def _no_entrego(respuesta) -> bool:
    if respuesta.status != 200:
        return True
    cuerpo = await respuesta.json()
    service_response = cuerpo.get("service_response")
    return not (
        isinstance(service_response, dict)
        and service_response.get("entregado") is True
    )


async def test_el_texto_llega_como_dato_y_no_se_interpreta_como_plantilla(
    hass: HomeAssistant,
) -> None:
    llamadas: list[dict] = []

    async def _enviar(call) -> None:  # noqa: ANN001
        llamadas.append(dict(call.data))

    await _montar(hass, _enviar)
    hass.states.async_set(TELEFONO, "ok")
    raro = '{{ 7 * 7 }}\n"comillas" y \\ llaves'
    respuesta = await hass.services.async_call(
        "script",
        SCRIPT,
        {"mensaje": raro},
        blocking=True,
        return_response=True,
    )
    assert len(llamadas) == 1
    assert llamadas[0]["message"] == raro
    assert llamadas[0]["title"] == "Tsukumo"
    assert respuesta["entregado"] is True


async def test_rest_confirma_la_entrega_cuando_el_notify_funciona(
    hass: HomeAssistant, hass_client
) -> None:
    llamadas: list[dict] = []

    async def _enviar(call) -> None:  # noqa: ANN001
        llamadas.append(dict(call.data))

    await _montar(hass, _enviar)
    hass.states.async_set(TELEFONO, "ok")
    client = await hass_client()
    async with client.post(
        f"/api/services/script/{SCRIPT}?return_response",
        json={"mensaje": "Alarma «despertar» de las 07:00."},
    ) as respuesta:
        cuerpo_texto = await respuesta.text()
        assert respuesta.status == 200, cuerpo_texto
        cuerpo = __import__("json").loads(cuerpo_texto)
    assert cuerpo["service_response"]["entregado"] is True
    assert llamadas[0]["message"] == "Alarma «despertar» de las 07:00."


async def test_rest_falla_si_la_entidad_del_telefono_no_existe(
    hass: HomeAssistant, hass_client
) -> None:
    llamadas: list[dict] = []

    async def _enviar(call) -> None:  # noqa: ANN001
        llamadas.append(dict(call.data))

    await _montar(hass, _enviar)
    client = await hass_client()
    async with client.post(
        f"/api/services/script/{SCRIPT}?return_response",
        json={"mensaje": "hola"},
    ) as respuesta:
        assert await _no_entrego(respuesta)
    assert llamadas == []


async def test_rest_falla_si_la_entidad_del_telefono_esta_unavailable(
    hass: HomeAssistant, hass_client
) -> None:
    llamadas: list[dict] = []

    async def _enviar(call) -> None:  # noqa: ANN001
        llamadas.append(dict(call.data))

    await _montar(hass, _enviar)
    hass.states.async_set(TELEFONO, "unavailable")
    client = await hass_client()
    async with client.post(
        f"/api/services/script/{SCRIPT}?return_response",
        json={"mensaje": "hola"},
    ) as respuesta:
        assert await _no_entrego(respuesta)
    assert llamadas == []


async def test_rest_falla_si_la_accion_de_notify_da_error(
    hass: HomeAssistant, hass_client
) -> None:
    async def _enviar(call) -> None:  # noqa: ANN001
        raise HomeAssistantError("el push falló")

    await _montar(hass, _enviar)
    hass.states.async_set(TELEFONO, "ok")
    client = await hass_client()
    async with client.post(
        f"/api/services/script/{SCRIPT}?return_response",
        json={"mensaje": "hola"},
    ) as respuesta:
        assert await _no_entrego(respuesta)
