"""Interruptores, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.interruptor import Frases

TEXTOS = Frases(
    estados=MappingProxyType({"on": "encendido", "off": "apagado"}),
    esta="{nombre} está {estado}.",
    ya_estaba="{nombre} ya estaba {estado}.",
    listo=MappingProxyType({"on": "Listo, encendí {nombre}.", "off": "Listo, apagué {nombre}."}),
)
