"""Cada tipo de aparato y cada proveedor de voz tiene sus textos en cada idioma.

Sin esto, la entrada que falte da `KeyError` en plena conversación.
"""

from __future__ import annotations

import pytest

from nucleo import idiomas
from nucleo.tipos import TIPOS
from nucleo.voz.registro import PROVEEDORES

# Se piden con `textos().tipos[...]` sin ser tipos de `TIPOS`.
APARTE = {"comun", "luz"}
# No dicen nada propio. Un proveedor nuevo trae sus textos o se anota aquí.
SIN_TEXTOS = {"gemini"}


@pytest.mark.parametrize("codigo", sorted(idiomas.IDIOMAS))
def test_estan_los_textos_de_cada_tipo(codigo: str) -> None:
    assert set(TIPOS) | APARTE <= set(idiomas.buscar(codigo)().tipos)


@pytest.mark.parametrize("codigo", sorted(idiomas.IDIOMAS))
def test_estan_los_textos_de_cada_proveedor_que_admite_el_idioma(codigo: str) -> None:
    admiten = {
        nombre
        for nombre, proveedor in PROVEEDORES.items()
        if proveedor.idiomas is None or codigo in proveedor.idiomas
    }
    assert admiten - SIN_TEXTOS <= set(idiomas.buscar(codigo)().voz)
