"""La herramienta `dispositivo`: el modelo elige un nombre de la configuración.

Core traduce el nombre a la entidad de Home Assistant. Ni el modelo ni la app
mandan `entity_id`, servicio ni script.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from types import MappingProxyType

from .tipos import TIPOS
from .tipos.contrato import (
    Resultado,
    accion_dicha,
    accion_para,
    acciones_para,
    disponible as _available,
    frases,
    no_puedo_accion,
    no_responde as _no_responde,
    nombre_dicho as _name,
    normalizar as _norm,
    scripts_para,
    sin_confirmar,
    sin_tiempo,
)

CONTROL_ENTITY = "input_boolean.asistente_control"
POLL_S = 0.2
DEDUP_S = 2.0
CONFIRM_MIN_S = 2.0
CONFIRM_MAX_S = 60.0

# El orden en que el modelo ve las acciones.
_ORDEN = (
    "interruptor",
    "clima",
    "riego",
    "opcion",
    "boton",
    "sensor",
    "parlante",
    "automatizacion",
    "tele",
)


# `catalogo` lo recorre para listar las acciones.
_TIPOS: dict[str, tuple[str, ...]] = {
    nombre: tuple(TIPOS[nombre].acciones) for nombre in dict.fromkeys((*_ORDEN, *TIPOS))
}

_LECTURAS = frozenset({"estado"})



@dataclass(frozen=True)
class Dispositivo:
    nombre: str
    tipo: str
    entidad: str
    descripcion: str = ""
    confirmar: frozenset[str] = frozenset()
    # Las del tipo, ya validadas; solo las escritas en la configuración.
    opciones: Mapping[str, object] = field(default_factory=lambda: MappingProxyType({}))


@dataclass
class _Envio:
    sent: bool = False
    sin_respuesta: bool = False


@dataclass
class SessionState:
    pending: dict[str, tuple[str, str, float]] = field(default_factory=dict)
    recent: dict[tuple[str, str, str], tuple[float, Resultado]] = field(default_factory=dict)


class _Expired(Exception):
    pass


class Casa:
    """Lo único que un manejador puede tocar: el aparato de esta orden.

    Pone la entidad de la configuración y rechaza las claves de datos no
    declaradas, los servicios y scripts de otro tipo y todo envío desde una lectura. Antes de cada orden
    pide el permiso, y nada pasa del plazo. El núcleo mira el aparato antes que
    el tipo y esa lectura es la que el tipo recibe.
    """

    def __init__(
        self,
        ha: object,
        disp: Dispositivo,
        accion: str,
        *,
        deadline: float,
        confirm_seconds: float = 3.0,
        before_command=None,
        envio: _Envio | None = None,
        puede_enviar: bool = True,
    ) -> None:
        self._ha = ha
        self._disp = disp
        self._deadline = deadline
        self._confirm_seconds = confirm_seconds
        self._before_command = before_command
        self._envio = envio
        tipo = TIPOS.get(disp.tipo)
        declarada = accion_para(tipo, disp.opciones, accion) if tipo else None
        self._servicios = tipo.servicios if tipo else {}
        self._scripts = scripts_para(tipo, disp.opciones) if tipo else {}
        self._lectura = accion in _LECTURAS or bool(declarada and declarada.lectura)
        self._sin_conexion = bool(declarada and declarada.sin_conexion)
        self._puede_enviar = puede_enviar and not self._lectura
        self._adelantado: list[dict | None] = []

    @property
    def nombre(self) -> str:
        return self._disp.nombre

    @property
    def dominio(self) -> str:
        return self._disp.entidad.split(".", 1)[0]

    @property
    def opciones(self) -> Mapping[str, object]:
        return MappingProxyType(dict(self._disp.opciones))

    async def _mirar(self) -> Resultado | None:
        """«No responde» si el aparato está `unavailable`; si no se pudo leer, None."""
        if self._sin_conexion:
            return None
        data = await self.leer()
        self._adelantado = [data]
        if data is not None and data["state"] == "unavailable":
            return _no_responde(self)
        return None

    async def leer(self) -> dict | None:
        if self._adelantado:
            return self._adelantado.pop()
        return await _read(self._ha, self._disp.entidad, self._deadline)

    async def servicio(self, dominio: str, servicio: str, /, **datos) -> bool | None:
        if not self._admite(self._servicios.get((dominio, servicio)), datos):
            return False
        await self._pedir_permiso()
        left = _left(self._deadline)
        if left <= 0:
            return False
        call = getattr(self._ha, "service", None)
        if call is None:
            return False
        data = {"entity_id": self._disp.entidad, **datos}
        return await call(dominio, servicio, data, timeout_s=left, envio=self._envio)

    async def script(self, nombre: str, /, **datos) -> dict | None:
        if not self._admite(self._scripts.get(nombre), datos):
            return None
        await self._pedir_permiso()
        left = _left(self._deadline)
        if left <= 0:
            return None
        call = getattr(self._ha, "script", None)
        if call is None:
            return None
        data = {"entidad": self._disp.entidad, **datos}
        return await call(nombre, data, timeout_s=left, envio=self._envio)

    async def esperar(self, listo: Callable[[dict], bool]) -> dict | None:
        """Relee hasta que `listo` o venza la espera; devuelve lo último leído."""
        loop = asyncio.get_running_loop()
        until = min(self._deadline, loop.time() + max(0.0, self._confirm_seconds))
        data: dict | None = None
        while True:
            fresh = await _read(self._ha, self._disp.entidad, min(self._deadline, until))
            if fresh is not None:
                data = fresh
                if listo(data):
                    return data
            left = min(until, self._deadline) - loop.time()
            if left <= 0:
                return data
            await asyncio.sleep(min(POLL_S, left))

    def _admite(self, claves: frozenset[str] | None, datos: Mapping[str, object]) -> bool:
        """`claves` es lo declarado para el envío; None si el tipo no lo tiene."""
        return self._puede_enviar and claves is not None and datos.keys() <= claves

    async def _pedir_permiso(self) -> None:
        if self._before_command is not None and not await self._before_command():
            raise _Expired


def dominios(tipo: str) -> frozenset[str]:
    return TIPOS[tipo].dominios


def tipos() -> frozenset[str]:
    return frozenset(_TIPOS)


def servicios(tipo: str) -> frozenset[tuple[str, str]]:
    return frozenset(TIPOS[tipo].servicios) if tipo in TIPOS else frozenset()


def scripts(tipo: str) -> frozenset[str]:
    return frozenset(TIPOS[tipo].scripts) if tipo in TIPOS else frozenset()


def opciones(tipo: str) -> frozenset[str]:
    return frozenset(TIPOS[tipo].opciones) if tipo in TIPOS else frozenset()


def tipos_con_opcion() -> dict[str, tuple[str, ...]]:
    """Cada opción declarada con los tipos que la tienen, en el orden de `TIPOS`."""
    con: dict[str, tuple[str, ...]] = {}
    for nombre, tipo in TIPOS.items():
        for opcion in tipo.opciones:
            con[opcion] = (*con.get(opcion, ()), nombre)
    return con


def presupuesto(tipo: str) -> float:
    return TIPOS[tipo].presupuesto_s if tipo in TIPOS else 10.0


def acciones(tipo: str) -> tuple[str, ...]:
    return _TIPOS.get(tipo, ())


def acciones_de(disp: Dispositivo) -> tuple[str, ...]:
    tipo = TIPOS.get(disp.tipo)
    return acciones_para(tipo, disp.opciones) if tipo is not None else ()


async def ejecutar(
    ha: object,
    nombre: str,
    accion: str,
    valor: str | None = None,
    *,
    devices: Mapping[str, Dispositivo],
    state: SessionState | None = None,
    confirmado: bool = False,
    control_entity: str = CONTROL_ENTITY,
    confirm_seconds: float = 3.0,
    deadline: float | None = None,
    now=None,
    before_command=None,
) -> Resultado | None:
    disp = devices.get(nombre) if isinstance(nombre, str) else None
    if disp is None:
        return Resultado(False, frases().no_en_lista)
    if accion not in acciones_de(disp):
        return no_puedo_accion(disp)
    if disp.opciones.get("solo_estado") and accion in ("activar", "desactivar"):
        return Resultado(False, frases().solo_consulta.format(nombre=_name(disp)))
    session = state if state is not None else SessionState()
    clock = now if now is not None else asyncio.get_running_loop().time
    if deadline is None:
        deadline = asyncio.get_running_loop().time() + presupuesto(disp.tipo)

    if accion in disp.confirmar:
        blocked = await _precheck(ha, disp, accion, valor, deadline, control_entity)
        if blocked is not None:
            if confirmado:  # ese «sí» ya se gastó: la próxima vez se vuelve a preguntar
                session.pending.pop(disp.nombre, None)
            return blocked
        returned = _confirmation(session, disp, accion, valor, confirmado, clock)
        if returned is not None:
            return returned

    key = (disp.nombre, accion, _norm(valor))
    declarada = accion_para(TIPOS[disp.tipo], disp.opciones, accion)
    repetible = bool(declarada and declarada.repetible)
    if repetible:
        hit = session.recent.get(key)
        if hit is not None and 0.0 <= clock() - hit[0] < DEDUP_S:
            return hit[1]

    envio = _Envio()
    try:
        result = await _run(
            ha,
            disp,
            accion,
            valor,
            control_entity=control_entity,
            confirm_seconds=confirm_seconds,
            deadline=deadline,
            before_command=before_command,
            envio=envio,
        )
    except asyncio.CancelledError:
        _remember_sent(session, key, repetible, envio, clock)
        raise
    except _Expired:
        _remember_sent(session, key, repetible, envio, clock)
        return None
    except BaseException:
        _remember_sent(session, key, repetible, envio, clock)
        raise
    if repetible and result.enviada:
        _remember(session, key, result, clock)
    return result


def _remember(session: SessionState, key: tuple[str, str, str], result: Resultado, clock) -> None:
    now_ts = clock()
    for stale in [item for item, (ts, _r) in session.recent.items() if now_ts - ts >= DEDUP_S]:
        del session.recent[stale]
    session.recent[key] = (now_ts, result)


def _remember_sent(
    session: SessionState,
    key: tuple[str, str, str],
    repetible: bool,
    envio: _Envio,
    clock,
) -> None:
    if repetible and envio.sent:
        _remember(session, key, Resultado(False, sin_confirmar(), enviada=True), clock)


def _confirmation(
    session: SessionState,
    disp: Dispositivo,
    accion: str,
    valor: str | None,
    confirmado: bool,
    clock,
) -> Resultado | None:
    normal = _norm(valor)
    at = clock()
    pending = session.pending.get(disp.nombre)
    if confirmado and pending is not None and pending[0] == accion and pending[1] == normal:
        age = at - pending[2]
        if CONFIRM_MIN_S <= age <= CONFIRM_MAX_S:
            del session.pending[disp.nombre]
            return None
        if age < CONFIRM_MIN_S:
            return Resultado(True, _pendiente(disp, accion, valor))
    session.pending[disp.nombre] = (accion, normal, at)
    return Resultado(True, _pendiente(disp, accion, valor))


async def _precheck(ha, disp: Dispositivo, accion: str, valor: str | None, deadline: float, control_entity: str):
    control = await _read(ha, control_entity, deadline)
    if _left(deadline) <= 0:
        return Resultado(False, sin_tiempo())
    if not _available(control) or control["state"] != "on":
        return Resultado(False, frases().control_apagado)
    casa = Casa(ha, disp, accion, deadline=deadline, puede_enviar=False)
    blocked = await casa._mirar()
    if blocked is not None:
        return blocked
    return await _validar(disp.tipo, casa, accion, valor)


async def _validar(tipo: str, casa: Casa, accion: str, valor: str | None):
    modulo = TIPOS.get(tipo)
    if modulo is not None and modulo.validar is not None:
        return await modulo.validar(casa, accion, valor)
    return None


def _pendiente(disp: Dispositivo, accion: str, valor: str | None) -> str:
    decir = TIPOS[disp.tipo].decir_valor
    extra = f" {decir(accion, valor) if decir else valor}" if valor else ""
    return frases().falta_confirmar.format(nombre=_name(disp), accion=accion_dicha(accion), extra=extra)


async def _run(
    ha: object,
    disp: Dispositivo,
    accion: str,
    valor: str | None,
    *,
    control_entity: str,
    confirm_seconds: float,
    deadline: float,
    before_command,
    envio: _Envio | None = None,
) -> Resultado:
    control = await _read(ha, control_entity, deadline)
    if _left(deadline) <= 0:
        return Resultado(False, sin_tiempo())
    if not _available(control) or control["state"] != "on":
        return Resultado(False, frases().control_apagado)
    casa = Casa(
        ha,
        disp,
        accion,
        deadline=deadline,
        confirm_seconds=confirm_seconds,
        before_command=before_command,
        envio=envio,
    )
    if not casa._lectura:  # las lecturas contestan con la frase de su tipo
        blocked = await casa._mirar()
        if blocked is not None:
            return blocked
    result = await TIPOS[disp.tipo].ejecutar(casa, accion, valor)
    return _marcar(result, envio)


def _marcar(result: Resultado, envio: _Envio | None) -> Resultado:
    if envio is None or not envio.sent:
        return result
    if envio.sin_respuesta and not result.ok:
        return Resultado(False, sin_confirmar(), enviada=True)
    if result.enviada:
        return result
    return Resultado(result.ok, result.spoken, enviada=True)


def _left(deadline: float) -> float:
    return deadline - asyncio.get_running_loop().time()


async def _read(ha: object, entity: str, deadline: float) -> dict | None:
    read = getattr(ha, "read", None)
    if read is None:
        return None
    left = _left(deadline)
    if left <= 0:
        return None
    data = await read(entity, timeout_s=left)
    if not isinstance(data, dict):
        return None
    attributes = data.get("attributes")
    if not isinstance(attributes, dict):
        attributes = {}
    state = data.get("state")
    return {"state": state, "attributes": attributes}
