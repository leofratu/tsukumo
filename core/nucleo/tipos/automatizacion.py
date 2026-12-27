"""Automatizaciones de Home Assistant: dominio `automation`."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass

from ..idiomas import textos
from .contrato import (
    Accion,
    Casa,
    Opcion,
    Resultado,
    Tipo,
    booleano,
    disponible,
    no_responde,
    nombre_dicho,
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    estados: Mapping[str, str]  # "on" y "off"
    esta: str
    ya_estaba: str
    no_pude: Mapping[str, str]  # por estado pedido
    listo: Mapping[str, str]  # por estado pedido


def frases() -> Frases:
    return textos().tipos["automatizacion"]


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if accion == "estado":
        words = frases().estados.get(data["state"], data["state"])
        return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=words))
    target = "on" if accion == "activar" else "off"
    if data["state"] == target:
        return Resultado(True, frases().ya_estaba.format(nombre=nombre_dicho(casa), estado=frases().estados[target]))
    ok = await casa.servicio("automation", f"turn_{target}")
    if not ok:
        return Resultado(False, frases().no_pude[target].format(nombre=nombre_dicho(casa)))
    confirmed = await casa.esperar(lambda item: item["state"] == target)
    if confirmed is not None and confirmed["state"] == target:
        return Resultado(True, frases().listo[target].format(nombre=nombre_dicho(casa)))
    if confirmed is not None and confirmed["state"] == "unavailable":
        return no_responde(casa)
    return Resultado(False, sin_confirmar())


TIPO = Tipo(
    nombre="automatizacion",
    dominios=frozenset({"automation"}),
    acciones={"activar": Accion(), "desactivar": Accion(), "estado": Accion(lectura=True)},
    servicios={("automation", "turn_on"): frozenset(), ("automation", "turn_off"): frozenset()},
    opciones={"solo_estado": Opcion(booleano, no_junto_con=("confirmar",))},
    ejecutar=_ejecutar,
)
