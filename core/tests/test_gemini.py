"""Gemini Live por WebRTC. GPT-Live sigue en provider = openai."""

from __future__ import annotations

import asyncio
import json
import re
import time
from dataclasses import replace
from decimal import Decimal
from pathlib import Path

import aiohttp
import pytest
from aiohttp import web

from e2e_fake import GEMINI_CREATE_ID
from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll, revoke
from nucleo.server import CoreServer
from test_core import (
    HA_TOKEN,
    OFFER_AUDIO,
    OFFER_VIDEO,
    FakeHA,
    request,
    write_secret,
)
from test_review import SseStream

GEMINI_KEY = "AIza-test-jarvis-gemini-DO-NOT-LEAK"
ANSWER = "v=0\r\ns=gemini-answer\r\n"


def _gemini_toml(
    tmp: Path,
    *,
    provider: str | None,
    include_openai: bool,
    openai_key_exists: bool,
    thinking: str | None = "low",
    google_search: bool | None = None,
    place: object = None,
) -> Path:
    tmp.mkdir(parents=True, exist_ok=True)
    data = tmp / "data"
    secrets = tmp / "secrets"
    data.mkdir(exist_ok=True)
    secrets.mkdir(exist_ok=True)
    gemini = secrets / "gemini_key"
    write_secret(gemini, GEMINI_KEY)
    ha = secrets / "ha_token"
    write_secret(ha, HA_TOKEN)
    live = ""
    if provider is not None:
        live = f'\n[live]\nprovider = "{provider}"\n'
    openai = ""
    if include_openai:
        key = secrets / "openai_key"
        if openai_key_exists:
            write_secret(key, "sk-test-jarvis-core-DO-NOT-LEAK-9f3a7c")
        openai = f"""
[openai]
key_file = {str(key)!r}
base_url = "http://127.0.0.1:9"
voice = "luciernaga"
max_seconds = 120
attach_backoff_ms = [0]
"""
    thinking_line = f'thinking_level = "{thinking}"\n' if thinking else ""
    search_line = f"google_search = {'true' if google_search else 'false'}\n" if google_search is not None else ""
    place_line = f"place = {json.dumps(place)}\n" if place is not None else ""
    text = f"""
[server]
host = "127.0.0.1"
port = 0
data_dir = {str(data)!r}
heartbeat_ms = 1000
{live}
[gemini]
key_file = {str(gemini)!r}
base_url = "http://127.0.0.1:9"
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
{thinking_line}{search_line}{place_line}{openai}
[home_assistant]
url = "http://127.0.0.1:9"
token_file = {str(ha)!r}
control_flag_entity = "input_boolean.asistente_control"
timeout_seconds = 5

[budget]
day_limit_usd = "2"
total_limit_usd = "20"
timezone = "America/Santiago"

[luces]
living = "switch.ejemplo_living"
cocina = "switch.ejemplo_cocina"
dormitorio = "switch.ejemplo_dormitorio"

[sideband]
settle_ms = 0
max_wait_ms = 0
"""
    path = tmp / "config.toml"
    path.write_text(text)
    return path


def test_gemini_is_the_default_and_only_the_active_key_is_required(tmp_path: Path) -> None:
    cfg = load_config(_gemini_toml(tmp_path / "default", provider=None, include_openai=False, openai_key_exists=False))
    assert cfg.live_provider == "gemini"
    assert cfg.voz.model == "gemini-live-1"
    assert cfg.voz.language == "es-MX"
    assert cfg.max_seconds == 120
    assert cfg.voz.key == GEMINI_KEY

    missing_openai = tmp_path / "missing-openai-key"
    load_config(
        _gemini_toml(missing_openai, provider="gemini", include_openai=True, openai_key_exists=False)
    )

    openai = load_config(
        _gemini_toml(tmp_path / "openai", provider="openai", include_openai=True, openai_key_exists=True)
    )
    assert openai.live_provider == "openai"
    assert openai.clave_de("gemini") == ""

    with pytest.raises(ConfigError):
        load_config(_gemini_toml(tmp_path / "bad", provider="otro", include_openai=False, openai_key_exists=False))


def test_gemini_audio_reservation_uses_published_rates_plus_margin() -> None:
    from nucleo.budget import gemini_session_cost

    audio = gemini_session_cost(OFFER_AUDIO, 120)
    video = gemini_session_cost(OFFER_VIDEO, 120)
    assert audio == Decimal("0.103500")
    assert video == audio


class FakeGemini:
    def __init__(self) -> None:
        self.requests: list[dict] = []
        self.create_status = 200
        self.create_statuses: list[int] = []
        self.webrtc_status = 200
        self.answer = ANSWER
        self.interaction_id = GEMINI_CREATE_ID
        self.error_body: dict = {"error": {"code": 500, "message": "no"}}
        self.ids: list[str] = []
        self.create_count = 0
        self.webrtc_failures = 0
        self.webrtc_failure_status = 500
        self.webrtc_drop = 0
        self.create_invalid_bodies = 0
        self.create_delay = 0.0
        self.split_bodies = False
        self.truncate_create = 0
        self.truncate_webrtc = 0
        self.chunk_pause = 0.02
        self.webrtc_gate: asyncio.Event | None = None
        self.create_gate: asyncio.Event | None = None
        self.create_response_gate: asyncio.Event | None = None
        self.create_started = asyncio.Event()
        self._runner: web.AppRunner | None = None
        self.url = ""

    async def start(self) -> FakeGemini:
        self.create_started = asyncio.Event()
        app = web.Application()
        app.router.add_post("/v1beta/interactions", self._create)
        app.router.add_post("/v1beta/interactions/{interaction_id}:webrtc", self._webrtc)
        app.router.add_route("*", "/{tail:.*}", self._other)
        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        self._runner = runner
        self.url = f"http://127.0.0.1:{runner.addresses[0][1]}"
        return self

    async def stop(self) -> None:
        if self.create_gate is not None:
            self.create_gate.set()
        if self.create_response_gate is not None:
            self.create_response_gate.set()
        if self.webrtc_gate is not None:
            self.webrtc_gate.set()
        if self._runner is not None:
            await self._runner.cleanup()

    def next_id(self) -> str:
        if self.ids:
            return self.ids.pop(0)
        return self.interaction_id

    async def _send(
        self,
        request: web.Request,
        payload: dict,
        status: int,
        *,
        truncate: bool = False,
    ) -> web.StreamResponse:
        if not self.split_bodies and not truncate:
            return web.json_response(
                payload,
                status=status,
                headers={"Server": "fake-google"},
            )
        body = json.dumps(payload).encode("utf-8")
        half = max(1, len(body) // 2)
        response = web.StreamResponse(
            status=status,
            headers={"Content-Type": "application/json", "Server": "fake-google"},
        )
        await response.prepare(request)
        await response.write(body[:half])
        if truncate:
            if request.transport is not None:
                request.transport.abort()
            return response
        await asyncio.sleep(self.chunk_pause)
        await response.write(body[half:])
        await response.write_eof()
        return response

    async def _create(self, request: web.Request) -> web.Response:
        body = await request.json()
        self.create_started.set()
        gate = self.create_gate
        if gate is not None:
            await gate.wait()
        self.requests.append(
            {
                "path": request.path,
                "at": time.monotonic(),
                "key": request.headers.get("x-goog-api-key", ""),
                "body": body,
            }
        )
        if self.create_delay:
            await asyncio.sleep(self.create_delay)
        status = self.create_statuses.pop(0) if self.create_statuses else self.create_status
        if status == 0:
            if request.transport is not None:
                request.transport.abort()
            return web.Response(status=500)
        if self.create_response_gate is not None:
            await self.create_response_gate.wait()
        truncate = self.truncate_create > 0
        if truncate:
            self.truncate_create -= 1
        if status not in (200, 201):
            return await self._send(
                request, self.error_body, status, truncate=truncate
            )
        if self.create_invalid_bodies > 0:
            self.create_invalid_bodies -= 1
            return await self._send(
                request, {"status": "idle", "object": "interaction"}, status, truncate=truncate
            )
        self.create_count += 1
        return await self._send(
            request,
            {
                "id": self.next_id(),
                "status": "idle",
                "object": "interaction",
                "model": "gemini-live-1",
            },
            status,
            truncate=truncate,
        )

    async def _webrtc(self, request: web.Request) -> web.Response:
        body = await request.json()
        self.requests.append(
            {
                "path": request.path,
                "at": time.monotonic(),
                "key": request.headers.get("x-goog-api-key", ""),
                "body": body,
            }
        )
        if self.webrtc_gate is not None:
            await self.webrtc_gate.wait()
        if self.webrtc_drop > 0:
            self.webrtc_drop -= 1
            if request.transport is not None:
                request.transport.abort()
            return web.Response(status=500)
        truncate = self.truncate_webrtc > 0
        if truncate:
            self.truncate_webrtc -= 1
        if self.webrtc_failures > 0:
            self.webrtc_failures -= 1
            status = self.webrtc_failure_status
            return await self._send(
                request, {"error": {"code": status, "message": "no"}}, status, truncate=truncate
            )
        if self.webrtc_status != 200:
            return await self._send(
                request, self.error_body, self.webrtc_status, truncate=truncate
            )
        return await self._send(request, {"answer_sdp": self.answer}, 200, truncate=truncate)

    async def _other(self, request: web.Request) -> web.Response:
        self.requests.append({"path": request.path, "key": "", "body": {}})
        return web.Response(status=500, text="ruta no permitida")


def _point_gemini(server: CoreServer, url: str, *, ha_url: str | None = None) -> None:
    updates: dict[str, object] = {"voz": replace(server.config.voz, base_url=url)}
    if ha_url is not None:
        updates["ha_url"] = ha_url
    server.config = replace(server.config, **updates)


async def wait_until(predicate, timeout: float = 5.0, interval: float = 0.01) -> None:
    limit = time.monotonic() + timeout
    while not predicate():
        if time.monotonic() >= limit:
            raise AssertionError("condicion no alcanzada a tiempo")
        await asyncio.sleep(interval)


async def _gemini_server(tmp: Path, fake: FakeGemini, ha: FakeHA | None = None) -> tuple[CoreServer, str]:
    path = _gemini_toml(tmp, provider="gemini", include_openai=False, openai_key_exists=False)
    text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
    if ha is not None:
        text = text.replace("http://127.0.0.1:9", ha.url, 1)
    path.write_text(text)
    server = CoreServer(load_config(path))
    await server.start()
    token = enroll(server.config.data_dir, "tablet")
    return server, token


async def test_gemini_session_returns_the_answer_without_a_sideband(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.create_gate = asyncio.Event()
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        payload = json.loads(body)
        assert payload["provider"] == "gemini"
        assert payload["session_id"] == GEMINI_CREATE_ID
        assert payload["answer_sdp"] == ANSWER
        assert payload["max_seconds"] == 120
        assert GEMINI_KEY not in body
        assert [item["path"] for item in fake.requests] == [
            "/v1beta/interactions",
            f"/v1beta/interactions/{GEMINI_CREATE_ID}:webrtc",
        ]
        created = fake.requests[0]["body"]
        assert created["model"] == "gemini-live-1"
        assert created["store"] is False
        assert created["generation_config"]["speech_config"] == [{"voice": "Fola", "language": "es-MX"}]
        assert created["generation_config"]["thinking_level"] == "low"
        nombres = [item.get("name") for item in created["tools"]]
        tool = created["tools"][0]
        assert tool["name"] == "luz"
        assert nombres[1:] == [
            "crear_recordatorio",
            "consultar_recordatorios",
            "cancelar_recordatorio",
            "terminar_conversacion",
            "no_es_para_mi",
            "recordar",
            "olvidar",
            None,
        ]
        assert created["tools"][-1] == {"type": "google_search"}
        assert tool["parameters"]["properties"]["area"]["enum"] == ["living", "cocina", "dormitorio"]
        assert tool["parameters"]["properties"]["estado"]["enum"] == ["on", "off"]
        assert "max_seconds" not in created
        assert fake.requests[0]["key"] == GEMINI_KEY
        assert fake.requests[1]["body"] == {"offer_sdp": OFFER_AUDIO}
        spent = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert spent["day_spent_usd"] == "0.103500"
        assert "Tsukumo" in created["system_instruction"]
        assert "español de México" in created["system_instruction"]
    finally:
        await server.stop()
        await fake.stop()


async def test_create_response_uses_the_verified_200_shape() -> None:
    fake = await FakeGemini().start()
    try:
        async with aiohttp.ClientSession() as session:
            async with session.post(
                f"{fake.url}/v1beta/interactions",
                json={"model": "gemini-live-1", "store": False},
            ) as response:
                assert response.status == 200
                body = await response.json()
        assert body["status"] == "idle"
        assert body["object"] == "interaction"
        assert body["model"] == "gemini-live-1"
        assert body["id"].startswith("v1_")
        suffix = body["id"].removeprefix("v1_")
        assert 70 <= len(suffix) <= 80
        assert re.fullmatch(r"[A-Za-z0-9_-]+", suffix)
        assert GEMINI_CREATE_ID in Path("e2e.mjs").read_text(encoding="utf-8")
    finally:
        await fake.stop()


async def test_gemini_tolerates_create_201(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.create_status = 201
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
        session_id = json.loads(body)["session_id"]
        assert session_id.startswith("v1_")
        assert f"/v1beta/interactions/{session_id}:webrtc" in [item["path"] for item in fake.requests]
    finally:
        await server.stop()
        await fake.stop()


async def test_gemini_create_failure_releases_and_webrtc_failure_keeps_the_charge(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.create_status = 500
    server, token = await _gemini_server(tmp_path / "create", fake)
    try:
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        spent = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert spent["day_spent_usd"] == "0.000000"
    finally:
        await server.stop()
        await fake.stop()

    fake = await FakeGemini().start()
    fake.webrtc_status = 500
    server, token = await _gemini_server(tmp_path / "webrtc", fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        assert ANSWER not in body
        spent = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert spent["day_spent_usd"] == "0.103500"
        assert spent["sessions"][0]["status"] == "webrtc_failed"
    finally:
        await server.stop()
        await fake.stop()


async def test_luz_tool_validates_is_idempotent_and_confirms(tmp_path: Path) -> None:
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
        assert status == 201
        session_id = json.loads(body)["session_id"]
        tool = {
            "call_id": "call_1",
            "name": "luz",
            "arguments": {"area": "living", "estado": "off"},
        }
        status, body, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/tool", token=token, json_body=tool
        )
        assert status == 200
        first = json.loads(body)
        assert first["is_error"] is False
        assert first["result"] == "Listo, apagué la luz del living."
        posts = [call for call in ha.calls if call[0] == "POST"]
        status, body, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/tool", token=token, json_body=tool
        )
        assert json.loads(body) == first
        assert [call for call in ha.calls if call[0] == "POST"] == posts

        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "call_2", "name": "luz", "arguments": {"area": "quincho", "estado": "off"}},
        )
        denied = json.loads(body)
        assert status == 200
        assert denied["is_error"] is True
        assert [call for call in ha.calls if call[0] == "POST"] == posts

        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={
                "call_id": "call_entity",
                "name": "luz",
                "arguments": {"area": "switch.ejemplo_living", "estado": "off"},
            },
        )
        entity_denied = json.loads(body)
        assert status == 200
        assert entity_denied["is_error"] is True
        assert [call for call in ha.calls if call[0] == "POST"] == posts

        other = enroll(server.config.data_dir, "otra")
        status, _body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=other,
            json_body={"call_id": "call_3", "name": "luz", "arguments": {"area": "living", "estado": "on"}},
        )
        assert status == 404
        status, _body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "", "name": "luz", "arguments": {"area": "living", "estado": "on"}},
        )
        assert status == 400
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_gemini_cutoff_emits_sse_close_and_does_not_call_upstream(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path / "cap", fake)
    server.config = replace(server.config, max_seconds=1)
    stream = SseStream(server, token, sock_read=5)
    try:
        await stream.open()
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        blob = await stream.read_until(lambda data: b"event: close" in data, 30)
        assert b"event: close" in blob
        assert all(":webrtc" in item["path"] or item["path"] == "/v1beta/interactions" for item in fake.requests)
        assert not any(item["path"].endswith("/attach") for item in fake.requests)
    finally:
        await stream.close()
        await server.stop()
        await fake.stop()

    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path / "revoke", fake)
    stream = SseStream(server, token, sock_read=5)
    try:
        await stream.open()
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        revoke(server.config.data_dir, "tablet")
        blob = await stream.read_until(lambda data: b"event: close" in data, 30)
        assert b"event: close" in blob
    finally:
        await stream.close()
        await server.stop()
        await fake.stop()


def test_gemini_thinking_defaults_to_minimal_and_search_is_on() -> None:
    from tempfile import TemporaryDirectory

    with TemporaryDirectory() as raw:
        path = _gemini_toml(
            Path(raw),
            provider="gemini",
            include_openai=False,
            openai_key_exists=False,
            thinking=None,
        )
        cfg = load_config(path)
    assert cfg.voz.thinking_level == "minimal"
    assert cfg.voz.google_search is True


def test_a_thinking_level_that_hides_functions_still_starts_with_a_warning(
    caplog: pytest.LogCaptureFixture,
) -> None:
    import logging
    from tempfile import TemporaryDirectory

    caplog.set_level(logging.WARNING, logger="nucleo.config")
    with TemporaryDirectory() as raw:
        path = _gemini_toml(
            Path(raw),
            provider="gemini",
            include_openai=False,
            openai_key_exists=False,
            thinking="medium",
        )
        cfg = load_config(path)
    assert cfg.voz.thinking_level == "medium"
    assert "medium" in caplog.text
    assert "minimal" in caplog.text
    assert "function_call" in caplog.text


def test_google_search_can_be_turned_off() -> None:
    from tempfile import TemporaryDirectory

    with TemporaryDirectory() as raw:
        path = _gemini_toml(
            Path(raw),
            provider="gemini",
            include_openai=False,
            openai_key_exists=False,
            google_search=False,
        )
        cfg = load_config(path)
    from nucleo.gemini_live import interaction_body

    assert cfg.voz.google_search is False
    tools = interaction_body(cfg)["tools"]
    assert [tool.get("name") for tool in tools] == [
        "luz",
        "crear_recordatorio",
        "consultar_recordatorios",
        "cancelar_recordatorio",
        "terminar_conversacion",
        "no_es_para_mi",
        "recordar",
        "olvidar",
    ]


async def test_a_google_quota_rejection_is_distinguishable_and_logs_only_the_code(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    import logging

    caplog.set_level(logging.INFO)
    fake = await FakeGemini().start()
    fake.create_status = 429
    fake.error_body = {"error": {"code": 429, "message": "SECRETO cupo agotado"}}
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 429
        assert json.loads(body) == {"error": "provider_quota"}
        assert "HTTP 429" in caplog.text
        assert "error.code=429" in caplog.text
        assert "SECRETO" not in caplog.text
        assert GEMINI_KEY not in body
    finally:
        await server.stop()
        await fake.stop()


async def test_the_luz_tool_logs_name_room_state_result_and_duration(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    import logging

    caplog.set_level(logging.INFO)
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
        assert status == 201
        session_id = json.loads(body)["session_id"]
        caplog.clear()
        status, _body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={
                "call_id": "call_log",
                "name": "luz",
                "arguments": {"area": "living", "estado": "on"},
            },
        )
        assert status == 200
        assert "tool luz" in caplog.text
        assert "pieza=living" in caplog.text
        assert "estado=on" in caplog.text
        assert "resultado=ok" in caplog.text
        assert "duracion_ms=" in caplog.text
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_the_luz_tool_log_only_carries_known_room_and_state(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    import logging

    caplog.set_level(logging.INFO)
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
        assert status == 201
        session_id = json.loads(body)["session_id"]
        caplog.clear()
        status, _body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={
                "call_id": "call_inject",
                "name": "luz",
                "arguments": {"area": "living\nINYECTADO", "estado": "on\nINYECTADO"},
            },
        )
        assert status == 200
        assert "pieza=?" in caplog.text
        assert "estado=?" in caplog.text
        assert "INYECTADO" not in caplog.text
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_creating_and_closing_a_session_is_logged(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    import logging

    caplog.set_level(logging.INFO)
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
        session_id = json.loads(body)["session_id"]
        assert f"sesion creada {session_id}" in caplog.text
        status, _body, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/close", token=token, json_body={}
        )
        assert status == 202
        assert f"sesion cerrada {session_id}" in caplog.text
    finally:
        await server.stop()
        await fake.stop()


def test_info_logs_reach_stderr_without_caplog() -> None:
    import subprocess
    import sys

    code = (
        "import logging\n"
        "from nucleo.__main__ import _configure_logging\n"
        "_configure_logging()\n"
        "logging.getLogger('nucleo.server').info('sesion creada subproceso')\n"
    )
    run = subprocess.run(
        [sys.executable, "-c", code],
        cwd=Path(__file__).resolve().parents[1],
        capture_output=True,
        text=True,
        timeout=30,
    )
    assert run.returncode == 0, run.stderr
    assert "sesion creada subproceso" in run.stderr


def test_instructions_only_mention_search_when_google_search_is_on() -> None:
    from tempfile import TemporaryDirectory

    from nucleo.gemini_live import interaction_body
    from nucleo.prompt import instructions

    assert "búsqueda de Google" not in instructions(False)
    assert "búsqueda de Google" in instructions(True)
    with TemporaryDirectory() as raw:
        on = load_config(
            _gemini_toml(Path(raw) / "on", provider="gemini", include_openai=False, openai_key_exists=False)
        )
        off = load_config(
            _gemini_toml(
                Path(raw) / "off",
                provider="gemini",
                include_openai=False,
                openai_key_exists=False,
                google_search=False,
            )
        )
    assert "búsqueda de Google" in interaction_body(on)["system_instruction"]
    assert "búsqueda de Google" not in interaction_body(off)["system_instruction"]


async def test_a_429_in_the_sdp_step_keeps_the_charge_and_returns_provider_quota(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    fake.webrtc_status = 429
    fake.error_body = {"error": {"code": 429, "message": "SECRETO cupo en webrtc"}}
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 429
        assert json.loads(body) == {"error": "provider_quota"}
        spent = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert spent["day_spent_usd"] == "0.103500"
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert "SECRETO" not in body
    finally:
        await server.stop()
        await fake.stop()


async def test_a_hostile_error_code_never_reaches_the_log(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    import logging

    caplog.set_level(logging.INFO)
    fake = await FakeGemini().start()
    fake.create_status = 429
    fake.error_body = {"error": {"code": "linea1\nlinea2", "message": "SECRETO"}}
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 429
        assert "error.code=sin_codigo" in caplog.text
        assert "linea1" not in caplog.text
        assert "SECRETO" not in caplog.text
    finally:
        await server.stop()
        await fake.stop()


def test_readme_says_gemini_cannot_close_the_remote_session() -> None:
    readme = Path(__file__).resolve().parents[1].joinpath("README.md").read_text(encoding="utf-8")
    assert "gemini" in readme
    assert "no puede" in readme
    assert "max_seconds" in readme
    lowered = readme.lower()
    assert "gasto" in lowered or "límite" in readme or "limite" in lowered


def test_gemini_key_is_redacted(caplog: pytest.LogCaptureFixture) -> None:
    import logging

    from nucleo.redact import install as install_redactor

    caplog.set_level(logging.DEBUG)
    install_redactor([GEMINI_KEY])
    logging.getLogger("nucleo.gemini").error("clave %s", GEMINI_KEY)
    assert GEMINI_KEY not in caplog.text
    assert "[redacted]" in caplog.text


async def test_echoed_gemini_key_is_not_returned(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    import logging

    caplog.set_level(logging.DEBUG)
    fake = await FakeGemini().start()
    fake.answer = f"v=0\r\n{GEMINI_KEY}\r\n"
    server, token = await _gemini_server(tmp_path, fake)
    try:
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        assert GEMINI_KEY not in body
        assert GEMINI_KEY not in caplog.text
    finally:
        await server.stop()
        await fake.stop()


def test_transcription_language_is_sent_to_gemini(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    body = interaction_body(cfg)
    assert body["generation_config"]["transcription_config"] == {"language_codes": ["es-MX"]}


def test_goodbye_phrases_are_in_the_gemini_prompt_and_not_in_the_openai_one(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body
    from nucleo.prompt import instructions

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    gemini_prompt = interaction_body(cfg)["system_instruction"]
    openai_prompt = instructions(True)
    for phrase in ("chao", "chao Tsukumo", "nada más", "eso es todo", "nos vemos", "ya, gracias, eso es todo"):
        assert phrase in gemini_prompt
        assert phrase not in openai_prompt
    assert "«ya, gracias»" not in gemini_prompt
    assert "despedida" in gemini_prompt
    assert "terminar_conversacion" in gemini_prompt
    assert "herramienta" in gemini_prompt
    assert "Chile" in gemini_prompt
    assert "Chile" not in openai_prompt


def test_gracias_alone_keeps_listening_and_ambiguous_names_are_asked(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    prompt = interaction_body(cfg)["system_instruction"]
    assert "«gracias» a secas no es una despedida" in prompt
    assert "sigue escuchando" in prompt
    assert "no calza" in prompt
    assert "pregunta cuál es" in prompt
    assert "nunca elige otro parecido" in prompt
    assert "prende algo para probar" in prompt
    assert "corrige una orden equivocada" in prompt
    assert "ofrece deshacer" in prompt


def test_place_is_absent_by_default(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    assert cfg.voz.place == ""
    assert "La casa está en" not in interaction_body(cfg)["system_instruction"]


def test_place_is_used_for_weather_and_local_time(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(
        _gemini_toml(
            tmp_path,
            provider="gemini",
            include_openai=False,
            openai_key_exists=False,
            place="Ciudad, País",
        )
    )
    assert cfg.voz.place == "Ciudad, País"
    prompt = interaction_body(cfg)["system_instruction"]
    assert "Ciudad, País" in prompt
    assert "clima" in prompt
    assert "hora local" in prompt


def test_place_longer_than_80_characters_is_rejected(tmp_path: Path) -> None:
    with pytest.raises(ConfigError):
        load_config(
            _gemini_toml(
                tmp_path,
                provider="gemini",
                include_openai=False,
                openai_key_exists=False,
                place="x" * 81,
            )
        )


def test_place_with_a_newline_is_rejected(tmp_path: Path) -> None:
    with pytest.raises(ConfigError):
        load_config(
            _gemini_toml(
                tmp_path,
                provider="gemini",
                include_openai=False,
                openai_key_exists=False,
                place="Ciudad\nPaís",
            )
        )


def test_place_of_the_wrong_type_is_rejected(tmp_path: Path) -> None:
    with pytest.raises(ConfigError):
        load_config(
            _gemini_toml(
                tmp_path,
                provider="gemini",
                include_openai=False,
                openai_key_exists=False,
                place=5,
            )
        )


def test_prompt_silences_audio_that_is_not_addressed_to_jarvis(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    prompt = interaction_body(cfg)["system_instruction"]
    assert "Lo primero que oyes en cada sesión" in prompt
    assert "el saludo con la palabra de activación aparece al comienzo" in prompt
    assert "o en medio de lo oído" in prompt
    assert "ya po, oye Jarvis, prende la luz" in prompt
    assert "activación falsa" in prompt
    assert "no_es_para_mi" in prompt
    assert "no digas nada, ni una palabra" in prompt
    assert "que te mencionen" in prompt
    assert "no es llamarte" in prompt
    assert "sin que repitan la palabra de activación" in prompt
    assert "tanto «Oye Jarvis» como «Oye Tsukumo» valen como llamarte" in prompt


def test_not_addressed_tool_is_declared_and_the_prompt_calls_it_instead_of_answering(tmp_path: Path) -> None:
    from nucleo.gemini_live import interaction_body

    cfg = load_config(_gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False))
    body = interaction_body(cfg)
    tools = {tool.get("name"): tool for tool in body["tools"] if tool.get("type") == "function"}
    assert "no_es_para_mi" in tools
    assert tools["no_es_para_mi"]["parameters"] == {"type": "object", "properties": {}}
    prompt = body["system_instruction"]
    assert "no_es_para_mi" in prompt
    assert "no digas nada" in prompt
