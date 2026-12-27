"""Tests for the approved 8 s fallback (docs/alexa-8s.md §8, items A1-A8)."""

from __future__ import annotations

import asyncio
from datetime import datetime, timezone
import logging
from typing import Any
from unittest.mock import patch

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
import pytest

from skill_voz.idiomas.es import TEXTOS as ES
from skill_voz.ha_client import ConversationResult, HAError, HomeAssistantClient
from skill_voz.server import (
    create_app,
)

from .conftest import (
    DEFAULT_CERT_URL,
    KNOWN_DEVICE_2_ID,
    KNOWN_DEVICE_3_ID,
    KNOWN_DEVICE_ID,
    TEST_ENDPOINT_PATH,
    TEST_HA_TOKEN,
    UNKNOWN_DEVICE_ID,
    FakeCertFetcher,
    FakeClock,
    FakeHAState,
    TestPKI,
    create_fake_ha_app,
    make_envelope,
    make_test_config,
    sign_request,
)


# Plazo de los pedidos que tienen que pasar a segundo plano. HA queda retenido
# con un evento hasta después de la respuesta, así que el plazo solo tiene que
# alcanzar para lo anterior (leer el flag y la comprobación local).
PLAZO_HOLGADO = 2.0


class _RecordingProgressiveSession:
    """Fake aiohttp.ClientSession recording outgoing Alexa progressive directive POSTs."""

    def __init__(
        self,
        *,
        status: int = 204,
        delay: float = 0.0,
        exc: Exception | None = None,
    ) -> None:
        self.status = status
        self.delay = delay
        self.exc = exc
        self.calls: list[dict[str, Any]] = []
        self.called_event = asyncio.Event()
        self.closed = False

    def post(self, url: str, **kwargs: Any) -> Any:
        session = self

        class _Ctx:
            async def __aenter__(self) -> Any:
                session.calls.append({"url": url, **kwargs})
                if session.delay > 0:
                    await asyncio.sleep(session.delay)
                session.called_event.set()
                if session.exc is not None:
                    raise session.exc

                class _Resp:
                    status = session.status

                return _Resp()

            async def __aexit__(self, *_args: Any) -> None:
                return None

        return _Ctx()

    async def close(self) -> None:
        self.closed = True


async def _start_8s_stack(
    pki: TestPKI,
    *,
    ha_state: FakeHAState | None = None,
    clock: FakeClock | None = None,
    progressive_session: Any = None,
    deadline_seconds: float = 6.5,
    min_ha_timeout_seconds: float = 1.0,
    max_concurrent_requests: int = 16,
    **extra_limits: Any,
) -> tuple[TestClient, TestServer, FakeHAState, FakeClock]:
    state = ha_state or FakeHAState()
    clk = clock or FakeClock()
    ha_server = TestServer(create_fake_ha_app(state))
    await ha_server.start_server()
    ha_url = str(ha_server.make_url("")).rstrip("/")

    cfg = make_test_config(
        ha_url=ha_url,
        deadline_seconds=deadline_seconds,
        min_ha_timeout_seconds=min_ha_timeout_seconds,
        max_concurrent_requests=max_concurrent_requests,
        **extra_limits,
    )
    fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
    app_kwargs: dict[str, Any] = {
        "trust_store": pki.trust_store,
        "cert_fetcher": fetcher,
        "now_fn": clk.now,
        "mono_fn": clk.monotonic,
    }
    if progressive_session is not None:
        app_kwargs["progressive_session"] = progressive_session
    app = create_app(cfg, **app_kwargs)
    client = TestClient(TestServer(app))
    await client.start_server()
    return client, ha_server, state, clk


async def _stop_stack(client: TestClient, ha_server: TestServer) -> None:
    await client.close()
    await ha_server.close()


async def _post_signed(
    client: TestClient,
    pki: TestPKI,
    envelope: dict[str, Any],
) -> tuple[int, str, dict[str, Any] | None]:
    raw, headers = sign_request(envelope, pki.leaf_key)
    resp = await client.post(TEST_ENDPOINT_PATH, data=raw, headers=headers)
    text = await resp.text()
    data = await resp.json() if text and resp.content_type == "application/json" else None
    return resp.status, text, data


# ---------------------------------------------------------------------------
# A1: Messages
# ---------------------------------------------------------------------------


def test_a1_messages_exact_strings() -> None:

    assert ES.tiempo_agotado_chat == "No alcancé a responder, pregúntame de nuevo."
    assert ES.en_segundo_plano == "Lo dejé en marcha. Te aviso al teléfono cómo terminó."
    assert (
        ES.ocupado_mismo_echo
        == "Todavía está corriendo tu pedido anterior; espera el aviso al teléfono antes de repetir."
    )
    assert ES.ocupado_otros_pedidos == "Ahora estoy con otros pedidos. Inténtalo en un momento."


# ---------------------------------------------------------------------------
# A2: Control foreground vs detached, outcomes, caps, same-Echo, Chat, cancel
# ---------------------------------------------------------------------------


async def test_a2_control_in_time_no_push_and_saves_session(pki: TestPKI) -> None:
    ha_state = FakeHAState(
        control_state="on",
        process_delay=0.02,
        process_reply="Prendí la luz del living.",
        process_data={
            "success": [{"type": "entity", "id": "light.living"}],
            "failed": [],
        },
    )
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=0.5,
        min_ha_timeout_seconds=0.05,
        background_timeout_seconds=30.0,
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="ctrl-fast-1",
                session_id="sess-ctrl-fast",
                device_id=KNOWN_DEVICE_ID,
                query="prende la luz",
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == "Prendí la luz del living."
        assert data["response"]["shouldEndSession"] is False
        assert ha_state.aviso_requests == []

        # Immediately issuing turn 2 on same Echo reuses conversation_id and is not busy
        status2, _, data2 = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="ctrl-fast-2",
                session_id="sess-ctrl-fast",
                device_id=KNOWN_DEVICE_ID,
                query="y ahora apágala",
            ),
        )
        assert status2 == 200 and data2 is not None
        assert ha_state.process_requests[1]["body"]["conversation_id"] == "ha-conv-1"
        assert ha_state.aviso_requests == []
    finally:
        await _stop_stack(client, ha_server)


async def test_a2_detached_control_listo_push_and_session_not_stored(pki: TestPKI) -> None:

    ha_finish = asyncio.Event()
    ha_started = asyncio.Event()

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        ha_started.set()
        if body["text"] == "pedido lento":
            await ha_finish.wait()
            return web.json_response(
                {
                    "response": {
                        "speech": {"plain": {"speech": "Listo, prendí el aire y va a llover."}},
                        "response_type": "action_done",
                        "data": {
                            "success": [
                                {"type": "entity", "id": "climate.living"},
                                {"type": "area", "id": "living"},
                                {"type": "entity", "id": "climate.living"},
                            ],
                            "failed": [
                                {"type": "entity", "id": "light.patio"},
                                {"type": "entity", "id": "INVALID.ID"},
                            ],
                        },
                    },
                    "conversation_id": "conv-detached-should-not-store",
                }
            )
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Turno nuevo."}},
                    "response_type": "action_done",
                },
                "conversation_id": "conv-fresh-2",
            }
        )

    clock = FakeClock(utc=datetime(2026, 12, 10, 15, 30, 0, tzinfo=timezone.utc))
    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        clock=clock,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.02,
        background_timeout_seconds=30.0,
        aviso_timeout_seconds=10.0,
    )
    try:
        # Turn 1 detaches when the deadline runs out
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="det-listo-1",
                session_id="sess-det",
                timestamp=clock.now(),
                device_id=KNOWN_DEVICE_ID,
                query="pedido lento",
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        assert data["response"]["shouldEndSession"] is True
        assert ha_state.aviso_requests == []

        # Allow HA to finish; expect exactly one push
        ha_finish.set()
        await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
        await asyncio.sleep(0.02)

        assert len(ha_state.aviso_requests) == 1
        aviso = ha_state.aviso_requests[0]
        assert aviso["auth"] == f"Bearer {TEST_HA_TOKEN}"
        assert aviso["body"]["entity_id"] == "script.asistente_aviso"
        variables = aviso["body"]["variables"]
        assert variables["desenlace"] == "listo"
        assert variables["objetivos"] == ["climate.living"]
        assert variables["fallidos"] == ["light.patio"]
        assert variables["texto"] == "Listo, prendí el aire y va a llover."
        parsed_inicio = datetime.fromisoformat(variables["inicio"].replace("Z", "+00:00"))
        assert parsed_inicio == datetime(2026, 12, 10, 15, 30, 0, tzinfo=timezone.utc)

        # Device is now free AND detached conversation_id was NOT stored
        status2, _, data2 = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="det-listo-2",
                session_id="sess-det",
                timestamp=clock.now(),
                device_id=KNOWN_DEVICE_ID,
                query="siguiente pedido",
            ),
        )
        assert status2 == 200 and data2 is not None
        assert data2["response"]["outputSpeech"]["text"] == "Turno nuevo."
        assert "conversation_id" not in ha_state.process_requests[1]["body"]
    finally:
        await _stop_stack(client, ha_server)


async def test_a2_detaching_forgets_previous_conversation(pki: TestPKI) -> None:

    ha_finish = asyncio.Event()

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        if body["text"] == "pedido lento":
            await ha_finish.wait()
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Hecho."}},
                    "response_type": "action_done",
                },
                "conversation_id": "conv-previa",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        # El primer turno tiene que contestar dentro del plazo; el segundo lo
        # agota entero.
        deadline_seconds=5.0,
        min_ha_timeout_seconds=0.02,
        background_timeout_seconds=30.0,
        aviso_timeout_seconds=5.0,
    )

    async def _turn(request_id: str, query: str) -> str:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id=request_id,
                session_id="sess-forget",
                device_id=KNOWN_DEVICE_ID,
                query=query,
            ),
        )
        assert status == 200 and data is not None
        return data["response"]["outputSpeech"]["text"]

    try:
        assert await _turn("forget-1", "prende la luz") == "Hecho."
        assert await _turn("forget-2", "pedido lento") == ES.en_segundo_plano
        assert ha_state.process_requests[1]["body"]["conversation_id"] == "conv-previa"

        ha_finish.set()
        await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)

        # The busy mark is released once the push call returns.
        async with asyncio.timeout(30.0):
            attempt = 0
            while (speech := await _turn(f"forget-3-{attempt}", "y ahora")) == ES.ocupado_mismo_echo:
                attempt += 1
        assert speech == "Hecho."
        assert "conversation_id" not in ha_state.process_requests[2]["body"]
    finally:
        ha_finish.set()
        await _stop_stack(client, ha_server)


async def test_a2_detached_control_error_timeout_and_failed_push(pki: TestPKI) -> None:

    # 1) response_type == "error" after deadline -> desenlace="error", texto=""
    ha_gate = asyncio.Event()
    ha_state = FakeHAState(
        control_state="on",
        process_gate=ha_gate,
        process_response_type="error",
        process_reply="Error interno que no debe ir en texto.",
        process_data={"code": "failed_to_handle", "failed": [{"type": "entity", "id": "light.living"}]},
    )
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
    )
    try:
        status, _, data = await _post_signed(
            client, pki, make_envelope(request_id="det-err-rt", device_id=KNOWN_DEVICE_ID)
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        ha_gate.set()
        await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
        await asyncio.sleep(0.02)
        assert len(ha_state.aviso_requests) == 1
        vars1 = ha_state.aviso_requests[0]["body"]["variables"]
        assert vars1["desenlace"] == "error"
        assert vars1["texto"] == ""
        assert vars1["fallidos"] == ["light.living"]

        # 2) HTTP 500 after deadline -> desenlace="error", empty targets & texto
        ha_gate.clear()
        ha_state.aviso_event.clear()
        ha_state.process_status = 500
        status, _, data = await _post_signed(
            client, pki, make_envelope(request_id="det-err-500", device_id=KNOWN_DEVICE_ID)
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        ha_gate.set()
        await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
        await asyncio.sleep(0.02)
        assert len(ha_state.aviso_requests) == 2
        vars2 = ha_state.aviso_requests[1]["body"]["variables"]
        assert vars2["desenlace"] == "error"
        assert vars2["objetivos"] == []
        assert vars2["fallidos"] == []
        assert vars2["texto"] == ""
    finally:
        ha_gate.set()
        await _stop_stack(client, ha_server)

    # 3) Exceeds background_timeout_seconds -> desenlace="timeout", zero retries, failed push frees device
    ha_gate3 = asyncio.Event()
    ha_state3 = FakeHAState(
        control_state="on",
        process_gate=ha_gate3,
        aviso_status=500,  # push itself fails -> logged, not retried, device still freed
    )
    client3, ha_server3, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state3,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=PLAZO_HOLGADO + 2.0,
        aviso_timeout_seconds=10.0,
    )
    try:
        status, _, data = await _post_signed(
            client3, pki, make_envelope(request_id="det-timeout-1", device_id=KNOWN_DEVICE_ID)
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        await asyncio.wait_for(ha_state3.aviso_event.wait(), timeout=30.0)
        await asyncio.sleep(0.03)
        assert len(ha_state3.process_requests) == 1  # zero retries
        assert len(ha_state3.aviso_requests) == 1  # failed push not retried
        vars3 = ha_state3.aviso_requests[0]["body"]["variables"]
        assert vars3["desenlace"] == "timeout"
        assert vars3["objetivos"] == []
        assert vars3["fallidos"] == []
        assert vars3["texto"] == ""

        # Device was freed even though push returned 500
        ha_gate3.set()
        ha_state3.aviso_status = 200
        status_after, _, data_after = await _post_signed(
            client3, pki, make_envelope(request_id="det-after-fail", device_id=KNOWN_DEVICE_ID)
        )
        assert status_after == 200 and data_after is not None
        assert data_after["response"]["outputSpeech"]["text"] == ha_state3.process_reply
    finally:
        ha_gate3.set()
        await _stop_stack(client3, ha_server3)


async def test_a2_same_echo_busy_global_cap_and_chat_unaffected(pki: TestPKI) -> None:

    release_ctrl = asyncio.Event()
    ctrl_entered = asyncio.Event()
    ctrl_count = 0

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        nonlocal ctrl_count
        if body["agent_id"] == "conversation.jarvis_control":
            ctrl_count += 1
            ctrl_entered.set()
            await release_ctrl.wait()
            return web.json_response(
                {
                    "response": {
                        "speech": {"plain": {"speech": "Control listo."}},
                        "response_type": "action_done",
                    },
                    "conversation_id": "c-ctrl",
                }
            )
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Chat siempre responde."}},
                    "response_type": "action_done",
                },
                "conversation_id": "c-chat",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.02,
        background_timeout_seconds=30.0,
        max_background_control_tasks=2,
        max_concurrent_requests=16,
    )
    try:
        # Start Control on Echo 1 -> detaches at the deadline, keeps running
        st1, _, d1 = await _post_signed(
            client, pki, make_envelope(request_id="cap-e1", device_id=KNOWN_DEVICE_ID)
        )
        assert st1 == 200 and d1 is not None
        assert d1["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        assert d1["response"]["shouldEndSession"] is True
        assert ctrl_count == 1

        # Second Control from SAME Echo 1 -> ES.ocupado_mismo_echo, no HA conversation call
        prev_calls = len(ha_state.process_requests)
        st_busy, _, d_busy = await _post_signed(
            client, pki, make_envelope(request_id="cap-e1-dup", device_id=KNOWN_DEVICE_ID)
        )
        assert st_busy == 200 and d_busy is not None
        assert d_busy["response"]["outputSpeech"]["text"] == ES.ocupado_mismo_echo
        assert d_busy["response"]["shouldEndSession"] is True
        assert len(ha_state.process_requests) == prev_calls

        # Control on Echo 2 -> fills cap (2 of 2) while in foreground!
        t_echo2 = asyncio.create_task(
            _post_signed(
                client, pki, make_envelope(request_id="cap-e2", device_id=KNOWN_DEVICE_2_ID)
            )
        )
        # Wait until Echo 2 enters HA (still foreground before the deadline)
        async with asyncio.timeout(30.0):
            while ctrl_count < 2:
                await asyncio.sleep(0.005)
        assert ctrl_count == 2

        # Echo 3 arrives while cap is full (1 detached + 1 foreground == 2) -> ES.ocupado_otros_pedidos, no HA call
        prev_calls2 = len(ha_state.process_requests)
        st_full, _, d_full = await _post_signed(
            client, pki, make_envelope(request_id="cap-e3-full", device_id=KNOWN_DEVICE_3_ID)
        )
        assert st_full == 200 and d_full is not None
        assert d_full["response"]["outputSpeech"]["text"] == ES.ocupado_otros_pedidos
        assert d_full["response"]["shouldEndSession"] is True
        assert len(ha_state.process_requests) == prev_calls2

        # Chat (unknown device) is completely unaffected while Control cap is full
        st_chat, _, d_chat = await _post_signed(
            client, pki, make_envelope(request_id="cap-chat-ok", device_id=UNKNOWN_DEVICE_ID)
        )
        assert st_chat == 200 and d_chat is not None
        assert d_chat["response"]["outputSpeech"]["text"] == "Chat siempre responde."

        # Chat on busy Echo 1 when jarvis_control=off is also unaffected
        ha_state.control_state = "off"
        st_chat2, _, d_chat2 = await _post_signed(
            client, pki, make_envelope(request_id="cap-chat-e1", device_id=KNOWN_DEVICE_ID)
        )
        assert st_chat2 == 200 and d_chat2 is not None
        assert d_chat2["response"]["outputSpeech"]["text"] == "Chat siempre responde."

        # Wait for Echo 2 to also detach, then release HA and verify both pushes fire
        st2, _, d2 = await t_echo2
        assert st2 == 200 and d2 is not None
        assert d2["response"]["outputSpeech"]["text"] == ES.en_segundo_plano

        release_ctrl.set()
        async with asyncio.timeout(30.0):
            while len(ha_state.aviso_requests) < 2:
                await asyncio.sleep(0.01)
        assert len(ha_state.aviso_requests) == 2
    finally:
        release_ctrl.set()
        await _stop_stack(client, ha_server)


async def test_a2_handler_cancelled_after_control_start_detaches_and_pushes(pki: TestPKI) -> None:
    ha_started = asyncio.Event()
    ha_release = asyncio.Event()

    async def _handler(_req: web.Request, _body: dict[str, Any]) -> web.Response:
        ha_started.set()
        await ha_release.wait()
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Terminado tras desconexión."}},
                    "response_type": "action_done",
                },
                "conversation_id": "c-cancel",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    ha_server = TestServer(create_fake_ha_app(ha_state))
    await ha_server.start_server()
    try:
        cfg = make_test_config(
            ha_url=str(ha_server.make_url("")).rstrip("/"),
            deadline_seconds=2.0,
            background_timeout_seconds=30.0,
        )
        clock = FakeClock()
        app = create_app(
            cfg,
            trust_store=pki.trust_store,
            cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        # handler_cancellation=True cancels the aiohttp handler task when client drops
        runner = web.AppRunner(app, handler_cancellation=True)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        try:
            assert site._server is not None
            port = site._server.sockets[0].getsockname()[1]
            raw, headers = sign_request(
                make_envelope(request_id="cancel-mid-ha", device_id=KNOWN_DEVICE_ID),
                pki.leaf_key,
            )

            async with aiohttp.ClientSession() as http:
                req_task = asyncio.create_task(
                    http.post(
                        f"http://127.0.0.1:{port}{TEST_ENDPOINT_PATH}",
                        data=raw,
                        headers=headers,
                    )
                )
                await asyncio.wait_for(ha_started.wait(), timeout=30.0)
                # Abort client connection while HA call is running -> cancels HTTP handler
                req_task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await req_task

            await asyncio.sleep(0.03)
            ha_release.set()
            await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
            assert len(ha_state.aviso_requests) == 1
            assert ha_state.aviso_requests[0]["body"]["variables"]["desenlace"] == "listo"
            assert (
                ha_state.aviso_requests[0]["body"]["variables"]["texto"]
                == "Terminado tras desconexión."
            )
        finally:
            ha_release.set()
            await runner.cleanup()
    finally:
        await ha_server.close()


# ---------------------------------------------------------------------------
# A3: Extended process_conversation & notify_outcome
# ---------------------------------------------------------------------------


async def test_a3_process_conversation_targets_and_notify_outcome() -> None:
    trap_hits: list[str] = []
    aviso_received: list[dict[str, Any]] = []

    success_items = [
        {"type": "area", "id": "living"},
        {"type": "entity", "id": "light.living"},
        {"type": "entity", "id": "light.living"},  # duplicate
        {"type": "entity", "id": "Light.Upper"},  # invalid uppercase
        {"type": "entity", "id": "light.newline\n"},  # invalid newline
        {"type": "entity", "id": "../escape"},  # invalid path
        {"type": "entity", "id": 123},  # non-string
        *[
            {"type": "entity", "id": f"switch.item_{i}"}
            for i in range(12)  # exceeds cap of 10
        ],
    ]
    failed_items = [
        {"type": "domain", "id": "light"},
        {"type": "entity", "id": "climate.ac_1"},
        {"type": "entity", "id": "climate.ac_1"},
        *[{"type": "entity", "id": f"fan.bad_{i}"} for i in range(12)],
    ]

    async def _proc(_req: web.Request) -> web.Response:
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Hecho."}},
                    "response_type": "action_done",
                    "data": {"success": success_items, "failed": failed_items},
                },
                "conversation_id": "conv-a3",
            }
        )

    redirect_aviso = False

    async def _aviso(req: web.Request) -> web.Response:
        if redirect_aviso:
            raise web.HTTPFound("/trap")
        aviso_received.append(
            {"auth": req.headers.get("Authorization"), "body": await req.json()}
        )
        return web.json_response([])

    async def _trap(req: web.Request) -> web.Response:
        trap_hits.append(req.headers.get("Authorization", ""))
        return web.json_response([])

    app = web.Application()
    app.router.add_post("/api/conversation/process", _proc)
    app.router.add_post("/api/services/script/turn_on", _aviso)
    app.router.add_route("*", "/trap", _trap)

    async with TestClient(TestServer(app)) as client:
        cfg = make_test_config(ha_url=str(client.make_url("")).rstrip("/"))
        ha = HomeAssistantClient(cfg.home_assistant, client.session)

        res = await ha.process_conversation(
            text="prende todo",
            agent_id="conversation.jarvis_control",
            conversation_id=None,
            timeout=30.0,
        )
        assert res.speech == "Hecho."
        assert res.conversation_id == "conv-a3"
        assert res.response_type == "action_done"
        assert len(res.targets_success) == 10
        assert res.targets_success[0] == "light.living"
        assert res.targets_success[1] == "switch.item_0"
        assert len(res.targets_failed) == 10
        assert res.targets_failed[0] == "climate.ac_1"

        # notify_outcome clamps texto to <=500 chars and sends exact fixed entity_id
        long_text = "X" * 700
        await ha.notify_outcome(
            desenlace="listo",
            objetivos=["light.living", "BAD.ID", "light.living"],
            fallidos=["switch.bad\n", "fan.ok"],
            texto=long_text,
            inicio="2026-12-10T12:00:00Z",
            timeout=30.0,
        )
        assert len(aviso_received) == 1
        assert aviso_received[0]["auth"] == f"Bearer {TEST_HA_TOKEN}"
        body = aviso_received[0]["body"]
        assert body["entity_id"] == "script.asistente_aviso"
        assert body["variables"]["desenlace"] == "listo"
        assert body["variables"]["objetivos"] == ["light.living"]
        assert body["variables"]["fallidos"] == ["fan.ok"]
        assert len(body["variables"]["texto"]) <= 500
        assert body["variables"]["inicio"] == "2026-12-10T12:00:00Z"

        # Error/timeout forces empty texto
        await ha.notify_outcome(
            desenlace="error",
            objetivos=[],
            fallidos=[],
            texto="no debe enviarse",
            inicio="2026-12-10T12:00:00Z",
            timeout=30.0,
        )
        assert aviso_received[1]["body"]["variables"]["texto"] == ""

        # Non-positive timeout raises HAError("timeout")
        with pytest.raises(HAError, match="timeout"):
            await ha.notify_outcome(
                desenlace="timeout",
                objetivos=[],
                fallidos=[],
                texto="",
                inicio="2026-12-10T12:00:00Z",
                timeout=0.0,
            )

        # Redirects are disallowed
        redirect_aviso = True
        with pytest.raises(HAError) as exc:
            await ha.notify_outcome(
                desenlace="listo",
                objetivos=[],
                fallidos=[],
                texto="ok",
                inicio="2026-12-10T12:00:00Z",
                timeout=30.0,
            )
        assert exc.value.kind == "http_error"
        assert trap_hits == []


# ---------------------------------------------------------------------------
# A4: Shutdown cleanup drains then cancels before closing HA session
# ---------------------------------------------------------------------------


async def test_a4_cleanup_drains_then_cancels_before_closing_session(pki: TestPKI) -> None:

    # Case 1: task completes within background_drain_seconds -> push sent BEFORE session closed
    ha_gate1 = asyncio.Event()
    ha_state1 = FakeHAState(control_state="on", process_gate=ha_gate1)
    client1, ha_server1, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state1,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        background_drain_seconds=30.0,
    )
    try:
        st, _, data = await _post_signed(
            client1, pki, make_envelope(request_id="drain-ok-1", device_id=KNOWN_DEVICE_ID)
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        # Close server immediately while background task is still running;
        # HA answers once the drain is already waiting for it.
        asyncio.get_running_loop().call_later(0.1, ha_gate1.set)
        await client1.close()
        assert len(ha_state1.aviso_requests) == 1
        assert ha_state1.aviso_requests[0]["body"]["variables"]["desenlace"] == "listo"
    finally:
        ha_gate1.set()
        await ha_server1.close()

    # Case 2: task exceeds background_drain_seconds -> cancelled, NO push, session closed after
    ha_gate2 = asyncio.Event()
    ha_state2 = FakeHAState(control_state="on", process_gate=ha_gate2)
    client2, ha_server2, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state2,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        background_drain_seconds=0.04,
    )
    try:
        st, _, data = await _post_signed(
            client2, pki, make_envelope(request_id="drain-cancel-1", device_id=KNOWN_DEVICE_ID)
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        await client2.close()
        ha_gate2.set()
        await asyncio.sleep(0.05)
        assert ha_state2.aviso_requests == []
    finally:
        ha_gate2.set()
        await ha_server2.close()


# ---------------------------------------------------------------------------
# A5: Optional local pre-check
# ---------------------------------------------------------------------------


async def test_a5_local_precheck_behavior(pki: TestPKI) -> None:
    local_mode = "success"

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        if body["agent_id"] == "conversation.home_assistant":
            if local_mode == "success":
                return web.json_response(
                    {
                        "response": {
                            "speech": {"plain": {"speech": "Apagué la luz local."}},
                            "response_type": "action_done",
                        },
                        "conversation_id": "local-conv-1",
                    }
                )
            if local_mode == "no_intent_match":
                return web.json_response(
                    {
                        "response": {
                            "speech": {"plain": {"speech": "No entendí."}},
                            "response_type": "error",
                            "data": {"code": "no_intent_match"},
                        },
                        "conversation_id": "local-conv-2",
                    }
                )
            if local_mode == "failed_to_handle":
                return web.json_response(
                    {
                        "response": {
                            "speech": {"plain": {"speech": "Falló."}},
                            "response_type": "error",
                            "data": {"code": "failed_to_handle"},
                        },
                        "conversation_id": "local-conv-3",
                    }
                )
            if local_mode == "no_valid_targets":
                return web.json_response(
                    {
                        "response": {
                            "speech": {"plain": {"speech": "No encontré ese dispositivo."}},
                            "response_type": "error",
                            "data": {"code": "no_valid_targets"},
                        },
                        "conversation_id": "local-conv-nvt",
                    }
                )
            if local_mode == "timeout":
                await asyncio.sleep(0.25)
                return web.json_response({})
            return web.Response(status=500)

        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": f"LLM:{body['agent_id']}"}},
                    "response_type": "action_done",
                },
                "conversation_id": body.get("conversation_id") or "llm-conv-1",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=1.0,
        min_ha_timeout_seconds=0.1,
        local_precheck=True,
        local_precheck_timeout_seconds=0.08,
    )
    try:
        # 1) Local success answers directly without calling LLM
        local_mode = "success"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-1", session_id="sess-lp-1", device_id=KNOWN_DEVICE_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == "Apagué la luz local."
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant"
        ]

        # 2) no_intent_match falls through to LLM and stores LLM conversation_id
        ha_state.process_requests.clear()
        local_mode = "no_intent_match"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-2", session_id="sess-lp-2", device_id=KNOWN_DEVICE_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == "LLM:conversation.jarvis_control"
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant",
            "conversation.jarvis_control",
        ]

        # 3) Turn 2 in sess-lp-2 HAS stored Control conversation_id -> skips local precheck!
        ha_state.process_requests.clear()
        local_mode = "success"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-3", session_id="sess-lp-2", device_id=KNOWN_DEVICE_ID
            ),
        )
        assert st == 200 and data is not None
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.jarvis_control"
        ]
        assert ha_state.process_requests[0]["body"]["conversation_id"] == "llm-conv-1"

        # 4) failed_to_handle -> ES.tiempo_agotado_control, NEVER falls through
        ha_state.process_requests.clear()
        local_mode = "failed_to_handle"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-4", session_id="sess-lp-4", device_id=KNOWN_DEVICE_2_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant"
        ]

        # 4b) no_valid_targets -> ES.tiempo_agotado_control, NEVER falls through
        ha_state.process_requests.clear()
        local_mode = "no_valid_targets"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-4b", session_id="sess-lp-4b", device_id=KNOWN_DEVICE_2_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant"
        ]

        # 5) Local timeout -> ES.tiempo_agotado_control, NEVER falls through
        ha_state.process_requests.clear()
        local_mode = "timeout"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-5", session_id="sess-lp-5", device_id=KNOWN_DEVICE_2_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant"
        ]

        # 6) Local HTTP 500 -> ES.tiempo_agotado_control, NEVER falls through
        ha_state.process_requests.clear()
        local_mode = "http_500"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-6", session_id="sess-lp-6", device_id=KNOWN_DEVICE_2_ID
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant"
        ]

        # 7) Chat path NEVER runs local precheck
        ha_state.process_requests.clear()
        local_mode = "success"
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-chat", session_id="sess-lp-chat", device_id=UNKNOWN_DEVICE_ID
            ),
        )
        assert st == 200 and data is not None
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.jarvis_chat"
        ]
    finally:
        await _stop_stack(client, ha_server)


# ---------------------------------------------------------------------------
# A6: Optional progressive response
# ---------------------------------------------------------------------------


async def test_a6_progressive_response_valid_rejected_fast_and_errors(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    prog = _RecordingProgressiveSession()
    ha_state = FakeHAState(control_state="on", process_delay=0.1)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        progressive_session=prog,
        deadline_seconds=0.5,
        min_ha_timeout_seconds=0.05,
        progressive_response=True,
        progressive_after_seconds=0.03,
    )
    try:
        # 1) All three allowed Amazon endpoints work on both Control and Chat
        for idx, (ep, dev) in enumerate(
            [
                ("https://api.amazonalexa.com", KNOWN_DEVICE_ID),
                ("https://api.eu.amazonalexa.com", UNKNOWN_DEVICE_ID),
                ("https://api.fe.amazonalexa.com", KNOWN_DEVICE_ID),
            ]
        ):
            prog.calls.clear()
            prog.called_event.clear()
            token = f"SECRET_ALEXA_ACCESS_TOKEN_{idx}"
            st, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id=f"prog-ok-{idx}",
                    device_id=dev,
                    api_endpoint=ep,
                    api_access_token=token,
                ),
            )
            assert st == 200 and data is not None
            await asyncio.wait_for(prog.called_event.wait(), timeout=0.5)
            assert len(prog.calls) == 1
            call = prog.calls[0]
            assert call["url"] == f"{ep}/v1/directives"
            assert call["headers"] == {"Authorization": f"Bearer {token}"}
            assert call["json"] == {
                "header": {"requestId": f"prog-ok-{idx}"},
                "directive": {
                    "type": "VoicePlayer.Speak",
                    "speech": "<speak>Un momento, estoy en eso.</speak>",
                },
            }
            assert call["allow_redirects"] is False
            assert call["timeout"].total == 1.5

        # 2) Fast HA response (< progressive_after_seconds) does NOT fire progressive
        prog.calls.clear()
        ha_state.process_delay = 0.0
        st, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="prog-fast",
                device_id=UNKNOWN_DEVICE_ID,
                api_endpoint="https://api.amazonalexa.com",
                api_access_token="TOKEN_FAST",
            ),
        )
        assert st == 200
        await asyncio.sleep(0.05)
        assert prog.calls == []

        # 3) Non-Amazon / malformed endpoints are strictly rejected (zero calls!)
        ha_state.process_delay = 0.07
        bad_endpoints = [
            "http://api.amazonalexa.com",
            "https://api.amazonalexa.com/",
            "https://api.amazonalexa.com:443",
            "https://api.amazonalexa.com.evil.example",
            "https://evil.example.com",
            "http://127.0.0.1:8123",
            None,
        ]
        for idx, bad_ep in enumerate(bad_endpoints):
            prog.calls.clear()
            st, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id=f"prog-bad-{idx}",
                    device_id=UNKNOWN_DEVICE_ID,
                    api_endpoint=bad_ep,
                    api_access_token="TOKEN_BAD_EP",
                ),
            )
            assert st == 200
            assert prog.calls == []

        # 4) Progressive failure (HTTP 500 or network error) is ignored and never leaks token
        prog.calls.clear()
        prog.exc = aiohttp.ClientError("boom SECRET_ERR")
        caplog.clear()
        with caplog.at_level(logging.DEBUG, logger="skill_voz"):
            st, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="prog-err",
                    device_id=UNKNOWN_DEVICE_ID,
                    api_endpoint="https://api.amazonalexa.com",
                    api_access_token="ULTRA_SECRET_ALEXA_TOKEN_XYZ",
                ),
            )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ha_state.process_reply
        await asyncio.sleep(0.03)
        full_log = "\n".join(r.getMessage() for r in caplog.records)
        assert "ULTRA_SECRET_ALEXA_TOKEN_XYZ" not in full_log
    finally:
        await _stop_stack(client, ha_server)


async def test_a6_progressive_creates_separate_cookieless_session_and_closes_on_cleanup(
    pki: TestPKI,
) -> None:
    created_sessions: list[aiohttp.ClientSession] = []
    real_client_session = aiohttp.ClientSession

    def _recording_session(*args: Any, **kwargs: Any) -> aiohttp.ClientSession:
        sess = real_client_session(*args, **kwargs)
        created_sessions.append(sess)
        return sess

    cfg = make_test_config(progressive_response=True)
    with patch("skill_voz.server.aiohttp.ClientSession", side_effect=_recording_session):
        app = create_app(cfg, trust_store=pki.trust_store)
        server = TestServer(app)
        await server.start_server()
        try:
            assert len(created_sessions) == 3
            ha_sess, cert_sess, prog_sess = created_sessions
            assert prog_sess is not ha_sess
            assert prog_sess is not cert_sess
            assert isinstance(prog_sess.cookie_jar, aiohttp.DummyCookieJar)
            assert not prog_sess.closed
        finally:
            await server.close()

    assert all(s.closed for s in created_sessions)


# ---------------------------------------------------------------------------
# A8: Logs privacy across all new paths
# ---------------------------------------------------------------------------


async def test_a8_privacy_logs_never_leak_speech_targets_or_tokens(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    secret_query = "CONSULTA_SECRETA_USUARIO_8S"
    secret_speech = "RESPUESTA_SECRETA_DEL_AGENTE_8S"
    secret_entity = "light.secreta_dormitorio"
    secret_alexa_tok = "ALEXA_TOKEN_PRIVADO_8S"

    ha_gate = asyncio.Event()
    ha_state = FakeHAState(
        control_state="on",
        process_gate=ha_gate,
        process_reply=secret_speech,
        process_data={"success": [{"type": "entity", "id": secret_entity}], "failed": []},
        aviso_status=500,
    )
    prog = _RecordingProgressiveSession(status=500)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        progressive_session=prog,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        progressive_response=True,
        progressive_after_seconds=0.02,
    )
    try:
        with caplog.at_level(logging.DEBUG, logger="skill_voz"):
            st, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="priv-8s-1",
                    device_id=KNOWN_DEVICE_ID,
                    query=secret_query,
                    api_endpoint="https://api.amazonalexa.com",
                    api_access_token=secret_alexa_tok,
                ),
            )
            assert st == 200
            ha_gate.set()
            await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
            await asyncio.sleep(0.03)

        full_log = "\n".join(rec.getMessage() for rec in caplog.records)
        assert "priv-8s-1" in full_log
        for secret in (
            secret_query,
            secret_speech,
            secret_entity,
            TEST_HA_TOKEN,
            secret_alexa_tok,
        ):
            assert secret not in full_log
    finally:
        ha_gate.set()
        await _stop_stack(client, ha_server)


async def test_edge_cases_notify_errors_zero_drain_and_local_deadline(pki: TestPKI) -> None:
    """Cover notify_outcome error kinds, background_drain_seconds=0, and local precheck deadline."""

    # 1) notify_outcome auth (401), timeout, and connect errors
    async def _auth_fail(_req: web.Request) -> web.Response:
        return web.Response(status=401)

    async def _slow_aviso(_req: web.Request) -> web.Response:
        await asyncio.sleep(0.2)
        return web.json_response([])

    app_auth = web.Application()
    app_auth.router.add_post("/api/services/script/turn_on", _auth_fail)
    async with TestClient(TestServer(app_auth)) as c_auth:
        ha = HomeAssistantClient(
            make_test_config(ha_url=str(c_auth.make_url("")).rstrip("/")).home_assistant,
            c_auth.session,
        )
        with pytest.raises(HAError) as exc_a:
            await ha.notify_outcome(
                desenlace="listo",
                objetivos=[],
                fallidos=[],
                texto="ok",
                inicio="2026-12-10T00:00:00Z",
                timeout=30.0,
            )
        assert exc_a.value.kind == "auth"

    app_slow = web.Application()
    app_slow.router.add_post("/api/services/script/turn_on", _slow_aviso)
    async with TestClient(TestServer(app_slow)) as c_slow:
        ha_slow = HomeAssistantClient(
            make_test_config(ha_url=str(c_slow.make_url("")).rstrip("/")).home_assistant,
            c_slow.session,
        )
        with pytest.raises(HAError) as exc_t:
            await ha_slow.notify_outcome(
                desenlace="listo",
                objetivos=[],
                fallidos=[],
                texto="ok",
                inicio="2026-12-10T00:00:00Z",
                timeout=0.03,
            )
        assert exc_t.value.kind == "timeout"

        ha_conn = HomeAssistantClient(
            make_test_config(ha_url="http://127.0.0.1:1").home_assistant,
            c_slow.session,
        )
        with pytest.raises(HAError) as exc_c:
            await ha_conn.notify_outcome(
                desenlace="listo",
                objetivos=[],
                fallidos=[],
                texto="ok",
                inicio="2026-12-10T00:00:00Z",
                timeout=0.5,
            )
        assert exc_c.value.kind == "connect"

    # 2) background_drain_seconds == 0 cancels immediately without push + cancels pending progressive
    prog = _RecordingProgressiveSession(delay=30.0)
    ha_gate = asyncio.Event()
    ha_state = FakeHAState(control_state="on", process_gate=ha_gate)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        progressive_session=prog,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        background_drain_seconds=0.0,
        progressive_response=True,
        progressive_after_seconds=0.01,
    )
    try:
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="zero-drain-1",
                device_id=KNOWN_DEVICE_ID,
                api_endpoint="https://api.amazonalexa.com",
                api_access_token="TOK_ZERO_DRAIN",
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        await client.close()
        assert ha_state.aviso_requests == []
    finally:
        ha_gate.set()
        await ha_server.close()

    # 3) local_precheck returns no_intent_match (even with empty speech) when clock leaves < min_ha_timeout
    clock = FakeClock()

    async def _local_no_speech(_req: web.Request, body: dict[str, Any]) -> web.Response:
        assert body["agent_id"] == "conversation.home_assistant"
        clock.advance(0.95)  # leaves 0.05 < min_ha_timeout_seconds (0.2)
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": ""}},
                    "response_type": "error",
                    "data": {"code": "no_intent_match"},
                }
            }
        )

    ha_state3 = FakeHAState(control_state="on", process_handler=_local_no_speech)
    client3, ha_server3, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state3,
        clock=clock,
        deadline_seconds=1.0,
        min_ha_timeout_seconds=0.2,
        local_precheck=True,
        local_precheck_timeout_seconds=0.5,
    )
    try:
        st, _, data = await _post_signed(
            client3, pki, make_envelope(request_id="lp-deadline", device_id=KNOWN_DEVICE_ID)
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
        assert len(ha_state3.process_requests) == 1  # skipped LLM because < min_ha_timeout
    finally:
        await _stop_stack(client3, ha_server3)


# ---------------------------------------------------------------------------
# Review round 1 tests (decisions 2, 4, 5, 6, 7, 8)
# ---------------------------------------------------------------------------


async def test_review_stale_done_callback_does_not_clear_newer_busy_mark(
    pki: TestPKI,
) -> None:
    """Decision 2: stale _on_ctrl_done from request 1 must not clear request 2's busy mark."""
    req1_ha_release = asyncio.Event()
    req1_aviso_entered = asyncio.Event()
    req1_aviso_release = asyncio.Event()
    req2_flag_entered = asyncio.Event()
    req2_flag_release = asyncio.Event()
    req2_ha_entered = asyncio.Event()
    req2_ha_release = asyncio.Event()

    flag_calls = 0
    process_calls = 0

    class _RaceHAClient:
        async def is_control_enabled(self, *, timeout: float) -> bool:
            nonlocal flag_calls
            flag_calls += 1
            if flag_calls == 2:
                req2_flag_entered.set()
                await req2_flag_release.wait()
            return True

        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            nonlocal process_calls
            process_calls += 1
            call_num = process_calls
            if call_num == 1:
                await req1_ha_release.wait()
                return ConversationResult(
                    speech="Pedido 1 listo.",
                    conversation_id="c-1",
                    response_type="action_done",
                )
            if call_num == 2:
                req2_ha_entered.set()
                await req2_ha_release.wait()
                return ConversationResult(
                    speech="Pedido 2 listo.",
                    conversation_id="c-2",
                    response_type="action_done",
                )
            return ConversationResult(
                speech="Pedido 3 no debió entrar.",
                conversation_id="c-3",
                response_type="action_done",
            )

        async def notify_outcome(
            self,
            *,
            desenlace: str,
            objetivos: Any,
            fallidos: Any,
            texto: str,
            inicio: str,
            timeout: float,
        ) -> None:
            req1_aviso_entered.set()
            await req1_aviso_release.wait()

    cfg = make_test_config(
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        aviso_timeout_seconds=2.0,
    )
    clock = FakeClock()
    app = create_app(
        cfg,
        ha_client=_RaceHAClient(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    req2_task: asyncio.Task[Any] | None = None
    client = TestClient(TestServer(app))
    await client.start_server()
    try:
        # 1) Request 1 detaches at the deadline and runs in background
        st1, _, d1 = await _post_signed(
            client, pki, make_envelope(request_id="race-1", device_id=KNOWN_DEVICE_ID)
        )
        assert st1 == 200 and d1 is not None
        assert d1["response"]["outputSpeech"]["text"] == ES.en_segundo_plano

        # Let Request 1 reach notify_outcome and pause there
        req1_ha_release.set()
        await asyncio.wait_for(req1_aviso_entered.wait(), timeout=30.0)

        # 2) Start Request 2 on the SAME Echo; pause it inside is_control_enabled
        req2_task = asyncio.create_task(
            _post_signed(
                client, pki, make_envelope(request_id="race-2", device_id=KNOWN_DEVICE_ID)
            )
        )
        await asyncio.wait_for(req2_flag_entered.wait(), timeout=30.0)

        # Deterministic ready-queue ordering:
        # - req1_aviso_release wakes ctrl_task_1 first -> runs finally (releases D1)
        #   and schedules _on_ctrl_done at the tail of the ready queue.
        # - req2_flag_release wakes req2 BEFORE _on_ctrl_done -> req2 claims D1 and
        #   starts ctrl_task_2.
        # - _on_ctrl_done runs last and must NOT wipe req2's mark.
        req1_aviso_release.set()
        req2_flag_release.set()

        await asyncio.wait_for(req2_ha_entered.wait(), timeout=30.0)
        # Ensure _on_ctrl_done from req1 has definitely executed on the loop
        await asyncio.sleep(0.01)

        # 3) Request 3 on the SAME Echo while Request 2 is still running must be rejected
        st3, _, d3 = await _post_signed(
            client, pki, make_envelope(request_id="race-3", device_id=KNOWN_DEVICE_ID)
        )
        assert st3 == 200 and d3 is not None
        assert d3["response"]["outputSpeech"]["text"] == ES.ocupado_mismo_echo
        assert d3["response"]["shouldEndSession"] is True
        assert process_calls == 2

        req2_ha_release.set()
        st2, _, _ = await req2_task
        assert st2 == 200
    finally:
        req1_ha_release.set()
        req1_aviso_release.set()
        req2_flag_release.set()
        req2_ha_release.set()
        if req2_task is not None and not req2_task.done():
            req2_task.cancel()
            await asyncio.gather(req2_task, return_exceptions=True)
        await client.close()


async def test_review_entity_id_regex_matches_ha_valid_entity_id() -> None:
    """Decision 4: HA VALID_ENTITY_ID rejects double/leading/trailing underscores."""
    aviso_received: list[dict[str, Any]] = []
    malformed_ids = [
        "light.__x",
        "light.a__b",
        "a__b.c",
        "_._",
        "_light.foo",
        "light_.foo",
        "light._foo",
        "light.foo_",
        "light.foo\n",
        "Light.foo",
        "light..foo",
        ".foo",
        "light.",
    ]
    valid_ids = [
        "light.living",
        "input_boolean.prueba_luz_living",
        "climate.ac_1",
        "a.b",
    ]

    async def _proc(_req: web.Request) -> web.Response:
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Listo."}},
                    "response_type": "action_done",
                    "data": {
                        "success": [{"type": "entity", "id": eid} for eid in malformed_ids + valid_ids],
                        "failed": [{"type": "entity", "id": eid} for eid in malformed_ids + ["fan.ok_1"]],
                    },
                },
                "conversation_id": "conv-eid",
            }
        )

    async def _aviso(req: web.Request) -> web.Response:
        aviso_received.append(await req.json())
        return web.json_response([])

    app = web.Application()
    app.router.add_post("/api/conversation/process", _proc)
    app.router.add_post("/api/services/script/turn_on", _aviso)

    async with TestClient(TestServer(app)) as client:
        cfg = make_test_config(ha_url=str(client.make_url("")).rstrip("/"))
        ha = HomeAssistantClient(cfg.home_assistant, client.session)

        res = await ha.process_conversation(
            text="prende",
            agent_id="conversation.jarvis_control",
            conversation_id=None,
            timeout=30.0,
        )
        assert res.targets_success == tuple(valid_ids)
        assert res.targets_failed == ("fan.ok_1",)

        await ha.notify_outcome(
            desenlace="listo",
            objetivos=[*malformed_ids, "switch.ok_2"],
            fallidos=[*malformed_ids, "cover.ok_3"],
            texto="Listo.",
            inicio="2026-12-10T12:00:00Z",
            timeout=30.0,
        )
        assert len(aviso_received) == 1
        assert aviso_received[0]["variables"]["objetivos"] == ["switch.ok_2"]
        assert aviso_received[0]["variables"]["fallidos"] == ["cover.ok_3"]


async def test_review_progressive_ssml_bearer_token_rejection_and_split_outcomes(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """Decisions 5, 6, 7: SSML speech, strict ASCII bearer validation, and split log outcomes."""
    assert ES.progresiva == "<speak>Un momento, estoy en eso.</speak>"

    prog = _RecordingProgressiveSession()
    ha_state = FakeHAState(control_state="off", process_delay=0.07)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        progressive_session=prog,
        deadline_seconds=0.5,
        min_ha_timeout_seconds=0.05,
        progressive_response=True,
        progressive_after_seconds=0.02,
    )
    try:
        # 1) Invalid endpoint logs progressive_rejected_endpoint
        caplog.clear()
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            st, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="prog-bad-ep-log",
                    device_id=UNKNOWN_DEVICE_ID,
                    api_endpoint="https://evil.example.com",
                    api_access_token="VALID_TOKEN_123",
                ),
            )
            assert st == 200
            await asyncio.sleep(0.02)
        assert prog.calls == []
        log_ep = "\n".join(r.getMessage() for r in caplog.records)
        assert "outcome=progressive_rejected_endpoint" in log_ep
        assert "outcome=progressive_rejected_token" not in log_ep

        # 2) Valid endpoint + invalid tokens (None, empty, whitespace, CR/LF, non-ASCII)
        bad_tokens: list[str | None] = [
            None,
            "",
            "tok with space",
            "tok\ttab",
            "tok\r\nX-Inject: 1",
            "tok\nline",
            "tok\rret",
            "tokén",
            "tok\u200b",
            "tok\x7f",
        ]
        for idx, bad_tok in enumerate(bad_tokens):
            prog.calls.clear()
            caplog.clear()
            with caplog.at_level(logging.INFO, logger="skill_voz"):
                st, _, _ = await _post_signed(
                    client,
                    pki,
                    make_envelope(
                        request_id=f"prog-bad-tok-{idx}",
                        device_id=UNKNOWN_DEVICE_ID,
                        api_endpoint="https://api.amazonalexa.com",
                        api_access_token=bad_tok,
                    ),
                )
                assert st == 200
                await asyncio.sleep(0.02)
            assert prog.calls == [], f"token {bad_tok!r} should have been rejected"
            log_tok = "\n".join(r.getMessage() for r in caplog.records)
            assert "outcome=progressive_rejected_token" in log_tok
            assert "outcome=progressive_rejected_endpoint" not in log_tok
            if bad_tok:
                assert bad_tok not in log_tok
    finally:
        await _stop_stack(client, ha_server)


async def test_review_local_precheck_no_intent_match_detaches_and_pushes_once(
    pki: TestPKI,
) -> None:
    """Decision 6: local no_intent_match falls through to slow Control, detaches, pushes once."""
    llm_release = asyncio.Event()

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        if body["agent_id"] == "conversation.home_assistant":
            return web.json_response(
                {
                    "response": {
                        "speech": {"plain": {"speech": ""}},
                        "response_type": "error",
                        "data": {"code": "no_intent_match"},
                    }
                }
            )
        await llm_release.wait()
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Prendí el aire y va a llover."}},
                    "response_type": "action_done",
                    "data": {
                        "success": [{"type": "entity", "id": "climate.living"}],
                        "failed": [],
                    },
                },
                "conversation_id": "conv-det-after-local",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=PLAZO_HOLGADO,
        min_ha_timeout_seconds=0.02,
        background_timeout_seconds=30.0,
        local_precheck=True,
        local_precheck_timeout_seconds=1.0,
    )
    try:
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-detach-1",
                session_id="sess-lp-detach",
                device_id=KNOWN_DEVICE_ID,
                query="prende el aire y dime el pronóstico",
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        assert data["response"]["shouldEndSession"] is True
        assert [r["body"]["agent_id"] for r in ha_state.process_requests] == [
            "conversation.home_assistant",
            "conversation.jarvis_control",
        ]
        assert ha_state.aviso_requests == []

        llm_release.set()
        await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
        await asyncio.sleep(0.02)
        assert len(ha_state.aviso_requests) == 1
        vars_ = ha_state.aviso_requests[0]["body"]["variables"]
        assert vars_["desenlace"] == "listo"
        assert vars_["objetivos"] == ["climate.living"]
        assert vars_["texto"] == "Prendí el aire y va a llover."
    finally:
        llm_release.set()
        await _stop_stack(client, ha_server)


async def test_review_concurrent_same_echo_before_detach(pki: TestPKI) -> None:
    """Decision 6: second Control request from same Echo while first is still foreground is busy."""
    ha_entered = asyncio.Event()
    ha_release = asyncio.Event()

    async def _handler(_req: web.Request, _body: dict[str, Any]) -> web.Response:
        ha_entered.set()
        await ha_release.wait()
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Listo en primer plano."}},
                    "response_type": "action_done",
                },
                "conversation_id": "conv-fg-1",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        deadline_seconds=1.0,
        min_ha_timeout_seconds=0.05,
        background_timeout_seconds=30.0,
    )
    try:
        req1_task = asyncio.create_task(
            _post_signed(
                client,
                pki,
                make_envelope(request_id="same-fg-1", device_id=KNOWN_DEVICE_ID),
            )
        )
        await asyncio.wait_for(ha_entered.wait(), timeout=30.0)

        # Request 2 arrives while Request 1 is still in foreground (not detached)
        st2, _, d2 = await _post_signed(
            client,
            pki,
            make_envelope(request_id="same-fg-2", device_id=KNOWN_DEVICE_ID),
        )
        assert st2 == 200 and d2 is not None
        assert d2["response"]["outputSpeech"]["text"] == ES.ocupado_mismo_echo
        assert d2["response"]["shouldEndSession"] is True
        assert len(ha_state.process_requests) == 1

        # Release Request 1 -> completes in foreground without push
        ha_release.set()
        st1, _, d1 = await req1_task
        assert st1 == 200 and d1 is not None
        assert d1["response"]["outputSpeech"]["text"] == "Listo en primer plano."
        assert d1["response"]["shouldEndSession"] is False
        assert ha_state.aviso_requests == []

        # Echo is now free for a subsequent request
        st3, _, d3 = await _post_signed(
            client,
            pki,
            make_envelope(request_id="same-fg-3", device_id=KNOWN_DEVICE_ID),
        )
        assert st3 == 200 and d3 is not None
        assert d3["response"]["outputSpeech"]["text"] == "Listo en primer plano."
    finally:
        ha_release.set()
        await _stop_stack(client, ha_server)


async def test_review_handler_cancellation_releases_busy_and_clears_session(
    pki: TestPKI,
) -> None:
    """Decision 6: after handler cancellation, busy mark is released and session is removed."""
    ha_started = asyncio.Event()
    ha_release = asyncio.Event()
    turn = 0

    async def _handler(_req: web.Request, body: dict[str, Any]) -> web.Response:
        nonlocal turn
        turn += 1
        if turn == 1:
            return web.json_response(
                {
                    "response": {
                        "speech": {"plain": {"speech": "Turno 1 ok."}},
                        "response_type": "action_done",
                    },
                    "conversation_id": "conv-before-cancel",
                }
            )
        if turn == 2:
            ha_started.set()
            await ha_release.wait()
            return web.json_response(
                {
                    "response": {
                        "speech": {"plain": {"speech": "Turno 2 tras cancelación."}},
                        "response_type": "action_done",
                    },
                    "conversation_id": "conv-cancelled-should-not-stick",
                }
            )
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": "Turno 3 limpio."}},
                    "response_type": "action_done",
                },
                "conversation_id": "conv-turn-3",
            }
        )

    ha_state = FakeHAState(control_state="on", process_handler=_handler)
    ha_server = TestServer(create_fake_ha_app(ha_state))
    await ha_server.start_server()
    try:
        cfg = make_test_config(
            ha_url=str(ha_server.make_url("")).rstrip("/"),
            deadline_seconds=2.0,
            background_timeout_seconds=30.0,
        )
        clock = FakeClock()
        app = create_app(
            cfg,
            trust_store=pki.trust_store,
            cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        runner = web.AppRunner(app, handler_cancellation=True)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        try:
            assert site._server is not None
            port = site._server.sockets[0].getsockname()[1]
            url = f"http://127.0.0.1:{port}{TEST_ENDPOINT_PATH}"

            async with aiohttp.ClientSession() as http:
                # Turn 1: establishes session conv-before-cancel
                raw1, hdr1 = sign_request(
                    make_envelope(
                        request_id="cancel-clean-1",
                        session_id="sess-cancel-clean",
                        device_id=KNOWN_DEVICE_ID,
                    ),
                    pki.leaf_key,
                )
                async with http.post(url, data=raw1, headers=hdr1) as r1:
                    assert r1.status == 200
                    d1 = await r1.json()
                    assert d1["response"]["outputSpeech"]["text"] == "Turno 1 ok."

                # Turn 2: cancelled mid-HA
                raw2, hdr2 = sign_request(
                    make_envelope(
                        request_id="cancel-clean-2",
                        session_id="sess-cancel-clean",
                        device_id=KNOWN_DEVICE_ID,
                    ),
                    pki.leaf_key,
                )
                req2_task = asyncio.create_task(http.post(url, data=raw2, headers=hdr2))
                await asyncio.wait_for(ha_started.wait(), timeout=30.0)
                assert ha_state.process_requests[1]["body"]["conversation_id"] == "conv-before-cancel"
                req2_task.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await req2_task

                await asyncio.sleep(0.03)
                ha_release.set()
                await asyncio.wait_for(ha_state.aviso_event.wait(), timeout=30.0)
                await asyncio.sleep(0.03)

                # Turn 3 on SAME Echo & SAME session_id:
                # - NOT rejected as busy (busy mark released)
                # - NO conversation_id sent (session removed on cancellation)
                raw3, hdr3 = sign_request(
                    make_envelope(
                        request_id="cancel-clean-3",
                        session_id="sess-cancel-clean",
                        device_id=KNOWN_DEVICE_ID,
                    ),
                    pki.leaf_key,
                )
                async with http.post(url, data=raw3, headers=hdr3) as r3:
                    assert r3.status == 200
                    d3 = await r3.json()
                    assert d3["response"]["outputSpeech"]["text"] == "Turno 3 limpio."
                assert "conversation_id" not in ha_state.process_requests[2]["body"]
        finally:
            ha_release.set()
            await runner.cleanup()
    finally:
        await ha_server.close()


async def test_review_local_precheck_empty_speech_returns_timeout_control(
    pki: TestPKI,
) -> None:
    """Decision 8: local pre-check success with empty speech answers ES.tiempo_agotado_control."""
    agents_called: list[str] = []

    class _EmptyLocalSpeechHAClient:
        async def is_control_enabled(self, *, timeout: float) -> bool:
            return True

        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            agents_called.append(agent_id)
            return ConversationResult(
                speech="",
                conversation_id="local-empty-1",
                response_type="action_done",
            )

        async def notify_outcome(self, **_kwargs: Any) -> None:
            return None

    cfg = make_test_config(
        deadline_seconds=1.0,
        min_ha_timeout_seconds=0.1,
        local_precheck=True,
        local_precheck_timeout_seconds=0.5,
    )
    clock = FakeClock()
    app = create_app(
        cfg,
        ha_client=_EmptyLocalSpeechHAClient(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    client = TestClient(TestServer(app))
    await client.start_server()
    try:
        st, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="lp-empty-speech",
                session_id="sess-lp-empty",
                device_id=KNOWN_DEVICE_ID,
            ),
        )
        assert st == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert data["response"]["shouldEndSession"] is False
        assert agents_called == ["conversation.home_assistant"]
    finally:
        await client.close()


async def test_progressive_response_timeout_and_unexpected_errors_logged(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    prog = _RecordingProgressiveSession()
    ha_state = FakeHAState(control_state="off", process_delay=0.08)
    client, ha_server, _, _ = await _start_8s_stack(
        pki,
        ha_state=ha_state,
        progressive_session=prog,
        deadline_seconds=0.5,
        min_ha_timeout_seconds=0.05,
        progressive_response=True,
        progressive_after_seconds=0.01,
    )
    try:
        for exc, reason in (
            (TimeoutError("slow"), "timeout"),
            (RuntimeError("boom SECRET"), "error"),
        ):
            prog.calls.clear()
            prog.called_event.clear()
            prog.exc = exc
            caplog.clear()
            with caplog.at_level(logging.INFO, logger="skill_voz"):
                st, _, data = await _post_signed(
                    client,
                    pki,
                    make_envelope(
                        request_id=f"prog-err-{reason}",
                        device_id=UNKNOWN_DEVICE_ID,
                        api_endpoint="https://api.amazonalexa.com",
                        api_access_token="TOKEN_SECRET",
                    ),
                )
                assert st == 200 and data is not None
                await asyncio.wait_for(prog.called_event.wait(), timeout=30.0)
                await asyncio.sleep(0.02)
            logs = "\n".join(r.getMessage() for r in caplog.records)
            assert f"outcome=progressive_failed reason={reason}" in logs
            assert "TOKEN_SECRET" not in logs
    finally:
        await _stop_stack(client, ha_server)


async def test_detached_aviso_unexpected_error_is_logged(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    aviso_called = asyncio.Event()

    class _UnexpectedAvisoHA:
        async def is_control_enabled(self, *, timeout: float) -> bool:
            del timeout
            return True

        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            del text, agent_id, conversation_id, timeout
            await asyncio.sleep(0.08)
            return ConversationResult(
                speech="Listo.", conversation_id="c-1", response_type="action_done"
            )

        async def notify_outcome(self, **kwargs: Any) -> None:
            del kwargs
            aviso_called.set()
            raise RuntimeError("boom SECRET")

    clock = FakeClock()
    cfg = make_test_config(
        deadline_seconds=0.04,
        min_ha_timeout_seconds=0.01,
        background_timeout_seconds=30.0,
        aviso_timeout_seconds=0.5,
    )
    app = create_app(
        cfg,
        ha_client=_UnexpectedAvisoHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            st, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="aviso-unexpected", device_id=KNOWN_DEVICE_ID),
            )
            assert st == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
            await asyncio.wait_for(aviso_called.wait(), timeout=30.0)
            await asyncio.sleep(0.02)
        logs = "\n".join(r.getMessage() for r in caplog.records)
        assert "outcome=bg_listo agent=control" in logs
        assert "aviso=failed:unexpected" in logs
        assert "boom SECRET" not in logs


async def test_progressive_timer_skipped_without_initialized_session(pki: TestPKI) -> None:
    class _ImmediateHA:
        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            del text, agent_id, conversation_id, timeout
            return ConversationResult(
                speech="Respuesta normal.", conversation_id="c-1", response_type="action_done"
            )

    clock = FakeClock()
    cfg = make_test_config(
        progressive_response=False,
        progressive_after_seconds=0.0,
    )
    calls: list[tuple[Any, ...]] = []

    async def _record(*args: Any, **kwargs: Any) -> None:
        calls.append((args, kwargs))

    app = create_app(
        cfg,
        ha_client=_ImmediateHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    with patch("skill_voz.server._send_progressive_response", side_effect=_record):
        async with TestClient(TestServer(app)) as client:
            object.__setattr__(cfg.limits, "progressive_response", True)
            st, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="prog-missing-session",
                    device_id=UNKNOWN_DEVICE_ID,
                    api_endpoint="https://api.amazonalexa.com",
                    api_access_token="TOKEN",
                ),
            )
            assert st == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == "Respuesta normal."
            await asyncio.sleep(0.02)
    assert calls == []
