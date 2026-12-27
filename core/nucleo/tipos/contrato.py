"""Lo que un tipo de aparato declara, lo que puede tocar y las ayudas comunes.

Un módulo de tipo solo importa de aquí y de `idiomas`.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable, Iterable, Mapping
from dataclasses import dataclass, field
import math
from types import MappingProxyType
from typing import Protocol
import unicodedata

from ..idiomas import textos


@dataclass(frozen=True)
class Frases:
    """Las frases que comparten varios tipos."""

    no_responde: str
    sin_confirmar: str
    no_pude_cambiar: str
    no_puedo_accion: str
    no_en_lista: str
    solo_consulta: str  # {nombre}
    control_apagado: str
    sin_tiempo: str
    falta_confirmar: str  # {nombre}, {accion}, {extra} (el valor, con su espacio, o nada)
    acciones: Mapping[str, str]  # cómo se dice cada acción


def frases() -> Frases:
    return textos().tipos["comun"]


@dataclass(frozen=True)
class Resultado:
    ok: bool
    spoken: str
    enviada: bool = False


@dataclass(frozen=True)
class Accion:
    lectura: bool = False  # no puede mandar órdenes
    repetible: bool = False  # la misma orden en menos de 2 s se manda una vez
    sin_conexion: bool = False  # vale aunque el aparato esté `unavailable`


class Casa(Protocol):
    """El aparato de una orden; la implementa el núcleo."""

    @property
    def nombre(self) -> str: ...
    @property
    def dominio(self) -> str: ...
    @property
    def opciones(self) -> Mapping[str, object]: ...  # solo las escritas en la configuración

    async def leer(self) -> dict | None: ...
    async def servicio(self, dominio: str, servicio: str, /, **datos) -> bool | None: ...
    async def script(self, nombre: str, /, **datos) -> dict | None: ...
    async def esperar(self, listo: Callable[[dict], bool]) -> dict | None: ...


_NADA: Mapping = MappingProxyType({})


# Las de cualquier aparato: ningún tipo puede declarar una opción con estos nombres.
CLAVES_COMUNES = frozenset({"tipo", "entidad", "descripcion", "confirmar"})


@dataclass(frozen=True)
class Opcion:
    """Una clave de configuración propia de un tipo."""

    # Recibe lo que venga del TOML. Si no vale lanza `ValueError` con lo que sigue al
    # nombre de la clave («tiene que ser …»), sin repetir el valor.
    validar: Callable[[object], None]
    no_junto_con: tuple[str, ...] = ()  # claves que no pueden ir en la misma tabla


def booleano(valor: object) -> None:
    """La validación de una opción de sí o no."""
    if not isinstance(valor, bool):
        raise ValueError("tiene que ser verdadero o falso")


@dataclass(frozen=True)
class Tipo:
    nombre: str
    dominios: frozenset[str]
    acciones: Mapping[str, Accion]
    ejecutar: Callable[[Casa, str, str | None], Awaitable[Resultado]]
    # Revisión previa a pedir confirmación; no puede mandar.
    validar: Callable[[Casa, str, str | None], Awaitable[Resultado | None]] | None = None
    # Cada servicio y script con las claves de datos que admite.
    servicios: Mapping[tuple[str, str], frozenset[str]] = field(default_factory=lambda: _NADA)
    scripts: Mapping[str, frozenset[str]] = field(default_factory=lambda: _NADA)
    # Cómo se dice (acción, valor) al pedir confirmación; sin esto, tal como llegó.
    decir_valor: Callable[[str, str], str] | None = None
    opciones: Mapping[str, Opcion] = field(default_factory=lambda: _NADA)
    presupuesto_s: float = 10.0
    # Acciones y scripts que solo existen con ciertas opciones del aparato.
    extras: (
        Callable[
            [Mapping[str, object]],
            tuple[Mapping[str, Accion], Mapping[str, frozenset[str]]],
        ]
        | None
    ) = None

    def __post_init__(self) -> None:
        for opcion in self.opciones:
            if opcion in CLAVES_COMUNES:
                raise ValueError(f"{self.nombre}: la opción {opcion!r} es una clave común")


def acciones_para(tipo: Tipo, opciones: Mapping[str, object]) -> tuple[str, ...]:
    """Las acciones del tipo con las que agregan sus opciones, dejando `estado` al final."""
    base = tuple(tipo.acciones)
    if tipo.extras is None:
        return base
    extra, _ = tipo.extras(opciones)
    nuevas = tuple(nombre for nombre in extra if nombre not in tipo.acciones)
    if not nuevas:
        return base
    if base and base[-1] == "estado":
        return (*base[:-1], *nuevas, base[-1])
    return (*base, *nuevas)


def accion_para(
    tipo: Tipo, opciones: Mapping[str, object], accion: str
) -> Accion | None:
    if accion in tipo.acciones:
        return tipo.acciones[accion]
    if tipo.extras is None:
        return None
    extra, _ = tipo.extras(opciones)
    return extra.get(accion)


def scripts_para(
    tipo: Tipo, opciones: Mapping[str, object]
) -> Mapping[str, frozenset[str]]:
    if tipo.extras is None:
        return tipo.scripts
    _, extra = tipo.extras(opciones)
    if not extra:
        return tipo.scripts
    return {**tipo.scripts, **extra}


def nombre_dicho(aparato) -> str:
    return aparato.nombre.replace("_", " ")


def accion_dicha(accion: str) -> str:
    return frases().acciones.get(accion, accion.replace("_", " "))


def no_responde(aparato) -> Resultado:
    return Resultado(False, frases().no_responde.format(nombre=nombre_dicho(aparato)))


def sin_confirmar() -> str:
    return frases().sin_confirmar


def sin_tiempo() -> str:
    return frases().sin_tiempo


def no_pude_cambiar(aparato) -> Resultado:
    return Resultado(False, frases().no_pude_cambiar.format(nombre=nombre_dicho(aparato)))


def no_puedo_accion(aparato) -> Resultado:
    return Resultado(False, frases().no_puedo_accion.format(nombre=nombre_dicho(aparato)))


def disponible(data: dict | None) -> bool:
    return isinstance(data, dict) and data.get("state") not in (None, "unavailable", "unknown")


def normalizar(value: object) -> str:
    if value is None:
        return ""
    text = unicodedata.normalize("NFKD", str(value).strip())
    text = "".join(ch for ch in text if not unicodedata.combining(ch))
    return " ".join(text.lower().split())


def texto(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    text = value.strip()
    return text or None


def numero(value: object) -> float | None:
    if isinstance(value, bool) or value is None:
        return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) else None


def formato_numero(value: float) -> str:
    return str(int(value)) if float(value).is_integer() else f"{value:g}"


def elegir_opcion(value: object, options: Iterable[str]) -> str | None:
    wanted = normalizar(value)
    if not wanted:
        return None
    for option in options:
        if normalizar(option) == wanted:
            return option
    return None
