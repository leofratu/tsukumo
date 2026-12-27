"""Pedir una luz de oído y lo que se responde, en español."""

from __future__ import annotations

import re
from types import MappingProxyType

from ....luz import Frases

_ORDEN: tuple[tuple[str, ...], re.Pattern[str]] | None = None


def orden(nombres: tuple[str, ...]) -> re.Pattern[str]:
    """La orden de luz, con el saludo limitado a los nombres permitidos."""
    global _ORDEN
    actual = _ORDEN
    if actual is None or actual[0] != nombres:
        saludo = "|".join(re.escape(nombre) for nombre in sorted(set(nombres), key=len, reverse=True))
        patron = re.compile(
            rf"^(?:(?:oye|hey)\s+(?P<saludo>{saludo})\s*(?:[,:]\s*)?)?"
            r"(?P<verb>apaga(?:r)?|enciende(?:r)?|prende(?:r)?)\s+"
            r"la\s+luz\s+"
            r"(?:del|de\s+la|de)\s+"
            r"(?P<area>[0-9a-záéíóúñ_]+)\b",
            re.IGNORECASE,
        )
        _ORDEN = (nombres, patron)
        return patron
    return actual[1]


TEXTOS = Frases(
    separador=re.compile(r"(?<!\s)\s+y\s+|[.;?!]"),
    orden=orden,
    negacion=re.compile(r"^(?:no|nunca|tampoco)\b", re.IGNORECASE),
    raiz_apagar="apag",
    rechazada="Esa luz no está permitida.",
    control_apagado="El control de la casa está desactivado.",
    sin_confirmar="No pude confirmar el cambio de la luz.",
    no_enviada="No pude cambiar la luz.",
    lugar=MappingProxyType(
        {
            "living": "del living",
            "cocina": "de la cocina",
            "dormitorio": "del dormitorio",
        }
    ),
    lugar_otro="de {area}",
    hice=MappingProxyType({"off": "apagué", "on": "encendí"}),
    hecho="Listo, {verbo} la luz {lugar}.",
    esta=MappingProxyType({"off": "apagada", "on": "encendida"}),
    ya_estaba="La luz {lugar} ya estaba {estado}.",
    no_responde="La luz {lugar} no responde.",
)
