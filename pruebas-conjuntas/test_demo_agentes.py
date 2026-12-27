"""El demo y la configuración de las pruebas de la skill usan los mismos agentes."""

from __future__ import annotations

import ast
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[1]
DEMO = RAIZ / "demo" / "run_demo.py"
CONFTEST = RAIZ / "skill" / "tests" / "conftest.py"


def _constantes_del_demo() -> dict[str, str]:
    arbol = ast.parse(DEMO.read_text(encoding="utf-8"))
    valores: dict[str, str] = {}
    for nodo in arbol.body:
        if (
            isinstance(nodo, ast.Assign)
            and len(nodo.targets) == 1
            and isinstance(nodo.targets[0], ast.Name)
            and nodo.targets[0].id in ("CHAT", "CONTROL")
            and isinstance(nodo.value, ast.Constant)
            and isinstance(nodo.value.value, str)
        ):
            valores[nodo.targets[0].id] = nodo.value.value
    return valores


def _agentes_de_conftest() -> dict[str, str]:
    arbol = ast.parse(CONFTEST.read_text(encoding="utf-8"))
    valores: dict[str, str] = {}
    for nodo in ast.walk(arbol):
        if not isinstance(nodo, ast.Call):
            continue
        for palabra in nodo.keywords:
            if (
                palabra.arg in ("chat_agent_id", "control_agent_id")
                and isinstance(palabra.value, ast.Constant)
                and isinstance(palabra.value.value, str)
            ):
                valores[palabra.arg] = palabra.value.value
    return valores


def test_agentes_del_demo_coinciden_con_conftest() -> None:
    demo = _constantes_del_demo()
    conftest = _agentes_de_conftest()

    assert demo["CHAT"] == conftest["chat_agent_id"]
    assert demo["CONTROL"] == conftest["control_agent_id"]
