"""Direct tests for the server's envelope helpers and SessionStore branches."""

from __future__ import annotations

from datetime import datetime, timezone
import json

from skill_voz.respuestas import (
    _extract_alexa_api_credentials,
    _extract_device_id,
    _extract_session_id,
    _extract_slot_value,
    alexa_response,
)
from skill_voz.server import _utc_now
from skill_voz.sesiones import SessionStore

from .conftest import FakeClock


def test_extract_session_id_handles_missing_and_invalid_session() -> None:
    assert _extract_session_id({}) is None
    assert _extract_session_id({"session": {}}) is None
    assert _extract_session_id({"session": {"sessionId": "sess-1"}}) == "sess-1"


def test_extract_device_id_handles_missing_and_invalid_context() -> None:
    assert _extract_device_id({}) is None
    assert _extract_device_id({"context": {}}) is None
    assert _extract_device_id({"context": {"System": {}}}) is None
    assert _extract_device_id({"context": {"System": {"device": {}}}}) is None
    assert (
        _extract_device_id(
            {"context": {"System": {"device": {"deviceId": "dev-1"}}}}
        )
        == "dev-1"
    )


def test_extract_slot_value_handles_missing_and_invalid_slots() -> None:
    assert _extract_slot_value({"slots": "nope"}, "query") is None
    assert _extract_slot_value({"slots": {}}, "query") is None
    assert _extract_slot_value(
        {"slots": {"query": {"value": 5}}}, "query"
    ) is None
    assert (
        _extract_slot_value({"slots": {"query": {"value": " hola "}}}, "query")
        == "hola"
    )


def test_extract_alexa_api_credentials_handles_missing_context() -> None:
    assert _extract_alexa_api_credentials({}) == (None, None)
    assert _extract_alexa_api_credentials({"context": {}}) == (None, None)
    assert _extract_alexa_api_credentials(
        {
            "context": {
                "System": {
                    "apiEndpoint": "https://api.example",
                    "apiAccessToken": "tok",
                }
            }
        }
    ) == ("https://api.example", "tok")


def test_session_store_ignores_empty_conversation_id() -> None:
    store = SessionStore()
    store.set("sess-1", "agent", "")
    assert store.get("sess-1", "agent") is None


def test_delete_session_removes_only_that_session() -> None:
    store = SessionStore()
    store.set("sess-1", "agent", "conv-1")
    store.set("sess-2", "agent", "conv-2")
    store.delete_session("sess-1")
    assert store.get("sess-1", "agent") is None
    assert store.get("sess-2", "agent") == "conv-2"


def test_delete_context_scopes() -> None:
    store = SessionStore()
    store.set("sess-1", "agent", "conv-1", device_id="dev-1")
    store.set("sess-1", "agent", "conv-2")
    store.delete_context("sess-1")
    assert store.get("sess-1", "agent", device_id="dev-1") == "conv-1"
    assert store.get("sess-1", "agent") is None

    store.delete_context(None, "dev-1")
    assert store.get("sess-1", "agent", device_id="dev-1") is None

    store.set("sess-1", "agent", "conv-3")
    store.delete_context(None, None)
    assert store.get("sess-1", "agent") == "conv-3"


def test_utc_now_returns_aware_utc_timestamp() -> None:
    before = datetime.now(timezone.utc)
    now = _utc_now()
    after = datetime.now(timezone.utc)
    assert now.tzinfo is timezone.utc
    assert before <= now <= after


def test_alexa_response_truncates_long_speech_and_reprompt() -> None:
    response = alexa_response("a" * 7501, reprompt="b" * 7501)
    body = json.loads(response.body)["response"]
    assert body["outputSpeech"]["text"] == "a" * 7499 + "…"
    assert body["reprompt"]["outputSpeech"]["text"] == "b" * 7499 + "…"


def test_session_store_get_slides_the_expiry() -> None:
    clock = FakeClock()
    store = SessionStore(context_ttl_seconds=300, mono_fn=clock.monotonic)
    store.set("sess-1", "agent", "conv-1", device_id="dev-1")

    clock.advance(200)
    assert store.get("sess-1", "agent", device_id="dev-1") == "conv-1"
    # 400 s after set, 200 s after the last read: still alive.
    clock.advance(200)
    assert store.get("sess-1", "agent", device_id="dev-1") == "conv-1"

    clock.advance(300)
    assert store.get("sess-1", "agent", device_id="dev-1") is None


def test_alexa_response_omits_reprompt_when_it_closes_the_session() -> None:
    response = alexa_response("chao", end_session=True, reprompt="¿sigues ahí?")
    body = json.loads(response.body)["response"]
    assert body["shouldEndSession"] is True
    assert "reprompt" not in body
