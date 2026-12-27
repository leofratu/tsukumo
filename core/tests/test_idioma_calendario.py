"""Área `calendario`: las frases byte a byte y cada camino que las produce."""

from __future__ import annotations

from dataclasses import fields
from datetime import date, datetime
from zoneinfo import ZoneInfo

import pytest

from nucleo import calendario as cal, idiomas
from nucleo.recordatorios import describir
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)

UTC = ZoneInfo("UTC")
# Miércoles 2031-01-15 12:00 UTC.
AHORA = int(datetime(2031, 1, 15, 12, 0, tzinfo=UTC).timestamp())
MEDIANOCHE = date(2031, 1, 15)


def _epoch(*partes: int) -> int:
    return int(datetime(*partes, tzinfo=UTC).timestamp())


# Cada camino de calendario.py que lanza un error, con la frase que se dice.
CASOS = [
    (lambda: cal._hora(7, False), "la hora tiene que venir como HH:MM"),
    (lambda: cal._hora("siete", False), "la hora tiene que venir como HH:MM"),
    (lambda: cal._hora("13:00", True), "con hora ambigua el reloj va de 1 a 12"),
    (lambda: cal._hora("24:00", False), "la hora tiene que estar entre 0 y 23"),
    (lambda: cal._hora("10:60", False), "los minutos tienen que estar entre 0 y 59"),
    (lambda: cal._repeticion("x"), "la repetición tiene que ser diaria, laborables o dias"),
    (lambda: cal._dias(None, "dias"), "con repetición por días hace falta la lista de días"),
    (lambda: cal._dias([], "dias"), "los días tienen que ser una lista del 0 al 6"),
    (lambda: cal._dias([7], "dias"), "los días tienen que ser números del 0 al 6"),
    (lambda: cal._dias([1], "diaria"), "la lista de días solo va con repetición por días"),
    (lambda: cal._fecha(3, AHORA, UTC), "la fecha tiene que venir como AAAA-MM-DD o MM-DD"),
    (lambda: cal._fecha("mayo", AHORA, UTC), "la fecha tiene que venir como AAAA-MM-DD o MM-DD"),
    (lambda: cal._fecha("02-30", AHORA, UTC), "esa fecha no existe"),
    (lambda: cal._fecha("2031-02-30", AHORA, UTC), "esa fecha no existe"),
    (lambda: cal._fecha("02-29", _epoch(2033, 3, 1), UTC), "esa fecha queda a más de un año"),
    (lambda: cal._fecha("2033-01-01", AHORA, UTC), "esa fecha queda a más de un año"),
    (lambda: cal._fecha("2030-01-01", AHORA, UTC), "esa fecha ya pasó"),
    # Samoa saltó el 30 de diciembre de 2011 entero.
    (
        lambda: cal._resolver_local(date(2011, 12, 30), 12, 0, ZoneInfo("Pacific/Apia")),
        "no se pudo resolver la hora local",
    ),
    (lambda: cal._resolver_hora(1, 0, MEDIANOCHE, True, _epoch(2031, 1, 15, 14), UTC), "esa hora ya pasó"),
    (lambda: cal._resolver_hora(1, 0, MEDIANOCHE, False, AHORA, UTC), "esa hora ya pasó"),
    (lambda: cal._resolver_dia("hoy", 1, 0, False, AHORA, UTC), "esa hora ya pasó"),
    (lambda: cal._resolver_repeticion(8, 0, False, "dias", [], AHORA, UTC), "no encontré una hora futura"),
]


@pytest.mark.parametrize(("llamada", "frase"), CASOS)
def test_cada_error_dice_su_frase_exacta(llamada, frase: str) -> None:
    with pytest.raises(cal.RecordatoriosError) as caught:
        llamada()
    assert str(caught.value) == frase


@pytest.mark.parametrize(
    ("cuando", "dicho"),
    [
        ((2031, 1, 15, 18, 5), "hoy a las 18:05"),
        ((2031, 1, 16, 7, 0), "mañana a las 07:00"),
        ((2031, 1, 20, 9, 30), "el lunes 20 de enero a las 09:30"),
    ],
)
def test_la_fecha_se_dice_igual(cuando: tuple[int, ...], dicho: str) -> None:
    assert describir(_epoch(*cuando), AHORA, UTC) == dicho


def test_cada_dia_y_cada_mes_se_dicen_igual() -> None:
    semana = [describir(_epoch(2031, 2, dia, 9), AHORA, UTC).split()[1] for dia in range(3, 10)]
    assert semana == ["lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo"]
    meses = [describir(_epoch(2032, mes, 1, 9), AHORA, UTC).split()[4] for mes in range(1, 13)]
    assert meses == [
        "enero", "febrero", "marzo", "abril", "mayo", "junio",
        "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre",
    ]


def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho = []
    for llamada, _ in CASOS:
        with pytest.raises(cal.RecordatoriosError) as caught:
            llamada()
        dicho.append(str(caught.value))
    for cuando in ((2031, 1, 15, 18), (2031, 1, 16, 7), (2031, 1, 20, 9), (2032, 1, 15, 9)):
        dicho.append(describir(_epoch(*cuando), AHORA, UTC))

    campos = {campo.name for campo in fields(juguete.calendario)}
    assert campos_dichos(dicho, "calendario") == campos


@pytest.mark.parametrize(
    ("hoy", "cuando", "dicho"),
    [
        ((2026, 12, 24), (2027, 12, 24), "el viernes 24 de diciembre de 2027 a las 18:00"),
        ((2026, 12, 24), (2027, 12, 25), "el sábado 25 de diciembre de 2027 a las 18:00"),
        ((2026, 12, 24), (2027, 12, 23), "el jueves 23 de diciembre a las 18:00"),
        ((2026, 12, 24), (2027, 1, 5), "el martes 5 de enero a las 18:00"),
        ((2028, 2, 27), (2028, 2, 29), "el martes 29 de febrero a las 18:00"),
        ((2027, 3, 1), (2028, 2, 29), "el martes 29 de febrero a las 18:00"),
    ],
)
def test_el_ano_se_dice_solo_si_no_es_la_proxima_vez_que_cae_el_dia(
    hoy: tuple[int, int, int], cuando: tuple[int, int, int], dicho: str
) -> None:
    ahora = datetime(*hoy, 12, 0, tzinfo=UTC).timestamp()
    momento = datetime(*cuando, 18, 0, tzinfo=UTC).timestamp()
    assert describir(momento, ahora, UTC) == dicho
