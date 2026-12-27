"""El bucle de avisos y sus frases."""

from __future__ import annotations

import asyncio
from datetime import datetime
from pathlib import Path
import time
from zoneinfo import ZoneInfo

from aiohttp import web
import pytest

from nucleo import avisos as avisos_module
from nucleo.avisos import Avisos
from nucleo.config import load_config
from nucleo.recordatorios import Recordatorios
from nucleo.server import CoreServer

from test_core import write_config


class _Telefono:
    """El script de aviso de Home Assistant, con lo que le llegó."""

    def __init__(self) -> None:
        self.mensajes: list[str] = []
        self.llego = asyncio.Event()
        self.url = ""
        self._runner: web.AppRunner | None = None

    async def start(self) -> _Telefono:
        app = web.Application()
        app.router.add_post("/api/services/script/asistente_recordatorio_aviso", self._aviso)
        self._runner = web.AppRunner(app, access_log=None)
        await self._runner.setup()
        site = web.TCPSite(self._runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{self._runner.addresses[0][1]}"
        return self

    async def _aviso(self, request: web.Request) -> web.Response:
        self.mensajes.append((await request.json())["mensaje"])
        self.llego.set()
        return web.json_response({"service_response": {"entregado": True}})

    async def stop(self) -> None:
        assert self._runner is not None
        await self._runner.cleanup()


class _HA:
    def __init__(self) -> None:
        self.mensajes: list[str] = []

    async def aviso_recordatorio(self, mensaje: str, **_kwargs) -> bool:
        self.mensajes.append(mensaje)
        return True


class _AlmacenFijo:
    """Da por vigente cualquier aviso y no guarda nada."""

    def __init__(self, espera: float = 0.0) -> None:
        self.espera = espera

    def avisos(self) -> list[dict]:
        return []

    def segundos_hasta_proximo(self) -> float:
        return self.espera

    def vigente(self, aviso: dict) -> bool:
        return True

    def confirmar(self, *args, **kwargs) -> None:
        return None


async def test_start_arranca_el_bucle_de_avisos(tmp_path: Path) -> None:
    telefono = await _Telefono().start()
    config = load_config(write_config(tmp_path, ha_url=telefono.url))
    Recordatorios(config.data_dir, timezone=config.timezone).crear(
        "recordatorio", texto="agua", en_minutos=1, now=time.time() - 120
    )
    server = CoreServer(config)
    try:
        await server.start()
        await asyncio.wait_for(telefono.llego.wait(), timeout=5)
        assert "«agua»" in telefono.mensajes[0]
    finally:
        await server.stop()
        await telefono.stop()


@pytest.mark.parametrize(
    ("aviso", "frase"),
    [
        (
            {"ocurrencia": "a:1", "tipo": "recordatorio", "texto": "agua", "atrasado": True},
            "Aviso atrasado: Recordatorio «agua» de las {hora}.",
        ),
        (
            {"perdido": True, "perdido_id": "p1", "cuantos": 3, "texto": "despertar"},
            "No se pudieron entregar a tiempo 3 avisos, el primero de «despertar».",
        ),
    ],
)
async def test_las_frases_de_atrasado_y_de_varios_perdidos(
    tmp_path: Path, aviso: dict, frase: str
) -> None:
    config = load_config(write_config(tmp_path))
    ha = _HA()
    avisos = Avisos(config, lambda: _AlmacenFijo(), lambda: ha)
    vencimiento = 1_800_000_000

    await avisos.enviar({**aviso, "vencimiento": vencimiento})

    hora = datetime.fromtimestamp(vencimiento, ZoneInfo(config.timezone)).strftime("%H:%M")
    assert ha.mensajes == [frase.format(hora=hora)]


@pytest.mark.parametrize(("pedida", "dormida"), [(3600.0, 30.0), (12.0, 12.0), (0.0, 0.5)])
async def test_el_bucle_nunca_duerme_mas_de_30_s(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, pedida: float, dormida: float
) -> None:
    config = load_config(write_config(tmp_path))
    esperas: list[float] = []

    async def _dormir(segundos: float) -> None:
        esperas.append(segundos)
        raise asyncio.CancelledError

    avisos = Avisos(config, lambda: _AlmacenFijo(pedida), lambda: _HA())
    monkeypatch.setattr(avisos_module.asyncio, "sleep", _dormir)

    with pytest.raises(asyncio.CancelledError):
        await avisos.correr()

    assert esperas == [dormida]
