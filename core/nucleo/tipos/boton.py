"""Botones: dominio `button`."""

from __future__ import annotations

from dataclasses import dataclass

from ..idiomas import textos
from .contrato import (
    Accion,
    Casa,
    Resultado,
    Tipo,
    no_responde,
    nombre_dicho,
)


@dataclass(frozen=True)
class Frases:
    no_pude_pulsar: str
    pulse: str


def frases() -> Frases:
    return textos().tipos["boton"]


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if data is None or data["state"] == "unavailable":
        return no_responde(casa)
    ok = await casa.servicio("button", "press")
    if not ok:
        return Resultado(False, frases().no_pude_pulsar.format(nombre=nombre_dicho(casa)))
    return Resultado(True, frases().pulse.format(nombre=nombre_dicho(casa)))


TIPO = Tipo(
    nombre="boton",
    dominios=frozenset({"button"}),
    acciones={"pulsar": Accion(repetible=True)},
    servicios={("button", "press"): frozenset()},
    ejecutar=_ejecutar,
)
