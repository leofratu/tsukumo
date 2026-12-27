"""Lo que responde el sideband de OpenAI, en español."""

from __future__ import annotations

from ....live import Frases

TEXTOS = Frases(
    sin_pedido="No hay un pedido nuevo.",
    sin_herramienta="No tengo esa herramienta.",
    no_entendido="No entendí un pedido de luz.",
)
