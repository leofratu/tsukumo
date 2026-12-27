"""Los proveedores que Core conoce, por el nombre de `live.provider`."""

from __future__ import annotations

from .. import gemini_live, live
from ..budget import gemini_renewal_cost, gemini_session_cost, session_cost
from . import gemini, openai
from .contrato import Capacidades, Proveedor

PROVEEDORES: dict[str, Proveedor] = {
    "gemini": Proveedor(
        capacidades=Capacidades(dialecto="gemini", herramientas="app", renovable=True, preparada=True),
        leer_config=gemini_live.leer_config,
        abrir=gemini._open_gemini,
        atender=gemini._run_gemini_slot,
        costo=gemini_session_cost,
        costo_renovacion=gemini_renewal_cost,
        renovar=gemini._renew,
        preparar=gemini.preparar,
    ),
    "openai": Proveedor(
        capacidades=Capacidades(dialecto="openai", herramientas="core", renovable=False, preparada=False),
        leer_config=live.leer_config,
        abrir=openai._open_openai,
        atender=openai._run_slot,
        costo=session_cost,
        idiomas=frozenset({"es"}),
        tablas_extra=("sideband",),
    ),
}
