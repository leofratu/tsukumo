"""Cobertura residual de encargos: ramas de recorte sin reloj."""

from __future__ import annotations

from pathlib import Path

from nucleo.encargos import Encargos


class Reloj:
    def __init__(self, inicio: float = 1_000_000.0) -> None:
        self.ahora = inicio

    def __call__(self) -> float:
        return self.ahora


def test_recortado_sin_ahora_no_agrega_sin_noticias(tmp_path: Path) -> None:
    reloj = Reloj()
    store = Encargos(tmp_path, clock=reloj)
    encargo, _ = store.encargar("revisa los respaldos", session_id="s1")
    interno = store._buscar(store._leer(), encargo["id"])
    assert interno is not None

    assert "sin_noticias" not in store._recortado(interno)
    assert "sin_noticias" in store._recortado(interno, reloj.ahora)
