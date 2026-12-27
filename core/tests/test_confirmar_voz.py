"""`hubo_voz`: la app dice si la persona habló desde que Core pidió confirmar."""

from __future__ import annotations

import pytest
from nucleo.server import _tool_request


def _pedido(argumentos: dict, **extra: object):
    return _tool_request({"call_id": "c1", "name": "dispositivo", "arguments": argumentos, **extra})


@pytest.mark.parametrize(
    ("argumentos", "extra", "esperado"),
    [
        ({"confirmado": True}, {"hubo_voz": False}, {"confirmado": False}),
        ({"confirmado": True}, {"hubo_voz": True}, {"confirmado": True}),
        ({"confirmado": True}, {}, {"confirmado": True}),
        ({"confirmado": True}, {"hubo_voz": None}, {"confirmado": True}),
        # No se agrega la clave ni se arregla un valor mal escrito.
        ({}, {"hubo_voz": False}, {}),
        ({"confirmado": "si"}, {"hubo_voz": False}, {"confirmado": "si"}),
    ],
)
def test_sin_voz_no_vale_el_confirmado(argumentos: dict, extra: dict, esperado: dict) -> None:
    assert _pedido(argumentos, **extra) == ("c1", "dispositivo", esperado)


@pytest.mark.parametrize("valor", ["false", 0, []])
def test_hubo_voz_que_no_es_booleano_se_rechaza(valor: object) -> None:
    assert _pedido({"confirmado": True}, hubo_voz=valor).status == 400
