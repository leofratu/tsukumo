"""End-to-end HTTP server tests with fake Home Assistant and offline signed Alexa requests."""

from __future__ import annotations

import asyncio
import logging
from typing import Any
from unittest.mock import patch

import aiohttp
from aiohttp import compression_utils, web
from aiohttp.test_utils import TestClient, TestServer
from multidict import CIMultiDict
import pytest

from skill_voz.config import AlexaConfig
from skill_voz.idiomas.es import TEXTOS as ES
from skill_voz.ha_client import (
    ConversationResult,
    HAError,
    HomeAssistantClient,
    _extract_speech,
)
from skill_voz.server import (
    create_app,
)
from skill_voz.sesiones import SessionStore
from skill_voz.verifier import AlexaRequestVerifier

from .conftest import (
    DEFAULT_CERT_URL,
    KNOWN_DEVICE_2_ID,
    KNOWN_DEVICE_ID,
    TEST_ENDPOINT_PATH,
    TEST_HA_TOKEN,
    TEST_SKILL_ID,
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


async def _start_stack(
    pki: TestPKI,
    *,
    ha_state: FakeHAState | None = None,
    ha_url_override: str | None = None,
    clock: FakeClock | None = None,
    deadline_seconds: float = 6.5,
    min_ha_timeout_seconds: float = 1.0,
    max_concurrent_requests: int = 16,
    rate_limit_per_minute: int = 30,
    max_body_bytes: int = 65536,
    session_ttl_seconds: int = 600,
    youtube_action: object | None = None,
    youtube_tv: object | None = None,
    alexa: AlexaConfig | None = None,
    **extra_limits: object,
) -> tuple[TestClient, TestServer | None, FakeHAState, FakeClock]:
    state = ha_state or FakeHAState()
    clk = clock or FakeClock()
    ha_server: TestServer | None = None
    if ha_url_override is None:
        ha_server = TestServer(create_fake_ha_app(state))
        await ha_server.start_server()
        ha_url = str(ha_server.make_url("")).rstrip("/")
    else:
        ha_url = ha_url_override

    cfg = make_test_config(
        ha_url=ha_url,
        deadline_seconds=deadline_seconds,
        min_ha_timeout_seconds=min_ha_timeout_seconds,
        max_concurrent_requests=max_concurrent_requests,
        rate_limit_per_minute=rate_limit_per_minute,
        max_body_bytes=max_body_bytes,
        session_ttl_seconds=session_ttl_seconds,
        youtube_tv=youtube_tv,
        alexa=alexa,
        **extra_limits,
    )
    fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
    app = create_app(
        cfg,
        trust_store=pki.trust_store,
        cert_fetcher=fetcher,
        now_fn=clk.now,
        mono_fn=clk.monotonic,
        youtube_action=youtube_action,
    )
    client = TestClient(TestServer(app))
    await client.start_server()
    return client, ha_server, state, clk


async def _stop_stack(client: TestClient, ha_server: TestServer | None) -> None:
    await client.close()
    if ha_server is not None:
        await ha_server.close()


async def _post_signed(
    client: TestClient,
    pki: TestPKI,
    envelope: dict[str, Any],
    *,
    path: str = TEST_ENDPOINT_PATH,
) -> tuple[int, str, dict[str, Any] | None]:
    raw, headers = sign_request(envelope, pki.leaf_key)
    resp = await client.post(path, data=raw, headers=headers)
    text = await resp.text()
    data = await resp.json() if text and resp.content_type == "application/json" else None
    return resp.status, text, data


async def test_routing_method_body_limit_and_rejection_empty_400(pki: TestPKI) -> None:
    client, ha_server, _, _ = await _start_stack(
        pki,
        max_body_bytes=2048,
        rate_limit_per_minute=2,
    )
    try:
        # Other paths -> 404 empty
        for path in ("/", "/other", "/alexa/wrong"):
            resp = await client.post(path, data=b"{}")
            assert resp.status == 404
            assert await resp.text() == ""

        # Other methods on configured path -> 404 empty
        for method in ("GET", "PUT", "DELETE"):
            resp = await client.request(method, TEST_ENDPOINT_PATH)
            assert resp.status == 404
            assert await resp.text() == ""

        # Oversize body -> 413 empty (via Content-Length)
        resp = await client.post(TEST_ENDPOINT_PATH, data=b"x" * 3000)
        assert resp.status == 413
        assert await resp.text() == ""

        # Oversize body -> 413 empty (chunked without Content-Length)
        async def _chunks():
            yield b"a" * 1500
            yield b"b" * 1500

        resp = await client.post(TEST_ENDPOINT_PATH, data=_chunks())
        assert resp.status == 413
        assert await resp.text() == ""

        # Verification failure -> 400 with empty body (no detail leaked)
        resp = await client.post(TEST_ENDPOINT_PATH, data=b"{}")
        assert resp.status == 400
        assert await resp.text() == ""
    finally:
        await _stop_stack(client, ha_server)


async def test_junk_flood_does_not_starve_verified_alexa_requests(pki: TestPKI) -> None:
    client, ha_server, _, _ = await _start_stack(
        pki,
        rate_limit_per_minute=2,
    )
    try:
        # 5 junk requests (> verified limit of 2) are rejected with 400
        for _ in range(5):
            resp = await client.post(TEST_ENDPOINT_PATH, data=b"junk")
            assert resp.status == 400
            assert await resp.text() == ""

        # 2 real signed Alexa requests still succeed
        for idx in range(2):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_type="LaunchRequest", request_id=f"legit-{idx}"),
            )
            assert status == 200 and data is not None

        # 3rd real signed Alexa request hits verified rate_limit_per_minute=2 -> 400 empty
        status, text, _ = await _post_signed(
            client,
            pki,
            make_envelope(request_type="LaunchRequest", request_id="legit-2"),
        )
        assert status == 400
        assert text == ""
    finally:
        await _stop_stack(client, ha_server)


async def test_builtin_requests_and_session_lifecycle(pki: TestPKI) -> None:
    client, ha_server, ha_state, _ = await _start_stack(pki)
    try:
        # LaunchRequest
        status, _, data = await _post_signed(
            client, pki, make_envelope(request_type="LaunchRequest", request_id="r-launch")
        )
        assert status == 200
        assert data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.bienvenida
        assert data["response"]["shouldEndSession"] is False
        assert "reprompt" in data["response"]

        # HelpIntent
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="r-help", intent_name="AMAZON.HelpIntent", query=None
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.ayuda
        assert data["response"]["shouldEndSession"] is False

        # FallbackIntent
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="r-fallback", intent_name="AMAZON.FallbackIntent", query=None
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.no_entendido
        assert data["response"]["shouldEndSession"] is False

        # Empty slot -> fallback
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="r-empty", query="   "),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.no_entendido

        # StopIntent -> goodbye + end session
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="r-stop", intent_name="AMAZON.StopIntent", query=None
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.despedida
        assert data["response"]["shouldEndSession"] is True

        # CancelIntent -> goodbye + end session
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="r-cancel", intent_name="AMAZON.CancelIntent", query=None
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.despedida
        assert data["response"]["shouldEndSession"] is True

        # SessionEndedRequest -> valid empty JSON body so Alexa can close silently
        status, text, data = await _post_signed(
            client,
            pki,
            make_envelope(request_type="SessionEndedRequest", request_id="r-ended"),
        )
        assert status == 200
        assert text != ""
        assert data == {"version": "1.0", "response": {}}
        assert "outputSpeech" not in data["response"]

        # IntentRequest missing intent block -> fallback
        no_intent = make_envelope(request_id="r-nointent")
        no_intent["request"].pop("intent")
        status, _, data = await _post_signed(client, pki, no_intent)
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.no_entendido

        # Unhandled request type -> valid empty JSON body, never an empty response
        status, text, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_type="System.ExceptionEncountered",
                request_id="r-sys",
                include_session=False,
            ),
        )
        assert status == 200
        assert text != ""
        assert data == {"version": "1.0", "response": {}}
        assert ha_state.process_requests == []
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.parametrize("configured_intent", ["AskIntent", "AskJarvisIntent"])
async def test_both_alexa_intent_names_are_accepted_during_migration(
    pki: TestPKI, configured_intent: str
) -> None:
    client, ha_server, ha_state, _ = await _start_stack(
        pki,
        alexa=AlexaConfig(skill_id=TEST_SKILL_ID, intent_name=configured_intent),
    )
    try:
        for index, intent_name in enumerate(("AskIntent", "AskJarvisIntent")):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id=f"r-migration-{index}",
                    intent_name=intent_name,
                    query="hola",
                ),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == "Listo desde Home Assistant."
            assert ha_state.process_requests[-1]["body"]["text"] == "hola"
    finally:
        await _stop_stack(client, ha_server)


async def test_session_store_and_ha_client_edge_cases(pki: TestPKI) -> None:
    clock = FakeClock()
    store = SessionStore(ttl_seconds=60, max_entries=2, mono_fn=clock.monotonic)
    assert store.get(None, "a") is None
    store.set(None, "a", "cid")
    store.delete_session(None)
    store.set("s1", "a", "c1")
    store.set("s2", "a", "c2")
    store.set("s3", "a", "c3")  # evicts s1
    assert store.get("s1", "a") is None
    assert store.get("s2", "a") == "c2"

    # _extract_speech edge cases
    assert _extract_speech("not-a-dict") is None
    assert _extract_speech({"response": "bad"}) is None
    assert _extract_speech({"response": {"speech": "bad"}}) is None
    assert _extract_speech({"response": {"speech": {"plain": "bad"}}}) is None
    assert _extract_speech({"response": {"speech": {"plain": {"speech": "   "}}}}) is None

    # HomeAssistantClient non-positive timeouts skip network immediately
    cfg = make_test_config()
    async with TestClient(TestServer(create_fake_ha_app(FakeHAState()))) as ha_client_http:
        ha = HomeAssistantClient(cfg.home_assistant, ha_client_http.session)
        assert await ha.is_control_enabled(timeout=0.0) is False
        with pytest.raises(HAError, match="timeout"):
            await ha.process_conversation(
                text="hola", agent_id="conversation.jarvis_chat", conversation_id=None, timeout=0.0
            )


async def test_session_store_prunes_per_entry_expiry() -> None:
    clock = FakeClock()
    store = SessionStore(
        ttl_seconds=600,
        context_ttl_seconds=300,
        mono_fn=clock.monotonic,
    )
    # Session-scoped entry (ttl 600) at the head, then a device entry (ttl 300).
    store.set("s1", "a", "conv-session")
    clock.advance(10)
    store.set("s1", "a", "conv-device", device_id="echo-1")

    # At t=400 the session entry is still alive but the device entry expired.
    clock.advance(390)
    assert store.get("s1", "a", device_id="echo-1") is None
    assert store.get("s1", "a") == "conv-session"


async def test_chat_vs_control_selection(pki: TestPKI) -> None:
    ha_state = FakeHAState(control_state="on")
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        # 1. Known device + jarvis_control=on -> Control
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="sel-1",
                session_id="sess-ctrl",
                device_id=KNOWN_DEVICE_ID,
                query="prende la luz",
            ),
        )
        assert status == 200 and data is not None
        assert ha_state.state_requests[-1]["entity_id"] == "input_boolean.asistente_control"
        assert ha_state.state_requests[-1]["auth"] == f"Bearer {TEST_HA_TOKEN}"
        assert ha_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_control"
        assert ha_state.process_requests[-1]["body"]["language"] == "es"
        assert ha_state.process_requests[-1]["auth"] == f"Bearer {TEST_HA_TOKEN}"

        # 2. Unknown device + jarvis_control=on -> Chat (does NOT query state!)
        prev_state_calls = len(ha_state.state_requests)
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="sel-2",
                session_id="sess-unk",
                device_id=UNKNOWN_DEVICE_ID,
                query="prende la luz",
            ),
        )
        assert status == 200
        assert len(ha_state.state_requests) == prev_state_calls
        assert ha_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_chat"

        # 3. Known device + jarvis_control=off -> Chat
        ha_state.control_state = "off"
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="sel-3",
                session_id="sess-off",
                device_id=KNOWN_DEVICE_ID,
                query="prende la luz",
            ),
        )
        assert status == 200
        assert ha_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_chat"

        # 4. Known device + jarvis_control HTTP 500 -> Chat
        ha_state.control_state = "on"
        ha_state.control_status = 500
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="sel-4",
                session_id="sess-err",
                device_id=KNOWN_DEVICE_ID,
                query="prende la luz",
            ),
        )
        assert status == 200
        assert ha_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_chat"
    finally:
        await _stop_stack(client, ha_server)


async def test_control_flag_unreachable_falls_back_to_chat(pki: TestPKI) -> None:
    # Unreachable HA: state check fails -> Chat -> conversation call fails politely
    client, ha_server, _, _ = await _start_stack(
        pki, ha_url_override="http://127.0.0.1:1"
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="unreach-1", device_id=KNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.error_ha
    finally:
        await _stop_stack(client, ha_server)


async def test_conversation_id_reuse_expiry_and_concurrent_sessions(pki: TestPKI) -> None:
    ha_state = FakeHAState(control_state="off")
    clock = FakeClock()
    client, ha_server, _, _ = await _start_stack(
        pki, ha_state=ha_state, clock=clock, session_ttl_seconds=120
    )
    try:
        # Turn 1 in session A -> no conversation_id sent, HA assigns ha-conv-1
        await _post_signed(
            client,
            pki,
            make_envelope(request_id="s-a1", session_id="sess-A", query="turno 1"),
        )
        assert "conversation_id" not in ha_state.process_requests[0]["body"]

        # Turn 2 in session A -> reuses ha-conv-1
        await _post_signed(
            client,
            pki,
            make_envelope(request_id="s-a2", session_id="sess-A", query="turno 2"),
        )
        assert ha_state.process_requests[1]["body"]["conversation_id"] == "ha-conv-1"

        # SessionEndedRequest no longer drops the device context: the same Echo
        # in a new Alexa session keeps reusing the stored conversation_id.
        await _post_signed(
            client,
            pki,
            make_envelope(
                request_type="SessionEndedRequest",
                request_id="s-a-end",
                session_id="sess-A",
            ),
        )
        await _post_signed(
            client,
            pki,
            make_envelope(request_id="s-a3", session_id="sess-A", query="turno 3"),
        )
        assert ha_state.process_requests[2]["body"]["conversation_id"] == "ha-conv-1"

        # After the context TTL (300 s by default) expires, conversation_id is dropped
        clock.advance(301)
        await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="s-a4",
                session_id="sess-A",
                timestamp=clock.now(),
                query="turno 4",
            ),
        )
        assert "conversation_id" not in ha_state.process_requests[3]["body"]

        # Two concurrent sessions from two devices do not mix conversation_ids
        ha_state.process_delay = 0.05
        req_dev1_t1 = _post_signed(
            client,
            pki,
            make_envelope(
                request_id="conc-1a",
                session_id="sess-dev1",
                device_id=KNOWN_DEVICE_ID,
                timestamp=clock.now(),
                query="desde living 1",
            ),
        )
        req_dev2_t1 = _post_signed(
            client,
            pki,
            make_envelope(
                request_id="conc-2a",
                session_id="sess-dev2",
                device_id=KNOWN_DEVICE_2_ID,
                timestamp=clock.now(),
                query="desde dormitorio 1",
            ),
        )
        await asyncio.gather(req_dev1_t1, req_dev2_t1)

        req_dev1_t2 = _post_signed(
            client,
            pki,
            make_envelope(
                request_id="conc-1b",
                session_id="sess-dev1",
                device_id=KNOWN_DEVICE_ID,
                timestamp=clock.now(),
                query="desde living 2",
            ),
        )
        req_dev2_t2 = _post_signed(
            client,
            pki,
            make_envelope(
                request_id="conc-2b",
                session_id="sess-dev2",
                device_id=KNOWN_DEVICE_2_ID,
                timestamp=clock.now(),
                query="desde dormitorio 2",
            ),
        )
        await asyncio.gather(req_dev1_t2, req_dev2_t2)

        by_text = {r["body"]["text"]: r["body"].get("conversation_id") for r in ha_state.process_requests}
        cid_dev1 = by_text["desde living 2"]
        cid_dev2 = by_text["desde dormitorio 2"]
        assert cid_dev1 is not None and cid_dev2 is not None
        assert cid_dev1 != cid_dev2
    finally:
        await _stop_stack(client, ha_server)


async def test_conversation_context_survives_new_alexa_session_by_device(pki: TestPKI) -> None:
    """A new Alexa session from the same Echo reuses the conversation within the TTL."""
    ha_state = FakeHAState(control_state="off")
    clock = FakeClock()
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state, clock=clock)

    async def _turn(
        request_id: str, session_id: str, device_id: str | None, query: str
    ) -> None:
        await _post_signed(
            client,
            pki,
            make_envelope(
                request_id=request_id,
                session_id=session_id,
                device_id=device_id,
                timestamp=clock.now(),
                query=query,
            ),
        )

    try:
        # Same Echo, two different Alexa sessions within the TTL -> same conversation
        await _turn("ctx-1a", "sess-A", KNOWN_DEVICE_ID, "turno uno")
        await _turn("ctx-1b", "sess-B", KNOWN_DEVICE_ID, "turno dos")
        assert "conversation_id" not in ha_state.process_requests[0]["body"]
        assert (
            ha_state.process_requests[1]["body"].get("conversation_id") == "ha-conv-1"
        )

        # A different Echo does not share the conversation, even with the same sessionId
        await _turn("ctx-2a", "sess-A", KNOWN_DEVICE_2_ID, "turno otro")
        assert "conversation_id" not in ha_state.process_requests[2]["body"]

        # Without a device id it falls back to the Alexa sessionId
        await _turn("ctx-3a", "sess-C", None, "sin device uno")
        await _turn("ctx-3b", "sess-D", None, "sin device dos")
        await _turn("ctx-3c", "sess-C", None, "sin device tres")
        assert "conversation_id" not in ha_state.process_requests[3]["body"]
        assert "conversation_id" not in ha_state.process_requests[4]["body"]
        assert ha_state.process_requests[5]["body"].get("conversation_id") is not None

        # After the 300 s context TTL the device conversation is no longer reused
        clock.advance(301)
        await _turn("ctx-4a", "sess-E", KNOWN_DEVICE_ID, "tras el ttl")
        assert "conversation_id" not in ha_state.process_requests[6]["body"]
    finally:
        await _stop_stack(client, ha_server)


async def test_ha_timeouts_chat_vs_control_and_no_retry(pki: TestPKI) -> None:
    ha_state = FakeHAState(control_state="off", process_delay=0.2)
    client, ha_server, _, _ = await _start_stack(
        pki, ha_state=ha_state, deadline_seconds=0.06, min_ha_timeout_seconds=0.02
    )
    try:
        # Chat timeout
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="to-chat", device_id=UNKNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
        assert len(ha_state.process_requests) == 1  # never retried

        # Control hitting deadline detaches and returns ES.en_segundo_plano (no retry)

        ha_state.control_state = "on"
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="to-ctrl", device_id=KNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.en_segundo_plano
        assert data["response"]["shouldEndSession"] is True
        assert len(ha_state.process_requests) == 2  # exactly one call per request
    finally:
        await _stop_stack(client, ha_server)


async def test_deadline_already_passed_skips_ha_call(pki: TestPKI) -> None:
    ha_state = FakeHAState(control_state="on")
    # Clock advances past deadline during cert fetch so deadline is already expired before HA
    clock = FakeClock()
    ha_server = TestServer(create_fake_ha_app(ha_state))
    await ha_server.start_server()
    try:
        cfg = make_test_config(
            ha_url=str(ha_server.make_url("")).rstrip("/"),
            deadline_seconds=1.0,
        )

        async def _slow_cert_fetcher(_url: str, _timeout: float, _max: int) -> bytes:
            clock.advance(2.0)  # exceeds 1.0s deadline before HA is reached
            return pki.leaf_pem_chain

        app = create_app(
            cfg,
            trust_store=pki.trust_store,
            cert_fetcher=_slow_cert_fetcher,
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        async with TestClient(TestServer(app)) as client:
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="late-1", device_id=KNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
            assert ha_state.state_requests == []
            assert ha_state.process_requests == []
    finally:
        await ha_server.close()


async def test_ha_401_500_and_invalid_json_give_polite_reply(pki: TestPKI) -> None:
    ha_state = FakeHAState()
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        # Chat path keeps ES.error_ha for 401, 403, 500, and invalid response
        for idx, (http_status, bad_body) in enumerate(
            [(401, False), (403, False), (500, False), (200, True)]
        ):
            ha_state.process_status = http_status
            ha_state.process_invalid_body = bad_body
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id=f"ha-chat-err-{idx}", device_id=UNKNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == ES.error_ha
        assert len(ha_state.process_requests) == 4  # no retries
    finally:
        await _stop_stack(client, ha_server)


async def test_control_unknown_outcome_vs_definite_non_execution(pki: TestPKI) -> None:
    """Plan 8.4: Control reports unknown outcome whenever HA may have acted."""
    ha_state = FakeHAState(control_state="on")
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        # 401 and 403: HA rejected auth before acting -> ES.error_ha
        for idx, code in enumerate((401, 403)):
            ha_state.process_status = code
            ha_state.process_invalid_body = False
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id=f"ctrl-auth-{idx}", device_id=KNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == ES.error_ha

        # 500 (http_error) and invalid 200 body (invalid_response): HA may have acted -> ES.tiempo_agotado_control
        for idx, (code, bad_body) in enumerate([(500, False), (502, False), (200, True)]):
            ha_state.process_status = code
            ha_state.process_invalid_body = bad_body
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id=f"ctrl-unk-{idx}", device_id=KNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
    finally:
        await _stop_stack(client, ha_server)


async def test_control_failed_targets_never_say_success(pki: TestPKI) -> None:
    """A failed service target must override an optimistic agent speech."""
    ha_state = FakeHAState(
        control_state="on",
        process_reply="Listo, volumen 6.",
        process_data={
            "success": [],
            "failed": [{"type": "entity", "id": "media_player.tv_ejemplo"}],
        },
    )
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="ctrl-failed-targets", device_id=KNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
    finally:
        await _stop_stack(client, ha_server)


async def test_local_precheck_failed_targets_is_conservative(pki: TestPKI) -> None:
    """Local precheck with data.failed must answer conservatively, not call the LLM."""
    ha_state = FakeHAState(
        control_state="on",
        process_reply="Listo, volumen 6.",
        process_data={
            "success": [],
            "failed": [{"type": "entity", "id": "media_player.tv_ejemplo"}],
        },
    )
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state, local_precheck=True)
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="local-failed-targets", device_id=KNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
        assert len(ha_state.process_requests) == 1
        assert ha_state.process_requests[0]["body"]["agent_id"] == "conversation.home_assistant"
    finally:
        await _stop_stack(client, ha_server)


async def test_ha_client_connect_vs_post_connect_network_error_on_control(
    pki: TestPKI,
) -> None:
    """Distinguish ClientConnectorError ('connect') from post-connect drop ('network')."""
    # 1) Direct HomeAssistantClient check: refused port -> 'connect'
    cfg_unreach = make_test_config(ha_url="http://127.0.0.1:1")
    async with TestClient(TestServer(create_fake_ha_app(FakeHAState()))) as helper:
        ha_unreach = HomeAssistantClient(cfg_unreach.home_assistant, helper.session)
        with pytest.raises(HAError) as exc_conn:
            await ha_unreach.process_conversation(
                text="prende luz",
                agent_id="conversation.jarvis_control",
                conversation_id=None,
                timeout=1.0,
            )
        assert exc_conn.value.kind == "connect"

    # 2) Raw TCP server that accepts the connection, reads request, and drops -> 'network'
    async def _drop_after_connect(
        reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        await reader.read(1024)
        writer.close()
        await writer.wait_closed()

    tcp_server = await asyncio.start_server(_drop_after_connect, "127.0.0.1", 0)
    port = tcp_server.sockets[0].getsockname()[1]
    try:
        cfg_drop = make_test_config(ha_url=f"http://127.0.0.1:{port}")
        async with TestClient(TestServer(create_fake_ha_app(FakeHAState()))) as helper:
            ha_drop = HomeAssistantClient(cfg_drop.home_assistant, helper.session)
            with pytest.raises(HAError) as exc_net:
                await ha_drop.process_conversation(
                    text="prende luz",
                    agent_id="conversation.jarvis_control",
                    conversation_id=None,
                    timeout=1.0,
                )
            assert exc_net.value.kind == "network"
    finally:
        tcp_server.close()
        await tcp_server.wait_closed()

    # 3) Server-level Control path: 'connect' -> ES.error_ha, 'network' -> ES.tiempo_agotado_control
    class _StubHA:
        def __init__(self, error_kind: str) -> None:
            self.error_kind = error_kind

        async def is_control_enabled(self, *, timeout: float) -> bool:
            return True

        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> tuple[str, str | None]:
            raise HAError(self.error_kind)

    for kind, expected_msg in (
        ("connect", ES.error_ha),
        ("network", ES.tiempo_agotado_control),
    ):
        clock = FakeClock()
        cfg = make_test_config()
        fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
        app = create_app(
            cfg,
            ha_client=_StubHA(kind),  # type: ignore[arg-type]
            trust_store=pki.trust_store,
            cert_fetcher=fetcher,
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        async with TestClient(TestServer(app)) as client:
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id=f"ctrl-{kind}", device_id=KNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert data["response"]["outputSpeech"]["text"] == expected_msg


async def test_logs_never_contain_user_text_reply_or_token(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    secret_query = "FRASE_PRIVADA_DEL_USUARIO_987654"
    secret_reply = "RESPUESTA_PRIVADA_DE_HA_123456"
    ha_state = FakeHAState(control_state="off", process_reply=secret_reply)
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        with caplog.at_level(logging.DEBUG):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="log-check-1",
                    device_id=KNOWN_DEVICE_ID,
                    query=secret_query,
                ),
            )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == secret_reply

        full_log = "\n".join(rec.getMessage() for rec in caplog.records)
        assert "log-check-1" in full_log
        assert "outcome=ok" in full_log
        assert secret_query not in full_log
        assert secret_reply not in full_log
        assert TEST_HA_TOKEN not in full_log
    finally:
        await _stop_stack(client, ha_server)


async def test_f1_massive_junk_flood_never_blocks_signed_alexa_requests(pki: TestPKI) -> None:
    """F1: 150 unauthenticated junk POSTs must not DoS legitimate signed Alexa requests."""
    client, ha_server, _, _ = await _start_stack(pki)
    try:
        # Prime the cert cache with one valid LaunchRequest
        status, _, _ = await _post_signed(
            client, pki, make_envelope(request_type="LaunchRequest", request_id="prime-1")
        )
        assert status == 200

        # Send 150 empty/junk POSTs (> old 120 pre-verify limit)
        for _ in range(150):
            resp = await client.post(TEST_ENDPOINT_PATH, data=b"")
            assert resp.status == 400
            assert await resp.text() == ""

        # Legitimate signed Alexa request with cached cert must still succeed
        status, _, data = await _post_signed(
            client, pki, make_envelope(request_type="LaunchRequest", request_id="after-flood")
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == ES.bienvenida
    finally:
        await _stop_stack(client, ha_server)


async def test_f1_concurrency_cap_returns_503_empty_body(pki: TestPKI) -> None:
    """F1: concurrent in-flight requests above default cap (16) get 503 empty body."""
    release = asyncio.Event()
    entered = asyncio.Event()
    in_flight = 0

    class _BlockingHA:
        async def is_control_enabled(self, *, timeout: float) -> bool:
            return False

        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            nonlocal in_flight
            in_flight += 1
            if in_flight >= 16:
                entered.set()
            await release.wait()
            return ConversationResult(speech="ok", conversation_id="c-1")

    clock = FakeClock()
    cfg = make_test_config(rate_limit_per_minute=100)
    fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
    app = create_app(
        cfg,
        ha_client=_BlockingHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=fetcher,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        # Hold 16 concurrent signed IntentRequests inside HA
        tasks = [
            asyncio.create_task(
                _post_signed(
                    client,
                    pki,
                    make_envelope(
                        request_id=f"conc-cap-{i}",
                        device_id=UNKNOWN_DEVICE_ID,
                        query=f"hola {i}",
                    ),
                )
            )
            for i in range(16)
        ]
        await asyncio.wait_for(entered.wait(), timeout=2.0)

        # 17th concurrent request must immediately fail with 503 empty body
        resp_503 = await client.post(TEST_ENDPOINT_PATH, data=b"{}")
        assert resp_503.status == 503
        assert await resp_503.text() == ""

        release.set()
        results = await asyncio.gather(*tasks)
        assert all(st == 200 for st, _, _ in results)

        # After handlers finish, new request succeeds again
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(request_type="LaunchRequest", request_id="after-cap"),
        )
        assert status == 200


async def test_f2_slow_body_read_times_out_with_408(pki: TestPKI) -> None:
    """F2: slow body drip bounded by remaining deadline (max 2s) returns 408 empty body."""
    client, ha_server, _, _ = await _start_stack(pki, deadline_seconds=0.2)
    try:
        async def _slow_chunks():
            yield b'{"partial":'
            await asyncio.sleep(0.6)
            yield b" true}"

        resp = await asyncio.wait_for(
            client.post(TEST_ENDPOINT_PATH, data=_slow_chunks()),
            timeout=1.5,
        )
        assert resp.status == 408
        assert await resp.text() == ""
    finally:
        await _stop_stack(client, ha_server)


async def test_f2_client_disconnect_and_payload_error_no_500_or_traceback(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """F2: mid-body disconnect and payload errors are caught cleanly (no 500, no body in logs)."""
    clock = FakeClock()
    cfg = make_test_config()
    fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
    app = create_app(
        cfg,
        trust_store=pki.trust_store,
        cert_fetcher=fetcher,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    # Use AppRunner directly (same as web.run_app, where handler_cancellation=False
    # and mid-body disconnects raise ConnectionResetError into the handler).
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    try:
        assert site._server is not None
        port = site._server.sockets[0].getsockname()[1]

        with caplog.at_level(logging.INFO):
            # 1. Real TCP client disconnects mid-body -> ConnectionResetError caught cleanly
            _, writer = await asyncio.open_connection("127.0.0.1", port)
            writer.write(
                (
                    f"POST {TEST_ENDPOINT_PATH} HTTP/1.1\r\n"
                    f"Host: 127.0.0.1:{port}\r\n"
                    "Content-Length: 500\r\n"
                    "\r\n"
                    "SECRET_PARTIAL_PAYLOAD"
                ).encode("ascii")
            )
            await writer.drain()
            await asyncio.sleep(0.05)
            writer.close()
            await writer.wait_closed()
            await asyncio.sleep(0.1)

        server_errors = [
            rec
            for rec in caplog.records
            if rec.name == "aiohttp.server" and rec.levelno >= logging.ERROR
        ]
        assert server_errors == []
        all_logs = "\n".join(rec.getMessage() for rec in caplog.records)
        assert "SECRET_PARTIAL_PAYLOAD" not in all_logs
        assert "outcome=rejected:body_read_error" in all_logs

        # 2. Payload framing error (TransferEncodingError) -> 400 empty body, no 500
        caplog.clear()
        with (
            caplog.at_level(logging.INFO),
            patch(
                "skill_voz.server._read_bounded_body",
                side_effect=aiohttp.http_exceptions.TransferEncodingError(
                    "SECRET_CHUNK_BODY"
                ),
            ),
        ):
            async with aiohttp.ClientSession() as http:
                async with http.post(
                    f"http://127.0.0.1:{port}{TEST_ENDPOINT_PATH}", data=b"ignored"
                ) as resp:
                    assert resp.status == 400
                    assert await resp.text() == ""
        all_logs2 = "\n".join(rec.getMessage() for rec in caplog.records)
        assert "SECRET_CHUNK_BODY" not in all_logs2
        assert "outcome=rejected:body_read_error" in all_logs2
    finally:
        await runner.cleanup()


async def test_f4_separate_ha_and_cert_sessions_closed_on_cleanup(pki: TestPKI) -> None:
    """F4: two distinct ClientSessions (HA vs cert fetcher with limit=4 & DummyCookieJar), both closed."""
    created_sessions: list[aiohttp.ClientSession] = []
    real_client_session = aiohttp.ClientSession

    def _recording_session(*args: Any, **kwargs: Any) -> aiohttp.ClientSession:
        sess = real_client_session(*args, **kwargs)
        created_sessions.append(sess)
        return sess

    cfg = make_test_config()
    with patch("skill_voz.server.aiohttp.ClientSession", side_effect=_recording_session):
        app = create_app(cfg, trust_store=pki.trust_store)
        server = TestServer(app)
        await server.start_server()
        try:
            assert len(created_sessions) == 2
            ha_sess, cert_sess = created_sessions
            assert ha_sess is not cert_sess
            assert isinstance(cert_sess.connector, aiohttp.TCPConnector)
            assert cert_sess.connector.limit == 4
            assert cert_sess.connector.limit_per_host == 4
            assert isinstance(cert_sess.cookie_jar, aiohttp.DummyCookieJar)
            assert not ha_sess.closed
            assert not cert_sess.closed
        finally:
            await server.close()

    assert ha_sess.closed
    assert cert_sess.closed


async def test_f5_min_ha_timeout_floor_skips_ha_on_both_paths(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """F5: remaining < min_ha_timeout_seconds (default 1.0) skips HA on both Control and Chat paths."""
    ha_state = FakeHAState(control_state="on")
    clock = FakeClock()
    ha_server = TestServer(create_fake_ha_app(ha_state))
    await ha_server.start_server()
    try:
        cfg = make_test_config(
            ha_url=str(ha_server.make_url("")).rstrip("/"),
            deadline_seconds=3.0,
        )

        # Fetcher advances clock by 2.5s -> remaining = 0.5s (> 0 but < 1.0s floor)
        async def _slow_cert_fetcher(_url: str, _timeout: float, _max: int) -> bytes:
            clock.advance(2.5)
            return pki.leaf_pem_chain

        app = create_app(
            cfg,
            trust_store=pki.trust_store,
            cert_fetcher=_slow_cert_fetcher,
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        async with TestClient(TestServer(app)) as client:
            with caplog.at_level(logging.INFO, logger="skill_voz"):
                # 1. Known device (Control path candidate) -> skips HA completely, returns ES.tiempo_agotado_chat
                status, _, data = await _post_signed(
                    client,
                    pki,
                    make_envelope(request_id="floor-ctrl-1", device_id=KNOWN_DEVICE_ID),
                )
                assert status == 200 and data is not None
                assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
                assert ha_state.state_requests == []
                assert ha_state.process_requests == []
                assert "outcome=deadline_before_ha" in "\n".join(
                    r.getMessage() for r in caplog.records
                )

        # 2. Chat path (unknown device) with remaining=0.5s < 1.0s -> skips HA, returns ES.tiempo_agotado_chat
        clock2 = FakeClock()
        caplog.clear()

        async def _slow_cert_fetcher_2(_url: str, _timeout: float, _max: int) -> bytes:
            clock2.advance(2.5)
            return pki.leaf_pem_chain

        app2 = create_app(
            cfg,
            trust_store=pki.trust_store,
            cert_fetcher=_slow_cert_fetcher_2,
            now_fn=clock2.now,
            mono_fn=clock2.monotonic,
        )
        async with TestClient(TestServer(app2)) as client2:
            with caplog.at_level(logging.INFO, logger="skill_voz"):
                status, _, data = await _post_signed(
                    client2,
                    pki,
                    make_envelope(request_id="floor-chat-1", device_id=UNKNOWN_DEVICE_ID),
                )
                assert status == 200 and data is not None
                assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
                assert ha_state.process_requests == []
                assert "outcome=deadline_before_ha" in "\n".join(
                    r.getMessage() for r in caplog.records
                )

        # 3. Control path where is_control_enabled succeeds (returns True) but leaves
        # remaining < min_ha_timeout_seconds before process_conversation -> skips HA,
        # returns ES.tiempo_agotado_chat (no unknown-outcome side effect!)
        clock3 = FakeClock()
        caplog.clear()
        process_called = False

        class _SlowFlagHA:
            async def is_control_enabled(self, *, timeout: float) -> bool:
                clock3.advance(2.5)  # leaves 0.5s < 1.0s floor
                return True

            async def process_conversation(
                self,
                *,
                text: str,
                agent_id: str,
                conversation_id: str | None,
                timeout: float,
            ) -> ConversationResult:  # pragma: no cover
                nonlocal process_called
                process_called = True
                return ConversationResult(speech="should not run", conversation_id=None)

        app3 = create_app(
            cfg,
            ha_client=_SlowFlagHA(),  # type: ignore[arg-type]
            trust_store=pki.trust_store,
            cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
            now_fn=clock3.now,
            mono_fn=clock3.monotonic,
        )
        async with TestClient(TestServer(app3)) as client3:
            with caplog.at_level(logging.INFO, logger="skill_voz"):
                status, _, data = await _post_signed(
                    client3,
                    pki,
                    make_envelope(request_id="floor-after-flag", device_id=KNOWN_DEVICE_ID),
                )
                assert status == 200 and data is not None
                assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_chat
                assert process_called is False
                logs3 = "\n".join(r.getMessage() for r in caplog.records)
                assert "outcome=deadline_before_ha agent=control" in logs3
    finally:
        await ha_server.close()


async def test_f6_ha_client_disallows_redirects() -> None:
    """F6: HomeAssistantClient must pass allow_redirects=False on both GET and POST."""
    trap_hits: list[str] = []

    async def _redir_state(_req: web.Request) -> web.Response:
        raise web.HTTPFound("/trap")

    async def _redir_conv(_req: web.Request) -> web.Response:
        raise web.HTTPPermanentRedirect("/trap")

    async def _trap(req: web.Request) -> web.Response:
        trap_hits.append(req.headers.get("Authorization", ""))
        return web.json_response({"state": "on"})

    app = web.Application()
    app.router.add_get("/api/states/{entity_id}", _redir_state)
    app.router.add_post("/api/conversation/process", _redir_conv)
    app.router.add_route("*", "/trap", _trap)

    async with TestClient(TestServer(app)) as client:
        ha_url = str(client.make_url("")).rstrip("/")
        cfg = make_test_config(ha_url=ha_url)
        ha = HomeAssistantClient(cfg.home_assistant, client.session)

        assert await ha.is_control_enabled(timeout=1.0) is False
        assert trap_hits == []

        with pytest.raises(HAError) as exc_info:
            await ha.process_conversation(
                text="hola",
                agent_id="conversation.jarvis_chat",
                conversation_id=None,
                timeout=1.0,
            )
        assert exc_info.value.kind == "http_error"
        assert trap_hits == []


async def test_f9_duplicate_headers_http_and_speech_length_clamped(pki: TestPKI) -> None:
    """F9: duplicate signature headers return 400; speech over 8000 chars is clamped below 8000."""
    ha_state = FakeHAState(control_state="on", process_reply="A" * 10000)
    client, ha_server, _, _ = await _start_stack(pki, ha_state=ha_state)
    try:
        # 1. Duplicate Signature-256 header over HTTP -> 400 empty body
        raw, headers = sign_request(make_envelope(request_id="http-dup-hdr"), pki.leaf_key)
        dup_headers = CIMultiDict(list(headers.items()))
        dup_headers.add("Signature-256", headers["Signature-256"])
        resp = await client.post(TEST_ENDPOINT_PATH, data=raw, headers=dup_headers)
        assert resp.status == 400
        assert await resp.text() == ""

        # 2. 10,000-char HA reply is clamped strictly below 8,000 characters
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(request_id="long-speech-1", device_id=KNOWN_DEVICE_ID),
        )
        assert status == 200 and data is not None
        speech = data["response"]["outputSpeech"]["text"]
        assert 0 < len(speech) < 8000
    finally:
        await _stop_stack(client, ha_server)


async def test_unknown_device_logs_once_without_query(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """Un deviceId fuera de [devices] se registra una sola vez y sin el texto."""
    from skill_voz import server as server_module

    server_module._unknown_device_ids_seen.clear()
    client, ha_server, _, _ = await _start_stack(pki)
    try:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            for request_id in ("unknown-log-1", "unknown-log-2"):
                status, _, _ = await _post_signed(
                    client,
                    pki,
                    make_envelope(
                        request_id=request_id,
                        device_id=UNKNOWN_DEVICE_ID,
                        query="prende la luz del living",
                    ),
                )
                assert status == 200
        lines = [
            rec.getMessage()
            for rec in caplog.records
            if rec.getMessage().startswith("unknown_device")
        ]
        assert lines == [f"unknown_device device_id={UNKNOWN_DEVICE_ID}"]
        assert "prende la luz" not in "\n".join(
            rec.getMessage() for rec in caplog.records
        )
    finally:
        await _stop_stack(client, ha_server)


async def test_known_device_does_not_log_unknown(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """Un deviceId conocido no genera la línea unknown_device."""
    from skill_voz import server as server_module

    server_module._unknown_device_ids_seen.clear()
    client, ha_server, _, _ = await _start_stack(pki)
    try:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            status, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(request_id="known-log-1", device_id=KNOWN_DEVICE_ID),
            )
            assert status == 200
        assert not [
            rec for rec in caplog.records if "unknown_device" in rec.getMessage()
        ]
    finally:
        await _stop_stack(client, ha_server)


async def test_request_without_device_id_does_not_log_unknown(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    """Una petición sin deviceId no registra unknown_device."""
    from skill_voz import server as server_module

    server_module._unknown_device_ids_seen.clear()
    client, ha_server, _, _ = await _start_stack(pki)
    try:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            status, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(request_id="no-device-log-1", device_id=None),
            )
            assert status == 200
        assert not [
            rec for rec in caplog.records if "unknown_device" in rec.getMessage()
        ]
    finally:
        await _stop_stack(client, ha_server)


def test_unknown_device_set_is_bounded(caplog: pytest.LogCaptureFixture) -> None:
    """El conjunto de deviceId desconocidos se acota y expulsa el mas viejo."""
    from skill_voz import server as server_module

    server_module._unknown_device_ids_seen.clear()
    try:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            for index in range(server_module._MAX_UNKNOWN_DEVICE_IDS + 1):
                server_module._log_unknown_device(f"unknown-set-{index}")
        assert (
            len(server_module._unknown_device_ids_seen)
            == server_module._MAX_UNKNOWN_DEVICE_IDS
        )
        assert "unknown-set-0" not in server_module._unknown_device_ids_seen
        assert (
            f"unknown-set-{server_module._MAX_UNKNOWN_DEVICE_IDS}"
            in server_module._unknown_device_ids_seen
        )

        caplog.clear()
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            server_module._log_unknown_device("unknown-set-0")
        lines = [
            rec.getMessage()
            for rec in caplog.records
            if rec.getMessage().startswith("unknown_device")
        ]
        assert lines == ["unknown_device device_id=unknown-set-0"]
    finally:
        server_module._unknown_device_ids_seen.clear()
        caplog.clear()


async def test_create_app_reuses_injected_verifier_without_creating_cert_session(
    pki: TestPKI,
) -> None:
    created_sessions: list[aiohttp.ClientSession] = []
    real_client_session = aiohttp.ClientSession

    def _recording_session(*args: Any, **kwargs: Any) -> aiohttp.ClientSession:
        sess = real_client_session(*args, **kwargs)
        created_sessions.append(sess)
        return sess

    class _StubHA:
        async def process_conversation(
            self,
            *,
            text: str,
            agent_id: str,
            conversation_id: str | None,
            timeout: float,
        ) -> ConversationResult:
            del text, agent_id, conversation_id, timeout
            return ConversationResult(speech="Respuesta con verifier inyectado.", conversation_id="c-1")

    clock = FakeClock()
    cfg = make_test_config()
    fetcher = FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain})
    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=fetcher,
        trust_store=pki.trust_store,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    with patch("skill_voz.server.aiohttp.ClientSession", side_effect=_recording_session):
        app = create_app(
            cfg,
            verifier=verifier,
            ha_client=_StubHA(),  # type: ignore[arg-type]
            trust_store=pki.trust_store,
            cert_fetcher=fetcher,
            now_fn=clock.now,
            mono_fn=clock.monotonic,
        )
        async with TestClient(TestServer(app)) as client:
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="injected-verifier", device_id=UNKNOWN_DEVICE_ID),
            )
            assert status == 200 and data is not None
            assert (
                data["response"]["outputSpeech"]["text"]
                == "Respuesta con verifier inyectado."
            )
    assert created_sessions == []


async def test_control_unexpected_exception_maps_to_network_error(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    class _ExplodingHA:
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
            raise RuntimeError("boom SECRET")

    clock = FakeClock()
    cfg = make_test_config()
    app = create_app(
        cfg,
        ha_client=_ExplodingHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="ctrl-boom", device_id=KNOWN_DEVICE_ID),
            )
    assert status == 200 and data is not None
    assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
    logs = "\n".join(r.getMessage() for r in caplog.records)
    assert "outcome=ha_network agent=control" in logs
    assert "boom SECRET" not in logs


async def test_control_empty_speech_returns_timeout_and_logs_invalid_response(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    class _EmptySpeechHA:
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
            return ConversationResult(
                speech="", conversation_id="c-empty", response_type="action_done"
            )

    clock = FakeClock()
    cfg = make_test_config()
    app = create_app(
        cfg,
        ha_client=_EmptySpeechHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="ctrl-empty", device_id=KNOWN_DEVICE_ID),
            )
    assert status == 200 and data is not None
    assert data["response"]["outputSpeech"]["text"] == ES.tiempo_agotado_control
    logs = "\n".join(r.getMessage() for r in caplog.records)
    assert "outcome=ha_invalid_response agent=control" in logs


async def test_chat_empty_speech_returns_ha_error_and_logs_invalid_response(
    pki: TestPKI, caplog: pytest.LogCaptureFixture
) -> None:
    class _EmptySpeechHA:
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
                speech="", conversation_id="c-empty", response_type="action_done"
            )

    clock = FakeClock()
    cfg = make_test_config()
    app = create_app(
        cfg,
        ha_client=_EmptySpeechHA(),  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        with caplog.at_level(logging.INFO, logger="skill_voz"):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(request_id="chat-empty", device_id=UNKNOWN_DEVICE_ID),
            )
    assert status == 200 and data is not None
    assert data["response"]["outputSpeech"]["text"] == ES.error_ha
    logs = "\n".join(r.getMessage() for r in caplog.records)
    assert "outcome=ha_invalid_response agent=chat" in logs


async def test_control_cancelled_after_decision_keeps_session(
    pki: TestPKI,
) -> None:
    class _CancelAfterDecisionResult:
        conversation_id = "c-kept"
        targets_failed: tuple[str, ...] = ()

        def __init__(self, loop: asyncio.AbstractEventLoop) -> None:
            self._loop = loop
            self._cancel_scheduled = False

        @property
        def speech(self) -> str:
            if not self._cancel_scheduled:
                self._cancel_scheduled = True
                task = asyncio.current_task()
                assert task is not None
                self._loop.call_soon(task.cancel)
            return "Primero listo."

    class _CancelAfterDecisionHA:
        def __init__(self, loop: asyncio.AbstractEventLoop) -> None:
            self._loop = loop
            self.calls: list[str | None] = []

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
        ) -> Any:
            del text, agent_id, timeout
            self.calls.append(conversation_id)
            if len(self.calls) == 1:
                return _CancelAfterDecisionResult(self._loop)
            return ConversationResult(
                speech="Segundo listo.", conversation_id="c-second", response_type="action_done"
            )

    loop = asyncio.get_running_loop()
    ha = _CancelAfterDecisionHA(loop)
    clock = FakeClock()
    cfg = make_test_config()
    app = create_app(
        cfg,
        ha_client=ha,  # type: ignore[arg-type]
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    async with TestClient(TestServer(app)) as client:
        try:
            await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id="cancel-after-decision",
                    session_id="sess-cancel-after",
                    device_id=KNOWN_DEVICE_ID,
                ),
            )
        except (aiohttp.ClientError, asyncio.TimeoutError):
            pass
        await asyncio.sleep(0.02)

        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="after-cancel-after-decision",
                session_id="sess-cancel-after",
                device_id=KNOWN_DEVICE_ID,
            ),
        )
        assert status == 200 and data is not None
        assert data["response"]["outputSpeech"]["text"] == "Segundo listo."
        assert ha.calls == [None, "c-kept"]


@pytest.mark.parametrize(
    "cert_url",
    ["https://[", "https://[x]/echo.api/a", "//[::1/echo.api/secreto"],
)
async def test_malformed_cert_url_is_rejected_with_400_and_not_logged(
    pki: TestPKI, caplog: pytest.LogCaptureFixture, cert_url: str
) -> None:
    client, ha_server, _, clk = await _start_stack(pki)
    try:
        raw, headers = sign_request(make_envelope(timestamp=clk.now()), pki.leaf_key)
        headers["SignatureCertChainUrl"] = cert_url
        with caplog.at_level(logging.DEBUG):
            resp = await client.post(TEST_ENDPOINT_PATH, data=raw, headers=headers)
            assert resp.status == 400
            assert await resp.text() == ""
        assert "outcome=rejected:invalid_cert_url" in caplog.text
        assert cert_url not in caplog.text
        assert "Traceback" not in caplog.text
    finally:
        await _stop_stack(client, ha_server)


# Without zstd support aiohttp answers 400 by itself, before the skill sees the request.
_ZSTD = ["zstd"] if getattr(compression_utils, "HAS_ZSTD", False) else []


@pytest.mark.parametrize("encoding", ["gzip", "deflate", *_ZSTD])
async def test_body_that_does_not_match_its_content_encoding_is_rejected_with_400(
    pki: TestPKI, caplog: pytest.LogCaptureFixture, encoding: str
) -> None:
    client, ha_server, _, _ = await _start_stack(pki)
    try:
        with caplog.at_level(logging.INFO):
            resp = await client.post(
                TEST_ENDPOINT_PATH,
                data=b"SECRETO sin comprimir",
                headers={"Content-Encoding": encoding},
            )
            assert resp.status == 400
            assert await resp.text() == ""
            assert resp.headers.get("Connection") == "close"
        assert "outcome=rejected:body_read_error" in caplog.text
        assert "SECRETO" not in caplog.text
        assert "Traceback" not in caplog.text
    finally:
        await _stop_stack(client, ha_server)
