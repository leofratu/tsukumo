"""La consulta de la tablet registra un fallo de disco al empezar y al recuperarse."""

from __future__ import annotations

import logging
from pathlib import Path

import pytest

from nucleo.devices import enroll
from test_core import request, start_core


async def _consultar(
    tmp_path: Path, caplog: pytest.LogCaptureFixture, pasos: list[Exception | None]
) -> tuple[list[int], list[str]]:
    server, _path = await start_core(tmp_path)
    try:
        await server._avisos.parar()
        store = server._recordatorios
        tablet = enroll(server.config.data_dir, "tablet")
        estados: list[int] = []
        with caplog.at_level(logging.INFO, logger="nucleo"):
            caplog.clear()
            for fallo in pasos:

                def _proximas(fallo=fallo) -> dict:
                    if fallo is not None:
                        raise fallo
                    return {}

                store.proximas = _proximas
                estado, _, _ = await request(
                    server, "GET", "/v1/recordatorios", token=tablet
                )
                estados.append(estado)
        return estados, [
            r.getMessage() for r in caplog.records if r.name == "nucleo"
        ]
    finally:
        await server.stop()


def _fallo(texto: str) -> str:
    return f"recordatorios: no se pudo atender la tablet (OSError: {texto})"


_RECUPERADA = "recordatorios: la consulta de la tablet se recuperó"


async def test_registra_al_empezar_a_fallar_y_al_recuperarse(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    pasos = [OSError("a"), OSError("a"), OSError("b"), OSError("b"), None, None, OSError("b")]

    estados, registros = await _consultar(tmp_path, caplog, pasos)

    assert estados == [503, 503, 503, 503, 200, 200, 503]
    assert registros == [_fallo("a"), _fallo("b"), _RECUPERADA, _fallo("b")]


async def test_un_timeout_no_empieza_corta_ni_recupera_un_fallo(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    pasos = [TimeoutError(), None, OSError("a"), TimeoutError(), OSError("a"), None]

    estados, registros = await _consultar(tmp_path, caplog, pasos)

    assert estados == [503, 200, 503, 503, 503, 200]
    assert registros == [_fallo("a"), _RECUPERADA]
