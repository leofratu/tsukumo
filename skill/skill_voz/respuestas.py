"""Alexa response builders and request envelope extractors."""

from __future__ import annotations

from typing import Any

from aiohttp import web

_MAX_SPEECH_CHARS = 7500


def _clamp_speech(text: str, max_chars: int = _MAX_SPEECH_CHARS) -> str:
    if len(text) <= max_chars:
        return text
    return text[: max_chars - 1].rstrip() + "…"


def alexa_response(
    text: str,
    *,
    end_session: bool = False,
    reprompt: str | None = None,
) -> web.Response:
    """Build a minimal Alexa JSON PlainText response."""
    response_body: dict[str, Any] = {
        "outputSpeech": {"type": "PlainText", "text": _clamp_speech(text)},
        "shouldEndSession": end_session,
    }
    if reprompt and not end_session:
        response_body["reprompt"] = {
            "outputSpeech": {"type": "PlainText", "text": _clamp_speech(reprompt)}
        }
    return web.json_response({"version": "1.0", "response": response_body})


def alexa_empty_response() -> web.Response:
    """Build the minimal valid JSON body Alexa needs to close silently.

    Alexa treats an HTTP 200 with an empty body as an error and the Echo says
    "Hubo un problema con la respuesta de la skill". A JSON envelope with an
    empty ``response`` object (and no ``outputSpeech``) closes without speech.
    """
    return web.json_response({"version": "1.0", "response": {}})


def _extract_session_id(envelope: dict[str, Any]) -> str | None:
    session = envelope.get("session")
    if isinstance(session, dict):
        sid = session.get("sessionId")
        if isinstance(sid, str) and sid:
            return sid
    return None


def _extract_device_id(envelope: dict[str, Any]) -> str | None:
    context = envelope.get("context")
    if isinstance(context, dict):
        system = context.get("System")
        if isinstance(system, dict):
            device = system.get("device")
            if isinstance(device, dict):
                did = device.get("deviceId")
                if isinstance(did, str) and did:
                    return did
    return None


def _extract_slot_value(intent: dict[str, Any], slot_name: str) -> str | None:
    slots = intent.get("slots")
    if not isinstance(slots, dict):
        return None
    slot = slots.get(slot_name)
    if not isinstance(slot, dict):
        return None
    value = slot.get("value")
    if isinstance(value, str) and value.strip():
        return value.strip()
    return None


def _extract_alexa_api_credentials(envelope: dict[str, Any]) -> tuple[str | None, str | None]:
    context = envelope.get("context")
    if not isinstance(context, dict):
        return None, None
    system = context.get("System")
    if not isinstance(system, dict):
        return None, None
    endpoint = system.get("apiEndpoint")
    token = system.get("apiAccessToken")
    ep_str = endpoint if isinstance(endpoint, str) and endpoint else None
    tok_str = token if isinstance(token, str) and token else None
    return ep_str, tok_str
