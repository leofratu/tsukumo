"""Listas de opciones: dominio `select`."""

from __future__ import annotations

from dataclasses import dataclass

from ..idiomas import textos
from .contrato import (
    Accion,
    Casa,
    Resultado,
    Tipo,
    disponible,
    elegir_opcion,
    no_pude_cambiar,
    no_responde,
    nombre_dicho,
    normalizar,
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    esta_en: str
    sin_opcion: str
    listo: str


def frases() -> Frases:
    return textos().tipos["opcion"]


def _opciones(data: dict) -> list[str]:
    return [item for item in data["attributes"].get("options", []) if isinstance(item, str)]


def _sin_opcion(casa: Casa) -> Resultado:
    return Resultado(False, frases().sin_opcion.format(nombre=nombre_dicho(casa)))


async def _validar(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    if accion != "elegir":
        return None
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if elegir_opcion(valor, _opciones(data)) is None:
        return _sin_opcion(casa)
    return None


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if accion == "estado":
        return Resultado(True, frases().esta_en.format(nombre=nombre_dicho(casa), estado=data["state"]))
    canonical = elegir_opcion(valor, _opciones(data))
    if canonical is None:
        return _sin_opcion(casa)
    ok = await casa.servicio("select", "select_option", option=canonical)
    if not ok:
        return no_pude_cambiar(casa)
    confirmed = await casa.esperar(lambda item: normalizar(item["state"]) == normalizar(canonical))
    if confirmed is not None and normalizar(confirmed["state"]) == normalizar(canonical):
        return Resultado(True, frases().listo.format(opcion=canonical, nombre=nombre_dicho(casa)))
    return Resultado(False, sin_confirmar())


TIPO = Tipo(
    nombre="opcion",
    dominios=frozenset({"select"}),
    acciones={"elegir": Accion(), "estado": Accion(lectura=True)},
    servicios={("select", "select_option"): frozenset({"option"})},
    ejecutar=_ejecutar,
    validar=_validar,
)
