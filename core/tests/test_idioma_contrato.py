"""Core dice en qué idioma habla: al abrir la sesión y al entregar un encargo."""

from __future__ import annotations

from dataclasses import replace
import json
from pathlib import Path

import pytest

from nucleo import idiomas

import test_contratos
from test_contratos import Mundo, _cargar, _sembrar_encargo
from test_voz_respuestas import _abrir, _openai_server


@pytest.fixture
async def mundo(tmp_path: Path):
    creado = Mundo(tmp_path)
    yield creado
    await creado.cerrar()


async def test_las_dos_respuestas_llevan_el_idioma_configurado(
    mundo: Mundo, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", idiomas.IDIOMAS["es"])
    cargar = test_contratos.load_config
    monkeypatch.setattr(
        test_contratos, "load_config", lambda ruta: replace(cargar(ruta), idioma="zz")
    )
    await mundo.abrir()
    estado, texto = await mundo.pedir(
        "POST", "/v1/live/session", mundo.token(), _cargar("app/sesion")["peticion"]
    )
    assert estado == 201, texto
    assert json.loads(texto)["idioma"] == "zz"
    _sembrar_encargo(mundo)
    estado, texto = await mundo.pedir("POST", "/v1/puente/tomar", mundo.token("puente", "puente"))
    assert estado == 200, texto
    assert json.loads(texto)["idioma"] == "zz"


async def test_la_sesion_de_openai_tambien_lleva_el_idioma_configurado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token, fake = await _openai_server(tmp_path)
    try:
        # OpenAI solo admite `es` al cargar: el de juguete entra con la config ya validada.
        monkeypatch.setattr(server, "config", replace(server.config, idioma="zz"))
        sesion = await _abrir(server, token)
    finally:
        await server.stop()
        await fake.stop()

    abre = next(c for c in _cargar("app/sesion")["casos"] if c["nombre"] == "abre")
    # Los campos del contrato, sin `renewable`: OpenAI no renueva.
    assert set(sesion) == set(abre["respuesta"]) - {"renewable"}
    assert sesion["idioma"] == "zz"
