"""Español."""

from __future__ import annotations

from types import MappingProxyType

from ..contrato import Textos
from . import (
    avisos,
    calendario,
    catalogo,
    encargos,
    herramientas,
    memoria,
    prompt,
    recordatorios,
)
from .tipos import (
    automatizacion,
    boton,
    clima,
    comun,
    cortina,
    interruptor,
    luz,
    opcion,
    parlante,
    riego,
    sensor,
    tele,
)
from .voz import openai

TEXTOS = Textos(
    calendario=calendario.TEXTOS,
    catalogo=catalogo.TEXTOS,
    prompt=prompt.TEXTOS,
    memoria=memoria.TEXTOS,
    encargos=encargos.TEXTOS,
    recordatorios=recordatorios.TEXTOS,
    herramientas=herramientas.TEXTOS,
    avisos=avisos.TEXTOS,
    tipos=MappingProxyType(
        {
            "automatizacion": automatizacion.TEXTOS,
            "boton": boton.TEXTOS,
            "clima": clima.TEXTOS,
            "comun": comun.TEXTOS,
            "cortina": cortina.TEXTOS,
            "interruptor": interruptor.TEXTOS,
            "luz": luz.TEXTOS,
            "opcion": opcion.TEXTOS,
            "parlante": parlante.TEXTOS,
            "riego": riego.TEXTOS,
            "sensor": sensor.TEXTOS,
            "tele": tele.TEXTOS,
        }
    ),
    voz=MappingProxyType({"openai": openai.TEXTOS}),
)
