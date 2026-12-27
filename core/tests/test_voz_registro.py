"""El registro de proveedores de voz: qué declara cada uno."""

from __future__ import annotations

from nucleo.voz.registro import PROVEEDORES


def test_cada_proveedor_declara_sus_capacidades() -> None:
    declarado = {
        nombre: (p.capacidades.herramientas, p.capacidades.renovable, p.capacidades.preparada)
        for nombre, p in PROVEEDORES.items()
    }
    assert {n: declarado[n] for n in ("gemini", "openai")} == {"gemini": ("app", True, True), "openai": ("core", False, False)}
    assert {herramientas for herramientas, _, _ in declarado.values()} <= {"app", "core"}


def test_cada_proveedor_trae_las_funciones_de_lo_que_declara() -> None:
    for proveedor in PROVEEDORES.values():
        assert (proveedor.renovar is not None) is proveedor.capacidades.renovable
        assert (proveedor.preparar is not None) is proveedor.capacidades.preparada


def test_solo_los_renovables_saben_cobrar_una_renovacion() -> None:
    for proveedor in PROVEEDORES.values():
        assert (proveedor.costo_renovacion is not None) is proveedor.capacidades.renovable


def test_cada_proveedor_declara_como_se_habla_con_el() -> None:
    dialectos = {n: p.capacidades.dialecto for n, p in PROVEEDORES.items()}
    assert {n: dialectos[n] for n in ("gemini", "openai")} == {"gemini": "gemini", "openai": "openai"}
    assert all(isinstance(d, str) and d for d in dialectos.values())
