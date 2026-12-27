"""Parlantes: dominio `media_player`."""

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
    formato_numero,
    no_pude_cambiar,
    no_puedo_accion,
    no_responde,
    nombre_dicho,
    numero,
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    estados: Mapping[str, str]  # por estado de `media_player`
    esta: str
    volumen_rango: str
    volumen_listo: str
    ya_en_pausa: str
    pausado: str
    ya_reproduciendo: str
    reproduciendo: str


def frases() -> Frases:
    return textos().tipos["parlante"]


def _volumen_pedido(valor: str | None) -> float | None:
    number = numero(valor)
    if number is None or not (0 <= number <= 100):
        return None
    return number


def _volumen_actual(data: dict) -> float | None:
    level = numero(data.get("attributes", {}).get("volume_level"))
    if level is None:
        return None
    return level * 100.0


async def _validar(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    if accion == "volumen" and _volumen_pedido(valor) is None:
        return Resultado(False, frases().volumen_rango)
    return None


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    if accion == "estado":
        return _estado(casa, data["state"])
    if accion == "volumen":
        number = _volumen_pedido(valor)
        if number is None:
            return Resultado(False, frases().volumen_rango)
        ok = await casa.servicio("media_player", "volume_set", volume_level=number / 100.0)
        if not ok:
            return no_pude_cambiar(casa)

        def matches(item: dict) -> bool:
            current = _volumen_actual(item)
            return current is not None and abs(current - number) <= 1

        confirmed = await casa.esperar(matches)
        if confirmed is not None and matches(confirmed):
            listo = frases().volumen_listo.format(nombre=nombre_dicho(casa), volumen=formato_numero(number))
            return Resultado(True, listo)
        return Resultado(False, sin_confirmar())
    if accion == "pausa":
        if data["state"] == "paused":
            return Resultado(True, frases().ya_en_pausa.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("media_player", "media_pause")
        if not ok:
            return no_pude_cambiar(casa)
        confirmed = await casa.esperar(lambda item: item["state"] == "paused")
        if confirmed is not None and confirmed["state"] == "paused":
            return Resultado(True, frases().pausado.format(nombre=nombre_dicho(casa)))
        return Resultado(False, sin_confirmar())
    if accion == "play":
        if data["state"] == "playing":
            return Resultado(True, frases().ya_reproduciendo.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("media_player", "media_play")
        if not ok:
            return no_pude_cambiar(casa)
        confirmed = await casa.esperar(lambda item: item["state"] == "playing")
        if confirmed is not None and confirmed["state"] == "playing":
            return Resultado(True, frases().reproduciendo.format(nombre=nombre_dicho(casa)))
        return Resultado(False, sin_confirmar())
    return no_puedo_accion(casa)


def _estado(casa: Casa, value: str) -> Resultado:
    words = frases().estados.get(value, value)
    return Resultado(True, frases().esta.format(nombre=nombre_dicho(casa), estado=words))


TIPO = Tipo(
    nombre="parlante",
    dominios=frozenset({"media_player"}),
    acciones={"volumen": Accion(), "pausa": Accion(), "play": Accion(), "estado": Accion(lectura=True)},
    servicios={
        ("media_player", "volume_set"): frozenset({"volume_level"}),
        ("media_player", "media_play"): frozenset(),
        ("media_player", "media_pause"): frozenset(),
    },
    ejecutar=_ejecutar,
    validar=_validar,
)
