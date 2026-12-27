"""Hallazgos de la revisión de la PR 42. Cada prueba falla si el arreglo no está."""

from __future__ import annotations

import asyncio
import hashlib
import json
import time
from dataclasses import replace
from decimal import Decimal
from pathlib import Path

import aiohttp
import pytest

from nucleo.budget import gemini_session_cost
from nucleo.config import ConfigError, load_config
from nucleo.server import CoreServer, _Slot
from nucleo.devices import enroll, revoke
from nucleo.gemini_live import GeminiHandshake, GeminiLiveClient
from nucleo.luz import aplicar_luz
from test_core import OFFER_AUDIO, OFFER_VIDEO, FakeHA, request
from test_gemini import _gemini_server, _gemini_toml, FakeGemini, wait_until


def test_gemini_reserves_double_audio_and_not_video() -> None:
    audio = gemini_session_cost(OFFER_AUDIO, 120)
    video = gemini_session_cost(OFFER_VIDEO, 120)
    assert audio == Decimal("0.103500")
    assert video == audio


def test_only_gemini_live_1_is_accepted(tmp_path: Path) -> None:
    path = _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
    text = path.read_text(encoding="utf-8").replace('model = "gemini-live-1"', 'model = "gemini-live-duplex-1"', 1)
    path.write_text(text)
    with pytest.raises(ConfigError, match="gemini-live-1"):
        load_config(path)


def test_session_id_rejects_dot_and_dotdot() -> None:
    from nucleo.gemini_live import _valid_session_id

    assert _valid_session_id("v1_abc")
    assert not _valid_session_id(".")
    assert not _valid_session_id("..")
    assert not _valid_session_id("a..b")


def test_handshake_does_not_keep_an_unused_flag() -> None:
    assert "failed_after_create" not in GeminiHandshake.__dataclass_fields__


def test_readme_separates_provider_keys_and_corrects_thinking() -> None:
    readme = Path(__file__).resolve().parents[1].joinpath("README.md").read_text(encoding="utf-8")
    blocks = readme.split("docker run")
    assert len(blocks) >= 3
    for block in blocks[1:]:
        assert not ("gemini_key" in block and "openai_key" in block)
    assert "gemini-live-duplex-1" in readme
    assert "el doble" in readme


async def test_health_reports_the_active_provider_and_real_keys(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        health = json.loads(body)
        assert health["provider"] == "gemini"
        assert health["gemini"] == "configured"
        assert health["openai"] == "missing"
        assert health["home_assistant"] == "configured"
    finally:
        await server.stop()
        await fake.stop()


async def test_provider_mismatch_is_409_before_budget_or_upstream(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        before = list(fake.requests)
        fake.create_gate = asyncio.Event()
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO, "provider": "openai"},
        )
        assert status == 409
        assert json.loads(body)["error"] == "provider_mismatch"
        assert fake.requests == before
        budget_path = server.config.data_dir / "budget.json"
        if budget_path.is_file():
            spent = json.loads(budget_path.read_text(encoding="utf-8"))
            assert spent["day_spent_usd"] == "0.000000"
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO, "provider": "gemini"},
        )
        assert status == 201
        assert json.loads(body)["provider"] == "gemini"
        assert len(fake.requests) == 2
    finally:
        await server.stop()
        await fake.stop()


async def test_omitted_provider_keeps_the_current_session(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        assert json.loads(body)["provider"] == "gemini"
    finally:
        await server.stop()
        await fake.stop()


async def test_client_accepts_the_verified_create_200(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    path = _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
    cfg = load_config(path)
    cfg = replace(cfg, voz=replace(cfg.voz, base_url=fake.url))
    try:
        async with aiohttp.ClientSession() as session:
            handshake = await GeminiLiveClient(session, cfg).open(OFFER_AUDIO)
        assert handshake.answer_sdp
        assert handshake.session_id is not None
        assert handshake.session_id.startswith("v1_")
        assert any(item["path"].endswith(":webrtc") for item in fake.requests)
    finally:
        await fake.stop()


async def test_dotdot_session_id_is_not_used_in_the_webrtc_path(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.interaction_id = ".."
    path = _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
    cfg = load_config(path)
    cfg = replace(cfg, voz=replace(cfg.voz, base_url=fake.url))
    try:
        async with aiohttp.ClientSession() as session:
            handshake = await GeminiLiveClient(session, cfg).open(OFFER_AUDIO)
        assert handshake.session_id is None
        assert not any(":webrtc" in item["path"] or ".." in item["path"] for item in fake.requests)
    finally:
        await fake.stop()


async def test_tool_stops_at_ten_seconds_and_says_unconfirmed_after_the_command(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    server.config = replace(server.config, confirm_seconds=30.0, ha_timeout_s=30.0)
    ha.confirm = False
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
        started = time.monotonic()
        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "call_slow", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
            timeout_s=15,
        )
        elapsed = time.monotonic() - started
        assert elapsed < 12
        assert status == 200
        payload = json.loads(body)
        assert payload["result"] == "No pude confirmar el cambio de la luz."
        assert "falló" not in payload["result"]
        assert any(call[0] == "POST" for call in ha.calls)
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_each_home_assistant_call_uses_the_time_left(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    ha.service_delay = 30
    server, token = await _gemini_server(tmp_path / "slow", fake, ha)
    server.config = replace(server.config, ha_timeout_s=30.0, confirm_seconds=30.0)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        session_id = json.loads(body)["session_id"]
        started = time.monotonic()
        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "call_turn", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
            timeout_s=15,
        )
        elapsed = time.monotonic() - started
        assert elapsed < 12
        assert status == 200
        assert json.loads(body)["result"] == "No pude confirmar el cambio de la luz."
        assert any(call[0] == "POST" for call in ha.calls)
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def _blocked_tool(tmp_path: Path, mutate) -> tuple[CoreServer, str, FakeGemini, FakeHA]:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    ha.gate = asyncio.Event()
    server, token = await _gemini_server(tmp_path, fake, ha)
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
        tool = {"call_id": "call_1", "name": "luz", "arguments": {"area": "living", "estado": "off"}}
        # Las dos llamadas tienen que haber pasado la autenticación antes de
        # mutar; entre `_owned_slot` y el candado no hay esperas. El `GET` de
        # más abajo no basta: la memoria también lee Home Assistant.
        las_dos_adentro = asyncio.Event()
        buscar = server._owned_slot
        entradas = []

        def buscar_y_contar(*args):
            entradas.append(args)
            if len(entradas) == 2:
                las_dos_adentro.set()
            return buscar(*args)

        server._owned_slot = buscar_y_contar
        first = asyncio.create_task(
            request(
                server,
                "POST",
                f"/v1/live/session/{session_id}/tool",
                token=token,
                json_body=tool,
                timeout_s=8,
            )
        )
        for _ in range(50):
            if any(call[0] == "GET" for call in ha.calls):
                break
            await asyncio.sleep(0.05)
        assert any(call[0] == "GET" for call in ha.calls)
        second = asyncio.create_task(
            request(
                server,
                "POST",
                f"/v1/live/session/{session_id}/tool",
                token=token,
                json_body={"call_id": "call_2", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
                timeout_s=8,
            )
        )
        await asyncio.wait_for(las_dos_adentro.wait(), timeout=10)
        mutate(server)
        ha.gate.set()
        status_1, body_1, _headers = await first
        status_2, body_2, _headers = await second
        assert [call for call in ha.calls if call[0] == "POST"] == []
        assert status_1 == 409
        assert status_2 == 409
        assert json.loads(body_1)["error"] == "expired"
        assert json.loads(body_2)["error"] == "expired"
        return server, token, fake, ha
    except BaseException:
        if ha.gate is not None:
            ha.gate.set()
        await server.stop()
        await fake.stop()
        await ha.stop()
        raise


async def test_revocation_inside_the_lock_does_not_send_the_command(tmp_path: Path) -> None:
    server, token, fake, ha = await _blocked_tool(
        tmp_path, lambda srv: revoke(srv.config.data_dir, "tablet")
    )
    try:
        assert [call for call in ha.calls if call[0] == "POST"] == []
        assert server._slots == [] or server._slots[0].close_requested.is_set()
        slot = _Slot(
            device="tablet",
            token_sha256=hashlib.sha256(bytes.fromhex(token)).hexdigest(),
            started=asyncio.get_running_loop().time(),
        )
        assert server._tool_allowed(slot) is False
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_expiry_inside_the_lock_does_not_send_the_command(tmp_path: Path) -> None:
    def expire(srv: CoreServer) -> None:
        srv._slots[0].expires_at -= srv.config.max_seconds + 1

    server, token, fake, ha = await _blocked_tool(tmp_path, expire)
    try:
        assert [call for call in ha.calls if call[0] == "POST"] == []
        now = asyncio.get_running_loop().time()
        slot = _Slot(
            device="tablet",
            token_sha256=hashlib.sha256(bytes.fromhex(token)).hexdigest(),
            started=now - server.config.max_seconds - 1,
            expires_at=now - server.config.max_seconds - 1,
        )
        assert server._tool_allowed(slot) is False
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


class _SlowStateAfterTurn:
    def __init__(self, post_turn_state: str | None) -> None:
        self.post_turn_state = post_turn_state
        self.turned = False
        self.posts = 0
        self.reads_after_turn = 0

    async def get_state(self, entity_id: str, timeout_s: float | None = None) -> str | None:
        if entity_id == "input_boolean.asistente_control":
            return "on"
        if not self.turned:
            return "on"
        self.reads_after_turn += 1
        if self.post_turn_state is not None:
            return self.post_turn_state
        await asyncio.sleep((timeout_s if timeout_s is not None else 1.0) + 0.05)
        return None

    async def turn(self, entity_id: str, on: bool, timeout_s: float | None = None) -> bool:
        self.turned = True
        self.posts += 1
        return True


async def test_turn_accepted_without_a_state_read_is_unconfirmed() -> None:
    ha = _SlowStateAfterTurn(post_turn_state=None)
    result = await aplicar_luz(
        ha,
        "living",
        "off",
        lights={"living": "switch.ejemplo_living"},
        confirm_seconds=10.0,
        deadline=asyncio.get_running_loop().time() + 0.3,
    )
    assert ha.posts == 1
    assert ha.reads_after_turn >= 1
    assert result is not None
    assert result.ok is False
    assert result.spoken == "No pude confirmar el cambio de la luz."


async def test_turn_accepted_and_state_unavailable_stays_unresponsive() -> None:
    ha = _SlowStateAfterTurn(post_turn_state="unavailable")
    result = await aplicar_luz(
        ha,
        "living",
        "off",
        lights={"living": "switch.ejemplo_living"},
        confirm_seconds=1.0,
        deadline=asyncio.get_running_loop().time() + 0.5,
    )
    assert ha.posts == 1
    assert result is not None
    assert result.ok is False
    assert result.spoken == "La luz del living no responde."


async def test_tool_total_deadline_bounds_slow_get_state(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    server.config = replace(server.config, confirm_seconds=30.0, ha_timeout_s=30.0)
    monkeypatch.setattr("nucleo.herramientas._TOOL_BUDGET_S", 0.8)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        session_id = json.loads(body)["session_id"]
        route = f"/v1/live/session/{session_id}/tool"

        ha.calls.clear()
        ha.states["switch.ejemplo_living"] = "on"
        ha.delay = 2.0
        started = time.monotonic()
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "call_control", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
            timeout_s=8,
        )
        control_elapsed = time.monotonic() - started
        assert status == 200
        assert control_elapsed < 1.6
        assert json.loads(body)["is_error"] is True
        assert not any(call[0] == "POST" for call in ha.calls)
        assert any(call == ("GET", "input_boolean.asistente_control") for call in ha.calls)

        ha.calls.clear()
        ha.delay = 0.0
        ha.posted.clear()
        ha.delay_after_command = 2.0
        ha.states["switch.ejemplo_living"] = "on"
        started = time.monotonic()
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "call_luz", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
            timeout_s=8,
        )
        luz_elapsed = time.monotonic() - started
        assert status == 200
        assert luz_elapsed < 1.6
        assert json.loads(body)["result"] == "No pude confirmar el cambio de la luz."
        assert any(call[0] == "POST" for call in ha.calls)
        assert any(call == ("GET", "switch.ejemplo_living") for call in ha.calls)
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_tool_results_stay_bounded_and_old_call_ids_are_evicted(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        session_id = json.loads(body)["session_id"]
        route = f"/v1/live/session/{session_id}/tool"
        for index in range(64):
            estado = "off" if index % 2 == 0 else "on"
            status, _body, _headers = await request(
                server,
                "POST",
                route,
                token=token,
                json_body={
                    "call_id": f"c{index}",
                    "name": "luz",
                    "arguments": {"area": "living", "estado": estado},
                },
            )
            assert status == 200
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={
                "call_id": "c64",
                "name": "luz",
                "arguments": {"area": "living", "estado": "on"},
            },
        )
        assert status == 200
        session = server._owned_slot(session_id, hashlib.sha256(bytes.fromhex(token)).hexdigest())
        assert session is not None
        assert len(session.tool_results) == 64
        assert "c0" not in session.tool_results
        assert "c64" in session.tool_results
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_call_id_is_stripped_and_the_name_is_bounded(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path / "norm", fake, ha)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        route = f"/v1/live/session/{json.loads(body)['session_id']}/tool"
        long_name = "n" * 65
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "larga", "name": long_name, "arguments": {}},
        )
        assert status == 400
        posts_before = [call for call in ha.calls if call[0] == "POST"]
        status, first_body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "call_norm", "name": "luz", "arguments": {"area": "cocina", "estado": "on"}},
        )
        assert status == 200
        status, second_body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "call_norm ", "name": "luz", "arguments": {"area": "cocina", "estado": "on"}},
        )
        assert json.loads(second_body) == json.loads(first_body)
        posts_after = [call for call in ha.calls if call[0] == "POST"]
        assert len(posts_after) == len(posts_before) + 1
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_tool_is_404_when_the_provider_is_openai(tmp_path: Path) -> None:
    path = _gemini_toml(tmp_path, provider="openai", include_openai=True, openai_key_exists=True)
    server = CoreServer(load_config(path))
    await server.start()
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session/live_1/tool",
            token=None,
            json_body={"call_id": "c", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert status == 401
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session/live_1/tool",
            token=enroll(server.config.data_dir, "tablet"),
            json_body={"call_id": "c", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert status == 404
        assert json.loads(body)["error"] == "not_found"
    finally:
        await server.stop()


async def test_tool_edges_from_the_review(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    ha.confirm = False
    server, token = await _gemini_server(tmp_path / "edges", fake, ha)
    server.config = replace(server.config, confirm_seconds=0.4)
    try:
        status, _body, _headers = await request(
            server, "POST", "/v1/live/session/cualquier/tool", token=None, json_body={"call_id": "a", "name": "luz", "arguments": {}}
        )
        assert status == 401
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        session_id = json.loads(body)["session_id"]
        route = f"/v1/live/session/{session_id}/tool"
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "extra", "name": "luz", "arguments": {"area": "living", "estado": "off", "otra": 1}},
        )
        assert status == 200
        assert json.loads(body)["is_error"] is True
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "x" * 129, "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert status == 400
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "call\n1", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert status == 400
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "confirm", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
        )
        assert json.loads(body)["result"] == "No pude confirmar el cambio de la luz."
        held = asyncio.Event()
        ha.gate = held
        same = {"call_id": "same", "name": "luz", "arguments": {"area": "dormitorio", "estado": "on"}}
        first = asyncio.create_task(request(server, "POST", route, token=token, json_body=same, timeout_s=8))
        await asyncio.sleep(0.1)
        second = asyncio.create_task(request(server, "POST", route, token=token, json_body=same, timeout_s=8))
        await asyncio.sleep(0.1)
        held.set()
        status_1, body_1, _headers = await first
        status_2, body_2, _headers = await second
        assert status_1 == 200 and status_2 == 200
        assert json.loads(body_1) == json.loads(body_2)
        posts = [call for call in ha.calls if call[0] == "POST" and call[-1] == "switch.ejemplo_dormitorio"]
        assert len(posts) == 1
    finally:
        if ha.gate is not None:
            ha.gate.set()
        await server.stop()
        await fake.stop()
        await ha.stop()
