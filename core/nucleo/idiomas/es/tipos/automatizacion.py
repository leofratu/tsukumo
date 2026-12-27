"""Automatizaciones, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.automatizacion import Frases

TEXTOS = Frases(
    estados=MappingProxyType({"on": "activada", "off": "desactivada"}),
    esta="{nombre} está {estado}.",
    ya_estaba="{nombre} ya estaba {estado}.",
    no_pude=MappingProxyType({"on": "No pude activar {nombre}.", "off": "No pude desactivar {nombre}."}),
    listo=MappingProxyType({"on": "Listo, activé {nombre}.", "off": "Listo, desactivé {nombre}."}),
)
