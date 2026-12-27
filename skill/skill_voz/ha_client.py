"""Async Home Assistant REST client for conversation, control flag, and aviso push."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
import re
from typing import Any

import aiohttp

from .config import HomeAssistantConfig

_AVISO_SERVICE_PATH = "/api/services/script/turn_on"
_AVISO_ENTITY_ID = "script.asistente_aviso"
_ENTITY_ID_RE = re.compile(
    r"^(?!.+__)(?!_)[a-z0-9_]+(?<!_)\.(?!_)[a-z0-9_]+(?<!_)\Z"
)
_MAX_TARGETS = 10
_MAX_AVISO_TEXT_CHARS = 500
_SERVICE_NAME_RE = re.compile(r"^[a-z][a-z0-9_]{0,63}$")
_ALLOWED_SERVICES = frozenset({("script", "turn_on")})


class HAError(Exception):
    """Raised when a Home Assistant API call fails or times out."""

    def __init__(self, kind: str) -> None:
        super().__init__(kind)
        self.kind = kind


@dataclass(frozen=True)
class ConversationResult:
    """Structured result from POST /api/conversation/process.

    Note: for LLM conversation agents, Home Assistant Core returns only the
    last intent tool's targets (``tool_results[-1].original``) in
    ``response.data.success`` / ``response.data.failed``.
    """

    speech: str
    conversation_id: str | None
    response_type: str | None = None
    error_code: str | None = None
    targets_success: tuple[str, ...] = ()
    targets_failed: tuple[str, ...] = ()


class HomeAssistantClient:
    """Minimal Home Assistant client restricted to three allow-listed routes."""

    def __init__(
        self,
        config: HomeAssistantConfig,
        session: aiohttp.ClientSession,
    ) -> None:
        self._base_url = config.url
        self._token = config.token
        self._control_flag_entity = config.control_flag_entity
        self._language = config.language
        self._session = session

    def _auth_headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self._token}"}

    async def is_control_enabled(self, *, timeout: float) -> bool:
        """Return True only when HA reports the control flag entity state as 'on'."""
        if timeout <= 0:
            return False
        url = f"{self._base_url}/api/states/{self._control_flag_entity}"
        try:
            async with self._session.get(
                url,
                headers=self._auth_headers(),
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout),
            ) as resp:
                if resp.status != 200:
                    return False
                data: Any = await resp.json()
        except (TimeoutError, aiohttp.ClientError, ValueError):
            return False
        return isinstance(data, dict) and data.get("state") == "on"

    async def process_conversation(
        self,
        *,
        text: str,
        agent_id: str,
        conversation_id: str | None,
        timeout: float,
    ) -> ConversationResult:
        """Call POST /api/conversation/process once without retries."""
        payload: dict[str, Any] = {
            "text": text,
            "language": self._language,
            "agent_id": agent_id,
        }
        if conversation_id:
            payload["conversation_id"] = conversation_id

        data = await self._post(
            "/api/conversation/process", payload, timeout=timeout, read_json=True
        )

        speech = _extract_speech(data)
        response_type, error_code, targets_success, targets_failed = _extract_response_meta(data)
        if not speech:
            if response_type == "error" and error_code == "no_intent_match":
                speech = ""
            else:
                raise HAError("invalid_response")
        new_conv_id = data.get("conversation_id")
        if not isinstance(new_conv_id, str) or not new_conv_id:
            new_conv_id = None
        return ConversationResult(
            speech=speech,
            conversation_id=new_conv_id,
            response_type=response_type,
            error_code=error_code,
            targets_success=targets_success,
            targets_failed=targets_failed,
        )

    async def notify_outcome(
        self,
        *,
        desenlace: str,
        objetivos: Sequence[str],
        fallidos: Sequence[str],
        texto: str,
        inicio: str,
        timeout: float,
    ) -> None:
        """Invoke fixed script.asistente_aviso via POST /api/services/script/turn_on once."""
        clean_objetivos = _sanitize_entity_ids(objetivos)
        clean_fallidos = _sanitize_entity_ids(fallidos)
        clean_texto = _clamp_aviso_text(texto) if desenlace == "listo" else ""

        payload = {
            "entity_id": _AVISO_ENTITY_ID,
            "variables": {
                "desenlace": desenlace,
                "objetivos": clean_objetivos,
                "fallidos": clean_fallidos,
                "texto": clean_texto,
                "inicio": inicio,
            },
        }
        await self._post(_AVISO_SERVICE_PATH, payload, timeout=timeout)

    async def call_service(
        self,
        domain: str,
        service: str,
        data: dict[str, Any],
        *,
        timeout: float,
    ) -> None:
        """POST one allow-listed service. The caller builds the body."""
        if (
            not _SERVICE_NAME_RE.fullmatch(domain)
            or not _SERVICE_NAME_RE.fullmatch(service)
            or (domain, service) not in _ALLOWED_SERVICES
        ):
            raise HAError("invalid_request")
        if not isinstance(data, dict):
            raise HAError("invalid_request")
        entity_id = data.get("entity_id")
        if entity_id is not None:
            if not isinstance(entity_id, str) or not _ENTITY_ID_RE.fullmatch(entity_id):
                raise HAError("invalid_request")
        if timeout <= 0:
            raise HAError("timeout")
        await self._post(
            f"/api/services/{domain}/{service}", data, timeout=timeout
        )

    async def _post(
        self,
        path: str,
        payload: dict[str, Any],
        *,
        timeout: float,
        read_json: bool = False,
    ) -> Any:
        """POST once without retries and map every failure to HAError.

        Return the decoded body when ``read_json`` is set, otherwise None.
        """
        if timeout <= 0:
            raise HAError("timeout")

        try:
            async with self._session.post(
                f"{self._base_url}{path}",
                headers=self._auth_headers(),
                json=payload,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout),
            ) as resp:
                if resp.status in (401, 403):
                    raise HAError("auth")
                if resp.status != 200:
                    raise HAError("http_error")
                if not read_json:
                    return None
                try:
                    return await resp.json()
                except (aiohttp.ContentTypeError, ValueError) as exc:
                    raise HAError("invalid_response") from exc
        except HAError:
            raise
        except TimeoutError as exc:
            raise HAError("timeout") from exc
        except aiohttp.ClientConnectorError as exc:
            raise HAError("connect") from exc
        except aiohttp.ClientError as exc:
            raise HAError("network") from exc


def _sanitize_entity_ids(raw_ids: Sequence[Any]) -> list[str]:
    seen: set[str] = set()
    cleaned: list[str] = []
    for item in raw_ids:
        if not isinstance(item, str):
            continue
        if not _ENTITY_ID_RE.fullmatch(item):
            continue
        if item in seen:
            continue
        seen.add(item)
        cleaned.append(item)
        if len(cleaned) >= _MAX_TARGETS:
            break
    return cleaned


def _extract_entity_targets(raw_list: Any) -> tuple[str, ...]:
    if not isinstance(raw_list, list):
        return ()
    candidates = [
        item.get("id")
        for item in raw_list
        if isinstance(item, dict) and item.get("type") == "entity"
    ]
    return tuple(_sanitize_entity_ids(candidates))


def _extract_response_meta(
    data: Any,
) -> tuple[str | None, str | None, tuple[str, ...], tuple[str, ...]]:
    if not isinstance(data, dict):
        return None, None, (), ()
    response = data.get("response")
    if not isinstance(response, dict):
        return None, None, (), ()
    raw_rt = response.get("response_type")
    response_type = raw_rt if isinstance(raw_rt, str) and raw_rt else None
    resp_data = response.get("data")
    if not isinstance(resp_data, dict):
        return response_type, None, (), ()
    raw_code = resp_data.get("code")
    error_code = raw_code if isinstance(raw_code, str) and raw_code else None
    targets_success = _extract_entity_targets(resp_data.get("success"))
    targets_failed = _extract_entity_targets(resp_data.get("failed"))
    return response_type, error_code, targets_success, targets_failed


def _clamp_aviso_text(text: str) -> str:
    stripped = text.strip()
    if len(stripped) <= _MAX_AVISO_TEXT_CHARS:
        return stripped
    return stripped[: _MAX_AVISO_TEXT_CHARS - 1].rstrip() + "…"


def _extract_speech(data: Any) -> str | None:
    if not isinstance(data, dict):
        return None
    response = data.get("response")
    if not isinstance(response, dict):
        return None
    speech_block = response.get("speech")
    if not isinstance(speech_block, dict):
        return None
    plain = speech_block.get("plain")
    if not isinstance(plain, dict):
        return None
    text = plain.get("speech")
    if isinstance(text, str) and text.strip():
        return text.strip()
    return None
