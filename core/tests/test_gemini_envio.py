"""`stop` entre la creación y el `:webrtc`: lo que no salió no se cobra."""

from __future__ import annotations

import asyncio

import pytest

from nucleo.gemini_live import GeminiLiveClient

from test_gemini_cancelacion import (
    Caso,
    Compuerta,
    _app,
    _comprobar_dinero,
    _comprobar_libro,
    _creaciones,
    _detener,
    _enviados,
    _nada_vivo,
    libro,  # noqa: F401 - fixture
    montar,  # noqa: F401 - fixture
)


def _frenar_creacion(monkeypatch: pytest.MonkeyPatch, caso: Caso, numero: int) -> Compuerta:
    """Retiene la creación número `numero` ya contestada, antes de devolverla."""
    freno = Compuerta()
    caso.libro.frenos.append(freno)
    real = GeminiLiveClient.create
    vistas = 0

    async def crear(client: GeminiLiveClient, timeout_s: float | None = None):
        nonlocal vistas
        resultado = await real(client, timeout_s)
        vistas += 1
        if vistas == numero:
            await freno.pasar()
        return resultado

    monkeypatch.setattr(GeminiLiveClient, "create", crear)
    return freno


# previos, creación que se retiene, :webrtc ya enviados, registro
_CASOS = {
    "sin_webrtc_previo": ({}, 1, 0, "devuelta"),
    "tras_un_webrtc": ({("webrtc", 1): "502"}, 2, 1, "webrtc_failed"),
}


@pytest.mark.parametrize("previo", list(_CASOS))
async def test_detener_entre_la_creacion_y_el_webrtc(montar, monkeypatch, previo) -> None:  # noqa: F811
    guion, numero, enviados, estado = _CASOS[previo]
    caso = await montar()
    caso.fake.guion.update(guion)
    freno = _frenar_creacion(monkeypatch, caso, numero)
    app = asyncio.create_task(_app(caso))
    await freno.llego.wait()
    await _detener(caso)
    freno.soltar.set()
    respuesta = await app
    await asyncio.wait_for(caso.parada, timeout=3.0)
    assert (_creaciones(caso), len(_enviados(caso))) == (numero, enviados)
    _comprobar_dinero(caso)
    assert respuesta == (502, "upstream")
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)
