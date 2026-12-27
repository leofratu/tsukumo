"""Avisos al teléfono de recordatorios y encargos, en español."""

from __future__ import annotations

from ..contrato import Avisos

TEXTOS = Avisos(
    recordatorio="{tipo} «{texto}» de las {hora}.",
    atrasado="Aviso atrasado: {tipo} «{texto}» de las {hora}.",
    perdido="No se pudo entregar a tiempo el aviso de «{texto}».",
    perdidos="No se pudieron entregar a tiempo {cuantos} avisos, el primero de «{texto}».",
    encargo_pregunta="El encargo «{nombre}» pregunta: {resumen}",
    encargo_espera="El encargo «{nombre}» espera tu respuesta.",
    encargo_listo="Terminó el encargo «{nombre}».",
    encargo_dudoso="Puede que haya fallado el encargo «{nombre}».",
    encargo_fallido="Falló el encargo «{nombre}».",
)
