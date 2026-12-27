"""Pruebas de conectar altavoz, cambiarlo y devolver el sonido al salir de YouTube."""

from __future__ import annotations

import asyncio
from datetime import timedelta

import pytest
import yaml
from freezegun.api import FrozenDateTimeFactory
from homeassistant.core import HomeAssistant, ServiceCall, State
from homeassistant.helpers import entity_registry as er
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import (
    MockConfigEntry,
    async_fire_time_changed,
    mock_restore_cache,
)
from paquetes import paquete

PAQUETE = paquete("asistente_tele.yaml")
TELE = "media_player.sala"
ALTAVOZ = "media_player.parlante_sala"
OTRO = "media_player.parlante_otro"
FUENTE = "TV Sala[Audio]"
AYUDANTE = "input_text.asistente_tele_conexion"


def _conexion(
    altavoz: str = ALTAVOZ,
    *,
    previa: str = "",
    visto: int = 0,
    apagada: int = 0,
) -> str:
    return f"{TELE}|{altavoz}|{previa}|{visto}|{apagada}"


class Hogar:
    """Televisor y altavoces simulados que reflejan los estados."""

    def __init__(self, hass: HomeAssistant) -> None:
        self.hass = hass
        self.salidas: list[str] = []
        self.fuentes: list[tuple[str, str]] = []
        self.comandos: list[dict] = []
        self.botones: list[str] = []
        self.encendidos = 0
        self.enciende = True
        self.bloqueo: asyncio.Event | None = None
        self.bloqueo_fuente: asyncio.Event | None = None
        self.bloqueo_salida: asyncio.Event | None = None
        self.refleja = True
        self.fuentes_rotas: set[str] = set()
        self.fuente_comando = "YouTube"

    def _cambiar_tv(self, **cambios: object) -> None:
        actual = self.hass.states.get(TELE)
        attrs = dict(actual.attributes) if actual else {}
        attrs.update(cambios)
        estado = attrs.pop("_estado", actual.state if actual else "on")
        self.hass.states.async_set(TELE, estado, attrs)

    async def salida(self, call: ServiceCall) -> None:
        valor = call.data["sound_output"]
        self.salidas.append(valor)
        if self.bloqueo_salida is not None:
            await self.bloqueo_salida.wait()
        if self.refleja:
            self._cambiar_tv(sound_output=valor)

    async def fuente(self, call: ServiceCall) -> None:
        entidad = call.data["entity_id"]
        if isinstance(entidad, list):
            entidad = entidad[0]
        destino = call.data["source"]
        self.fuentes.append((entidad, destino))
        if self.bloqueo_fuente is not None:
            await self.bloqueo_fuente.wait()
        if entidad in self.fuentes_rotas:
            return
        actual = self.hass.states.get(entidad)
        if actual is not None:
            attrs = dict(actual.attributes)
            attrs["source"] = destino
            self.hass.states.async_set(entidad, actual.state, attrs)

    async def comando(self, call: ServiceCall) -> None:
        self.comandos.append(dict(call.data))
        if self.bloqueo is not None:
            await self.bloqueo.wait()
        self._cambiar_tv(source=self.fuente_comando)

    async def boton(self, call: ServiceCall) -> None:
        self.botones.append(str(call.data["button"]))

    async def encender(self, call: ServiceCall) -> None:
        del call
        self.encendidos += 1
        if self.enciende:
            self.hass.states.async_set(
                TELE,
                "on",
                {
                    "friendly_name": "TV sala",
                    "source": "HDMI1",
                    "sound_output": "bt_soundbar",
                    "volume_level": 0.5,
                },
            )


async def _setup(
    hass: HomeAssistant,
    *,
    estado: str = "on",
    fuente: str = "YouTube",
    salida: str = "bt_soundbar",
) -> Hogar:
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
        {
            "friendly_name": "TV sala",
            "source": fuente,
            "sound_output": salida,
            "volume_level": 0.5,
        },
    )
    for altavoz in (ALTAVOZ, OTRO):
        hass.states.async_set(
            altavoz,
            "on",
            {"friendly_name": altavoz, "source": "Local Speaker"},
        )
    hogar = Hogar(hass)
    hass.services.async_register("webostv", "select_sound_output", hogar.salida)
    hass.services.async_register("webostv", "command", hogar.comando)
    hass.services.async_register("webostv", "button", hogar.boton)
    hass.services.async_register("media_player", "select_source", hogar.fuente)
    hass.services.async_register("media_player", "turn_on", hogar.encender)
    await hass.async_block_till_done()
    return hogar


async def _correr(
    hass: HomeAssistant,
    freezer: FrozenDateTimeFactory,
    script: str,
    datos: dict,
    *,
    max_tics: int = 12,
) -> dict:
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script", script, datos, blocking=True, return_response=True
        ),
        script,
    )
    for _ in range(100):
        await asyncio.sleep(0)
    for _ in range(max_tics):
        if tarea.done():
            break
        freezer.tick(timedelta(seconds=1))
        async_fire_time_changed(hass)
        for _ in range(100):
            await asyncio.sleep(0)
    try:
        async with asyncio.timeout(5):
            respuesta = await tarea
    except BaseException:
        tarea.cancel()
        try:
            await tarea
        except asyncio.CancelledError:
            pass
        raise
    await hass.async_block_till_done()
    return respuesta


async def _dejar(hass: HomeAssistant) -> None:
    del hass
    for _ in range(100):
        await asyncio.sleep(0)


async def _avanzar(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory, segundos: int
) -> None:
    freezer.tick(timedelta(seconds=segundos))
    async_fire_time_changed(hass)
    await _dejar(hass)


async def _conectar(
    hass: HomeAssistant,
    freezer: FrozenDateTimeFactory,
    altavoz: str = ALTAVOZ,
    fuente: str = FUENTE,
) -> dict:
    return await _correr(
        hass,
        freezer,
        "asistente_tele_conectar",
        {"entidad": TELE, "altavoz": altavoz, "altavoz_fuente": fuente},
    )


async def _fuente_tv(hass: HomeAssistant, fuente: str | None) -> None:
    attrs = dict(hass.states.get(TELE).attributes)
    attrs.pop("_estado", None)
    if fuente is None:
        attrs.pop("source", None)
    else:
        attrs["source"] = fuente
    hass.states.async_set(TELE, hass.states.get(TELE).state, attrs)
    await _dejar(hass)


async def test_conectar_altavoz_anota_la_conexion_y_cambia_la_salida(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)

    respuesta = await _conectar(hass, freezer)

    assert respuesta == {
        "resultado": "listo",
        "altavoz": ALTAVOZ,
        "salida_sonido": "bt_soundbar",
        "motivo": "",
    }
    assert hogar.fuentes == [(ALTAVOZ, FUENTE)]
    assert hogar.salidas == ["bt_soundbar"]
    assert hass.states.get(AYUDANTE).state == _conexion()
    assert hogar.comandos == []


async def test_conectar_cambia_de_altavoz_y_suelta_el_anterior(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer, ALTAVOZ)
    hogar.fuentes.clear()

    respuesta = await _conectar(hass, freezer, OTRO)

    assert respuesta["resultado"] == "listo"
    assert (ALTAVOZ, "Local Speaker") in hogar.fuentes
    assert (OTRO, FUENTE) in hogar.fuentes
    assert hass.states.get(ALTAVOZ).attributes["source"] == "Local Speaker"
    assert hass.states.get(OTRO).attributes["source"] == FUENTE
    assert hass.states.get(AYUDANTE).state == _conexion(OTRO)


async def test_conectar_enciende_la_tele_apagada_y_conecta_el_altavoz(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, estado="off")

    respuesta = await _conectar(hass, freezer)

    assert hogar.encendidos == 1
    assert respuesta["resultado"] == "listo"
    assert hogar.fuentes == [(ALTAVOZ, FUENTE)]
    assert hogar.salidas == ["bt_soundbar"]
    assert hass.states.get(AYUDANTE).state == _conexion()


async def test_conectar_encendiendo_la_tele_no_dispara_el_retorno(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, estado="off")
    hass.states.async_set(
        AYUDANTE, _conexion(ALTAVOZ, previa="external_arc", apagada=1)
    )
    await _dejar(hass)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    respuesta = await _conectar(hass, freezer, OTRO)

    assert hogar.encendidos == 1
    assert respuesta["resultado"] == "listo"
    await _avanzar(hass, freezer, 10)

    assert hogar.salidas == ["bt_soundbar"]
    assert (ALTAVOZ, "Local Speaker") in hogar.fuentes
    assert hogar.fuentes[-1] == (OTRO, FUENTE)
    assert hass.states.get(AYUDANTE).state == _conexion(
        OTRO, previa="external_arc"
    )
    assert hass.states.get(OTRO).attributes["source"] == FUENTE


async def test_conectar_rechaza_un_altavoz_invalido_sin_tocar_nada(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)

    respuesta = await _correr(
        hass,
        freezer,
        "asistente_tele_conectar",
        {"entidad": TELE, "altavoz": "media_player.", "altavoz_fuente": FUENTE},
    )

    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "falta altavoz o fuente"
    assert hogar.fuentes == [] and hogar.salidas == []
    assert hass.states.get(AYUDANTE).state in ("unknown", "")


async def test_youtube_con_altavoz_anota_la_conexion_y_cambia_de_altavoz(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1")
    await _conectar(hass, freezer, ALTAVOZ, FUENTE)
    await _fuente_tv(hass, "HDMI1")
    hogar.fuentes.clear()

    respuesta = await _correr(
        hass,
        freezer,
        "asistente_tele_youtube",
        {
            "entidad": TELE,
            "busqueda": "gatitos",
            "altavoz": OTRO,
            "altavoz_fuente": FUENTE,
        },
    )

    assert respuesta["resultado"] == "listo"
    assert (ALTAVOZ, "Local Speaker") in hogar.fuentes
    assert (OTRO, FUENTE) in hogar.fuentes
    assert hass.states.get(AYUDANTE).state == _conexion(OTRO, visto=1)
    assert hogar.comandos


async def test_youtube_sin_altavoz_no_anota_conexion_ni_toca_parlantes(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1")
    await _fuente_tv(hass, "HDMI1")

    respuesta = await _correr(
        hass,
        freezer,
        "asistente_tele_youtube",
        {"entidad": TELE, "busqueda": "gatitos"},
    )

    assert respuesta["resultado"] == "listo"
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state in ("unknown", "")


async def test_sonido_suelta_el_altavoz_anotado_y_limpia_el_ayudante(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()

    respuesta = await _correr(
        hass, freezer, "asistente_tele_sonido", {"entidad": TELE}
    )

    assert respuesta["resultado"] == "listo"
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_el_ayudante_sobrevive_al_reinicio(
    hass: HomeAssistant,
) -> None:
    mock_restore_cache(
        hass,
        [State(AYUDANTE, f"{TELE}|{ALTAVOZ}")],
    )
    await _setup(hass)

    assert hass.states.get(AYUDANTE).state == f"{TELE}|{ALTAVOZ}"


async def test_al_salir_de_youtube_devuelve_el_sonido_tras_la_espera(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 4)
    assert hogar.salidas == [] and hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(visto=1)

    await _avanzar(hass, freezer, 2)
    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_un_corte_breve_de_estado_o_sin_fuente_no_cuenta_como_salir(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()

    hass.states.async_set(TELE, "unavailable", {})
    await _dejar(hass)
    await _avanzar(hass, freezer, 10)
    hass.states.async_set(TELE, "unknown", {})
    await _dejar(hass)
    await _avanzar(hass, freezer, 10)
    await _fuente_tv(hass, None)
    await _avanzar(hass, freezer, 10)

    assert hogar.salidas == [] and hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(visto=1)

    await _fuente_tv(hass, "YouTube")
    await _avanzar(hass, freezer, 10)
    assert hogar.salidas == [] and hogar.fuentes == []


async def test_si_se_apaga_y_enciende_fuera_de_youtube_devuelve_el_sonido(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()
    hogar.encendidos = 0

    hass.states.async_set(TELE, "off", {"friendly_name": "TV sala"})
    await _dejar(hass)
    await _avanzar(hass, freezer, 8)
    assert hogar.salidas == [] and hogar.fuentes == []

    hass.states.async_set(
        TELE, "on", {"friendly_name": "TV sala", "source": "HDMI1"}
    )
    await _dejar(hass)
    await _avanzar(hass, freezer, 6)

    assert hogar.encendidos == 0
    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_no_toca_una_barra_de_sonido_ajena_sin_conexion_anotada(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 10)

    assert hogar.salidas == [] and hogar.fuentes == []


async def test_conectar_fuera_de_youtube_no_se_devuelve_solo(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1")
    await _fuente_tv(hass, "HDMI1")

    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()
    await _avanzar(hass, freezer, 10)

    assert hogar.salidas == [] and hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion()


async def test_un_pedido_nuevo_de_youtube_a_medio_retorno_no_choca(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 2)

    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {"entidad": TELE, "busqueda": "gatitos"},
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    for _ in range(100):
        await asyncio.sleep(0)
    async with asyncio.timeout(5):
        await tarea
    await _avanzar(hass, freezer, 6)

    assert hogar.salidas == []
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(visto=1)


async def test_un_youtube_en_curso_durante_la_espera_cancela_el_retorno(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 2)
    hogar.bloqueo = asyncio.Event()
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {"entidad": TELE, "busqueda": "gatitos"},
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    for _ in range(100):
        await asyncio.sleep(0)
    await _avanzar(hass, freezer, 6)
    assert hogar.salidas == []
    assert hogar.fuentes == []

    hogar.bloqueo.set()
    async with asyncio.timeout(5):
        await tarea
    await _avanzar(hass, freezer, 6)
    assert hogar.salidas == []
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(visto=1)


async def test_conectar_guarda_la_salida_previa_y_la_conserva_al_cambiar_de_altavoz(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, salida="external_arc")
    await _conectar(hass, freezer)

    assert hogar.salidas == ["bt_soundbar"]
    assert hass.states.get(AYUDANTE).state == _conexion(
        previa="external_arc", visto=1
    )
    hogar.salidas.clear()
    hogar.fuentes.clear()

    await _conectar(hass, freezer, OTRO)

    assert hogar.salidas == ["bt_soundbar"]
    assert hass.states.get(AYUDANTE).state == _conexion(
        OTRO, previa="external_arc"
    )


async def test_el_retorno_automatico_devuelve_la_salida_previa(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, salida="external_arc")
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 6)

    assert hogar.salidas == ["external_arc"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_el_ayudante_con_una_previa_invalida_devuelve_tv_speaker(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    hass.states.async_set(AYUDANTE, _conexion(previa="hdmi", visto=1))
    await _dejar(hass)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 6)

    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]


async def test_un_ayudante_corrupto_no_rompe_la_conexion_ni_el_retorno(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    hass.states.async_set(AYUDANTE, "basura sin formato")
    await _dejar(hass)

    respuesta = await _conectar(hass, freezer)

    assert respuesta["resultado"] == "listo"
    assert hogar.fuentes == [(ALTAVOZ, FUENTE)]
    assert hass.states.get(AYUDANTE).state == _conexion()


async def test_youtube_conecta_el_altavoz_sin_bloquear_y_no_retrasa_el_enter(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1")
    hogar.bloqueo_fuente = asyncio.Event()
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {
                "entidad": TELE,
                "busqueda": "gatitos",
                "altavoz": OTRO,
                "altavoz_fuente": FUENTE,
                "salida_sonido": "bt_soundbar",
                "espera_perfil": 5,
            },
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    for _ in range(100):
        await asyncio.sleep(0)
    try:
        await _avanzar(hass, freezer, 4)
        assert hogar.botones == []
        await _avanzar(hass, freezer, 1)
        assert hogar.botones == ["ENTER"]
        assert hogar.salidas == []

        hogar.bloqueo_fuente.set()
        await _dejar(hass)
        await _avanzar(hass, freezer, 2)
        assert hogar.salidas == ["bt_soundbar"]
        async with asyncio.timeout(5):
            respuesta = await tarea
        assert respuesta["resultado"] == "listo"
    finally:
        hogar.bloqueo_fuente.set()
        if not tarea.done():
            tarea.cancel()


async def test_salir_de_youtube_pasando_por_sin_fuente_luego_devuelve(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    await _fuente_tv(hass, None)
    await _avanzar(hass, freezer, 2)
    assert hogar.salidas == []

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 4)
    assert hogar.salidas == []
    await _avanzar(hass, freezer, 2)

    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_salir_de_youtube_pasando_por_unavailable_luego_devuelve(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    hass.states.async_set(TELE, "unavailable", {})
    await _dejar(hass)
    await _avanzar(hass, freezer, 1)
    hass.states.async_set(
        TELE,
        "on",
        {
            "friendly_name": "TV sala",
            "source": "Netflix",
            "sound_output": "bt_soundbar",
            "volume_level": 0.5,
        },
    )
    await _dejar(hass)
    await _avanzar(hass, freezer, 6)

    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_encender_sin_fuente_y_luego_con_otra_app_devuelve(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    hass.states.async_set(TELE, "off", {"friendly_name": "TV sala"})
    await _dejar(hass)
    await _avanzar(hass, freezer, 8)
    hass.states.async_set(
        TELE,
        "on",
        {
            "friendly_name": "TV sala",
            "sound_output": "bt_soundbar",
            "volume_level": 0.5,
        },
    )
    await _dejar(hass)
    await _avanzar(hass, freezer, 15)

    assert hogar.salidas == []
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(visto=1, apagada=1)

    await _fuente_tv(hass, "HDMI1")
    await _avanzar(hass, freezer, 6)

    assert hogar.salidas == ["tv_speaker"]
    assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
    assert hass.states.get(AYUDANTE).state == ""


async def test_conectar_sin_youtube_y_cambiar_el_volumen_no_devuelve(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="Netflix")
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    hogar._cambiar_tv(volume_level=0.8)
    await _dejar(hass)
    hogar._cambiar_tv(volume_level=0.3, media_title="otra cosa")
    await _dejar(hass)
    await _avanzar(hass, freezer, 10)

    assert hogar.salidas == []
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion()


async def test_el_retorno_se_reevalua_cuando_termina_un_script_nuestro(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass)
    await _conectar(hass, freezer)
    hogar.salidas.clear()
    hogar.fuentes.clear()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 2)
    hogar.bloqueo = asyncio.Event()
    hogar.fuente_comando = "Netflix"
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {"entidad": TELE, "busqueda": "gatitos"},
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    for _ in range(100):
        await asyncio.sleep(0)
    try:
        await _avanzar(hass, freezer, 5)
        assert hogar.salidas == []
        assert hogar.fuentes == []

        hogar.bloqueo.set()
        await _dejar(hass)
        await _avanzar(hass, freezer, 16)
        async with asyncio.timeout(5):
            await tarea
        await _avanzar(hass, freezer, 2)

        assert hogar.salidas == ["tv_speaker"]
        assert hogar.fuentes == [(ALTAVOZ, "Local Speaker")]
        assert hass.states.get(AYUDANTE).state == ""
    finally:
        hogar.bloqueo.set()
        if not tarea.done():
            tarea.cancel()


async def test_un_cambio_de_la_tele_no_cancela_el_retorno_a_mitad(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, salida="external_arc")
    await _conectar(hass, freezer)
    hogar.fuentes.clear()
    hogar.salidas.clear()
    hogar.bloqueo_salida = asyncio.Event()

    await _fuente_tv(hass, "Netflix")
    await _avanzar(hass, freezer, 5)
    assert hogar.salidas == ["external_arc"]

    try:
        await _fuente_tv(hass, "Disney+")
        await _dejar(hass)
        hogar.bloqueo_salida.set()
        await _dejar(hass)
        await _avanzar(hass, freezer, 1)

        assert (ALTAVOZ, "Local Speaker") in hogar.fuentes
        assert hass.states.get(AYUDANTE).state == ""
    finally:
        hogar.bloqueo_salida.set()


async def test_cambiar_de_altavoz_si_el_segundo_falla_devuelve_la_previa(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, salida="external_arc")
    await _conectar(hass, freezer, ALTAVOZ)
    hogar.fuentes.clear()
    hogar.salidas.clear()
    hogar.fuentes_rotas.add(OTRO)

    respuesta = await _conectar(hass, freezer, OTRO)

    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "no pude conectar el altavoz"
    assert hogar.salidas == ["external_arc"]
    assert hass.states.get(TELE).attributes["sound_output"] == "external_arc"
    assert (ALTAVOZ, "Local Speaker") in hogar.fuentes
    assert (OTRO, FUENTE) in hogar.fuentes
    assert hass.states.get(AYUDANTE).state == ""


async def test_si_tampoco_se_confirma_la_previa_el_ayudante_conserva_los_datos(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, salida="external_arc")
    await _conectar(hass, freezer, ALTAVOZ)
    hogar.fuentes.clear()
    hogar.salidas.clear()
    hogar.fuentes_rotas.add(OTRO)
    hogar.refleja = False

    respuesta = await _correr(
        hass,
        freezer,
        "asistente_tele_conectar",
        {"entidad": TELE, "altavoz": OTRO, "altavoz_fuente": FUENTE},
        max_tics=20,
    )

    assert respuesta["resultado"] == "fallo"
    assert hogar.salidas == ["external_arc"]
    assert hass.states.get(TELE).attributes["sound_output"] == "bt_soundbar"
    estado = hass.states.get(AYUDANTE).state
    assert estado.startswith(f"{TELE}|{ALTAVOZ}|external_arc|")


async def _correr_con_tics(
    hass: HomeAssistant,
    freezer: FrozenDateTimeFactory,
    script: str,
    datos: dict,
    *,
    max_tics: int = 16,
) -> tuple[dict, int]:
    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script", script, datos, blocking=True, return_response=True
        ),
        script,
    )
    for _ in range(100):
        await asyncio.sleep(0)
    usados = 0
    while not tarea.done() and usados < max_tics:
        freezer.tick(timedelta(seconds=1))
        async_fire_time_changed(hass)
        for _ in range(100):
            await asyncio.sleep(0)
        usados += 1
    async with asyncio.timeout(5):
        respuesta = await tarea
    await hass.async_block_till_done()
    return respuesta, usados


async def test_youtube_con_altavoz_ya_conectado_a_mano_no_espera(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1", salida="external_arc")
    hass.states.async_set(ALTAVOZ, "on", {"friendly_name": ALTAVOZ, "source": FUENTE})
    await _dejar(hass)

    respuesta, usados = await _correr_con_tics(
        hass,
        freezer,
        "asistente_tele_youtube",
        {
            "entidad": TELE,
            "busqueda": "gatitos",
            "altavoz": ALTAVOZ,
            "altavoz_fuente": FUENTE,
            "salida_sonido": "bt_soundbar",
        },
    )

    assert respuesta["resultado"] == "listo"
    assert usados <= 3
    assert hogar.salidas == ["bt_soundbar"]
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state in ("unknown", "")


async def test_youtube_si_el_altavoz_falla_no_cambia_la_salida_y_lo_informa(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, fuente="HDMI1", salida="external_arc")
    hogar.fuentes_rotas.add(ALTAVOZ)

    respuesta, _usados = await _correr_con_tics(
        hass,
        freezer,
        "asistente_tele_youtube",
        {
            "entidad": TELE,
            "busqueda": "gatitos",
            "altavoz": ALTAVOZ,
            "altavoz_fuente": FUENTE,
            "salida_sonido": "bt_soundbar",
        },
    )

    assert respuesta["resultado"] == "fallo"
    assert respuesta["motivo"] == "no pude conectar el altavoz"
    assert hogar.salidas == []
    assert hogar.comandos
    assert hass.states.get(TELE).attributes["source"] == "YouTube"
    assert (ALTAVOZ, FUENTE) in hogar.fuentes
    assert hass.states.get(AYUDANTE).state in ("unknown", "")


async def test_youtube_limpia_las_marcas_antes_de_encender_la_tele(
    hass: HomeAssistant, freezer: FrozenDateTimeFactory
) -> None:
    hogar = await _setup(hass, estado="off", fuente="HDMI1", salida="external_arc")
    hogar.fuente_comando = "HDMI1"
    hass.states.async_set(
        AYUDANTE, _conexion(ALTAVOZ, previa="external_arc", visto=1, apagada=1)
    )
    await _dejar(hass)

    tarea = hass.async_create_background_task(
        hass.services.async_call(
            "script",
            "asistente_tele_youtube",
            {"entidad": TELE, "video": "dQw4w9WgXcQ"},
            blocking=True,
            return_response=True,
        ),
        "youtube",
    )
    for _ in range(100):
        await asyncio.sleep(0)
    for _ in range(18):
        if tarea.done():
            break
        freezer.tick(timedelta(seconds=1))
        async_fire_time_changed(hass)
        for _ in range(100):
            await asyncio.sleep(0)
    async with asyncio.timeout(5):
        respuesta = await tarea
    await _avanzar(hass, freezer, 8)

    assert respuesta["resultado"] == "listo"
    assert hogar.encendidos == 1
    assert hogar.salidas == []
    assert hogar.fuentes == []
    assert hass.states.get(AYUDANTE).state == _conexion(
        ALTAVOZ, previa="external_arc"
    )
