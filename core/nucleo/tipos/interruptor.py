"""Enchufes, relés y luces: dominios `switch` y `light`."""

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
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    estados: Mapping[str, str]  # "on" y "off"
    esta: str
    ya_estaba: str
    listo: Mapping[str, str]  # por estado pedido


def frases() -> Frases:
    return textos().tipos["interruptor"]


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if accion == "estado":
        return _estado(casa, data["state"])
    target = "on" if accion == "encender" else "off"
    if data["state"] == target:
        return Resultado(True, frases().ya_estaba.format(nombre=nombre_dicho(casa), estado=frases().estados[target]))
    ok = await casa.servicio(casa.dominio, f"turn_{target}")
    if not ok:
        return no_pude_cambiar(casa)
    confirmed = await casa.esperar(lambda item: item["state"] == target)
    if confirmed is not None and confirmed["state"] == target:
        return Resultado(True, frases().listo[target].format(nombre=nombre_dicho(casa)))
    if confirmed is not None and confirmed["state"] == "unavailable":
        return no_responde(casa)
    return Resultado(False, sin_confirmar())


def _estado(casa: Casa, value: str) -> Resultado:
    adjective = frases().estados["on" if value == "on" else "off"]
    return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=adjective))


TIPO = Tipo(
    nombre="interruptor",
    dominios=frozenset({"switch", "light"}),
    acciones={"encender": Accion(), "apagar": Accion(), "estado": Accion(lectura=True)},
    servicios={
        ("light", "turn_on"): frozenset(),
        ("light", "turn_off"): frozenset(),
        ("switch", "turn_on"): frozenset(),
        ("switch", "turn_off"): frozenset(),
    },
    ejecutar=_ejecutar,
)
