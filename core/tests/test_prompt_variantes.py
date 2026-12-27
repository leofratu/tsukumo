"""El texto exacto de cada variante del prompt: luces, aparatos, casa y búsqueda."""

from __future__ import annotations

import json
from dataclasses import replace
from itertools import product
from pathlib import Path

from nucleo.gemini_live import interaction_body
from nucleo.prompt import instructions
from test_luces_opcionales import _config

GOLDEN = Path(__file__).parent / "golden" / "prompt_variantes.jsonl"


def _variantes(tmp: Path) -> str:
    completo = _config(tmp, todo=True)
    lineas = []
    for luces, aparatos, casa, busqueda in product((True, False), repeat=4):
        config = replace(
            completo,
            lights=completo.lights if luces else {},
            dispositivos=completo.dispositivos if aparatos else {},
            ha_url=completo.ha_url if casa else "",
            voz=replace(completo.voz, google_search=busqueda),
        )
        cuerpo = interaction_body(config)
        lineas.append(
            {
                "luces": luces,
                "aparatos": aparatos,
                "casa": casa,
                "busqueda": busqueda,
                "instructions": instructions(busqueda, luces, aparatos, casa),
                "system_instruction": cuerpo["system_instruction"],
                "tools": cuerpo["tools"],
            }
        )
    return "".join(json.dumps(linea, ensure_ascii=False) + "\n" for linea in lineas)


def test_cada_variante_del_prompt_no_cambia(tmp_path: Path) -> None:
    assert _variantes(tmp_path).encode() == GOLDEN.read_bytes()
