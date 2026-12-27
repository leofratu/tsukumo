"""Áreas `encargos`, `herramientas` y errores de `recordatorios`: byte a byte."""

from __future__ import annotations

import json
from dataclasses import fields
from pathlib import Path

import pytest

import recorrido_encargos as recorrido
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)

FRASES = Path(__file__).parent / "idioma_frases"


@pytest.mark.parametrize("nombre", ["de_encargos", "de_recordatorios", "de_despacho"])
def test_cada_frase_se_dice_igual(tmp_path: Path, nombre: str) -> None:
    esperado = json.loads((FRASES / f"{nombre}.json").read_text(encoding="utf-8"))
    assert getattr(recorrido, nombre)(tmp_path) == esperado


# Lo que pone el recorrido: ids, textos, estados del protocolo y la zona de los datos.
DATOS = [
    "e1", "r1", "pan", "uno", "dos", "P", "C", "R",
    "en_espera", "trabajando", "listo", "espera_ok",
]


# De `recordatorios`, este recorrido dice solo los errores que la voz repite; el
# área entera la cubre `test_idioma_recordatorios.py`.
ERRORES_DE_RECORDATORIOS = {
    "dia_invalido", "dia_con_en_minutos", "ambigua_booleano", "en_minutos_mezclado",
    "en_minutos_rango", "falta_hora", "dia_con_fecha", "dia_con_repeticion",
    "fecha_con_repeticion", "no_existe", "falta_criterio", "no_encontrado",
    "disponible", "nada_a_las", "nada_a_las_pero_hay", "nombres",
}


@pytest.mark.parametrize(
    ("area", "nombres"),
    [
        ("encargos", ["de_encargos"]),
        ("recordatorios", ["de_recordatorios"]),
        ("herramientas", ["de_despacho"]),
    ],
)
def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(
    tmp_path: Path, juguete, area: str, nombres: list[str]
) -> None:
    dicho = []
    for nombre in nombres:
        dicho += getattr(recorrido, nombre)(tmp_path)
    esperados = {campo.name for campo in fields(getattr(juguete, area))}
    if area == "recordatorios":
        assert ERRORES_DE_RECORDATORIOS <= esperados
        esperados = ERRORES_DE_RECORDATORIOS
    assert campos_dichos(dicho, area, DATOS) == esperados
