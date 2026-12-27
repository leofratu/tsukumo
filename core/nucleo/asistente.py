"""Cómo se llama el asistente y con qué palabra lo activan: `[live] nombre`, `activacion`,
`habla` y `escucha`.

Se eligen una vez al arrancar, antes de atender, con `usar`. Una variante vacía
es la que trae el idioma.
"""

from __future__ import annotations

from dataclasses import dataclass

# La marca con que se presenta el asistente cuando `[live] nombre` no la cambia.
MARCA = "Tsukumo"

# Con qué palabra lo activan cuando `[live] activacion` no la cambia: la ponen
# el modelo de palabra y la compuerta de la app, no `[live] nombre`.
PALABRA_ACTIVACION = "Jarvis"


@dataclass(frozen=True)
class Asistente:
    nombre: str = MARCA
    habla: str = ""  # la variante en que habla
    escucha: str = ""  # la variante en que habla el usuario
    activacion: str = PALABRA_ACTIVACION


_actual = Asistente()


def usar(asistente: Asistente) -> None:
    global _actual
    _actual = asistente


def actual() -> Asistente:
    return _actual
