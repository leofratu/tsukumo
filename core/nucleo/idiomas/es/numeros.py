"""Cuántos, como se dicen en español."""

from __future__ import annotations

_EN_PALABRAS = dict(
    enumerate(("dos", "tres", "cuatro", "cinco", "seis", "siete", "ocho", "nueve", "diez"), 2)
)


def en_palabras(numero: int) -> str:
    """De dos a diez en palabras; el resto en cifras. El uno lo redacta cada frase."""
    return _EN_PALABRAS.get(numero, str(numero))
