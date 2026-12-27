"""Cortinas, persianas y toldos: dominio `cover`. Lo que da acceso a la casa queda fuera."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass

from ..idiomas import textos
from .contrato import (
    Accion,
    Casa,
    Resultado,
    Tipo,
    disponible,
    no_pude_cambiar,
    no_responde,
    nombre_dicho,
    numero,
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    estados: Mapping[str, str]  # por estado de `cover`
    esta: str
    estado_desconocido: str
    ya_estaba: str  # con el estado ya dicho
    listo: Mapping[str, str]  # por acción
    prohibida: str
    grupo: str


def frases() -> Frases:
    return textos().tipos["cortina"]


# `device_class` que se manejan y consultan; `None` es sin declarar. Lista de permitidos
# para que una clase nueva de Home Assistant quede fuera hasta revisarla.
_PERMITIDAS = (None, "awning", "blind", "curtain", "shade", "shutter")
_SERVICIO = {"abrir": "open_cover", "cerrar": "close_cover", "detener": "stop_cover"}
_EN_MOVIMIENTO = ("opening", "closing")
_QUIETA = ("open", "closed")


def _posicion(data: dict) -> float | None:
    """0 es cerrada y 100 abierta del todo; no todas la informan."""
    return numero(data["attributes"].get("current_position"))


def _rechazo(casa: Casa, data: dict | None) -> Resultado | None:
    if not disponible(data):
        return no_responde(casa)
    # Un grupo publica sus miembros y reparte la orden entre ellos, sin decir de qué clase es cada uno.
    if "entity_id" in data["attributes"]:
        return Resultado(False, frases().grupo.format(nombre=nombre_dicho(casa)))
    if data["attributes"].get("device_class") not in _PERMITIDAS:
        return Resultado(False, frases().prohibida.format(nombre=nombre_dicho(casa)))
    return None


async def _validar(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    return _rechazo(casa, await casa.leer())


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if (malo := _rechazo(casa, data)) is not None:
        return malo
    if accion == "estado":
        return _estado(casa, data["state"])
    antes = _posicion(data)
    # Cerrándose puede informar todavía 100: ahí «abrir» tiene que revertirlo.
    abierta = antes == 100 and data["state"] != "closing"
    if accion == "abrir" and (abierta or (antes is None and data["state"] == "open")):
        return _ya_estaba(casa, "open")
    if accion == "cerrar" and data["state"] == "closed":
        return _ya_estaba(casa, "closed")
    if not await casa.servicio("cover", _SERVICIO[accion]):
        return no_pude_cambiar(casa)
    # Detener algo que no avisaba movimiento no deja nada que comprobar.
    if accion == "detener" and data["state"] not in _EN_MOVIMIENTO:
        return Resultado(False, sin_confirmar())

    def hecho(item: dict) -> bool:
        if accion == "detener":
            return item["state"] in _QUIETA
        # Si sigue yendo al revés, la posición leída no prueba nada.
        if item["state"] == ("closing" if accion == "abrir" else "opening"):
            return False
        ahora = _posicion(item)
        if accion == "abrir":
            if item["state"] == "opening" or (antes is None and item["state"] == "open"):
                return True
            return ahora is not None and (ahora == 100 or (antes is not None and ahora > antes))
        if item["state"] in ("closing", "closed"):
            return True
        return ahora is not None and antes is not None and ahora < antes

    despues = await casa.esperar(hecho)
    if despues is not None and despues["state"] == "unavailable":
        return no_responde(casa)
    if despues is not None and hecho(despues):
        return Resultado(True, frases().listo[accion].format(nombre=nombre_dicho(casa)))
    return Resultado(False, sin_confirmar())


def _estado(casa: Casa, value: str) -> Resultado:
    adjective = frases().estados.get(value)
    if adjective is None:
        return Resultado(True, frases().estado_desconocido.format(nombre=nombre_dicho(casa)))
    return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=adjective))


def _ya_estaba(casa: Casa, estado: str) -> Resultado:
    return Resultado(True, frases().ya_estaba.format(nombre=nombre_dicho(casa), estado=frases().estados[estado]))


TIPO = Tipo(
    nombre="cortina",
    dominios=frozenset({"cover"}),
    acciones={"abrir": Accion(), "cerrar": Accion(), "detener": Accion(), "estado": Accion(lectura=True)},
    servicios={("cover", servicio): frozenset() for servicio in _SERVICIO.values()},
    ejecutar=_ejecutar,
    validar=_validar,
)
