"""Notas de memoria: se leen de Home Assistant o del almacén local.

El texto de una nota es un dato del dueño, nunca una instrucción: se limpia,
se acota y se delimita antes de entrar en la instrucción de la sesión.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Iterable
import re
from typing import Protocol
import unicodedata

from .idiomas import textos

MEMORIA_ENTITY = "sensor.asistente_memoria"
MAX_TEXTO = 200
MIN_OLVIDAR = 3
# HA guarda hasta 40 notas y 2500 caracteres antes de comprimir; si aun así
# sobra, se conservan las más nuevas, en orden cronológico.
MAX_NOTAS = 40
MAX_CARACTERES_MEMORIA = 2500
LEER_TIMEOUT_S = 1.5
CONFIRMAR_TIMEOUT_S = 2.0


class _MemoriaHA(Protocol):
    async def memoria(self, timeout_s: float | None = None) -> list[str] | None: ...


def limpiar_texto(value: object) -> str:
    """Quita saltos, controles y delimitadores; colapsa los espacios."""
    if not isinstance(value, str):
        return ""
    limpio: list[str] = []
    for ch in value:
        if ch in "<>":
            continue
        if ch.isspace() or unicodedata.category(ch).startswith("C"):
            limpio.append(" ")
        else:
            limpio.append(ch)
    return " ".join("".join(limpio).split())


def _notas_validas(notas: Iterable[object]) -> list[str]:
    limpias: list[str] = []
    for nota in notas:
        limpia = limpiar_texto(nota)
        if limpia:
            limpias.append(limpia)
    return limpias


def notas_para_instruccion(notas: Iterable[object]) -> list[str]:
    """Conserva lo que HA aún no comprime; si sobra, las más nuevas."""
    limpias = _notas_validas(notas)
    recientes = limpias[-MAX_NOTAS:]
    elegidas: list[str] = []
    total = 0
    for nota in reversed(recientes):
        if total + len(nota) > MAX_CARACTERES_MEMORIA:
            # Una nota larga no debe dejar fuera a las demás.
            continue
        elegidas.append(nota)
        total += len(nota)
    elegidas.reverse()
    return elegidas


def _lugar_instruccion(place: str, casa: bool) -> str:
    frases = textos().memoria
    lugar = frases.lugar_casa if casa else frases.lugar_sin_casa
    if place:
        return lugar.inicial.format(lugar=place) + lugar.conocido + lugar.resto
    return lugar.desconocido + lugar.resto


def memoria_instruccion(
    notas: Iterable[object] = (), place: str = "", casa: bool = True
) -> str:
    limpias = notas_para_instruccion(notas)
    partes: list[str] = []
    if limpias:
        listado = "\n".join(f"- {nota}" for nota in limpias)
        partes.append(textos().memoria.notas.format(notas=listado))
    partes.append(_lugar_instruccion(place, casa))
    return "".join(partes)


def termina_con(nota: str, texto: str) -> bool:
    return nota.split(": ", 1)[-1].strip().casefold() == texto.strip().casefold()


_FECHA = re.compile(r"^\d{4}-\d{2}-\d{2}:\s*")


def sin_fecha(nota: object) -> str:
    return _FECHA.sub("", str(nota)).strip()


def _normalizar(texto: str) -> str:
    descompuesto = unicodedata.normalize("NFKD", texto)
    sin_tildes = "".join(ch for ch in descompuesto if not unicodedata.combining(ch))
    return " ".join(sin_tildes.casefold().split())


def coincide(nota: str, termino: str) -> bool:
    """Palabras completas consecutivas, sin mayúsculas ni tildes, sin la fecha."""
    texto = _normalizar(sin_fecha(nota))
    buscado = _normalizar(termino)
    if not buscado:
        return False
    patron = r"(?<!\w)" + re.escape(buscado) + r"(?!\w)"
    return re.search(patron, texto) is not None


def es_igual(nota: str, termino: str) -> bool:
    """La nota completa (sin fecha) coincide con el término normalizado."""
    normalizada = _normalizar(sin_fecha(nota))
    buscado = _normalizar(termino)
    return bool(buscado) and normalizada == buscado


def contiene(nota: str, termino: str) -> bool:
    """El término normalizado aparece tal cual dentro de la nota normalizada."""
    buscado = _normalizar(termino)
    if not buscado:
        return False
    return buscado in _normalizar(sin_fecha(nota))


class Memoria:
    """Última copia buena de las notas, en RAM, sin escribirla en logs."""

    def __init__(
        self,
        ha: Callable[[], _MemoriaHA | None],
        *,
        timeout_s: float = LEER_TIMEOUT_S,
    ) -> None:
        self._ha = ha
        self._timeout_s = timeout_s
        self._notas: list[str] = []
        self._version = 0

    @property
    def notas(self) -> list[str]:
        return list(self._notas)

    @property
    def version(self) -> int:
        return self._version

    def actualizar(self, notas: Iterable[object]) -> None:
        self._version += 1
        self._notas = _notas_validas(notas)

    async def leer_actual(self) -> list[str] | None:
        """Lee el sensor con plazo corto; None si HA no responde o no calza."""
        ha = self._ha()
        if ha is None:
            return None
        limite = self._timeout_s + 0.25
        try:
            notas = await asyncio.wait_for(ha.memoria(timeout_s=self._timeout_s), timeout=limite)
        except (TimeoutError, asyncio.TimeoutError):
            return None
        except Exception:  # noqa: BLE001 - la memoria nunca rompe la apertura
            return None
        if notas is None:
            return None
        return _notas_validas(notas)

    async def refrescar(self) -> None:
        version = self._version
        notas = await self.leer_actual()
        if notas is not None and version == self._version:
            self._notas = notas
