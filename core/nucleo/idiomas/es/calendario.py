"""Fechas, horas y repeticiones de los recordatorios, en español."""

from __future__ import annotations

from datetime import date

from ..contrato import Calendario

_DIAS = ("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")
_MESES = (
    "enero", "febrero", "marzo", "abril", "mayo", "junio",
    "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre",
)


def _fecha(dia: date) -> str:
    return f"el {_DIAS[dia.weekday()]} {dia.day} de {_MESES[dia.month - 1]}"


def _fecha_con_ano(dia: date) -> str:
    return f"{_fecha(dia)} de {dia.year}"


def _momento(dia: str, hora: str) -> str:
    return f"{dia} a las {hora}"


TEXTOS = Calendario(
    hora_formato="la hora tiene que venir como HH:MM",
    hora_ambigua_rango="con hora ambigua el reloj va de 1 a 12",
    hora_rango="la hora tiene que estar entre 0 y 23",
    minutos_rango="los minutos tienen que estar entre 0 y 59",
    # diaria, laborables y dias son valores del protocolo: no se traducen.
    repeticion_desconocida="la repetición tiene que ser diaria, laborables o dias",
    faltan_dias="con repetición por días hace falta la lista de días",
    dias_no_lista="los días tienen que ser una lista del 0 al 6",
    dias_fuera_de_rango="los días tienen que ser números del 0 al 6",
    dias_sin_repeticion="la lista de días solo va con repetición por días",
    fecha_formato="la fecha tiene que venir como AAAA-MM-DD o MM-DD",
    fecha_no_existe="esa fecha no existe",
    fecha_muy_lejos="esa fecha queda a más de un año",
    fecha_pasada="esa fecha ya pasó",
    hora_local="no se pudo resolver la hora local",
    hora_pasada="esa hora ya pasó",
    sin_hora_futura="no encontré una hora futura",
    hoy="hoy",
    manana="mañana",
    fecha=_fecha,
    fecha_con_ano=_fecha_con_ano,
    momento=_momento,
)
