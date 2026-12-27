"""Área `tipos.luz`: con otro idioma no queda nada en español."""

from __future__ import annotations

import asyncio
from dataclasses import fields
import itertools
import random
import re
import time

from nucleo.luz import aplicar_luz, frases, interpretar
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_idioma_dorado import _Luces, _LuzLenta

LUCES = {"living": "light.living", "patio": "light.patio"}
# Se interpretan, no se dicen.
OIDO = {"separador", "orden", "negacion", "raiz_apagar"}


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho: list[str] = []

    async def correr(ha, area="living", estado="on", segundos=3.0, **extra) -> None:
        r = await aplicar_luz(ha, area, estado, lights=LUCES, confirm_seconds=segundos, **extra)
        dicho.append(r.spoken)

    for area in LUCES:
        for estado in ("on", "off"):
            await correr(_Luces(estado=estado), area, estado)
    await correr(_Luces(queda="aplica"))
    await correr(_Luces(estado="unavailable"))
    await correr(_Luces(), area="desvan")
    await correr(_Luces(control="off"))
    await correr(_Luces(manda=False))
    plazo = asyncio.get_running_loop().time() + 0.2
    await correr(_LuzLenta(plazo), deadline=plazo)

    campos = {campo.name for campo in fields(juguete.tipos["luz"])} - OIDO
    assert campos_dichos(dicho, "tipos.luz", datos=["patio"]) == campos


def test_lo_oido_se_interpreta_con_el_idioma_elegido(juguete) -> None:
    assert interpretar("apaga la luz del living") is None
    assert interpretar("⟦tipos.luz.orden⟧") is not None


def test_orden_lee_el_cache_una_sola_vez() -> None:
    primero = frases().orden(("frase", "marca"))

    class Nombres(tuple):
        def __ne__(self, _otro) -> bool:
            frases().orden(("otro",))
            return False

    assert frases().orden(Nombres(("frase", "marca"))) is primero


def test_separador_divide_igual_que_el_patron_viejo_en_textos_generados() -> None:
    viejo = re.compile(r"\s+y\s+|[.;?!]")
    partes = [" ", "\t", "\n", "  ", "y", "Y", "a", "x", ".", ";", "?", "!", " y ", "y "]
    textos = ["".join(tupla) for n in range(4) for tupla in itertools.product(partes, repeat=n)]
    generador = random.Random(7)
    textos.extend(
        "".join(generador.choice(partes) for _ in range(generador.randint(0, 25)))
        for _ in range(3000)
    )
    for texto in textos:
        assert frases().separador.split(texto) == viejo.split(texto), repr(texto)


def test_separador_crece_de_forma_lineal_con_los_espacios() -> None:
    separador = frases().separador

    def medir(espacios: int) -> float:
        inicio = time.perf_counter()
        separador.split("a" + " " * espacios + "x")
        return time.perf_counter() - inicio

    corto = min(medir(1000) for _ in range(3))
    largo = min(medir(16000) for _ in range(3))
    assert largo < max(corto * 20, 0.05)
