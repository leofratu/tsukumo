"""Área `avisos`: lo que llega al teléfono, byte a byte."""

from __future__ import annotations

from dataclasses import fields
from datetime import datetime
from types import SimpleNamespace
from zoneinfo import ZoneInfo

import pytest

from nucleo.avisos import Avisos
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)

VENCE = datetime(2031, 1, 15, 18, 5, tzinfo=ZoneInfo("UTC")).timestamp()


def _avisos() -> Avisos:
    return Avisos(SimpleNamespace(timezone="UTC"), lambda: None, lambda: None)


def _encargo(estado: str, **mas) -> dict:
    return {"estado": estado, "texto": "x1", "resumen": "", "dudoso": False, **mas}


CASOS = [
    ({"tipo": "alarma", "texto": "x1"}, "Alarma «x1» de las 18:05."),
    ({"tipo": "temporizador", "texto": ""}, "Temporizador «Temporizador» de las 18:05."),
    ({"texto": "x1", "atrasado": True}, "Aviso atrasado: Recordatorio «x1» de las 18:05."),
    ({"tipo": "otro", "texto": "x1"}, "Otro «x1» de las 18:05."),
]
PERDIDOS = [
    ({"texto": "x1"}, "No se pudo entregar a tiempo el aviso de «x1»."),
    ({}, "No se pudo entregar a tiempo el aviso de «recordatorio»."),
    ({"texto": "x1", "cuantos": 3},
     "No se pudieron entregar a tiempo 3 avisos, el primero de «x1»."),
]
ENCARGOS = [
    (_encargo("espera_ok", resumen="x2"), "El encargo «x1» pregunta: x2"),
    (_encargo("espera_ok"), "El encargo «x1» espera tu respuesta."),
    (_encargo("listo"), "Terminó el encargo «x1»."),
    (_encargo("fallido", dudoso=True), "Puede que haya fallado el encargo «x1»."),
    (_encargo("fallido"), "Falló el encargo «x1»."),
]


def _dichos() -> list[tuple[str, str]]:
    avisos = _avisos()
    return (
        [(avisos._mensaje_recordatorio({"vencimiento": VENCE, **a}), e) for a, e in CASOS]
        + [(avisos._mensaje_perdido(a), e) for a, e in PERDIDOS]
        + [(avisos._mensaje_encargo(a), e) for a, e in ENCARGOS]
    )


@pytest.mark.parametrize("indice", range(len(CASOS) + len(PERDIDOS) + len(ENCARGOS)))
def test_cada_aviso_se_dice_igual(indice: int) -> None:
    dicho, esperado = _dichos()[indice]
    assert dicho == esperado


def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho = [frase for frase, _ in _dichos()]

    campos = {campo.name for campo in fields(juguete.avisos)}
    # «Otro» es el tipo desconocido que pone la prueba.
    assert campos_dichos(dicho, "avisos", ("x1", "x2", "Otro")) == campos
