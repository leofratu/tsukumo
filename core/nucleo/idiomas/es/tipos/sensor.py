"""Sensores, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.sensor import Frases

TEXTOS = Frases(
    estados=MappingProxyType({"on": "activo", "off": "inactivo"}),
    esta="{nombre} está {estado}.",
    marca="{nombre} marca {valor}.",
)
