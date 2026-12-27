"""Área `voz.openai`: con otro idioma no queda nada en español."""

from __future__ import annotations

from dataclasses import fields, replace
from pathlib import Path

from nucleo.config import load_config
from nucleo.live import _handle
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_core import write_config


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(tmp_path: Path, juguete) -> None:
    config = load_config(write_config(tmp_path))
    dicho: list[str] = []

    class Socket:
        async def send_json(self, mensaje: dict) -> None:
            dicho.append(mensaje["content"])

    for texto, caso in (
        ("", config),
        ("algo", config),
        ("algo", replace(config, lights={})),
    ):
        await _handle(Socket(), object(), texto, "d1", "input_boolean.x", caso)

    campos = {campo.name for campo in fields(juguete.voz["openai"])}
    assert campos_dichos(dicho, "voz.openai") == campos
