"""Cobertura de los caminos de error de `dispositivo` y de la herramienta `luz`.

Cada prueba fija el efecto que ve el usuario (frase, `ok` y a quién se llamó)
para los rechazos y las ramas que no tocan los tests de comportamiento.
"""

from __future__ import annotations

import asyncio

import pytest

from nucleo.catalogo import dispositivo
from nucleo.dispositivos import (
    Casa,
    Dispositivo,
    Resultado,
    SessionState,
    ejecutar,
)
from nucleo.gemini_live import funcion
from nucleo.luz import _remaining, aplicar_luz, interpretar, resolve_light
from nucleo.tipos.clima import _temperatura_rango
from nucleo.tipos.contrato import sin_tiempo

CONTROL = "input_boolean.asistente_control"
UNCONFIRMED = "Lo mandé, pero no pude confirmarlo."


def state(value: str, **attributes) -> dict:
    return {"state": value, "attributes": attributes}


class FakeHA:
    """Home Assistant falso: estado por entidad, servicio y script configurables."""

    def __init__(self, data: dict | None = None, *, service_ok: bool = True, script_ok: bool = True) -> None:
        self.data = {CONTROL: state("on")}
        if data:
            self.data.update(data)
        self.service_ok = service_ok
        self.script_ok = script_ok
        self.mutate = None
        self.calls: list[tuple] = []

    async def read(self, entity: str, timeout_s: float | None = None) -> dict | None:
        self.calls.append(("read", entity))
        return self.data.get(entity)

    async def service(self, domain, service, data, timeout_s=None, envio=None) -> bool:
        self.calls.append(("service", domain, service, data))
        if envio is not None:
            envio.sent = True
        if self.service_ok and self.mutate is not None:
            self.mutate(self, domain, service, data)
        return self.service_ok

    async def script(self, name, data, timeout_s=None, envio=None):
        self.calls.append(("script", name, data))
        if envio is not None:
            envio.sent = True
        return {"resultado": "listo"} if self.script_ok else None

    def servicios(self) -> list[tuple]:
        return [call for call in self.calls if call[0] == "service"]

    def scripts(self) -> list[tuple]:
        return [call for call in self.calls if call[0] == "script"]


def casita(**overrides: Dispositivo) -> dict[str, Dispositivo]:
    devices = {
        "sala": Dispositivo("sala", "interruptor", "switch.sala"),
        "clima": Dispositivo("clima", "clima", "climate.clima"),
        "riego": Dispositivo("riego", "riego", "valve.riego"),
        "opcion": Dispositivo("opcion", "opcion", "select.opcion"),
        "sensor": Dispositivo("sensor", "sensor", "sensor.sensor"),
        "parlante": Dispositivo("parlante", "parlante", "media_player.parlante"),
        "tele": Dispositivo("tele", "tele", "media_player.tele"),
        "automatizacion": Dispositivo("automatizacion", "automatizacion", "automation.automatizacion"),
    }
    devices.update(overrides)
    return devices


def con_confirmar(nombre: str, tipo: str, entidad: str, acciones, **extra) -> dict[str, Dispositivo]:
    return casita(**{nombre: Dispositivo(nombre, tipo, entidad, confirmar=frozenset(acciones), **extra)})


async def correr(ha, nombre: str, accion: str, valor: str | None = None, **kwargs):
    kwargs.setdefault("devices", casita())
    kwargs.setdefault("confirm_seconds", 0.05)
    return await ejecutar(ha, nombre, accion, valor, **kwargs)


def climatizado(**extra) -> dict:
    return state(
        "off",
        hvac_modes=["off", "cool", "heat"],
        min_temp=16,
        max_temp=30,
        fan_modes=["auto", "high"],
        temperature=22,
        **extra,
    )


# --- declaración de la herramienta -------------------------------------------


def test_la_herramienta_incluye_la_descripcion_del_aparato() -> None:
    devices = casita(sala=Dispositivo("sala", "interruptor", "switch.sala", descripcion="luz del living"))
    tool = funcion(dispositivo(devices))
    assert "(luz del living)" in tool["description"]


# --- ejecutar: fallos inesperados y control -------------------------------


async def test_un_fallo_inesperado_se_propaga_sin_tragarse_la_orden() -> None:
    class Explota:
        async def read(self, entity, timeout_s=None):
            raise RuntimeError("socket roto")

    with pytest.raises(RuntimeError):
        await correr(Explota(), "sala", "encender")


async def test_sin_lector_el_control_cuenta_como_apagado() -> None:
    result = await correr(object(), "sala", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "El control de la casa está desactivado."


async def test_los_atributos_que_no_son_dict_se_ignoran() -> None:
    ha = FakeHA({"switch.sala": {"state": "on"}})
    result = await correr(ha, "sala", "estado")
    assert result is not None and result.spoken == "sala está encendido."


async def test_sin_servicio_el_interruptor_dice_que_no_pudo() -> None:
    class SoloLee:
        def __init__(self) -> None:
            self.data = {CONTROL: state("on"), "switch.sala": state("off")}

        async def read(self, entity, timeout_s=None):
            return self.data.get(entity)

    result = await correr(SoloLee(), "sala", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "No pude cambiar sala."


async def test_interruptor_confirmado_unavailable_no_dice_listo() -> None:
    ha = FakeHA({"switch.sala": state("off")})
    ha.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__("switch.sala", state("unavailable"))
    result = await correr(ha, "sala", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "sala no responde."


async def test_precheck_sin_tiempo_avisa_antes_de_leer_el_aparato() -> None:
    ha = FakeHA({"switch.sala": state("off")})
    devices = con_confirmar("sala", "interruptor", "switch.sala", {"encender"})
    pasado = asyncio.get_running_loop().time() - 1
    result = await ejecutar(ha, "sala", "encender", devices=devices, deadline=pasado)
    assert result is not None and result.ok is False
    assert result.spoken == sin_tiempo()
    assert ha.servicios() == []


# --- validaciones antes de confirmar ----------------------------------------


async def test_validar_clima_solo_envio_sin_respuesta() -> None:
    ha = FakeHA({"climate.polar": state("unavailable")})
    devices = con_confirmar("polar", "clima", "climate.polar", {"temperatura"}, opciones={"solo_envio": True})
    result = await ejecutar(ha, "polar", "temperatura", "22", devices=devices)
    assert result is not None and result.spoken == "polar no responde."


async def test_validar_temperatura_sin_respuesta() -> None:
    ha = FakeHA({"climate.clima": state("unavailable")})
    devices = con_confirmar("clima", "clima", "climate.clima", {"temperatura"})
    result = await ejecutar(ha, "clima", "temperatura", "22", devices=devices)
    assert result is not None and result.spoken == "clima no responde."


async def test_validar_temperatura_correcta_pasa_a_confirmacion() -> None:
    ha = FakeHA({"climate.clima": climatizado()})
    devices = con_confirmar("clima", "clima", "climate.clima", {"temperatura"})
    result = await ejecutar(ha, "clima", "temperatura", "22", devices=devices)
    assert result is not None and result.ok is True
    assert "falta confirmar" in result.spoken
    assert ha.servicios() == []


async def test_validar_modo_y_ventilador_desconocidos() -> None:
    ha = FakeHA({"climate.clima": climatizado()})
    devices = con_confirmar("clima", "clima", "climate.clima", {"modo", "ventilador"})
    modo = await ejecutar(ha, "clima", "modo", "turbo", devices=devices)
    assert modo is not None and modo.spoken == "clima no tiene ese modo."
    fan = await ejecutar(ha, "clima", "ventilador", "turbo", devices=devices)
    assert fan is not None and fan.spoken == "clima no tiene ese ventilador."
    assert ha.servicios() == []


async def test_validar_modo_conocido_pasa_a_confirmacion() -> None:
    ha = FakeHA({"climate.clima": climatizado()})
    devices = con_confirmar("clima", "clima", "climate.clima", {"modo"})
    result = await ejecutar(ha, "clima", "modo", "cool", devices=devices)
    assert result is not None and "falta confirmar" in result.spoken


async def test_validar_opcion_sin_respuesta() -> None:
    ha = FakeHA({"select.opcion": state("unavailable")})
    devices = con_confirmar("opcion", "opcion", "select.opcion", {"elegir"})
    result = await ejecutar(ha, "opcion", "elegir", "A", devices=devices)
    assert result is not None and result.spoken == "opcion no responde."


async def test_validar_volumen_fuera_de_rango_y_valido() -> None:
    ha = FakeHA({"media_player.parlante": state("on")})
    devices = con_confirmar("parlante", "parlante", "media_player.parlante", {"volumen"})
    alto = await ejecutar(ha, "parlante", "volumen", "200", devices=devices)
    assert alto is not None and alto.spoken == "El volumen va de 0 a 100."
    valido = await ejecutar(ha, "parlante", "volumen", "40", devices=devices)
    assert valido is not None and "falta confirmar" in valido.spoken
    assert ha.servicios() == []


async def test_validar_tele_pantalla_y_texto_faltante() -> None:
    ha = FakeHA({"media_player.tele": state("on")})
    devices = con_confirmar(
        "tele", "tele", "media_player.tele", {"pantalla", "abrir", "youtube", "boton"}
    )
    pantalla = await ejecutar(ha, "tele", "pantalla", "rojo", devices=devices)
    assert pantalla is not None and pantalla.spoken == "Para la pantalla usa apagar o encender."
    abrir = await ejecutar(ha, "tele", "abrir", "   ", devices=devices)
    assert abrir is not None and abrir.spoken == "Falta el valor para tele."
    assert ha.scripts() == []


async def test_validar_tele_pantalla_valida_pasa_a_confirmacion() -> None:
    ha = FakeHA({"media_player.tele": state("on")})
    devices = con_confirmar("tele", "tele", "media_player.tele", {"pantalla"})
    result = await ejecutar(ha, "tele", "pantalla", "apagar", devices=devices)
    assert result is not None and "falta confirmar" in result.spoken


# --- clima: encender, apagar, modo y ventilador -----------------------------


async def test_clima_estado_con_y_sin_temperatura() -> None:
    ha = FakeHA({"climate.clima": state("cool", temperature=22)})
    con_grados = await correr(ha, "clima", "estado")
    assert con_grados is not None and con_grados.spoken == "clima está en modo frío a 22 grados."

    ha.data["climate.clima"] = state("cool")
    sin_grados = await correr(ha, "clima", "estado")
    assert sin_grados is not None and sin_grados.spoken == "clima está en modo frío."


async def test_clima_estado_apagado() -> None:
    ha = FakeHA({"climate.clima": state("off")})
    result = await correr(ha, "clima", "estado")
    assert result is not None and result.spoken == "clima está apagado."


async def test_clima_encender_ya_encendido_no_llama_a_ha() -> None:
    ha = FakeHA({"climate.clima": state("cool", **climatizado()["attributes"])})
    result = await correr(ha, "clima", "encender")
    assert result is not None and result.spoken == "clima ya estaba encendido."
    assert ha.servicios() == []


async def test_clima_encender_si_el_servicio_falla() -> None:
    ha = FakeHA({"climate.clima": climatizado()}, service_ok=False)
    result = await correr(ha, "clima", "encender")
    assert result is not None and result.spoken == "No pude cambiar clima."


async def test_clima_apagar_y_confirma() -> None:
    ha = FakeHA({"climate.clima": state("cool", **climatizado()["attributes"])})
    ha.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__("climate.clima", state("off"))
    result = await correr(ha, "clima", "apagar")
    assert result is not None and result.spoken == "Listo, apagué clima."
    assert ("service", "climate", "turn_off", {"entity_id": "climate.clima"}) in ha.servicios()


async def test_clima_apagar_sin_confirmar_y_unavailable() -> None:
    ha = FakeHA({"climate.clima": state("cool", **climatizado()["attributes"])})
    sin = await correr(ha, "clima", "apagar")
    assert sin is not None and sin.ok is False and sin.spoken == UNCONFIRMED

    ha.data["climate.clima"] = state("cool", **climatizado()["attributes"])
    ha.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__("climate.clima", state("unavailable"))
    caida = await correr(ha, "clima", "apagar")
    assert caida is not None and caida.spoken == "clima no responde."


async def test_clima_modo_si_el_servicio_falla() -> None:
    ha = FakeHA({"climate.clima": climatizado()}, service_ok=False)
    result = await correr(ha, "clima", "modo", "cool")
    assert result is not None and result.spoken == "No pude cambiar clima."


async def test_clima_modo_sin_confirmar() -> None:
    ha = FakeHA({"climate.clima": climatizado()})
    result = await correr(ha, "clima", "modo", "cool")
    assert result is not None and result.ok is False and result.spoken == UNCONFIRMED


async def test_clima_ventilador_desconocido() -> None:
    ha = FakeHA({"climate.clima": state("off", fan_modes=["auto"], hvac_modes=["off"])})
    result = await correr(ha, "clima", "ventilador", "high")
    assert result is not None and result.spoken == "clima no tiene ese ventilador."
    assert ha.servicios() == []


async def test_clima_ventilador_si_el_servicio_falla() -> None:
    ha = FakeHA({"climate.clima": climatizado()}, service_ok=False)
    result = await correr(ha, "clima", "ventilador", "high")
    assert result is not None and result.spoken == "No pude cambiar clima."


async def test_clima_ventilador_sin_confirmar() -> None:
    ha = FakeHA({"climate.clima": climatizado()})
    result = await correr(ha, "clima", "ventilador", "high")
    assert result is not None and result.ok is False and result.spoken == UNCONFIRMED


async def test_clima_temperatura_con_limites_invertidos_los_ordena() -> None:
    ha = FakeHA({"climate.clima": state("cool", min_temp=30, max_temp=10, temperature=22)})
    result = await correr(ha, "clima", "temperatura", "5")
    assert result is not None and result.spoken == "La temperatura de clima tiene que estar entre 10 y 30."
    assert _temperatura_rango({"min_temp": 30, "max_temp": 10}) == (10.0, 30.0)
    assert ha.servicios() == []


# --- clima de solo envío: validación y envío --------------------------------


def solo_envio(**extra) -> dict[str, Dispositivo]:
    return casita(polar=Dispositivo("polar", "clima", "climate.polar", opciones={"solo_envio": True}, **extra))


async def test_solo_envio_validar_ventilador_desconocido() -> None:
    ha = FakeHA({"climate.polar": state("cool", fan_modes=["auto"], hvac_modes=["off"])})
    devices = con_confirmar("polar", "clima", "climate.polar", {"ventilador"}, opciones={"solo_envio": True})
    result = await ejecutar(ha, "polar", "ventilador", "high", devices=devices)
    assert result is not None and result.spoken == "polar no tiene ese ventilador."


async def test_solo_envio_validar_temperatura_sin_numero() -> None:
    ha = FakeHA({"climate.polar": climatizado()})
    devices = con_confirmar("polar", "clima", "climate.polar", {"temperatura"}, opciones={"solo_envio": True})
    result = await ejecutar(ha, "polar", "temperatura", "calor", devices=devices)
    assert result is not None and result.spoken == "Falta la temperatura de polar."


async def test_solo_envio_validar_temperatura_con_modo_inexistente() -> None:
    ha = FakeHA({"climate.polar": state("off", hvac_modes=["cool"], min_temp=16, max_temp=30)})
    devices = con_confirmar("polar", "clima", "climate.polar", {"temperatura"}, opciones={"solo_envio": True})
    result = await ejecutar(ha, "polar", "temperatura", "calor 22", devices=devices)
    assert result is not None and result.spoken == "polar no tiene ese modo."


async def test_solo_envio_ignora_palabras_de_relleno() -> None:
    ha = FakeHA({"climate.polar": climatizado()})
    result = await correr(ha, "polar", "modo", "modo calor a 22 grados", devices=solo_envio())
    assert result is not None and result.ok is True
    assert ha.servicios() == [
        ("service", "climate", "set_temperature", {"entity_id": "climate.polar", "hvac_mode": "heat", "temperature": 22.0})
    ]


async def test_solo_envio_encender_con_modo_que_no_existe() -> None:
    ha = FakeHA({"climate.polar": state("off", hvac_modes=["cool"], min_temp=16, max_temp=30)})
    result = await correr(ha, "polar", "encender", "ventilador", devices=solo_envio())
    assert result is not None and result.spoken == "polar no tiene ese modo."
    assert ha.servicios() == []


async def test_solo_envio_encender_con_temperatura_fuera_de_rango() -> None:
    ha = FakeHA({"climate.polar": climatizado()})
    result = await correr(ha, "polar", "encender", "calor 40", devices=solo_envio())
    assert result is not None and "entre 16 y 30" in result.spoken
    assert ha.servicios() == []


async def test_solo_envio_encender_si_falla_la_orden_con_temperatura() -> None:
    ha = FakeHA({"climate.polar": climatizado()}, service_ok=False)
    result = await correr(ha, "polar", "encender", "calor 22", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_encender_solo_modo() -> None:
    ha = FakeHA({"climate.polar": climatizado()})
    result = await correr(ha, "polar", "encender", "calor", devices=solo_envio())
    assert result is not None and result.spoken == "Le mandé a polar la orden de encender en calor."
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.polar", "hvac_mode": "heat"}) in ha.servicios()


async def test_solo_envio_encender_solo_modo_si_falla() -> None:
    ha = FakeHA({"climate.polar": climatizado()}, service_ok=False)
    result = await correr(ha, "polar", "encender", "calor", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_estado_sin_respuesta_y_sin_temperatura() -> None:
    ha = FakeHA({"climate.polar": state("unavailable")})
    caido = await correr(ha, "polar", "estado", devices=solo_envio())
    assert caido is not None and caido.spoken == "polar no responde."

    ha.data["climate.polar"] = state("cool")
    sin_grados = await correr(ha, "polar", "estado", devices=solo_envio())
    assert sin_grados is not None
    assert sin_grados.spoken == "Lo último que le mandé a polar fue modo frío; no puedo confirmarlo."


async def test_solo_envio_modo_si_falla_la_orden_con_temperatura() -> None:
    ha = FakeHA({"climate.polar": climatizado()}, service_ok=False)
    result = await correr(ha, "polar", "modo", "calor 22", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_modo_si_falla_la_orden_sin_temperatura() -> None:
    ha = FakeHA({"climate.polar": climatizado()}, service_ok=False)
    result = await correr(ha, "polar", "modo", "calor", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_temperatura_si_falla_la_orden() -> None:
    ha = FakeHA({"climate.polar": state("cool", min_temp=16, max_temp=30)}, service_ok=False)
    result = await correr(ha, "polar", "temperatura", "24", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_ventilador_desconocido() -> None:
    ha = FakeHA({"climate.polar": state("cool", fan_modes=["auto"], hvac_modes=["off"])})
    result = await correr(ha, "polar", "ventilador", "high", devices=solo_envio())
    assert result is not None and result.spoken == "polar no tiene ese ventilador."
    assert ha.servicios() == []


async def test_solo_envio_ventilador_si_falla_la_orden() -> None:
    ha = FakeHA({"climate.polar": state("cool", fan_modes=["high"], hvac_modes=["off"])}, service_ok=False)
    result = await correr(ha, "polar", "ventilador", "high", devices=solo_envio())
    assert result is not None and result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_ventilador_manda_la_orden() -> None:
    ha = FakeHA({"climate.polar": state("cool", fan_modes=["high"], hvac_modes=["off"])})
    result = await correr(ha, "polar", "ventilador", "high", devices=solo_envio())
    assert result is not None and result.spoken == "Le mandé a polar la orden de ventilador high."
    assert ("service", "climate", "set_fan_mode", {"entity_id": "climate.polar", "fan_mode": "high"}) in ha.servicios()


# --- riego, opción, sensor --------------------------------------------------


async def test_riego_estado_desconocido() -> None:
    ha = FakeHA({"valve.riego": state("broken")})
    result = await correr(ha, "riego", "estado")
    assert result is not None and result.spoken == "No sé en qué estado está riego."


async def test_riego_ya_abierto_no_llama_a_ha() -> None:
    ha = FakeHA({"valve.riego": state("open")})
    result = await correr(ha, "riego", "abrir")
    assert result is not None and result.spoken == "riego ya estaba abierto."
    assert ha.servicios() == []


async def test_opcion_estado() -> None:
    ha = FakeHA({"select.opcion": state("A")})
    result = await correr(ha, "opcion", "estado")
    assert result is not None and result.spoken == "opcion está en A."


async def test_sensor_binario_traduce_activo_e_inactivo() -> None:
    devices = casita(puerta=Dispositivo("puerta", "sensor", "binary_sensor.puerta"))
    ha = FakeHA({"binary_sensor.puerta": state("on")})
    activo = await correr(ha, "puerta", "estado", devices=devices)
    assert activo is not None and activo.spoken == "puerta está activo."

    ha.data["binary_sensor.puerta"] = state("off")
    inactivo = await correr(ha, "puerta", "estado", devices=devices)
    assert inactivo is not None and inactivo.spoken == "puerta está inactivo."


# --- parlante ---------------------------------------------------------------


async def test_parlante_estado() -> None:
    ha = FakeHA({"media_player.parlante": state("playing")})
    result = await correr(ha, "parlante", "estado")
    assert result is not None and result.spoken == "parlante está reproduciendo."


async def test_parlante_pausa_ya_pausado_no_llama_a_ha() -> None:
    ha = FakeHA({"media_player.parlante": state("paused")})
    result = await correr(ha, "parlante", "pausa")
    assert result is not None and result.spoken == "parlante ya estaba en pausa."
    assert ha.servicios() == []


async def test_parlante_pausa_si_el_servicio_falla() -> None:
    ha = FakeHA({"media_player.parlante": state("playing")}, service_ok=False)
    result = await correr(ha, "parlante", "pausa")
    assert result is not None and result.spoken == "No pude cambiar parlante."


async def test_parlante_pausa_confirma() -> None:
    ha = FakeHA({"media_player.parlante": state("playing")})
    ha.mutate = lambda fake, domain, service, _data: fake.data.__setitem__("media_player.parlante", state("paused"))
    result = await correr(ha, "parlante", "pausa")
    assert result is not None and result.spoken == "Listo, pausé parlante."


async def test_parlante_pausa_sin_confirmar() -> None:
    ha = FakeHA({"media_player.parlante": state("playing")})
    result = await correr(ha, "parlante", "pausa")
    assert result is not None and result.ok is False and result.spoken == UNCONFIRMED


async def test_parlante_play_ya_reproduciendo_no_llama_a_ha() -> None:
    ha = FakeHA({"media_player.parlante": state("playing")})
    result = await correr(ha, "parlante", "play")
    assert result is not None and result.spoken == "parlante ya estaba reproduciendo."
    assert ha.servicios() == []


async def test_parlante_play_si_el_servicio_falla() -> None:
    ha = FakeHA({"media_player.parlante": state("paused")}, service_ok=False)
    result = await correr(ha, "parlante", "play")
    assert result is not None and result.spoken == "No pude cambiar parlante."


async def test_parlante_play_sin_confirmar() -> None:
    ha = FakeHA({"media_player.parlante": state("paused")})
    result = await correr(ha, "parlante", "play")
    assert result is not None and result.ok is False and result.spoken == UNCONFIRMED


# --- tele -------------------------------------------------------------------


async def test_tele_estado_apagada_y_encendida() -> None:
    ha = FakeHA({"media_player.tele": state("off")})
    apagada = await correr(ha, "tele", "estado")
    assert apagada is not None and apagada.spoken == "La tele está apagada."

    ha.data["media_player.tele"] = state("on")
    encendida = await correr(ha, "tele", "estado")
    assert encendida is not None and encendida.spoken == "La tele está encendida."


async def test_tele_boton_sin_texto_lo_dice() -> None:
    ha = FakeHA({"media_player.tele": state("on")})
    result = await correr(ha, "tele", "boton", "")
    assert result is not None and result.spoken == "Falta el valor para tele."
    assert ha.scripts() == []


async def test_tele_volumen_fuera_de_rango() -> None:
    ha = FakeHA({"media_player.tele": state("on")})
    result = await correr(ha, "tele", "volumen", "200")
    assert result is not None and result.spoken == "El volumen va de 0 a 100."
    assert ha.scripts() == []


# --- envíos sin tiempo ------------------------------------------------------


async def test_script_sin_tiempo_no_manda_y_lo_dice() -> None:
    ha = FakeHA({"media_player.tele": state("on")})
    pasado = asyncio.get_running_loop().time() - 1
    casa = Casa(ha, Dispositivo("tele", "tele", "media_player.tele"), "siguiente", deadline=pasado)
    respuesta = await casa.script("asistente_tele_reproductor")
    assert respuesta is None
    assert ha.scripts() == []


async def test_sin_script_la_tele_dice_que_no_pudo() -> None:
    class SinScript:
        def __init__(self) -> None:
            self.data = {CONTROL: state("on")}

        async def read(self, entity, timeout_s=None):
            return self.data.get(entity)

    result = await correr(SinScript(), "tele", "siguiente")
    assert result is not None and result.ok is False
    assert result.spoken == "No pude pasar al siguiente."


# --- deduplicación de un envío cancelado -----------------------------------


async def test_un_envio_cancelado_se_recuerda_y_no_se_reenvia() -> None:
    class Cancela:
        def __init__(self) -> None:
            self.data = {CONTROL: state("on")}
            self.calls = 0

        async def read(self, entity, timeout_s=None):
            return self.data.get(entity)

        async def script(self, name, data, timeout_s=None, envio=None):
            self.calls += 1
            if envio is not None:
                envio.sent = True
            raise asyncio.CancelledError

    ha = Cancela()
    session = SessionState()
    with pytest.raises(asyncio.CancelledError):
        await ejecutar(
            ha,
            "tele",
            "siguiente",
            devices=casita(),
            state=session,
            now=lambda: 100.0,
            confirm_seconds=0.05,
        )
    repetido = await ejecutar(
        ha,
        "tele",
        "siguiente",
        devices=casita(),
        state=session,
        now=lambda: 100.0,
        confirm_seconds=0.05,
    )
    assert repetido == Resultado(False, UNCONFIRMED, enviada=True)
    assert ha.calls == 1


# --- luz --------------------------------------------------------------------


class LuzHA:
    """Home Assistant falso para la herramienta de luces."""

    def __init__(self, *, control: str = "on", estado: str = "off", retraso: float = 0.0) -> None:
        self.control = control
        self.estado = estado
        self.retraso = retraso
        self.turn_calls: list[tuple] = []

    async def get_state(self, entity: str, timeout_s: float | None = None) -> str:
        if entity == "input_boolean.asistente_control":
            return self.control
        if self.retraso:
            await asyncio.sleep(self.retraso)
        return self.estado

    async def turn(self, entity: str, on: bool, timeout_s: float | None = None) -> bool:
        self.turn_calls.append((entity, on))
        self.estado = "on" if on else "off"
        return True


def test_luz_interpretar_ignora_lo_que_no_es_texto() -> None:
    assert interpretar(None) is None  # type: ignore[arg-type]


def test_luz_resolve_light_ignora_area_no_texto() -> None:
    assert resolve_light(None, {"living": "light.living"}) is None  # type: ignore[arg-type]


async def test_luz_sin_lector_no_confirma() -> None:
    result = await aplicar_luz(object(), "living", "on", lights={"living": "light.living"})
    assert result is not None and result.ok is False
    assert result.spoken == "No pude confirmar el cambio de la luz."
    assert result.entity_id == "light.living"


async def test_luz_sin_tiempo_no_manda() -> None:
    ha = LuzHA(estado="off")
    pasado = asyncio.get_running_loop().time() - 1
    result = await aplicar_luz(ha, "living", "on", lights={"living": "light.living"}, deadline=pasado)
    assert result is not None and result.spoken == "El control de la casa está desactivado."
    assert ha.turn_calls == []


async def test_luz_se_queda_sin_tiempo_tras_leer_no_manda() -> None:
    ha = LuzHA(estado="off", retraso=0.05)
    plazo = asyncio.get_running_loop().time() + 0.02
    result = await aplicar_luz(ha, "living", "on", lights={"living": "light.living"}, deadline=plazo)
    assert result is not None and result.ok is False
    assert result.spoken == "No pude cambiar la luz."
    assert ha.turn_calls == []


def test_luz_remaining_sin_plazo_es_cero() -> None:
    assert _remaining(None) == 0.0


async def test_clima_estado_dice_el_modo_en_castellano() -> None:
    ha = FakeHA({"climate.clima": state("fan_only")})
    result = await correr(ha, "clima", "estado")
    assert result is not None and result.spoken == "clima está en modo ventilador."


async def test_la_confirmacion_dice_el_nombre_sin_guion_bajo() -> None:
    ha = FakeHA({"media_player.parlante": state("on")})
    devices = con_confirmar("parlante_sala", "parlante", "media_player.parlante", {"volumen"})
    result = await ejecutar(ha, "parlante_sala", "volumen", "40", devices=devices)
    assert result is not None
    assert result.spoken == "En parlante sala falta confirmar: volumen 40. ¿Lo hago?"
