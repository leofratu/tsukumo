"""Arma el prompt que reciben los proveedores de voz."""

from __future__ import annotations

import unicodedata

from . import asistente
from .idiomas import textos


def instructions(
    google_search: bool = True, luces: bool = True, aparatos: bool = False, casa: bool = True
) -> str:
    """La frase de búsqueda solo cuando el proveedor puede buscar de verdad.

    Sin luces configuradas, el prompt no habla de ellas; con aparatos conserva
    la regla de no afirmar un cambio sin confirmación. Sin Home Assistant no
    habla de la casa.
    """
    frases = textos().prompt
    quien = asistente.actual()
    habla = frases.habla.format(variante=quien.habla or frases.variante_habla)
    presentacion = f"{frases.presentacion.format(nombre=quien.nombre)}{habla} "
    if not casa:
        base = frases.presentacion_sin_casa.format(nombre=quien.nombre) + habla
    elif luces:
        base = presentacion + frases.pedir_luz + frases.automatizacion + frases.luz_pendiente
    else:
        base = presentacion + (frases.pedir_cambio if aparatos else "") + frases.automatizacion
    return f"{base} {frases.busqueda}" if google_search else base


def _nombre_dudoso(luces: bool) -> str:
    frases = textos().prompt
    cosas = frases.cosas_con_luces if luces else frases.cosas_sin_luces
    return frases.nombre_dudoso.format(cosas=cosas)


def gemini_goodbye(luces: bool = True, casa: bool = True) -> str:
    """Las despedidas; sin Home Assistant no hay lista de la que confundir un nombre."""
    frases = textos().prompt
    return (
        f" {frases.escucha.format(variante=asistente.actual().escucha or frases.variante_escucha)} "
        + frases.despedidas.format(nombre=asistente.actual().nombre)
        + (_nombre_dudoso(luces) if casa else "")
        + frases.correccion
    )


def _sin_tildes(texto: str) -> str:
    return "".join(
        char for char in unicodedata.normalize("NFKD", texto.casefold()) if not unicodedata.combining(char)
    )


def gemini_addressed(luces: bool = True, casa: bool = True) -> str:
    """Cuándo el usuario le habla a él; el ejemplo y la orden según lo configurado."""
    frases = textos().prompt
    nombre = asistente.actual().nombre
    activacion = asistente.actual().activacion
    otro_nombre = ""
    if _sin_tildes(nombre) != _sin_tildes(activacion):
        otro_nombre = frases.otro_nombre.format(activacion=activacion, nombre=nombre)
    return (
        frases.llamado.format(
            activacion=activacion,
            otro_nombre=otro_nombre,
            ejemplo=frases.ejemplo_luz if luces and casa else frases.ejemplo_sin_luz,
            orden=frases.orden_casa if casa else frases.orden_sin_casa,
        )
        + frases.otro_asistente.format(activacion=activacion)
    )


def herramientas_memoria() -> str:
    """Cuándo guardar y cuándo borrar una nota."""
    return textos().prompt.herramientas_memoria


def lugar_sin_casa(place: str) -> str:
    """El lugar configurado, cuando no hay memoria que lo acompañe."""
    if not place:
        return ""
    return textos().prompt.lugar_sin_casa.format(lugar=place)
