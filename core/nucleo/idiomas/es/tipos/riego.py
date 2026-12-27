"""Riego, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.riego import Frases

TEXTOS = Frases(
    estados=MappingProxyType(
        {"open": "abierto", "closed": "cerrado", "opening": "abriéndose", "closing": "cerrándose"}
    ),
    verbos=MappingProxyType({"open": "abrí", "closed": "cerré"}),
    esta="{nombre} está {estado}.",
    estado_desconocido="No sé en qué estado está {nombre}.",
    ya_estaba="{nombre} ya estaba {estado}.",
    listo="Listo, {verbo} {nombre}.",
)
