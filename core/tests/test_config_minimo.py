"""La configuración mínima arranca y el ejemplo vale con y sin lo opcional."""

from __future__ import annotations

import json
import re
from decimal import Decimal
from pathlib import Path

import pytest

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.server import CoreServer

from e2e_fake import GEMINI_CREATE_ID
from test_config_claves import CORE, _cargar
from test_core import OFFER_AUDIO, request, write_secret
from test_gemini import ANSWER, FakeGemini


def _cambiar(texto: str, viejo: str, nuevo: str) -> str:
    assert texto.count(viejo) == 1, viejo
    return texto.replace(viejo, nuevo)


async def test_la_configuracion_minima_completa_una_sesion_simulada(tmp_path: Path) -> None:
    clave = tmp_path / "gemini_key"
    write_secret(clave, "AIza-clave-ficticia-de-prueba")
    fake = await FakeGemini().start()
    texto = (CORE / "config.minimo.toml").read_text(encoding="utf-8")
    texto = _cambiar(texto, "/run/secrets/gemini_key", str(clave))
    texto = _cambiar(texto, "https://generativelanguage.googleapis.com", fake.url)
    texto = _cambiar(texto, "~/.local/share/nucleo", str(tmp_path / "data"))
    texto = _cambiar(texto, "port = 8443", "port = 0")
    path = tmp_path / "config.toml"
    path.write_text(texto, encoding="utf-8")
    config = load_config(path)
    assert not config.con_casa
    assert not config.lights and not config.dispositivos
    server = CoreServer(config)
    try:
        await server.start()
        token = enroll(config.data_dir, "tablet")
        status, body, _ = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        payload = json.loads(body)
        assert payload["session_id"] == GEMINI_CREATE_ID
        assert payload["answer_sdp"] == ANSWER
        status, _, _ = await request(
            server, "POST", f"/v1/live/session/{GEMINI_CREATE_ID}/close", token=token, json_body={}
        )
        assert status == 202
    finally:
        await server.stop()
        await fake.stop()


def test_la_configuracion_minima_trae_los_topes_que_promete_el_readme(tmp_path: Path) -> None:
    texto = _con_claves(tmp_path, (CORE / "config.minimo.toml").read_text(encoding="utf-8"))
    config = _cargar(tmp_path, texto)
    assert config.day_limit_usd == Decimal("2")
    assert config.total_limit_usd == Decimal("20")


def _con_claves(tmp_path: Path, texto: str) -> str:
    for nombre in ("gemini_key", "openai_key", "ha_token"):
        clave = tmp_path / nombre
        write_secret(clave, "valor-de-prueba")
        texto = texto.replace(f"/run/secrets/{nombre}", str(clave))
    return texto


def _ejemplo_tal_cual(tmp_path: Path) -> str:
    return _con_claves(tmp_path, (CORE / "config.example.toml").read_text(encoding="utf-8"))


def test_el_ejemplo_tal_cual_no_trae_casa(tmp_path: Path) -> None:
    config = _cargar(tmp_path, _ejemplo_tal_cual(tmp_path))
    assert not config.con_casa
    assert not config.lights and not config.dispositivos


@pytest.mark.parametrize("provider", ["gemini", "openai"])
def test_el_ejemplo_con_todo_descomentado_es_valido(tmp_path: Path, provider: str) -> None:
    # `#clave` es configuración opcional; `# texto` es explicación.
    texto = re.sub(r"(?m)^#(?=\S)", "", _ejemplo_tal_cual(tmp_path))
    texto = _cambiar(texto, "# [memoria]\n# donde", "[memoria]\ndonde")
    texto = _cambiar(texto, "# place =", "place =")
    config = _cargar(tmp_path, _cambiar(texto, 'provider = "gemini"', f'provider = "{provider}"'))
    assert config.con_casa and config.lights and config.memoria_local
    assert set(config.dispositivos) == {
        "sala", "clima", "living", "oficina", "riego", "perfil", "timbre", "temperatura", "parlante", "tele", "cortina",
    }
