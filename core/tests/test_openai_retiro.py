"""Al terminar el sideband: el orden entre el aviso a la app, la espera y el retiro."""

from __future__ import annotations

from dataclasses import replace
from pathlib import Path

import pytest

from nucleo.config import load_config
from nucleo.live import _handle
from nucleo.server import CoreServer, _Slot
from nucleo.voz import openai
from nucleo.voz.registro import PROVEEDORES

from test_core import write_config


@pytest.mark.parametrize(
    ("final", "pasos"),
    [
        (True, ["anota", "aviso sin socket", "retiro sin socket"]),
        (False, ["aviso con socket", "espera", "retiro sin socket"]),
        (RuntimeError, ["retiro sin socket"]),
    ],
    ids=["confirmado", "sin-confirmar", "sideband-roto"],
)
async def test_orden_entre_aviso_espera_y_retiro(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, final, pasos: list[str]
) -> None:
    server = CoreServer(load_config(write_config(tmp_path)))
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0, session_id="s1")
    slot.socket = object()
    hechos: list[str] = []

    def socket() -> str:
        return "sin socket" if slot.socket is None else "con socket"

    async def sideband(*_args, **_kwargs) -> bool:
        if final is RuntimeError:
            raise RuntimeError("roto")
        return final

    async def anota(_session_id) -> None:
        hechos.append("anota")

    async def espera(_core, _slot) -> None:
        hechos.append("espera")

    monkeypatch.setattr(openai, "run_sideband", sideband)
    monkeypatch.setattr(openai, "_hold", espera)
    monkeypatch.setattr(server._budget, "close", anota)
    monkeypatch.setattr(server, "_publish", lambda _token, nombre, _motivo=None: hechos.append(f"aviso {socket()}"))
    monkeypatch.setattr(server, "_retire_now", lambda _slot: hechos.append(f"retiro {socket()}"))

    atender = PROVEEDORES["openai"].atender(server, slot, slot.socket, None)
    if final is RuntimeError:
        with pytest.raises(RuntimeError):
            await atender
    else:
        await atender

    assert hechos == pasos


async def test_sin_luces_dice_que_no_tiene_la_herramienta(tmp_path: Path) -> None:
    config = replace(load_config(write_config(tmp_path)), lights={})
    dichos: list[str] = []

    class Socket:
        async def send_json(self, mensaje: dict) -> None:
            dichos.append(mensaje["content"])

    await _handle(Socket(), object(), "prende la luz del living", "d1", "input_boolean.x", config)

    assert dichos == ["No tengo esa herramienta."]
