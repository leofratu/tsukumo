"""Llaves de riego: dominio `valve`."""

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
    estados: Mapping[str, str]  # por estado de `valve`
    verbos: Mapping[str, str]  # por estado pedido
    esta: str
    estado_desconocido: str
    ya_estaba: str
    listo: str


def frases() -> Frases:
    return textos().tipos["riego"]


_RESULTADO = {
    "open": frozenset({"open", "opening"}),
    "closed": frozenset({"closed", "closing"}),
}


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if accion == "estado":
        adjective = frases().estados.get(data["state"])
        if adjective is None:
            return Resultado(True, frases().estado_desconocido.format(nombre=nombre_dicho(casa)))
        return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=adjective))
    target = "open" if accion == "abrir" else "closed"
    done = _RESULTADO[target]
    if data["state"] in done:
        return Resultado(True, frases().ya_estaba.format(nombre=nombre_dicho(casa), estado=frases().estados[target]))
    service = "open_valve" if target == "open" else "close_valve"
    ok = await casa.servicio("valve", service)
    if not ok:
        return no_pude_cambiar(casa)
    confirmed = await casa.esperar(lambda item: item["state"] in done)
    if confirmed is not None and confirmed["state"] in done:
        return Resultado(True, frases().listo.format(verbo=frases().verbos[target], nombre=nombre_dicho(casa)))
    return Resultado(False, sin_confirmar())


TIPO = Tipo(
    nombre="riego",
    dominios=frozenset({"valve"}),
    acciones={"abrir": Accion(), "cerrar": Accion(), "estado": Accion(lectura=True)},
    servicios={("valve", "open_valve"): frozenset(), ("valve", "close_valve"): frozenset()},
    ejecutar=_ejecutar,
)
