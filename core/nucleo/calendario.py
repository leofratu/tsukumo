"""Fechas, horas y repeticiones de los recordatorios.

Funciones puras: sin disco, sin candado y sin estado del store.
"""

from __future__ import annotations

from datetime import date, datetime, timedelta, timezone as dt_timezone
import re
from zoneinfo import ZoneInfo

from .idiomas import textos

REPETICIONES = frozenset({"diaria", "laborables", "dias"})
MAX_DIAS_ADELANTO = 366

_HORA = re.compile(r"^(\d{1,2}):(\d{2})$")
_FECHA = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_FECHA_CORTA = re.compile(r"^\d{2}-\d{2}$")

_DIAS = ("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")
_DIA_SEMANA = {nombre: indice for indice, nombre in enumerate(_DIAS)}
_DIAS_RELATIVOS = frozenset({"hoy", "mañana", "pasado_mañana"})
_DIAS_VALIDOS = _DIAS_RELATIVOS | frozenset(_DIA_SEMANA)


class RecordatoriosError(Exception):
    """Base de los errores de recordatorios."""


class HoraInvalida(RecordatoriosError):
    """La hora o los minutos no son válidos."""


class FechaInvalida(RecordatoriosError):
    """La fecha no es válida o queda demasiado lejos."""


class Pasado(RecordatoriosError):
    """La hora pedida ya pasó y la fecha era explícita."""


def _hora(valor: object, ambigua: bool) -> tuple[int, int]:
    if not isinstance(valor, str):
        raise HoraInvalida(textos().calendario.hora_formato)
    encontrado = _HORA.match(valor.strip())
    if encontrado is None:
        raise HoraInvalida(textos().calendario.hora_formato)
    hora, minuto = int(encontrado.group(1)), int(encontrado.group(2))
    if ambigua:
        if not 1 <= hora <= 12:
            raise HoraInvalida(textos().calendario.hora_ambigua_rango)
    elif not 0 <= hora <= 23:
        raise HoraInvalida(textos().calendario.hora_rango)
    if not 0 <= minuto <= 59:
        raise HoraInvalida(textos().calendario.minutos_rango)
    return hora, minuto


def _hora_simple(valor: object) -> str:
    hora, minuto = _hora(valor, False)
    return f"{hora:02d}:{minuto:02d}"


def _repeticion(valor: object) -> str | None:
    if valor is None:
        return None
    if not isinstance(valor, str) or valor not in REPETICIONES:
        raise HoraInvalida(textos().calendario.repeticion_desconocida)
    return valor


def _dias(valor: object, repeticion: str | None) -> list[int]:
    if valor is None:
        if repeticion == "dias":
            raise HoraInvalida(textos().calendario.faltan_dias)
        return []
    if not isinstance(valor, list) or not valor:
        raise HoraInvalida(textos().calendario.dias_no_lista)
    limpios: list[int] = []
    for dia in valor:
        if isinstance(dia, bool) or not isinstance(dia, int) or not 0 <= dia <= 6:
            raise HoraInvalida(textos().calendario.dias_fuera_de_rango)
        if dia not in limpios:
            limpios.append(dia)
    if repeticion not in (None, "dias"):
        raise HoraInvalida(textos().calendario.dias_sin_repeticion)
    return limpios


def _fecha(valor: object, ahora: int, tz: ZoneInfo) -> date | None:
    if valor is None:
        return None
    if not isinstance(valor, str):
        raise FechaInvalida(textos().calendario.fecha_formato)
    hoy = datetime.fromtimestamp(ahora, tz).date()
    if _FECHA_CORTA.match(valor):
        try:
            mes, dia_mes = (int(parte) for parte in valor.split("-"))
        except ValueError as exc:
            raise FechaInvalida(textos().calendario.fecha_no_existe) from exc
        for anio in (hoy.year, hoy.year + 1, hoy.year + 2):
            try:
                fecha = date(anio, mes, dia_mes)
            except ValueError:
                continue
            if fecha >= hoy:
                break
        else:
            try:
                date(2000, mes, dia_mes)  # bisiesto: admite el 29 de febrero
            except ValueError as exc:
                raise FechaInvalida(textos().calendario.fecha_no_existe) from exc
            raise FechaInvalida(textos().calendario.fecha_muy_lejos)
        if fecha > hoy + timedelta(days=MAX_DIAS_ADELANTO):
            raise FechaInvalida(textos().calendario.fecha_muy_lejos)
        return fecha
    if _FECHA.match(valor) is None:
        raise FechaInvalida(textos().calendario.fecha_formato)
    try:
        fecha = date.fromisoformat(valor)
    except ValueError as exc:
        raise FechaInvalida(textos().calendario.fecha_no_existe) from exc
    if fecha < hoy:
        raise Pasado(textos().calendario.fecha_pasada)
    if fecha > hoy + timedelta(days=MAX_DIAS_ADELANTO):
        raise FechaInvalida(textos().calendario.fecha_muy_lejos)
    return fecha


def _resolver_local(fecha: date, hora: int, minuto: int, tz: ZoneInfo) -> int:
    """Epoch de una hora de pared.

    Si la hora no existe por el salto de verano se usa el primer instante
    válido después del hueco; si existe dos veces se usa la primera lectura.
    """
    objetivo = datetime(fecha.year, fecha.month, fecha.day, hora, minuto)
    for extra in range(0, 181):
        naive = objetivo + timedelta(minutes=extra)
        candidato = naive.replace(tzinfo=tz, fold=0)
        vuelta = candidato.astimezone(dt_timezone.utc).astimezone(tz)
        if (vuelta.year, vuelta.month, vuelta.day, vuelta.hour, vuelta.minute) == (
            naive.year, naive.month, naive.day, naive.hour, naive.minute
        ):
            return int(candidato.timestamp())
    raise HoraInvalida(textos().calendario.hora_local)


def _permitidos(item: dict) -> set[int]:
    if item["repeticion"] == "diaria":
        return {0, 1, 2, 3, 4, 5, 6}
    if item["repeticion"] == "laborables":
        return {0, 1, 2, 3, 4}
    return set(item.get("dias") or ())


def _siguiente(item: dict, despues: int, tz: ZoneInfo) -> int | None:
    if item["repeticion"] is None:
        return None
    hora, minuto = item["hora"]
    local = datetime.fromtimestamp(despues, tz).date()
    inicio = local - timedelta(days=1)
    saltar = set(item.get("saltar", ()))
    permitidos = _permitidos(item)
    for adelanto in range(0, MAX_DIAS_ADELANTO + 2):
        fecha = inicio + timedelta(days=adelanto)
        if fecha.weekday() not in permitidos:
            continue
        vence = _resolver_local(fecha, hora, minuto, tz)
        if vence > despues and vence not in saltar:
            return vence
    return None


def _resolver_hora(
    hora: int, minuto: int, fecha: date | None, ambigua: bool, ahora: int, tz: ZoneInfo
) -> int:
    hoy = datetime.fromtimestamp(ahora, tz).date()
    if ambigua:
        lecturas = [hora % 12, (hora % 12) + 12]
        if fecha is not None:
            for lectura in lecturas:
                vence = _resolver_local(fecha, lectura, minuto, tz)
                if vence > ahora:
                    return vence
            raise Pasado(textos().calendario.hora_pasada)
        for adelanto in range(0, 3):
            objetivo = hoy + timedelta(days=adelanto)
            candidatos = [
                _resolver_local(objetivo, lectura, minuto, tz)
                for lectura in lecturas
            ]
            futuros = [vence for vence in candidatos if vence > ahora]
            if futuros:
                return min(futuros)
        raise Pasado(textos().calendario.hora_pasada)
    if fecha is not None:
        vence = _resolver_local(fecha, hora, minuto, tz)
        if vence <= ahora:
            raise Pasado(textos().calendario.hora_pasada)
        return vence
    vence = _resolver_local(hoy, hora, minuto, tz)
    if vence <= ahora:
        vence = _resolver_local(hoy + timedelta(days=1), hora, minuto, tz)
    return vence


def _resolver_dia(
    dia: str, hora: int, minuto: int, ambigua: bool, ahora: int, tz: ZoneInfo
) -> int:
    hoy = datetime.fromtimestamp(ahora, tz).date()
    lecturas = sorted({hora % 12, (hora % 12) + 12}) if ambigua else [hora]
    if dia in _DIAS_RELATIVOS:
        base = {
            "hoy": hoy,
            "mañana": hoy + timedelta(days=1),
            "pasado_mañana": hoy + timedelta(days=2),
        }[dia]
        candidatos = [
            _resolver_local(base, lectura, minuto, tz)
            for lectura in lecturas
        ]
        futuros = [vence for vence in candidatos if vence > ahora]
        if not futuros:
            raise Pasado(textos().calendario.hora_pasada)
        return min(futuros)
    objetivo = _DIA_SEMANA[dia]
    base = hoy + timedelta(days=(objetivo - hoy.weekday()) % 7)
    for salto in (0, 7):
        fecha = base + timedelta(days=salto)
        candidatos = [
            _resolver_local(fecha, lectura, minuto, tz)
            for lectura in lecturas
        ]
        futuros = [vence for vence in candidatos if vence > ahora]
        if futuros:
            return min(futuros)
    raise Pasado(textos().calendario.hora_pasada)


def _resolver_repeticion(
    hora: int,
    minuto: int,
    ambigua: bool,
    repeticion: str,
    dias: list[int],
    ahora: int,
    tz: ZoneInfo,
) -> tuple[int, list[int]]:
    """Primera ocurrencia futura entre las lecturas, dentro de los días."""
    lecturas = sorted({hora % 12, (hora % 12) + 12}) if ambigua else [hora]
    permitidos = _permitidos({"repeticion": repeticion, "dias": dias})
    hoy = datetime.fromtimestamp(ahora, tz).date()
    inicio = hoy - timedelta(days=1)
    for adelanto in range(0, MAX_DIAS_ADELANTO + 2):
        fecha = inicio + timedelta(days=adelanto)
        if fecha.weekday() not in permitidos:
            continue
        futuros: list[tuple[int, int]] = []
        for lectura in lecturas:
            vence = _resolver_local(fecha, lectura, minuto, tz)
            if vence > ahora:
                futuros.append((vence, lectura))
        if futuros:
            vence, lectura = min(futuros)
            return vence, [lectura, minuto]
    raise Pasado(textos().calendario.sin_hora_futura)
