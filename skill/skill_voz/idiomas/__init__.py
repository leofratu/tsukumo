"""Registro de idiomas: sumar uno es agregar su archivo y una línea en ``IDIOMAS``."""

from __future__ import annotations

import re

from . import es
from .contrato import Textos, TextosYoutube

IDIOMAS: dict[str, Textos] = {
    "es": es.TEXTOS,
}

IDIOMAS_YOUTUBE: dict[str, TextosYoutube] = {
    "es": es.TEXTOS_YOUTUBE,
}


def _codigo(language: str) -> str:
    return re.split("[-_]", language, maxsplit=1)[0].lower()


def textos(language: str) -> Textos:
    """Return the phrases for a language tag such as ``es`` or ``es-CL``."""
    codigo = _codigo(language)
    try:
        return IDIOMAS[codigo]
    except KeyError:
        disponibles = ", ".join(sorted(IDIOMAS))
        raise ValueError(f"idioma «{language}» sin textos; hay: {disponibles}") from None


def textos_youtube(language: str) -> TextosYoutube:
    """Return the YouTube phrases for a language tag."""
    codigo = _codigo(language)
    try:
        return IDIOMAS_YOUTUBE[codigo]
    except KeyError:
        disponibles = ", ".join(sorted(IDIOMAS_YOUTUBE))
        raise ValueError(
            f"idioma «{language}» sin textos de YouTube; hay: {disponibles}"
        ) from None
