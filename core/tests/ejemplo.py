"""El ejemplo de configuración deja la casa comentada; las pruebas la activan aquí."""

from __future__ import annotations

import re

_CASA = ("home_assistant", "luces", "dispositivos.sala", "dispositivos.clima")


def con_casa(texto: str) -> str:
    """Descomenta Home Assistant, las luces y los dos primeros aparatos."""
    for tabla in _CASA:
        texto, veces = re.subn(
            rf"(?m)^#\[{re.escape(tabla)}\]\n(?:#\S.*\n)+",
            lambda hallado: re.sub(r"(?m)^#", "", hallado[0]),
            texto,
        )
        assert veces == 1, tabla
    return texto
