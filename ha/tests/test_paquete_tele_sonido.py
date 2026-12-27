"""Pruebas del script asistente_tele_sonido: devolver el sonido y soltar el altavoz."""

from __future__ import annotations

import asyncio

import pytest
import yaml
from freezegun.api import FrozenDateTimeFactory
from homeassistant.core import HomeAssistant, ServiceCall
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import MockConfigEntry, async_fire_time_changed
from paquetes import paquete

PAQUETE = paquete("asistente_tele.yaml")
TELE = "media_player.sala"
ALTAVOZ = "media_player.parlante_sala"


class Televisor:
    """Registra la salida pedida y la refleja en el estado del televisor."""

    def __init__(self, hass: HomeAssistant, *, refleja: bool = True) -> None:
        self.hass = hass
        self.refleja = refleja
        self.salidas: list[str] = []
        self.llamada = asyncio.Event()

    async def salida(self, call: ServiceCall) -> None:
        valor = call.data["sound_output"]
        self.salidas.append(valor)
        self.llamada.set()
        if self.refleja:
            self.hass.states.async_set(
                TELE,
                "on",
                {
                    "friendly_name": "TV sala",
                    "sound_output": valor,
                    "volume_level": 0.5,
                },
            )


class Parlante:
    def __init__(self) -> None:
        self.fuentes: list[tuple[str, str]] = []

    async def fuente(self, call: ServiceCall) -> None:
        entidad = call.data["entity_id"]
        if isinstance(entidad, list):
            entidad = entidad[0]
        self.fuentes.append((entidad, call.data["source"]))


async def _setup(
    hass: HomeAssistant,
    *,
    estado: str = "on",
    salida: str = "bt_soundbar",
    refleja: bool = True,
    parlante_roto: bool = False,
) -> tuple[Televisor, Parlante]:
    data = yaml.safe_load(PAQUETE.read_text(encoding="utf-8"))
    for componente in ("input_boolean", "input_text", "automation", "script"):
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
        TELE,
        estado,
        {"friendly_name": "TV sala", "sound_output": salida, "volume_level": 0.5},
    )
    hass.states.async_set(
        ALTAVOZ, "on", {"friendly_name": "Parlante sala", "source": "TV Sala[Audio]"}
    )
    tele = Televisor(hass, refleja=refleja)
    parlante = Parlante()
    hass.services.async_register("webostv", "select_sound_output", tele.salida)

    async def seleccionar(call: ServiceCall) -> None:
        if parlante_roto:
            raise HomeAssistantError("el parlante no responde")
        await parlante.fuente(call)

    hass.services.async_register("media_player", "select_source", seleccionar)
    return tele, parlante


async def _llamar(hass: HomeAssistant, datos: dict) -> dict:
    respuesta = await hass.services.async_call(
        "script", "asistente_tele_sonido", datos, blocking=True, return_response=True
    )
    await hass.async_block_till_done()
    return respuesta


async def test_por_defecto_devuelve_el_sonido_a_la_tele_y_desconecta_el_altavoz(
    hass: HomeAssistant,
) -> None:
    tele, parlante = await _setup(hass)
    respuesta = await _llamar(hass, {"entidad": TELE, "altavoz": ALTAVOZ})

    assert tele.salidas == ["tv_speaker"]
    assert parlante.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert respuesta == {
        "resultado": "listo",
        "salida_sonido": "tv_speaker",
        "motivo": "",
    }


async def test_respeta_la_salida_pedida_y_sin_altavoz_no_toca_el_parlante(
    hass: HomeAssistant,
) -> None:
    tele, parlante = await _setup(hass)
    respuesta = await _llamar(
        hass, {"entidad": TELE, "salida_sonido": "external_speaker"}
    )

    assert tele.salidas == ["external_speaker"]
    assert parlante.fuentes == []
    assert respuesta["resultado"] == "listo"
    assert respuesta["salida_sonido"] == "external_speaker"


async def test_una_salida_desconocida_no_toca_la_tele(hass: HomeAssistant) -> None:
    tele, parlante = await _setup(hass)
    respuesta = await _llamar(
        hass, {"entidad": TELE, "salida_sonido": "hdmi", "altavoz": ALTAVOZ}
    )

    assert tele.salidas == [] and parlante.fuentes == []
    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "salida de sonido no permitida"


async def test_una_tele_apagada_no_se_enciende_ni_cambia_la_salida(
    hass: HomeAssistant,
) -> None:
    tele, parlante = await _setup(hass, estado="off")
    respuesta = await _llamar(hass, {"entidad": TELE, "altavoz": ALTAVOZ})

    assert tele.salidas == [] and parlante.fuentes == []
    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "el televisor no esta encendido"


async def test_no_dice_listo_si_la_tele_no_refleja_el_cambio(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    tele, _parlante = await _setup(hass, refleja=False)
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_sonido",
            {"entidad": TELE},
            blocking=True,
            return_response=True,
        ),
        "sonido",
    )
    async with asyncio.timeout(5):
        await tele.llamada.wait()
    for _ in range(50):
        await asyncio.sleep(0)
    freezer.tick(6)
    async_fire_time_changed(hass)
    async with asyncio.timeout(5):
        respuesta = await tarea

    assert tele.salidas == ["tv_speaker"]
    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "no pude confirmar el cambio de sonido"


async def test_un_fallo_del_parlante_no_anula_el_cambio_de_salida(
    hass: HomeAssistant,
) -> None:
    tele, _parlante = await _setup(hass, parlante_roto=True)
    respuesta = await _llamar(hass, {"entidad": TELE, "altavoz": ALTAVOZ})

    assert tele.salidas == ["tv_speaker"]
    assert respuesta["resultado"] == "listo"
    assert respuesta["salida_sonido"] == "tv_speaker"


async def test_devuelve_la_salida_previa_guardada_en_el_ayudante(
    hass: HomeAssistant,
) -> None:
    tele, parlante = await _setup(hass)
    hass.states.async_set(
        "input_text.asistente_tele_conexion",
        f"{TELE}|{ALTAVOZ}|external_arc|1|0",
    )
    await hass.async_block_till_done()

    respuesta = await _llamar(hass, {"entidad": TELE, "altavoz": ALTAVOZ})

    assert tele.salidas == ["external_arc"]
    assert parlante.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert respuesta["salida_sonido"] == "external_arc"
    assert hass.states.get("input_text.asistente_tele_conexion").state == ""


async def test_salida_explicita_gana_sobre_la_previa_guardada(
    hass: HomeAssistant,
) -> None:
    tele, _parlante = await _setup(hass)
    hass.states.async_set(
        "input_text.asistente_tele_conexion",
        f"{TELE}|{ALTAVOZ}|external_arc|1|0",
    )
    await hass.async_block_till_done()

    respuesta = await _llamar(
        hass, {"entidad": TELE, "salida_sonido": "tv_speaker"}
    )

    assert tele.salidas == ["tv_speaker"]
    assert respuesta["salida_sonido"] == "tv_speaker"


@pytest.mark.parametrize(
    "guardado",
    [
        f"{TELE}|{ALTAVOZ}",
        f"{TELE}|{ALTAVOZ}|hdmi|1|0",
        "no es una conexion",
        "",
    ],
)
async def test_un_ayudante_viejo_o_corrupto_no_rompe_el_sonido(
    hass: HomeAssistant, guardado: str
) -> None:
    tele, parlante = await _setup(hass)
    hass.states.async_set("input_text.asistente_tele_conexion", guardado)
    await hass.async_block_till_done()

    respuesta = await _llamar(hass, {"entidad": TELE, "altavoz": ALTAVOZ})

    assert tele.salidas == ["tv_speaker"]
    assert parlante.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert respuesta["resultado"] == "listo"
    assert respuesta["salida_sonido"] == "tv_speaker"


async def test_si_la_tele_no_confirma_no_suelta_el_altavoz_ni_borra_el_ayudante(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    tele, parlante = await _setup(hass, refleja=False)
    guardado = f"{TELE}|{ALTAVOZ}|external_arc|1|0"
    hass.states.async_set("input_text.asistente_tele_conexion", guardado)
    await hass.async_block_till_done()
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_sonido",
            {"entidad": TELE, "altavoz": ALTAVOZ},
            blocking=True,
            return_response=True,
        ),
        "sonido",
    )
    async with asyncio.timeout(5):
        await tele.llamada.wait()
    for _ in range(50):
        await asyncio.sleep(0)
    freezer.tick(6)
    async_fire_time_changed(hass)
    async with asyncio.timeout(5):
        respuesta = await tarea

    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "no pude confirmar el cambio de sonido"
    assert tele.salidas == ["external_arc"]
    assert parlante.fuentes == []
    assert hass.states.get("input_text.asistente_tele_conexion").state == guardado


async def test_no_borra_el_ayudante_de_otra_tele(
    hass: HomeAssistant,
) -> None:
    tele, parlante = await _setup(hass)
    guardado = f"media_player.otra|{ALTAVOZ}|external_arc|1|0"
    hass.states.async_set("input_text.asistente_tele_conexion", guardado)
    await hass.async_block_till_done()

    respuesta = await _llamar(hass, {"entidad": TELE, "salida_sonido": "tv_speaker"})

    assert respuesta["resultado"] == "listo"
    assert tele.salidas == ["tv_speaker"]
    assert parlante.fuentes == []
    assert hass.states.get("input_text.asistente_tele_conexion").state == guardado
