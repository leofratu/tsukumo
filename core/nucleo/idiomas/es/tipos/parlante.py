"""Parlantes, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.parlante import Frases

TEXTOS = Frases(
    estados=MappingProxyType(
        {
            "playing": "reproduciendo",
            "paused": "en pausa",
            "idle": "detenido",
            "off": "apagado",
            "on": "encendido",
        }
    ),
    esta="{nombre} está {estado}.",
    volumen_rango="El volumen va de 0 a 100.",
    volumen_listo="Listo, puse el volumen de {nombre} en {volumen}.",
    ya_en_pausa="{nombre} ya estaba en pausa.",
    pausado="Listo, pausé {nombre}.",
    ya_reproduciendo="{nombre} ya estaba reproduciendo.",
    reproduciendo="Listo, puse play en {nombre}.",
)
