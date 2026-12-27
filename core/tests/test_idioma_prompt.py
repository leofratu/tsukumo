"""Área `prompt`: lo que la dorada no fija, byte a byte."""

from __future__ import annotations

from dataclasses import fields
from itertools import product

from nucleo import asistente, prompt
from nucleo.prompt import lugar_sin_casa
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)


def test_el_lugar_sin_memoria_se_dice_igual() -> None:
    assert lugar_sin_casa("") == ""
    assert lugar_sin_casa("Ciudad, País") == (
        " El usuario está en Ciudad, País; usa ese lugar para el clima y la hora local "
        "sin preguntar la ciudad."
    )


def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho = [prompt.instructions(*v) for v in product((True, False), repeat=4)]
    for luces, casa in product((True, False), repeat=2):
        dicho += [prompt.gemini_goodbye(luces, casa), prompt.gemini_addressed(luces, casa)]
    dicho += [prompt.herramientas_memoria(), lugar_sin_casa("Lugar")]
    # La aclaración del nombre solo se dice si no es el de activación.
    asistente.usar(asistente.Asistente("Ejemplo"))
    try:
        dicho.append(prompt.gemini_addressed())
    finally:
        asistente.usar(asistente.Asistente())

    campos = {campo.name for campo in fields(juguete.prompt)}
    assert campos_dichos(
        dicho, "prompt", datos=[asistente.actual().nombre, asistente.actual().activacion, "Ejemplo", "Lugar"]
    ) == campos
