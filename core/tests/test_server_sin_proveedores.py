"""`server.py` no nombra a ningún proveedor de voz: eso va en `voz/`."""

from __future__ import annotations

from pathlib import Path

from nucleo import server
from nucleo.voz.registro import PROVEEDORES


def test_server_no_nombra_a_ningun_proveedor() -> None:
    texto = Path(server.__file__).read_text(encoding="utf-8").lower()
    nombres = {*PROVEEDORES, "google"}
    assert sorted(nombre for nombre in nombres if nombre in texto) == []
