from __future__ import annotations

from decimal import Decimal

from nucleo.respuestas import _unauthorized
from nucleo.server import _json


def test_json_escribe_los_decimales_como_numeros_con_seis_cifras() -> None:
    respuesta = _json({"a": Decimal("1.5"), "b": [{"c": Decimal("-0.25")}], "d": "ñ"})
    assert respuesta.text == '{"a": 1.500000, "b": [{"c": -0.250000}], "d": "ñ"}\n'
    assert respuesta.headers["Cache-Control"] == "no-store"


def test_el_401_cierra_la_conexion() -> None:
    respuesta = _unauthorized()
    assert respuesta.status == 401
    assert respuesta.headers["Connection"] == "close"
