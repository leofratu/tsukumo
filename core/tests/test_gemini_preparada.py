"""Una interacción de Gemini creada de antemano por cada conversación."""

from __future__ import annotations

import asyncio
import json
import logging
import socket
import time
from pathlib import Path

import pytest
from test_core import OFFER_AUDIO, request
from test_gemini import FakeGemini, _gemini_toml, wait_until

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.gemini_live import PREPARED_TTL_S, InteractionPreparer
from nucleo.server import CoreServer


class FakeClock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now += seconds


async def _start(
    tmp: Path,
    fake: FakeGemini,
    *,
    clock=None,
    retry_start: float = 0.05,
    retry_max: float = 0.2,
    day_limit: str | None = None,
) -> tuple[CoreServer, str]:
    path = _gemini_toml(tmp, provider="gemini", include_openai=False, openai_key_exists=False)
    text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
    if day_limit is not None:
        text = text.replace('day_limit_usd = "2"', f'day_limit_usd = "{day_limit}"')
    path.write_text(text, encoding="utf-8")
    server = CoreServer(
        load_config(path),
        clock=clock if clock is not None else time.monotonic,
        prepare_retry_start=retry_start,
        prepare_retry_max=retry_max,
    )
    await server.start()
    token = enroll(server.config.data_dir, "tablet")
    return server, token


def _open(server: CoreServer, token: str):
    return request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )


def _webrtc_paths(fake: FakeGemini) -> list[str]:
    return [item["path"] for item in fake.requests if item["path"].endswith(":webrtc")]


def _budget(server: CoreServer) -> dict:
    return json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))


async def test_opening_uses_the_prepared_interaction_with_a_single_post(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada", "v1_siguiente"]
    server, token = await _start(tmp_path / "preparada", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        prepared = server._preparer.prepared_id
        assert prepared == "v1_preparada"
        fake.create_gate = asyncio.Event()
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"] == prepared
        assert [item["path"] for item in fake.requests] == [
            "/v1beta/interactions",
            f"/v1beta/interactions/{prepared}:webrtc",
        ]
        assert fake.create_count == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_two_simultaneous_requests_do_not_share_the_prepared_id(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_a", "v1_b", "v1_c"]
    server, token = await _start(tmp_path / "simultaneas", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        second = enroll(server.config.data_dir, "tablet2")
        (status_a, body_a, _), (status_b, body_b, _) = await asyncio.gather(
            _open(server, token),
            _open(server, second),
        )
        assert status_a == 201
        assert status_b == 201
        id_a = json.loads(body_a)["session_id"]
        id_b = json.loads(body_b)["session_id"]
        assert id_a != id_b
        assert set(_webrtc_paths(fake)) == {
            f"/v1beta/interactions/{id_a}:webrtc",
            f"/v1beta/interactions/{id_b}:webrtc",
        }
    finally:
        await server.stop()
        await fake.stop()


async def test_an_expired_interaction_is_discarded_and_replaced(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_vieja", "v1_nueva"]
    clock = FakeClock()
    server, token = await _start(tmp_path / "vencida", fake, clock=clock)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        assert server._preparer.prepared_id == "v1_vieja"
        clock.advance(PREPARED_TTL_S + 1)
        await wait_until(lambda: server._preparer.prepared_id == "v1_nueva")
        fake.create_gate = asyncio.Event()
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"] == "v1_nueva"
        assert fake.create_count == 2
    finally:
        await server.stop()
        await fake.stop()


async def test_a_failed_prepare_retries_and_recovers(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.create_status = 500
    fake.ids = ["v1_recuperada"]
    server, token = await _start(tmp_path / "recupera", fake)
    try:
        await wait_until(lambda: len(fake.requests) >= 2, timeout=5)
        fake.create_status = 200
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        prepared = server._preparer.prepared_id
        fake.create_gate = asyncio.Event()
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"] == prepared
        assert _webrtc_paths(fake) == [f"/v1beta/interactions/{prepared}:webrtc"]
    finally:
        await server.stop()
        await fake.stop()


async def test_webrtc_failure_on_the_prepared_retries_once_with_a_fresh_interaction(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada", "v1_recien", "v1_otra"]
    server, token = await _start(tmp_path / "webrtc", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.webrtc_failures = 1
        status, body, _headers = await _open(server, token)
        assert status == 201
        session_id = json.loads(body)["session_id"]
        assert session_id != "v1_preparada"
        assert fake.create_count >= 2
        assert _webrtc_paths(fake) == [
            "/v1beta/interactions/v1_preparada:webrtc",
            f"/v1beta/interactions/{session_id}:webrtc",
        ]
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert [item["status"] for item in spent["sessions"]] == ["open"]
    finally:
        await server.stop()
        await fake.stop()


async def test_webrtc_429_on_the_prepared_does_not_retry(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp_path / "cuota", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.create_gate = asyncio.Event()
        fake.webrtc_status = 429
        status, body, _headers = await _open(server, token)
        assert status == 429
        assert json.loads(body)["error"] == "provider_quota"
        assert fake.create_count == 1
        assert _webrtc_paths(fake) == ["/v1beta/interactions/v1_preparada:webrtc"]
    finally:
        await server.stop()
        await fake.stop()


async def test_webrtc_timeout_on_the_prepared_does_not_retry_and_keeps_the_charge(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada", "v1_otra"]
    server, token = await _start(tmp_path / "sin_red", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.create_gate = asyncio.Event()
        fake.webrtc_drop = 1
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert fake.create_count == 1
        assert _webrtc_paths(fake) == ["/v1beta/interactions/v1_preparada:webrtc"]
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert [item["status"] for item in spent["sessions"]] == ["webrtc_failed"]
    finally:
        await server.stop()
        await fake.stop()


async def test_webrtc_200_with_invalid_body_on_the_prepared_does_not_retry_and_keeps_the_charge(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada", "v1_otra"]
    fake.answer = ""
    server, token = await _start(tmp_path / "cuerpo_invalido", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.create_gate = asyncio.Event()
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert fake.create_count == 1
        assert _webrtc_paths(fake) == ["/v1beta/interactions/v1_preparada:webrtc"]
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert [item["status"] for item in spent["sessions"]] == ["webrtc_failed"]
    finally:
        await server.stop()
        await fake.stop()


async def test_webrtc_502_on_the_prepared_retries_once(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada", "v1_recien", "v1_otra"]
    server, token = await _start(tmp_path / "reintento", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        status, body, _headers = await _open(server, token)
        assert status == 201
        session_id = json.loads(body)["session_id"]
        assert session_id != "v1_preparada"
        assert _webrtc_paths(fake) == [
            "/v1beta/interactions/v1_preparada:webrtc",
            f"/v1beta/interactions/{session_id}:webrtc",
        ]
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert [item["status"] for item in spent["sessions"]] == ["open"]
    finally:
        await server.stop()
        await fake.stop()


async def test_an_exhausted_budget_does_not_consume_the_prepared(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp_path / "presupuesto", fake, day_limit="0.01")
    try:
        await wait_until(lambda: server._preparer is not None)
        await asyncio.sleep(0.2)
        status, body, _headers = await _open(server, token)
        assert status == 402
        assert json.loads(body)["error"] == "budget"
        assert server._preparer.prepared_id is None
        assert fake.create_count == 0
        assert _webrtc_paths(fake) == []
    finally:
        await server.stop()
        await fake.stop()


async def test_402_with_a_prepared_ready_does_not_consume_it(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp_path / "presupuesto_listo", fake, day_limit="0.1035")
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        data = server._budget._load()
        data["day_spent_usd"] = "0.103500"
        server._budget._write(data)
        status, body, _headers = await _open(server, token)
        assert status == 402
        assert json.loads(body)["error"] == "budget"
        assert server._preparer.prepared_id is not None
        assert fake.create_count == 1
        assert _webrtc_paths(fake) == []
    finally:
        await server.stop()
        await fake.stop()


async def test_the_openai_provider_prepares_nothing(tmp_path: Path) -> None:
    path = _gemini_toml(
        tmp_path / "openai",
        provider="openai",
        include_openai=True,
        openai_key_exists=True,
    )
    server = CoreServer(load_config(path))
    await server.start()
    try:
        assert server._preparer is None
    finally:
        await server.stop()


async def test_stopping_during_an_in_flight_creation_cancels_cleanly(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.create_gate = asyncio.Event()
    server, _token = await _start(tmp_path / "apagado", fake)
    try:
        await asyncio.wait_for(fake.create_started.wait(), timeout=5)
        await asyncio.wait_for(server.stop(), timeout=5)
        assert server._preparer is None
    finally:
        fake.create_gate.set()
        await fake.stop()


class _PreparedResult:
    def __init__(self, session_id: str) -> None:
        self.status = 200
        self.error_code = None
        self.data = {"id": session_id}


class _PrepareClient:
    def __init__(self) -> None:
        self.creates = 0

    async def create(self) -> _PreparedResult:
        self.creates += 1
        return _PreparedResult(f"v1_{self.creates}")


class _BudgetGate:
    def __init__(self, allow_after: int = 0) -> None:
        self.allow_after = allow_after
        self.calls = 0

    async def __call__(self) -> bool:
        self.calls += 1
        return self.calls > self.allow_after


async def test_the_preparer_does_not_ask_google_while_the_budget_does_not_allow() -> None:
    client = _PrepareClient()
    gate = _BudgetGate(allow_after=3)
    preparer = InteractionPreparer(
        lambda: client,
        can_prepare=gate,
        retry_start=0.02,
        retry_max=0.05,
    )
    preparer.start()
    try:
        await wait_until(lambda: gate.calls >= 3)
        assert client.creates == 0
        assert preparer.prepared_id is None
        await wait_until(lambda: preparer.prepared_id is not None)
        assert client.creates == 1
    finally:
        await preparer.stop()


async def test_the_preparer_checks_the_same_cost_the_opening_reserves(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, _token = await _start(tmp_path / "costo_exacto", fake, day_limit="0.1035")
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        assert fake.create_count == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_the_preparer_waits_when_one_session_no_longer_fits(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, _token = await _start(tmp_path / "no_alcanza", fake, day_limit="0.1034")
    try:
        await wait_until(lambda: server._preparer is not None)
        await asyncio.sleep(0.3)
        assert fake.create_count == 0
        assert server._preparer.prepared_id is None
        assert not (server.config.data_dir / "budget.json").exists()
    finally:
        await server.stop()
        await fake.stop()


async def test_a_port_failure_leaves_no_task_asking_google(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    try:
        path = _gemini_toml(
            tmp_path / "puerto",
            provider="gemini",
            include_openai=False,
            openai_key_exists=False,
        )
        text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.bind(("127.0.0.1", 0))
            sock.listen(1)
            port = sock.getsockname()[1]
            path.write_text(text.replace("port = 0", f"port = {port}", 1), encoding="utf-8")
            server = CoreServer(load_config(path))
            with pytest.raises(OSError):
                await server.start()
        await asyncio.sleep(0.2)
        assert fake.requests == []
        assert server._preparer is None
        assert server._outbound is None
        assert server._runner is None
        await server.stop()
    finally:
        await fake.stop()


async def test_an_unexpected_exception_is_logged_and_the_loop_continues(caplog) -> None:
    caplog.set_level(logging.INFO, logger="nucleo.gemini")
    client = _PrepareClient()
    preparer = InteractionPreparer(
        lambda: client,
        retry_start=0.02,
        retry_max=0.05,
    )
    original = preparer._prepare
    calls = {"n": 0}

    async def flaky() -> bool:
        calls["n"] += 1
        if calls["n"] == 1:
            raise RuntimeError("detalle-que-no-debe-verse")
        return await original()

    preparer._prepare = flaky  # type: ignore[method-assign]
    preparer.start()
    try:
        await wait_until(lambda: preparer.prepared_id is not None)
        assert calls["n"] >= 2
        assert client.creates == 1
        assert "RuntimeError" in caplog.text
        assert "detalle-que-no-debe-verse" not in caplog.text
    finally:
        await preparer.stop()


async def test_a_cancelled_prepare_stops_the_loop_and_stop_does_not_raise() -> None:
    preparer = InteractionPreparer(
        lambda: _PrepareClient(),
        retry_start=0.02,
        retry_max=0.05,
    )

    async def cancel() -> bool:
        raise asyncio.CancelledError

    preparer._prepare = cancel  # type: ignore[method-assign]
    preparer.start()
    await wait_until(lambda: preparer._task is not None and preparer._task.done())
    assert preparer._task.cancelled()
    await preparer.stop()
