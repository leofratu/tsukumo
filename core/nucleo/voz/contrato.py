"""Lo que Core le pide a un proveedor de voz en vivo."""

from __future__ import annotations

from collections.abc import Awaitable, Callable, Coroutine
from dataclasses import dataclass
from decimal import Decimal
from typing import TYPE_CHECKING, Any, Literal

if TYPE_CHECKING:
    from aiohttp import web

    from ..server import CoreServer, _Slot
    from ..tablas import _Tabla


# Plazos de la apertura y de la preparada: `CoreServer` los recibe al construirse
# (las pruebas los acortan) y el proveedor que los usa los lee de ahí.
PREPARE_RETRY_START_S = 5.0
PREPARE_RETRY_MAX_S = 300.0

# La app corta a los 30 s. Toda la apertura (preparada, creaciones y
# respuestas) tiene que terminar antes, para no dejar el cupo tomado por una
# sesión que el cliente ya no espera.
OPEN_DEADLINE_S = 25.0
OPEN_POST_TIMEOUT_S = 20.0
OPEN_ATTEMPT_MIN_S = 3.0
OPEN_RETRY_DELAYS = (0.3, 0.6)


@dataclass(frozen=True)
class Capacidades:
    dialecto: str  # cómo se habla por el canal de datos: el adaptador de la app
    herramientas: Literal["app", "core"]  # "app": la app las reenvía a /tool
    renovable: bool  # /renew extiende la sesión
    preparada: bool  # Core deja una sesión lista antes de que la pidan


@dataclass(frozen=True)
class Proveedor:
    capacidades: Capacidades
    # (configuración, idioma) -> (su tabla ya validada, max_seconds)
    leer_config: Callable[[_Tabla, str], tuple[Any, int]]
    # (core, slot, aparato, oferta, petición) -> la respuesta a la app
    abrir: Callable[[CoreServer, _Slot, str, str, web.Request], Awaitable[web.Response]]
    # (core, slot, lo que dejó `abrir`...): dura lo que dura la sesión
    atender: Callable[..., Coroutine[Any, Any, None]]
    costo: Callable[[str, int], Decimal]  # (oferta, segundos): la reserva al abrir
    costo_renovacion: Callable[[int], Decimal] | None = None  # None si no es renovable
    # (core, slot, id): la respuesta de /renew; None si no es renovable
    renovar: Callable[[CoreServer, _Slot, str], Awaitable[web.Response]] | None = None
    # (core): la sesión preparada, con `start`, `stop`, `take`, `age` y `discard`;
    # None si no se prepara
    preparar: Callable[[CoreServer], Any] | None = None
    # Los idiomas de `live.idioma` que admite; None: cualquiera de los que haya.
    idiomas: frozenset[str] | None = None
    # Las tablas del TOML que usa además de la de su nombre.
    tablas_extra: tuple[str, ...] = ()
