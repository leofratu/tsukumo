"""Cortinas, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.cortina import Frases

TEXTOS = Frases(
    estados=MappingProxyType(
        {"open": "abierta", "closed": "cerrada", "opening": "abriéndose", "closing": "cerrándose"}
    ),
    esta="{nombre} está {estado}.",
    estado_desconocido="No sé en qué estado está {nombre}.",
    ya_estaba="{nombre} ya estaba {estado}.",
    listo=MappingProxyType(
        {"abrir": "Listo, abro {nombre}.", "cerrar": "Listo, cierro {nombre}.", "detener": "Listo, detuve {nombre}."}
    ),
    prohibida="No manejo puertas, ventanas ni cosas que no reconozco: {nombre}.",
    grupo=(
        "No manejo grupos, porque pueden incluir un portón o un garaje. "
        "Configura cada cortina por separado: {nombre}."
    ),
)
