"""El idioma de juguete `zz`: la forma de `es`, sin una palabra en español.

Cada frase es `⟦área.campo⟧` con los mismos huecos. En un mapa las claves son
protocolo o configuración y se conservan: lo que cambia con el idioma son los
valores.
"""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import fields, is_dataclass, replace
import re
from string import Formatter
from types import MappingProxyType
from typing import Any

import pytest

from nucleo import idiomas


def _patron(valor: re.Pattern, marca: str) -> re.Pattern:
    # Calza solo con su marca; los grupos quedan vacíos, con sus nombres.
    nombres = {numero: nombre for nombre, numero in valor.groupindex.items()}
    grupos = "".join(
        f"(?P<{nombres[n]}>)" if n in nombres else "()" for n in range(1, valor.groups + 1)
    )
    return re.compile(re.escape(marca) + grupos, valor.flags)


def _valor(valor: Any, ruta: str) -> Any:
    marca = f"⟦{ruta}⟧"
    if is_dataclass(valor):
        return replace(
            valor,
            **{c.name: _valor(getattr(valor, c.name), f"{ruta}.{c.name}") for c in fields(valor)},
        )
    if isinstance(valor, str):
        huecos = [h for _, h, _, _ in Formatter().parse(valor) if h is not None]
        return marca + "".join(f" {{{h}}}" for h in huecos)
    if isinstance(valor, Mapping):
        return MappingProxyType({k: _valor(v, f"{ruta}.{k}") for k, v in valor.items()})
    if isinstance(valor, tuple):
        return tuple(_valor(v, f"{ruta}.{i}") for i, v in enumerate(valor))
    if isinstance(valor, frozenset):
        return frozenset(_valor(v, f"{ruta}.{i}") for i, v in enumerate(sorted(valor)))
    if isinstance(valor, re.Pattern):
        return _patron(valor, marca)
    if callable(valor):
        if ruta.endswith(".orden"):
            modelo = valor(("⟦⟧",))
            return lambda *datos, **mas: _patron(modelo, marca)
        return lambda *datos, **mas: " ".join([marca, *map(str, [*datos, *mas.values()])])
    raise TypeError(f"el juguete no sabe generar {ruta}")


def juguete_de(textos: Any) -> Any:
    """Misma forma que `textos`, un dataclass con un campo por área."""
    return replace(
        textos, **{c.name: _valor(getattr(textos, c.name), c.name) for c in fields(textos)}
    )


def campos_dichos(frases: Iterable[str], area: str, datos: Iterable[str] = ()) -> set[str]:
    """Qué campos de `area` aparecen; falla si queda una letra fuera de las marcas.

    `datos` son las palabras que la prueba pone ella (una habitación, un nombre).
    """
    vistos: set[str] = set()
    for frase in frases:
        vistos.update(re.findall(rf"⟦{re.escape(area)}\.(\w+)", frase))
        resto = re.sub(r"⟦[^⟧]*⟧", "", frase)
        for dato in sorted(datos, key=len, reverse=True):
            resto = re.sub(rf"(?<!\w){re.escape(dato)}(?!\w)", "", resto)
        assert not any(c.isalpha() for c in resto), frase
    return vistos


@pytest.fixture
def juguete(monkeypatch: pytest.MonkeyPatch):
    zz = juguete_de(idiomas.buscar("es")())
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", lambda: zz)
    idiomas.usar("zz")
    try:
        yield zz
    finally:
        idiomas.usar("es")
