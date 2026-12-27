"""Lo que el servidor deja en manos del proveedor de voz: preparar y renovar."""

from __future__ import annotations

from dataclasses import replace
from pathlib import Path

import pytest
from aiohttp import web

from nucleo.voz.registro import PROVEEDORES

from test_server_rutas_y_herramientas import _Peticion, _agregar_slot, _servidor_gemini


class _Preparada:
    def __init__(self) -> None:
        self.pasos: list[str] = []

    def start(self) -> None:
        self.pasos.append("start")

    async def stop(self) -> None:
        self.pasos.append("stop")


async def test_la_preparada_y_la_renovacion_son_las_del_proveedor(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    preparada = _Preparada()
    renovadas: list[str] = []

    async def renovar(core, slot, session_id):  # noqa: ANN001
        renovadas.append(session_id)
        return web.json_response({"max_seconds": 7})

    monkeypatch.setitem(
        PROVEEDORES,
        "gemini",
        replace(PROVEEDORES["gemini"], preparar=lambda core: preparada, renovar=renovar),
    )
    server, token = _servidor_gemini(tmp_path)
    await server.start()
    try:
        slot = _agregar_slot(server, token, "live-1")
        respuesta = await server._renew(
            _Peticion(token=token, match={"session_id": "live-1"}, body={})
        )
        assert respuesta.status == 200
        assert renovadas == ["live-1"]
        server._retire_now(slot)
    finally:
        await server.stop()
    assert preparada.pasos == ["start", "stop"]
