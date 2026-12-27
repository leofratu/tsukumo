"""Error-path tests for the Home Assistant REST client."""

from __future__ import annotations

from typing import Any

import aiohttp
from aiohttp.client_reqrep import ConnectionKey
import pytest

from skill_voz.ha_client import (
    HAError,
    HomeAssistantClient,
    _extract_response_meta,
)

from .conftest import make_test_config


class _FakeResponse:
    def __init__(self, *, status: int = 200, payload: Any = None) -> None:
        self.status = status
        self._payload = payload

    async def __aenter__(self) -> "_FakeResponse":
        return self

    async def __aexit__(self, *exc_info: object) -> bool:
        return False

    async def json(self) -> Any:
        if isinstance(self._payload, Exception):
            raise self._payload
        return self._payload


class _Request:
    def __init__(self, response: _FakeResponse, error: Exception | None) -> None:
        self._response = response
        self._error = error

    async def __aenter__(self) -> _FakeResponse:
        if self._error is not None:
            raise self._error
        return self._response

    async def __aexit__(self, *exc_info: object) -> bool:
        return False


class _FakeSession:
    def __init__(
        self, *, response: _FakeResponse | None = None, error: Exception | None = None
    ) -> None:
        self._response = response or _FakeResponse()
        self._error = error
        self.post_calls = 0
        self.posts: list[tuple[Any, Any]] = []

    def get(self, *args: Any, **kwargs: Any) -> _Request:
        return _Request(self._response, self._error)

    def post(self, *args: Any, **kwargs: Any) -> _Request:
        self.post_calls += 1
        self.posts.append((args[0], kwargs.get("json")))
        return _Request(self._response, self._error)


def _client(*, session: _FakeSession | None = None) -> HomeAssistantClient:
    config = make_test_config().home_assistant
    return HomeAssistantClient(config, session or _FakeSession())


async def test_process_conversation_rejects_empty_speech() -> None:
    payload = {"response": {"speech": {}, "response_type": "action_done"}}
    client = _client(session=_FakeSession(response=_FakeResponse(payload=payload)))
    with pytest.raises(HAError, match="invalid_response"):
        await client.process_conversation(
            text="hola",
            agent_id="conversation.jarvis_chat",
            conversation_id=None,
            timeout=1.0,
        )


async def test_notify_outcome_network_failure_is_reported() -> None:
    client = _client(
        session=_FakeSession(error=aiohttp.ClientError("boom"))
    )
    with pytest.raises(HAError, match="network"):
        await client.notify_outcome(
            desenlace="listo",
            objetivos=(),
            fallidos=(),
            texto="listo",
            inicio="2024-01-01T00:00:00Z",
            timeout=1.0,
        )


async def test_call_service_rejects_domain_outside_allowlist() -> None:
    session = _FakeSession()
    client = _client(session=session)
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service("light", "turn_on", {}, timeout=1.0)
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service("script", "turn_off", {}, timeout=1.0)
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service("Script", "turn_on", {}, timeout=1.0)
    assert session.posts == []


async def test_call_service_without_entity_id_posts_the_payload() -> None:
    session = _FakeSession(response=_FakeResponse(status=200))
    client = _client(session=session)
    await client.call_service("script", "turn_on", {"foo": "bar"}, timeout=1.0)
    assert session.posts == [
        (
            "http://127.0.0.1:8123/api/services/script/turn_on",
            {"foo": "bar"},
        )
    ]


async def test_call_service_rejects_non_string_entity_id() -> None:
    client = _client()
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service(
            "script", "turn_on", {"entity_id": 5}, timeout=1.0
        )


async def test_call_service_rejects_malformed_entity_id() -> None:
    client = _client()
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service(
            "script", "turn_on", {"entity_id": "not an id"}, timeout=1.0
        )
    with pytest.raises(HAError, match="invalid_request"):
        await client.call_service("script", "turn_on", [], timeout=1.0)


async def test_call_service_rejects_non_positive_timeout() -> None:
    client = _client()
    with pytest.raises(HAError, match="timeout"):
        await client.call_service("script", "turn_on", {}, timeout=0.0)


async def test_call_service_maps_auth_status() -> None:
    client = _client(session=_FakeSession(response=_FakeResponse(status=401)))
    with pytest.raises(HAError, match="auth"):
        await client.call_service("script", "turn_on", {}, timeout=1.0)


@pytest.mark.parametrize(
    ("error", "kind"),
    [
        (TimeoutError(), "timeout"),
        (aiohttp.ClientConnectorError(None, OSError("connect")), "connect"),
        (aiohttp.ClientError("boom"), "network"),
    ],
)
async def test_call_service_maps_transport_errors(
    error: Exception, kind: str
) -> None:
    client = _client(session=_FakeSession(error=error))
    with pytest.raises(HAError, match=kind):
        await client.call_service("script", "turn_on", {}, timeout=1.0)


@pytest.mark.parametrize("payload", [[], {"response": 5}])
def test_extract_response_meta_ignores_non_mappings(payload: Any) -> None:
    assert _extract_response_meta(payload) == (None, None, (), ())


async def _call_process(client: HomeAssistantClient, timeout: float) -> None:
    await client.process_conversation(
        text="hola",
        agent_id="conversation.jarvis_chat",
        conversation_id=None,
        timeout=timeout,
    )


async def _call_notify(client: HomeAssistantClient, timeout: float) -> None:
    await client.notify_outcome(
        desenlace="listo",
        objetivos=(),
        fallidos=(),
        texto="listo",
        inicio="2024-01-01T00:00:00Z",
        timeout=timeout,
    )


_POST_METHODS = pytest.mark.parametrize(
    "call", [_call_process, _call_notify], ids=["process", "notify"]
)


def _connector_error() -> aiohttp.ClientConnectorError:
    key = ConnectionKey("ha.invalid", 8123, False, True, None, None, None)
    return aiohttp.ClientConnectorError(key, OSError("refused"))


@_POST_METHODS
@pytest.mark.parametrize(
    ("status", "kind"),
    [(401, "auth"), (403, "auth"), (302, "http_error"), (201, "http_error"), (500, "http_error")],
)
async def test_post_status_maps_to_kind_without_retry(call: Any, status: int, kind: str) -> None:
    session = _FakeSession(response=_FakeResponse(status=status))
    with pytest.raises(HAError) as caught:
        await call(_client(session=session), 1.0)
    assert caught.value.kind == kind
    assert session.post_calls == 1


@_POST_METHODS
@pytest.mark.parametrize(
    ("error", "kind"),
    [
        (TimeoutError(), "timeout"),
        (aiohttp.ServerTimeoutError(), "timeout"),
        (_connector_error(), "connect"),
        (aiohttp.ServerDisconnectedError(), "network"),
        (aiohttp.ClientError(), "network"),
    ],
    ids=["timeout", "server_timeout", "connector", "disconnected", "client_error"],
)
async def test_post_exception_maps_to_kind_without_retry(
    call: Any, error: Exception, kind: str
) -> None:
    session = _FakeSession(error=error)
    with pytest.raises(HAError) as caught:
        await call(_client(session=session), 1.0)
    assert caught.value.kind == kind
    assert caught.value.__cause__ is error
    assert session.post_calls == 1


@_POST_METHODS
async def test_post_without_time_left_does_not_call(call: Any) -> None:
    session = _FakeSession()
    with pytest.raises(HAError) as caught:
        await call(_client(session=session), 0.0)
    assert caught.value.kind == "timeout"
    assert session.post_calls == 0


@pytest.mark.parametrize(
    ("error", "kind"),
    [
        (ValueError("bad json"), "invalid_response"),
        (aiohttp.ContentTypeError(None, ()), "invalid_response"),
        (TimeoutError(), "timeout"),
        (aiohttp.ClientPayloadError(), "network"),
    ],
    ids=["value_error", "content_type", "timeout", "payload"],
)
async def test_process_conversation_body_errors(error: Exception, kind: str) -> None:
    session = _FakeSession(response=_FakeResponse(payload=error))
    with pytest.raises(HAError) as caught:
        await _call_process(_client(session=session), 1.0)
    assert caught.value.kind == kind
    assert session.post_calls == 1


async def test_notify_outcome_ignores_the_body() -> None:
    session = _FakeSession(response=_FakeResponse(payload=ValueError("bad json")))
    await _call_notify(_client(session=session), 1.0)
    assert session.post_calls == 1
