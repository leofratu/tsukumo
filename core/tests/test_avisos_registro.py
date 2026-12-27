"""Un fallo del bucle de avisos que se repite igual se registra una sola vez."""

from __future__ import annotations

import asyncio
import json
import logging
from pathlib import Path
from types import SimpleNamespace

import pytest

from nucleo.avisos import Avisos
from nucleo.devices import enroll
from nucleo.recordatorios import Recordatorios, buscar_archivo
from test_core import request, start_core

ROTO = b"{ no es json"


def _no_se_puede_apartar(monkeypatch: pytest.MonkeyPatch, ruta: Path) -> None:
    original = Path.replace

    def _falla(self, destino):
        if self == ruta:
            # Como el error real: trae el destino, que cambia con la hora.
            raise PermissionError(13, "Permission denied", str(self), None, str(destino))
        return original(self, destino)

    monkeypatch.setattr(Path, "replace", _falla)


async def _correr(
    monkeypatch: pytest.MonkeyPatch, avisos: Avisos, al_dormir
) -> list[float]:
    esperas: list[float] = []
    dormir_real = asyncio.sleep

    async def _dormir(segundos: float) -> None:
        esperas.append(segundos)
        al_dormir(len(esperas))
        await dormir_real(0)

    monkeypatch.setattr(asyncio, "sleep", _dormir)
    await avisos.correr()
    return esperas


async def test_el_mismo_fallo_se_registra_una_vez_y_al_arreglarse_sale_el_aviso(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store = Recordatorios(tmp_path, clock=lambda: ahora[0], timezone="UTC")
    ruta = buscar_archivo(tmp_path)
    ruta.write_bytes(ROTO)
    entregados: list[dict] = []
    avisos = Avisos(SimpleNamespace(con_casa=False), lambda: store, lambda: None)
    enviar = avisos.enviar

    async def _enviar(aviso: dict) -> None:
        entregados.append(aviso)
        await enviar(aviso)

    monkeypatch.setattr(avisos, "enviar", _enviar)
    disco = pytest.MonkeyPatch()
    _no_se_puede_apartar(disco, ruta)

    def _al_dormir(vuelta: int) -> None:
        ahora[0] += 5
        if vuelta == 10:
            disco.undo()
        elif vuelta == 11:
            store.crear("temporizador", en_minutos=1)
            ahora[0] += 60
        elif vuelta == 13:
            avisos._detenido = True

    with caplog.at_level(logging.INFO, logger="nucleo"):
        try:
            esperas = await _correr(monkeypatch, avisos, _al_dormir)
        finally:
            disco.undo()

    assert esperas[:10] == [5.0] * 10
    assert len(entregados) == 1
    registros = [(r.levelno, r.getMessage(), bool(r.exc_text)) for r in caplog.records]
    assert [r for r in registros if r[0] >= logging.ERROR] == [
        (logging.ERROR, "recordatorios: falló el bucle; se reintenta", True)
    ]
    # El alta del temporizador deja su propia línea («recordatorio <id> ...»).
    assert [
        r[1] for r in registros if r[0] != logging.ERROR and r[1].startswith("recordatorios:")
    ] == [
        "recordatorios: archivo corrupto respaldado en recordatorios.corrupto-1800000050.json",
        "recordatorios: el bucle se recuperó",
    ]


async def test_un_fallo_distinto_se_vuelve_a_registrar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    fallos = [
        OSError("a"),
        OSError("a"),
        OSError("b"),
        ValueError("b"),
        ValueError("b"),
        None,
        ValueError("b"),
    ]

    def _avisos() -> list:
        fallo = fallos.pop(0)
        if fallo is not None:
            raise fallo
        return []

    store = SimpleNamespace(avisos=_avisos, segundos_hasta_proximo=lambda: 30.0)
    avisos = Avisos(SimpleNamespace(), lambda: store, lambda: None)

    def _al_dormir(_vuelta: int) -> None:
        avisos._detenido = not fallos

    with caplog.at_level(logging.INFO, logger="nucleo"):
        await _correr(monkeypatch, avisos, _al_dormir)

    assert [
        # La última línea de la traza. `exc_text` está aunque la redacción de
        # secretos de Core ya haya quitado `exc_info`.
        r.exc_text.splitlines()[-1] if r.exc_text else r.getMessage() for r in caplog.records
    ] == [
        "OSError: a",
        "OSError: b",
        "ValueError: b",
        "recordatorios: el bucle se recuperó",
        "ValueError: b",
    ]


async def test_la_voz_y_las_rutas_dejan_registro_de_por_que_fallan(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    server, _path = await start_core(tmp_path)
    try:
        await server._avisos.parar()
        ruta = buscar_archivo(server.config.data_dir)
        ruta.write_bytes(ROTO)
        tablet = enroll(server.config.data_dir, "tablet")
        _no_se_puede_apartar(monkeypatch, ruta)
        llamadas = [
            ("GET", "/v1/recordatorios", None),
            ("POST", "/v1/recordatorios/x/visto", None),
            ("POST", "/v1/recordatorios/x/posponer", {"minutos": 5}),
        ]
        for metodo, camino, cuerpo in llamadas:
            caplog.clear()
            estado, respuesta, _ = await request(
                server, metodo, camino, token=tablet, json_body=cuerpo
            )
            assert (estado, json.loads(respuesta)) == (503, {"error": "recordatorios_ilegibles"})
            assert [r.getMessage() for r in caplog.records if r.name == "nucleo"] == [
                "recordatorios: no se pudo atender la tablet (PermissionError: "
                "[Errno 13] no se pudo respaldar el archivo corrupto: Permission denied)"
            ], camino

        caplog.clear()
        server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
        assert [r.getMessage() for r in caplog.records] == [
            "recordatorios: falló consultar_recordatorios (PermissionError: "
            "[Errno 13] no se pudo respaldar el archivo corrupto: Permission denied)"
        ]
    finally:
        await server.stop()
