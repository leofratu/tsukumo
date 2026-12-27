"""Luces opcionales: con luces nada cambia; sin ellas no se ofrecen."""

from __future__ import annotations

import json
from pathlib import Path
import re

import pytest

from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll
from nucleo.gemini_live import interaction_body
from nucleo.live import _handle, session_body
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, FakeHA, request, write_config
from test_gemini import FakeGemini

GOLDEN = Path(__file__).parent / "golden" / "con_luces.json"
_DISPOSITIVOS = """
[dispositivos.sala]
tipo = "interruptor"
entidad = "switch.ejemplo_sala"
"""


def _config(tmp: Path, *, todo: bool, **overrides: object):
    overrides.setdefault("live_provider", "gemini")
    path = write_config(tmp, **overrides)
    gemini = f"""
[gemini]
key_file = {str(tmp / "secrets" / "openai_key")!r}
base_url = "http://127.0.0.1:9"
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
google_search = {"true" if todo else "false"}
{'place = "Ciudad, País"' if todo else ""}

[encargos]
enabled = {"true" if todo else "false"}

[recordatorios]
enabled = {"true" if todo else "false"}
"""
    path.write_text(path.read_text() + gemini + (_DISPOSITIVOS if todo else ""))
    return load_config(path)


def _enviado(tmp: Path) -> str:
    """Los cuerpos tal como salen por `json=` hacia cada proveedor."""
    completo = _config(tmp / "todo", todo=True)
    minimo = _config(tmp / "minimo", todo=False)
    cuerpos = {
        "gemini_completo": interaction_body(completo, ["Al dueño le gusta el té."]),
        "gemini_minimo": interaction_body(minimo),
        "openai": session_body(_config(tmp / "openai", todo=False, live_provider="openai"), "v=0"),
    }
    return "".join(f"{nombre} {json.dumps(cuerpo)}\n" for nombre, cuerpo in cuerpos.items())


def test_con_luces_el_cuerpo_y_el_prompt_no_cambian(tmp_path: Path) -> None:
    assert _enviado(tmp_path).encode() == GOLDEN.read_bytes()


GOLDEN_SIN_LUCES = Path(__file__).parent / "golden" / "sin_luces.json"


def _enviado_sin_luces(tmp: Path) -> str:
    completo = _config(tmp / "todo", todo=True, luces=None)
    minimo = _config(tmp / "minimo", todo=False, luces=None)
    openai = _config(tmp / "openai", todo=False, luces=None, live_provider="openai")
    cuerpos = {
        "gemini_completo": interaction_body(completo, ["Al dueño le gusta el té."]),
        "gemini_minimo": interaction_body(minimo),
        "openai": session_body(openai, "v=0"),
    }
    return "".join(f"{nombre} {json.dumps(cuerpo)}\n" for nombre, cuerpo in cuerpos.items())


def test_sin_luces_el_cuerpo_y_el_prompt_no_cambian(tmp_path: Path) -> None:
    assert _enviado_sin_luces(tmp_path).encode() == GOLDEN_SIN_LUCES.read_bytes()


_HABLA_DE_LUCES = re.compile(r"\b(luz|luces)\b", re.IGNORECASE)


@pytest.mark.parametrize("tabla", [None, {}], ids=["sin_tabla", "tabla_vacia"])
def test_sin_luces_arranca_y_ningun_proveedor_oye_de_ellas(tmp_path: Path, tabla: dict | None) -> None:
    completo = _config(tmp_path / "todo", todo=True, luces=tabla)
    openai = _config(tmp_path / "openai", todo=False, luces=tabla, live_provider="openai")
    assert dict(completo.lights) == {}
    gemini = interaction_body(completo)
    assert "luz" not in [tool.get("name") for tool in gemini["tools"]]
    for cuerpo in (gemini, session_body(openai, "v=0")):
        assert _HABLA_DE_LUCES.findall(json.dumps(cuerpo, ensure_ascii=False)) == []


@pytest.mark.parametrize("valor", ['"no"', "1", "[]"])
def test_luces_que_no_es_una_tabla_sigue_siendo_error(tmp_path: Path, valor: str) -> None:
    path = write_config(tmp_path, luces=None)
    path.write_text(f"luces = {valor}\n" + path.read_text())
    with pytest.raises(ConfigError, match="falta la tabla luces"):
        load_config(path)


async def test_sin_luces_una_llamada_a_luz_da_error_y_no_sale_orden(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeHA().start()
    path = write_config(tmp_path, live_provider="gemini", luces=None, ha_url=ha.url)
    path.write_text(
        path.read_text()
        + f"""
[gemini]
key_file = {str(tmp_path / "secrets" / "openai_key")!r}
base_url = {gemini.url!r}
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
"""
    )
    server = CoreServer(load_config(path))
    await server.start()
    token = enroll(server.config.data_dir, "tablet")
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        session_id = json.loads(body)["session_id"]
        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "c1", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert status == 200
        assert json.loads(body) == {"result": "No tengo esa herramienta.", "is_error": True}
        assert [call for call in ha.calls if call[0] == "POST" and call[1] in ("light", "switch")] == []
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


_SIN_CONFIRMAR = re.compile(r"No digas que [^.]+ cambió si no te lo confirmaron\.")


@pytest.mark.parametrize(
    ("luces", "aparatos"),
    [(True, True), (True, False), (False, True), (False, False)],
    ids=["luces_y_aparatos", "solo_luces", "solo_aparatos", "ninguno"],
)
def test_no_afirmar_sin_confirmacion_si_algo_puede_cambiar_la_casa(
    tmp_path: Path, luces: bool, aparatos: bool
) -> None:
    overrides = {} if luces else {"luces": None}
    config = _config(tmp_path, todo=False, **overrides)
    if aparatos:
        path = tmp_path / "con_aparatos"
        config = _config(path, todo=False, **overrides)
        toml = path / "config.toml"
        toml.write_text(toml.read_text() + _DISPOSITIVOS)
        config = load_config(toml)
    prompt = interaction_body(config)["system_instruction"]
    assert bool(config.lights) is luces
    assert bool(config.dispositivos) is aparatos
    assert len(_SIN_CONFIRMAR.findall(prompt)) == (1 if luces or aparatos else 0)
    assert bool(_HABLA_DE_LUCES.search(prompt)) is luces


async def test_sin_luces_una_delegacion_no_habla_de_luces(tmp_path: Path) -> None:
    config = _config(tmp_path, todo=False, luces=None, live_provider="openai")
    enviados: list[dict] = []

    class Socket:
        async def send_json(self, mensaje: dict) -> None:
            enviados.append(mensaje)

    for pedido in ("prende la luz del living", "cuéntame algo"):
        await _handle(Socket(), object(), pedido, "d1", "input_boolean.control", config)
    assert [m["content"] for m in enviados] == ["No tengo esa herramienta."] * 2
