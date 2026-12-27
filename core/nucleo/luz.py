"""Una sola herramienta: encender o apagar una luz de la lista blanca."""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Mapping
from dataclasses import dataclass
import re

from . import asistente
from .idiomas import textos

_DEFAULT_CONTROL = "input_boolean.asistente_control"
_POLL_S = 0.2


@dataclass(frozen=True)
class Frases:
    """Cómo se pide una luz de oído y lo que se responde."""

    separador: re.Pattern  # entre una cláusula y otra
    orden: Callable[[tuple[str, ...]], re.Pattern]  # grupos `saludo`, `verb` y `area`
    negacion: re.Pattern
    raiz_apagar: str  # con esto empieza el verbo que apaga
    rechazada: str
    control_apagado: str
    sin_confirmar: str
    no_enviada: str
    lugar: Mapping[str, str]  # por pieza de `[luces]`
    lugar_otro: str  # {area}
    hice: Mapping[str, str]  # por estado: `on`, `off`
    hecho: str  # {verbo}, {lugar}
    esta: Mapping[str, str]  # por estado: `on`, `off`
    ya_estaba: str  # {lugar}, {estado}
    no_responde: str  # {lugar}


def frases() -> Frases:
    return textos().tipos["luz"]


@dataclass(frozen=True)
class LuzResult:
    ok: bool
    spoken: str
    entity_id: str | None


def interpretar(text: str) -> tuple[str, str] | None:
    if not isinstance(text, str):
        return None
    f = frases()
    nombres = tuple(
        sorted(
            {asistente.actual().activacion.casefold(), asistente.actual().nombre.casefold()},
            key=lambda nombre: (-len(nombre), nombre),
        )
    )
    permitidos = set(nombres)
    orden = f.orden(nombres)
    for clause in f.separador.split(text.strip().lower()):
        clause = clause.strip(" ,")
        if not clause or f.negacion.match(clause):
            continue
        match = orden.match(clause)
        if match is None:
            continue
        saludo = match.groupdict().get("saludo")
        if saludo and saludo.casefold() not in permitidos:
            continue
        verb = match.group("verb")
        estado = "off" if verb.startswith(f.raiz_apagar) else "on"
        return match.group("area"), estado
    return None


def resolve_light(area: str, lights: Mapping[str, str]) -> tuple[str, str] | None:
    if not isinstance(area, str):
        return None
    key = area.strip().lower()
    entity = lights.get(key)
    if entity is None:
        return None
    return key, entity


async def aplicar_luz(
    ha: object,
    area: str,
    estado: str,
    *,
    lights: Mapping[str, str],
    control_entity: str = _DEFAULT_CONTROL,
    confirm_seconds: float = 3.0,
    deadline: float | None = None,
    before_command=None,
) -> LuzResult | None:
    resolved = resolve_light(area, lights)
    if resolved is None or estado not in ("on", "off"):
        return LuzResult(False, frases().rechazada, None)
    room, entity = resolved
    get_state = getattr(ha, "get_state", None)
    turn = getattr(ha, "turn", None)
    if get_state is None or turn is None:
        return LuzResult(False, frases().sin_confirmar, entity)

    async def read(target: str, left: float):
        if deadline is None:
            return await get_state(target)
        budget = _remaining(deadline)
        if budget <= 0 or left <= 0:
            return None
        return await get_state(target, timeout_s=min(left, budget))

    control = await read(control_entity, _remaining(deadline) if deadline is not None else confirm_seconds)
    if control != "on":
        return LuzResult(False, frases().control_apagado, entity)
    current = await read(entity, _remaining(deadline) if deadline is not None else confirm_seconds)
    if current in (None, "unavailable"):
        return LuzResult(False, _unresponsive(room), entity)
    if current == estado:
        return LuzResult(True, _already(room, estado), entity)
    left = _remaining(deadline) if deadline is not None else None
    if left is not None and left <= 0:
        return LuzResult(False, frases().no_enviada, entity)
    if before_command is not None and not await before_command():
        return None
    if left is None:
        turned = await turn(entity, estado == "on")
    else:
        turned = await turn(entity, estado == "on", timeout_s=left)
    if not turned:
        return LuzResult(False, frases().sin_confirmar, entity)
    loop = asyncio.get_running_loop()
    confirm_deadline = loop.time() + max(0.0, confirm_seconds)
    if deadline is not None:
        confirm_deadline = min(confirm_deadline, deadline)
    state = await _confirm(read, entity, estado, confirm_deadline)
    if state == estado:
        return LuzResult(True, _spoken(room, estado), entity)
    if state == "unavailable":
        return LuzResult(False, _unresponsive(room), entity)
    return LuzResult(False, frases().sin_confirmar, entity)


def _remaining(deadline: float | None) -> float:
    if deadline is None:
        return 0.0
    return deadline - asyncio.get_running_loop().time()


async def _confirm(read, entity: str, estado: str, deadline: float) -> str | None:
    loop = asyncio.get_running_loop()
    state: str | None = None
    while True:
        left = deadline - loop.time()
        if left <= 0:
            return state
        state = await read(entity, left)
        if state == estado:
            return state
        remaining = deadline - loop.time()
        if remaining <= 0:
            return state
        await asyncio.sleep(min(_POLL_S, remaining))


def _where(area: str) -> str:
    return frases().lugar.get(area) or frases().lugar_otro.format(area=area.replace("_", " "))


def _spoken(area: str, estado: str) -> str:
    return frases().hecho.format(verbo=frases().hice[estado], lugar=_where(area))


def _already(area: str, estado: str) -> str:
    return frases().ya_estaba.format(lugar=_where(area), estado=frases().esta[estado])


def _unresponsive(area: str) -> str:
    return frases().no_responde.format(lugar=_where(area))
