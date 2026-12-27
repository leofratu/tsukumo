"""Bordes de los avisos: muchos intentos y un aviso que falla en la pasada."""

from __future__ import annotations

import asyncio
import json
import logging
from pathlib import Path
from types import SimpleNamespace

import pytest

from nucleo.avisos import Avisos
from nucleo.recordatorios import REINTENTO_MAX_S, Recordatorios, buscar_archivo


def test_un_perdido_con_miles_de_intentos_espera_el_maximo(tmp_path: Path) -> None:
    ahora = 1_800_000_000
    ruta = buscar_archivo(tmp_path)
    perdido = {"id": "perdido-1", "textos": ["uno"], "cuantos": 1, "intentos": 1024}
    ruta.write_text(json.dumps({"version": 1, "items": [], "perdidos": [perdido]}))
    store = Recordatorios(tmp_path, clock=lambda: ahora, timezone="UTC")

    store.fallar(perdido_id="perdido-1")

    guardado = json.loads(ruta.read_text())["perdidos"][0]
    assert guardado["intentos"] == 1025
    assert guardado["proximo"] == ahora + REINTENTO_MAX_S


async def test_un_aviso_que_falla_no_impide_enviar_los_demas(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store = Recordatorios(tmp_path, clock=lambda: ahora[0], timezone="UTC")
    store.crear("temporizador", texto="uno", en_minutos=1)
    store.crear("temporizador", texto="dos", en_minutos=1)
    ahora[0] += 60
    confirmar = store.confirmar
    confirmados: list[str] = []

    def _confirmar(*args, **kwargs):
        if not confirmados:
            confirmados.append("falló")
            raise RuntimeError("fallo al confirmar")
        resultado = confirmar(*args, **kwargs)
        confirmados.append(resultado["texto"])
        return resultado

    monkeypatch.setattr(store, "confirmar", _confirmar)
    avisos = Avisos(SimpleNamespace(con_casa=False), lambda: store, lambda: None)
    dormir_real = asyncio.sleep
    esperas: list[float] = []

    async def _dormir(segundos: float) -> None:
        esperas.append(segundos)
        avisos._detenido = True
        await dormir_real(0)

    monkeypatch.setattr(asyncio, "sleep", _dormir)
    with caplog.at_level(logging.ERROR, logger="nucleo"):
        await avisos.correr()

    assert len(confirmados) == 2
    assert esperas == [5.0]
    assert [r.getMessage() for r in caplog.records] == [
        "recordatorios: falló el bucle; se reintenta"
    ]


async def test_un_aviso_que_siempre_falla_no_se_da_por_recuperado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store = Recordatorios(tmp_path, clock=lambda: ahora[0], timezone="UTC")
    store.crear("temporizador", texto="uno", en_minutos=1)
    ahora[0] += 60
    intentos: list[float] = []
    rota = [True]

    class _Casa:
        async def aviso_recordatorio(self, *args, **kwargs) -> bool:
            return True

    def _casa() -> _Casa:
        intentos.append(ahora[0])
        if rota[0]:
            raise RuntimeError("sin casa")
        return _Casa()

    config = SimpleNamespace(con_casa=True, ha_timeout_s=1.0, timezone="UTC")
    avisos = Avisos(config, lambda: store, _casa)
    dormir_real = asyncio.sleep

    async def _dormir(segundos: float) -> None:
        ahora[0] += segundos
        rota[0] = len(intentos) < 3
        avisos._detenido = len(intentos) >= 4 or ahora[0] > 1_800_000_600.0
        await dormir_real(0)

    monkeypatch.setattr(asyncio, "sleep", _dormir)
    with caplog.at_level(logging.INFO, logger="nucleo"):
        await avisos.correr()

    bucle = [r.getMessage() for r in caplog.records if "bucle" in r.getMessage()]
    assert bucle == [
        "recordatorios: falló el bucle; se reintenta",
        "recordatorios: el bucle se recuperó",
    ]


async def test_cancelar_un_aviso_fallido_deja_recuperarse_al_bucle(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store = Recordatorios(tmp_path, clock=lambda: ahora[0], timezone="UTC")
    puesto, _ = store.crear("temporizador", texto="uno", en_minutos=1)
    ahora[0] += 60
    vueltas: list[float] = []

    def _casa() -> None:
        raise RuntimeError("sin casa")

    config = SimpleNamespace(con_casa=True, ha_timeout_s=1.0, timezone="UTC")
    avisos = Avisos(config, lambda: store, _casa)
    dormir_real = asyncio.sleep

    async def _dormir(segundos: float) -> None:
        if not vueltas:
            store.cancelar(id=puesto["id"])
        vueltas.append(segundos)
        ahora[0] += segundos
        avisos._detenido = len(vueltas) >= 2
        await dormir_real(0)

    monkeypatch.setattr(asyncio, "sleep", _dormir)
    with caplog.at_level(logging.INFO, logger="nucleo"):
        await avisos.correr()

    bucle = [r.getMessage() for r in caplog.records if "bucle" in r.getMessage()]
    assert bucle == [
        "recordatorios: falló el bucle; se reintenta",
        "recordatorios: el bucle se recuperó",
    ]
