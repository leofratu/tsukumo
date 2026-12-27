"""Apertura de la sesión de Gemini con plazo total, reintentos y cupo."""

from __future__ import annotations

import asyncio
from decimal import Decimal
import json
import logging
import time
from pathlib import Path
from urllib.parse import urlsplit

import pytest

from test_core import OFFER_AUDIO, request, ssl_context
from test_gemini import FakeGemini, _gemini_toml, wait_until

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.gemini_live import OPEN_MAX_ATTEMPTS, _PostResult
from nucleo.voz.contrato import OPEN_DEADLINE_S
from nucleo.server import CoreServer
from nucleo.voz.gemini import _Opening, _open_fresh


async def _start(tmp: Path, fake: FakeGemini, **overrides) -> tuple[CoreServer, str]:
    path = _gemini_toml(tmp, provider="gemini", include_openai=False, openai_key_exists=False)
    text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
    path.write_text(text, encoding="utf-8")
    server = CoreServer(load_config(path), **overrides)
    await server.start()
    token = enroll(server.config.data_dir, "tablet")
    return server, token


async def _drop_preparer(server: CoreServer) -> None:
    if server._preparer is not None:
        await server._preparer.stop()
        server._preparer = None


def _open(server: CoreServer, token: str):
    return request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        timeout_s=8,
    )


def _webrtc_paths(fake: FakeGemini) -> list[str]:
    return [item["path"] for item in fake.requests if item["path"].endswith(":webrtc")]


def _creates(fake: FakeGemini) -> list[dict]:
    return [item for item in fake.requests if item["path"] == "/v1beta/interactions"]


def _budget(server: CoreServer) -> dict:
    return json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))


async def _without_preparer_start(tmp: Path, fake: FakeGemini, **overrides):
    gate = asyncio.Event()
    fake.create_gate = gate
    server, token = await _start(tmp, fake, **overrides)
    await asyncio.sleep(0.05)
    await _drop_preparer(server)
    fake.create_gate = None
    gate.set()
    await asyncio.sleep(0.05)
    fake.requests.clear()
    fake.create_started.clear()
    return server, token


async def test_prepared_502_then_two_fresh_502_then_ok_returns_201(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.INFO, logger="nucleo")
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    fake.webrtc_failures = 3
    fake.webrtc_failure_status = 502
    server, token = await _start(
        tmp_path / "reintentos",
        fake,
        open_retry_delays=(0.01, 0.02),
        open_attempt_min_s=0.0,
    )
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"] != "v1_preparada"
        assert len(_webrtc_paths(fake)) == 4
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert [item["status"] for item in spent["sessions"]] == ["open"]
        assert "intento=" in caplog.text
        assert "etapa=" in caplog.text
        assert "ms=" in caplog.text
    finally:
        await server.stop()
        await fake.stop()


async def test_all_502_returns_502_within_the_deadline_and_frees_the_slot(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    fake.webrtc_failures = 100
    fake.webrtc_failure_status = 502
    server, token = await _start(
        tmp_path / "todos502",
        fake,
        open_deadline_s=2.0,
        open_retry_delays=(0.01,),
        open_attempt_min_s=0.0,
    )
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        started = time.monotonic()
        status, body, _headers = await _open(server, token)
        elapsed = time.monotonic() - started
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert elapsed < 2.5
        assert len(_webrtc_paths(fake)) == 4
        fake.webrtc_failures = 0
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_create_200_with_unusable_body_is_retried(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "creacion_inutil", fake)
    try:
        fake.create_invalid_bodies = 1
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"].startswith("v1_")
        assert len(_creates(fake)) == 2
        assert _creates(fake)[0]["body"]["model"] == "gemini-live-1"
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_create_201_with_unusable_body_is_retried(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "creacion_201_inutil", fake)
    try:
        fake.create_status = 201
        fake.truncate_create = 1
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"].startswith("v1_")
        assert len(_creates(fake)) == 2
        assert _creates(fake)[0]["body"]["model"] == "gemini-live-1"
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_the_registration_keeps_the_prepared_webrtc_id_when_the_creation_runs_out_of_time(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _prepared_server(
        tmp_path,
        fake,
        "preparada_sin_tiempo",
        open_deadline_s=0.5,
        open_attempt_min_s=0.4,
        open_retry_delays=(0.0,),
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        fake.create_delay = 0.3
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert len(_webrtc_paths(fake)) == 1
        assert len(_creates(fake)) == 1
        spent = _budget(server)
        assert len(spent["sessions"]) == 1
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert spent["sessions"][0]["session_id"] == "v1_preparada"
    finally:
        await server.stop()
        await fake.stop()


async def test_429_on_webrtc_is_not_retried(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.webrtc_status = 429
    server, token = await _without_preparer_start(tmp_path / "cuota", fake)
    try:
        status, body, _headers = await _open(server, token)
        assert status == 429
        assert json.loads(body)["error"] == "provider_quota"
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_a_webrtc_status_0_is_not_retried(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.webrtc_drop = 1
    server, token = await _without_preparer_start(tmp_path / "sin_red", fake)
    try:
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_slow_google_is_cut_by_the_total_deadline(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.create_delay = 3.0
    server, token = await _without_preparer_start(
        tmp_path / "lento",
        fake,
        open_deadline_s=0.2,
        open_attempt_min_s=0.0,
    )
    try:
        started = time.monotonic()
        status, body, _headers = await _open(server, token)
        elapsed = time.monotonic() - started
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert elapsed < 1.0
        assert len(_creates(fake)) == 1
        assert _budget(server)["day_spent_usd"] == "0.000000"
    finally:
        await server.stop()
        await fake.stop()


class _GoneTransport:
    def is_closing(self) -> bool:
        return True


class _GoneRequest:
    def __init__(self, token: str) -> None:
        self.headers = {"Authorization": f"Bearer {token}"}
        self.transport = _GoneTransport()

    async def json(self) -> dict:
        return {"mode": "station", "offer_sdp": OFFER_AUDIO}


async def test_a_client_that_left_before_opening_frees_the_slot_without_charge(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp_path / "desconectado", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        requests_before = len(fake.requests)
        response = await server._session(_GoneRequest(token))
        assert response.status == 502
        assert server._slots == []
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.000000"
        assert spent["sessions"] == []
        assert len(fake.requests) == requests_before
        fake.ids = ["v1_siguiente"]
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_the_budget_is_reserved_once_for_several_attempts(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    fake.webrtc_failures = 2
    fake.webrtc_failure_status = 502
    server, token = await _start(
        tmp_path / "una_reserva",
        fake,
        open_retry_delays=(0.01,),
        open_attempt_min_s=0.0,
    )
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        calls = 0
        original = server._budget.reserve

        async def counted(cost):
            nonlocal calls
            calls += 1
            return await original(cost)

        server._budget.reserve = counted
        status, _body, _headers = await _open(server, token)
        assert status == 201
        assert calls == 1
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
    finally:
        await server.stop()
        await fake.stop()


async def test_a_create_body_split_in_two_chunks_is_accepted(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "creacion_partida", fake)
    try:
        fake.split_bodies = True
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["session_id"].startswith("v1_")
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_a_webrtc_body_split_in_two_chunks_is_accepted(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp_path / "webrtc_partido", fake)
    try:
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        fake.split_bodies = True
        status, body, _headers = await _open(server, token)
        assert status == 201
        assert json.loads(body)["answer_sdp"] == "v=0\r\ns=gemini-answer\r\n"
    finally:
        await server.stop()
        await fake.stop()


async def test_a_split_502_error_body_is_logged_with_code_and_status(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.INFO, logger="nucleo.gemini")
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "error_partido",
        fake,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.split_bodies = True
        fake.create_status = 502
        fake.error_body = {
            "error": {
                "code": "UPSTREAM",
                "status": "UNAVAILABLE",
                "message": "SECRETO que no debe verse",
            }
        }
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert "error.code=UPSTREAM" in caplog.text
        assert "error.status=UNAVAILABLE" in caplog.text
        assert "content_type=application/json" in caplog.text
        assert "server=fake-google" in caplog.text
        assert "bytes=" in caplog.text
        assert "ms=" in caplog.text
        assert "SECRETO" not in caplog.text
    finally:
        await server.stop()
        await fake.stop()


class _OpenTransport:
    def is_closing(self) -> bool:
        return False


class _OpenRequest:
    def __init__(self, token: str) -> None:
        self.headers = {"Authorization": f"Bearer {token}"}
        self.transport = _OpenTransport()

    async def json(self) -> dict:
        return {"mode": "station", "offer_sdp": OFFER_AUDIO}


async def _prepared_server(
    tmp: Path, fake: FakeGemini, name: str, **overrides
) -> tuple[CoreServer, str]:
    fake.ids = ["v1_preparada"]
    server, token = await _start(tmp / name, fake, **overrides)
    await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
    await server._preparer.stop()
    fake.requests.clear()
    fake.create_started.clear()
    return server, token


def _status_case(fake: FakeGemini, status: str, stage: str) -> None:
    if stage == "creacion":
        if status == "0":
            fake.create_delay = 1.0
        elif status == "4xx":
            fake.create_status = 400
        elif status == "429":
            fake.create_status = 429
        elif status in ("500", "502", "503", "504"):
            fake.create_status = int(status)
        elif status == "200_invalido":
            fake.create_invalid_bodies = OPEN_MAX_ATTEMPTS
        return
    if status == "0":
        fake.webrtc_drop = 1
    elif status == "4xx":
        fake.webrtc_status = 400
    elif status == "429":
        fake.webrtc_status = 429
    elif status in ("500", "502", "503"):
        fake.webrtc_failures = OPEN_MAX_ATTEMPTS
        fake.webrtc_failure_status = int(status)
    elif status == "504":
        fake.webrtc_status = 504
    elif status == "200_invalido":
        fake.answer = ""


_PREPARADA = {
    "0": (0, 1),
    "4xx": (1, 2),
    "429": (0, 1),
    "500": (3, 4),
    "502": (3, 4),
    "503": (3, 4),
    "504": (0, 1),
    "200_invalido": (0, 1),
}
_FRESCA = {
    "0": (1, 1),
    "4xx": (1, 1),
    "429": (1, 1),
    "500": (4, 4),
    "502": (4, 4),
    "503": (4, 4),
    "504": (1, 1),
    "200_invalido": (1, 1),
}
_CREACION = {
    "0": (1, 0),
    "4xx": (1, 0),
    "429": (1, 0),
    "500": (4, 0),
    "502": (4, 0),
    "503": (4, 0),
    "504": (4, 0),
    "200_invalido": (4, 0),
}


@pytest.mark.parametrize("status", list(_PREPARADA))
async def test_matrix_prepared_stage_counts_posts(tmp_path: Path, status: str) -> None:
    fake = await FakeGemini().start()
    server, token = await _prepared_server(
        tmp_path,
        fake,
        f"preparada_{status}",
        open_deadline_s=5.0,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        _status_case(fake, status, "webrtc")
        await _open(server, token)
        creates, webrtc = _PREPARADA[status]
        assert len(_creates(fake)) == creates
        assert len(_webrtc_paths(fake)) == webrtc
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize("status", list(_FRESCA))
async def test_matrix_fresh_stage_counts_posts(tmp_path: Path, status: str) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / f"fresca_{status}",
        fake,
        open_deadline_s=5.0,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        _status_case(fake, status, "webrtc")
        await _open(server, token)
        creates, webrtc = _FRESCA[status]
        assert len(_creates(fake)) == creates
        assert len(_webrtc_paths(fake)) == webrtc
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize("status", list(_CREACION))
async def test_matrix_create_stage_counts_posts(tmp_path: Path, status: str) -> None:
    fake = await FakeGemini().start()
    deadline = 0.4 if status == "0" else 5.0
    server, token = await _without_preparer_start(
        tmp_path / f"creacion_{status}",
        fake,
        open_deadline_s=deadline,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        _status_case(fake, status, "creacion")
        await _open(server, token)
        creates, webrtc = _CREACION[status]
        assert len(_creates(fake)) == creates
        assert len(_webrtc_paths(fake)) == webrtc
    finally:
        await server.stop()
        await fake.stop()


def test_default_deadline_leaves_margin_below_the_app_cut() -> None:
    assert OPEN_DEADLINE_S < 30
    assert 30 - OPEN_DEADLINE_S >= 3


async def test_no_webrtc_when_not_enough_time_is_left_after_creating(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "minimo_tras_crear",
        fake,
        open_deadline_s=0.5,
        open_attempt_min_s=0.4,
        open_retry_delays=(0.0,),
    )
    try:
        fake.create_delay = 0.3
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert len(_creates(fake)) == 1
        assert _webrtc_paths(fake) == []
        assert _budget(server)["day_spent_usd"] == "0.000000"
    finally:
        await server.stop()
        await fake.stop()


async def test_the_pause_between_attempts_is_waited(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "pausa",
        fake,
        open_retry_delays=(0.25,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        status, _body, _headers = await _open(server, token)
        assert status == 201
        stamps = [item["at"] for item in fake.requests if item["path"].endswith(":webrtc")]
        assert len(stamps) == 2
        assert stamps[1] - stamps[0] >= 0.24
    finally:
        await server.stop()
        await fake.stop()


async def test_a_truncated_502_on_webrtc_is_retried_with_its_status(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "502_cortado",
        fake,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        fake.truncate_webrtc = 1
        status, _body, _headers = await _open(server, token)
        assert status == 201
        assert len(_creates(fake)) == 2
        assert len(_webrtc_paths(fake)) == 2
    finally:
        await server.stop()
        await fake.stop()


async def test_a_truncated_200_on_webrtc_is_not_retried(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "200_cortado",
        fake,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.truncate_webrtc = 1
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_a_truncated_502_on_creation_keeps_its_status_and_is_retried(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "creacion_502_cortada",
        fake,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.create_status = 502
        fake.truncate_create = 1
        status, _body, _headers = await _open(server, token)
        assert status == 502
        assert len(_creates(fake)) == OPEN_MAX_ATTEMPTS
        assert _webrtc_paths(fake) == []
    finally:
        await server.stop()
        await fake.stop()


async def test_a_200_webrtc_without_answer_sdp_is_logged_and_not_retried(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.INFO, logger="nucleo.gemini")
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "sin_answer",
        fake,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.answer = ""
        status, _body, _headers = await _open(server, token)
        assert status == 502
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
        assert "rechazo la SDP" in caplog.text
        assert "HTTP 200" in caplog.text
    finally:
        await server.stop()
        await fake.stop()


async def test_a_successful_webrtc_is_logged_with_its_real_status(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.INFO, logger="nucleo")
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "status_real", fake)
    try:
        status, _body, _headers = await _open(server, token)
        assert status == 201
        assert "etapa=webrtc status=200" in caplog.text
    finally:
        await server.stop()
        await fake.stop()


async def test_cancelling_the_opening_releases_the_reservation(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "cancelada", fake)
    try:
        fake.create_delay = 0.5
        task = asyncio.create_task(server._session(_OpenRequest(token)))
        await wait_until(lambda: len(_creates(fake)) == 1)
        await asyncio.sleep(0.05)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        await wait_until(
            lambda: _budget(server)["day_spent_usd"] == "0.000000"
        )
        assert _webrtc_paths(fake) == []
        assert server._slots == []
        fake.create_delay = 0.0
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def _raw_open(server: CoreServer, token: str) -> tuple[asyncio.StreamReader, asyncio.StreamWriter]:
    parts = urlsplit(server.url)
    host = parts.hostname or "127.0.0.1"
    port = parts.port
    reader, writer = await asyncio.open_connection(
        host, port, ssl=ssl_context(), server_hostname=host
    )
    body = json.dumps({"mode": "station", "offer_sdp": OFFER_AUDIO}).encode()
    head = (
        "POST /v1/live/session HTTP/1.1\r\n"
        f"Host: {host}:{port}\r\n"
        f"Authorization: Bearer {token}\r\n"
        "Content-Type: application/json\r\n"
        f"Content-Length: {len(body)}\r\n"
        "Connection: close\r\n\r\n"
    ).encode()
    writer.write(head + body)
    await writer.drain()
    return reader, writer


async def _close_quietly(writer: asyncio.StreamWriter) -> None:
    writer.close()
    try:
        await asyncio.wait_for(writer.wait_closed(), timeout=2.0)
    except (TimeoutError, ConnectionError, OSError):
        pass


async def test_a_real_disconnect_during_creation_frees_before_google_answers(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "corte_creacion", fake)
    try:
        fake.create_response_gate = asyncio.Event()
        _reader, writer = await _raw_open(server, token)
        await wait_until(lambda: len(_creates(fake)) == 1)
        await _close_quietly(writer)
        started = time.monotonic()
        await wait_until(lambda: _budget(server)["day_spent_usd"] == "0.000000")
        await wait_until(lambda: server._slots == [])
        assert time.monotonic() - started < 1.0
        assert not fake.create_response_gate.is_set()
        assert len(_creates(fake)) == 1
        assert _webrtc_paths(fake) == []
        fake.create_response_gate.set()
        fake.create_response_gate = None
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_a_real_disconnect_during_the_pause_before_it_ends_frees_the_slot(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "corte_pausa",
        fake,
        open_retry_delays=(2.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.create_status = 502
        _reader, writer = await _raw_open(server, token)
        await wait_until(lambda: len(_creates(fake)) == 1)
        await asyncio.sleep(0.1)
        await _close_quietly(writer)
        started = time.monotonic()
        await wait_until(lambda: _budget(server)["day_spent_usd"] == "0.000000")
        await wait_until(lambda: server._slots == [])
        assert time.monotonic() - started < 1.5
        assert len(_creates(fake)) == 1
        assert _webrtc_paths(fake) == []
        fake.create_status = 200
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_a_real_disconnect_with_webrtc_in_flight_keeps_and_records_the_reserva(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "corte_webrtc_vuelo",
        fake,
        open_retry_delays=(1.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_gate = asyncio.Event()
        _reader, writer = await _raw_open(server, token)
        await wait_until(lambda: len(_webrtc_paths(fake)) == 1)
        await _close_quietly(writer)
        started = time.monotonic()
        await wait_until(lambda: server._slots == [])
        await wait_until(lambda: len(_budget(server)["sessions"]) == 1)
        assert time.monotonic() - started < 1.0
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert spent["sessions"][0]["session_id"]
        fake.webrtc_gate.set()
        fake.webrtc_gate = None
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_a_real_disconnect_during_the_creation_after_a_failed_webrtc(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "corte_creacion_tras_webrtc",
        fake,
        open_retry_delays=(0.5,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        _reader, writer = await _raw_open(server, token)
        await wait_until(lambda: len(_webrtc_paths(fake)) == 1)
        fake.create_response_gate = asyncio.Event()
        fake.create_started.clear()
        await wait_until(lambda: fake.create_started.is_set())
        await _close_quietly(writer)
        started = time.monotonic()
        await wait_until(lambda: server._slots == [])
        await wait_until(lambda: len(_budget(server)["sessions"]) == 1)
        assert time.monotonic() - started < 1.0
        assert len(_creates(fake)) == 2
        assert len(_webrtc_paths(fake)) == 1
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        fake.create_response_gate.set()
        fake.create_response_gate = None
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


def test_readme_says_up_to_four_attempts_within_the_deadline() -> None:
    text = (Path(__file__).resolve().parents[1] / "README.md").read_text(encoding="utf-8")
    assert "hasta 4 intentos en total dentro del plazo" in text
    assert "se intenta una\nvez" not in text


async def test_cancelling_with_a_fresh_webrtc_in_flight_keeps_the_reservation(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "corte_webrtc_fresco", fake)
    try:
        fake.webrtc_gate = asyncio.Event()
        task = asyncio.create_task(server._session(_OpenRequest(token)))
        await wait_until(lambda: len(_webrtc_paths(fake)) == 1)
        await asyncio.sleep(0.05)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        await wait_until(lambda: server._slots == [])
        assert _budget(server)["day_spent_usd"] == "0.103500"
        assert len(_creates(fake)) == 1
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_cancelling_with_a_prepared_webrtc_in_flight_keeps_the_reservation(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _prepared_server(tmp_path, fake, "corte_webrtc_preparado")
    try:
        fake.webrtc_gate = asyncio.Event()
        task = asyncio.create_task(server._session(_OpenRequest(token)))
        await wait_until(lambda: len(_webrtc_paths(fake)) == 1)
        await asyncio.sleep(0.05)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        await wait_until(lambda: server._slots == [])
        assert _budget(server)["day_spent_usd"] == "0.103500"
        assert _creates(fake) == []
        assert len(_webrtc_paths(fake)) == 1
    finally:
        await server.stop()
        await fake.stop()


async def test_cancelling_during_the_release_does_not_release_twice(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "doble_devolucion", fake)
    try:
        cost = Decimal("0.103500")
        assert await server._budget.reserve(cost) is not None
        real_release = server._budget.release
        entered = asyncio.Event()
        let_go = asyncio.Event()
        first = True

        async def slow(cost_: Decimal, day_key_: str) -> None:
            nonlocal first
            if first:
                first = False
                entered.set()
                await let_go.wait()
            await real_release(cost_, day_key_)

        server._budget.release = slow
        task = asyncio.create_task(server._session(_GoneRequest(token)))
        await asyncio.wait_for(entered.wait(), timeout=2.0)
        task.cancel()
        let_go.set()
        with pytest.raises(asyncio.CancelledError):
            await task
        await asyncio.sleep(0.1)
        assert _budget(server)["day_spent_usd"] == "0.103500"
    finally:
        await server.stop()
        await fake.stop()


class _StubbornCreate:
    def __init__(self, gate: asyncio.Event) -> None:
        self.entered = asyncio.Event()
        self.gate = gate

    async def create(self, timeout_s: float | None = None):
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            self.entered.set()
            await self.gate.wait()
            raise


async def test_own_cancellation_while_cancelling_the_creation_propagates(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "cancelar_creacion", fake)
    try:
        gate = asyncio.Event()
        client = _StubbornCreate(gate)
        task = asyncio.create_task(
            server._await_or_gone(
                lambda: client.create(timeout_s=1.0), _GoneRequest(token)
            )
        )
        await asyncio.wait_for(client.entered.wait(), timeout=2.0)
        task.cancel()
        gate.set()
        with pytest.raises(asyncio.CancelledError):
            await task
    finally:
        await server.stop()
        await fake.stop()


_OUTCOME_CREACION = {
    "429": (429, "provider_quota"),
    "502": (502, "upstream"),
    "400": (502, "upstream"),
    "0": (502, "upstream"),
}


@pytest.mark.parametrize("outcome", list(_OUTCOME_CREACION))
async def test_prepared_webrtc_502_then_a_failed_creation_still_answers(
    tmp_path: Path, outcome: str
) -> None:
    fake = await FakeGemini().start()
    server, token = await _prepared_server(
        tmp_path,
        fake,
        f"preparada_falla_{outcome}",
        open_deadline_s=5.0,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        if outcome == "502":
            fake.create_statuses = [502] * OPEN_MAX_ATTEMPTS
        else:
            fake.create_statuses = [int(outcome)]
        status, body, _headers = await _open(server, token)
        expected_status, expected_error = _OUTCOME_CREACION[outcome]
        assert status == expected_status
        assert json.loads(body)["error"] == expected_error
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert len(spent["sessions"]) == 1
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert spent["sessions"][0]["session_id"] == "v1_preparada"
        await wait_until(lambda: server._slots == [])
        fake.webrtc_failures = 0
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize("outcome", list(_OUTCOME_CREACION))
async def test_fresh_webrtc_502_then_a_failed_creation_still_answers(
    tmp_path: Path, outcome: str
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / f"fresca_falla_{outcome}",
        fake,
        open_deadline_s=5.0,
        open_retry_delays=(0.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_failures = 1
        fake.webrtc_failure_status = 502
        if outcome == "502":
            fake.create_statuses = [200] + [502] * OPEN_MAX_ATTEMPTS
        else:
            fake.create_statuses = [200, int(outcome)]
        status, body, _headers = await _open(server, token)
        expected_status, expected_error = _OUTCOME_CREACION[outcome]
        assert status == expected_status
        assert json.loads(body)["error"] == expected_error
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert len(spent["sessions"]) == 1
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert spent["sessions"][0]["session_id"].startswith("v1_")
        await wait_until(lambda: server._slots == [])
        fake.webrtc_failures = 0
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()


class _ImmediateCreateClient:
    def __init__(self) -> None:
        self.answered = 0

    async def create(self, timeout_s: float | None = None) -> _PostResult:
        return _PostResult({"id": "v1_entre_creacion_y_webrtc"}, 200, None)

    async def answer(self, *args, **kwargs):
        self.answered += 1
        raise AssertionError("no debe mandar el webrtc si el cliente se fue")


async def test_the_client_is_checked_between_the_creation_and_the_webrtc(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "entre_crear_webrtc", fake)
    try:
        opening = _Opening()
        client = _ImmediateCreateClient()
        handshake, retry = await _open_fresh(
            server,
            client,
            OFFER_AUDIO,
            time.monotonic() + 5.0,
            1,
            _GoneRequest(token),
            opening,
        )
        assert client.answered == 0
        assert opening.gone is True
        assert opening.sent_webrtc is False
        assert retry is False
        assert handshake.answer_sdp is None
    finally:
        await server.stop()
        await fake.stop()


async def test_the_minimum_also_cuts_the_first_attempt(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(
        tmp_path / "minimo_primer_intento",
        fake,
        open_deadline_s=0.1,
        open_attempt_min_s=1.0,
        open_retry_delays=(0.0,),
    )
    try:
        status, body, _headers = await _open(server, token)
        assert status == 502
        assert json.loads(body)["error"] == "upstream"
        assert _creates(fake) == []
        assert _webrtc_paths(fake) == []
        assert _budget(server)["day_spent_usd"] == "0.000000"
    finally:
        await server.stop()
        await fake.stop()


class _HangingCreateClient:
    def __init__(self) -> None:
        self.started = asyncio.Event()
        self.cancelled = asyncio.Event()

    async def create(self, timeout_s: float | None = None):
        self.started.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            self.cancelled.set()
            raise


async def test_cancelling_the_opening_cancels_the_child_post(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "hija_cancelada", fake)
    try:
        client = _HangingCreateClient()
        task = asyncio.create_task(
            server._await_or_gone(
                lambda: client.create(timeout_s=1.0), _OpenRequest(token)
            )
        )
        await asyncio.wait_for(client.started.wait(), timeout=2.0)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        await asyncio.wait_for(client.cancelled.wait(), timeout=2.0)
    finally:
        await server.stop()
        await fake.stop()


async def test_a_creation_201_is_logged_with_its_real_status(
    tmp_path: Path, caplog
) -> None:
    caplog.set_level(logging.INFO, logger="nucleo")
    fake = await FakeGemini().start()
    server, token = await _without_preparer_start(tmp_path / "creacion_201", fake)
    try:
        fake.create_status = 201
        status, _body, _headers = await _open(server, token)
        assert status == 201
        assert "etapa=creacion status=201" in caplog.text
    finally:
        await server.stop()
        await fake.stop()


async def test_a_real_disconnect_with_a_prepared_webrtc_in_flight(
    tmp_path: Path,
) -> None:
    fake = await FakeGemini().start()
    server, token = await _prepared_server(
        tmp_path,
        fake,
        "corte_preparada_vuelo",
        open_retry_delays=(1.0,),
        open_attempt_min_s=0.0,
    )
    try:
        fake.webrtc_gate = asyncio.Event()
        _reader, writer = await _raw_open(server, token)
        await wait_until(lambda: len(_webrtc_paths(fake)) == 1)
        await _close_quietly(writer)
        started = time.monotonic()
        await wait_until(lambda: server._slots == [])
        await wait_until(lambda: len(_budget(server)["sessions"]) == 1)
        assert time.monotonic() - started < 1.0
        assert _creates(fake) == []
        assert len(_webrtc_paths(fake)) == 1
        spent = _budget(server)
        assert spent["day_spent_usd"] == "0.103500"
        assert spent["sessions"][0]["status"] == "webrtc_failed"
        assert spent["sessions"][0]["session_id"] == "v1_preparada"
        fake.webrtc_gate.set()
        fake.webrtc_gate = None
        status, _body, _headers = await _open(server, token)
        assert status == 201
    finally:
        await server.stop()
        await fake.stop()
