"""`--health` consulta /v1/health comprobando el certificado de data_dir."""

from __future__ import annotations

import asyncio
from pathlib import Path
from urllib.parse import urlsplit

import pytest

from nucleo.__main__ import main
from nucleo.tlsutil import load_or_create

from test_core import OPENAI_KEY, start_core


async def _config_con_puerto_real(tmp_path: Path):
    server, path = await start_core(tmp_path)
    port = urlsplit(server.url).port
    text = path.read_text(encoding="utf-8").replace("port = 0", f"port = {port}")
    path.write_text(text, encoding="utf-8")
    return server, path


async def test_health_sale_con_0_contra_core_arrancado(tmp_path: Path, capsys) -> None:
    server, path = await _config_con_puerto_real(tmp_path)
    try:
        assert await asyncio.to_thread(main, ["--config", str(path), "--health"]) == 0
        salida = capsys.readouterr()
        assert "0.0.1" in salida.out or "ok" in salida.out
        assert OPENAI_KEY not in salida.out + salida.err
    finally:
        await server.stop()


async def test_health_falla_si_el_certificado_no_es_el_de_data_dir(tmp_path: Path, capsys) -> None:
    server, path = await _config_con_puerto_real(tmp_path)
    try:
        otro = tmp_path / "otro"
        load_or_create(otro, "127.0.0.1")
        data = tmp_path / "data"
        (data / "cert.pem").write_bytes((otro / "cert.pem").read_bytes())
        assert await asyncio.to_thread(main, ["--config", str(path), "--health"]) == 1
        salida = capsys.readouterr()
        assert salida.err.strip()
        assert OPENAI_KEY not in salida.out + salida.err
    finally:
        await server.stop()


async def test_health_falla_si_falta_el_certificado(tmp_path: Path, capsys) -> None:
    server, path = await _config_con_puerto_real(tmp_path)
    try:
        (tmp_path / "data" / "cert.pem").unlink()
        assert await asyncio.to_thread(main, ["--config", str(path), "--health"]) == 1
        assert capsys.readouterr().err.strip()
    finally:
        await server.stop()


@pytest.mark.parametrize("extra", [["--check"], ["--enroll", "tablet"], ["--revoke", "tablet"]])
async def test_health_no_se_combina_con_otras_ordenes(tmp_path: Path, capsys, extra: list[str]) -> None:
    server, path = await _config_con_puerto_real(tmp_path)
    try:
        assert await asyncio.to_thread(main, ["--config", str(path), "--health", *extra]) == 1
        assert "--health" in capsys.readouterr().err
    finally:
        await server.stop()
