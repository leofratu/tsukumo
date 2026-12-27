"""Sensores: dominios `sensor` y `binary_sensor`."""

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
    no_responde,
    nombre_dicho,
)


@dataclass(frozen=True)
class Frases:
    estados: Mapping[str, str]  # "on" y "off" de `binary_sensor`
    esta: str
    marca: str


def frases() -> Frases:
    return textos().tipos["sensor"]


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    value = str(data["state"])
    if casa.dominio == "binary_sensor":
        adjective = frases().estados["on" if value == "on" else "off"]
        return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=adjective))
    unit = data["attributes"].get("unit_of_measurement")
    suffix = f" {unit}" if isinstance(unit, str) and unit else ""
    return Resultado(True, frases().marca.format(nombre=nombre_dicho(casa), valor=f"{value}{suffix}"))


TIPO = Tipo(
    nombre="sensor",
    dominios=frozenset({"sensor", "binary_sensor"}),
    acciones={"estado": Accion(lectura=True)},
    ejecutar=_ejecutar,
)
