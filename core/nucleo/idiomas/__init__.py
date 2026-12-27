"""Los textos que Jarvis dice o le da al modelo, por idioma.

El idioma se elige una vez al arrancar, antes de atender, con `usar`. Las frases
se piden con `textos()` al usarlas, nunca se copian a una constante de módulo:
quedarían fijas en el idioma que había al importar.

Importar este paquete no carga ningún idioma: los textos de un tipo o de un
proveedor importan su dataclass desde el módulo que, a su vez, importa `textos`.
"""

from __future__ import annotations

from collections.abc import Callable

from .contrato import Textos

POR_DEFECTO = "es"


def _es() -> Textos:
    from .es import TEXTOS

    return TEXTOS


IDIOMAS: dict[str, Callable[[], Textos]] = {"es": _es}

_actual: Textos | None = None


def buscar(codigo: str) -> Callable[[], Textos]:
    """Cómo cargar ese idioma; no lo carga."""
    try:
        return IDIOMAS[codigo]
    except KeyError:
        hay = ", ".join(sorted(IDIOMAS))
        raise ValueError(f"idioma «{codigo}» desconocido; hay: {hay}") from None


def usar(codigo: str) -> None:
    global _actual
    _actual = buscar(codigo)()


def textos() -> Textos:
    if _actual is None:
        usar(POR_DEFECTO)
    return _actual
