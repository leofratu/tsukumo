"""Bounded in-memory store of HA conversation ids per Echo or Alexa session."""

from __future__ import annotations

from collections import OrderedDict
from collections.abc import Callable
import time


class SessionStore:
    """Bounded in-memory map of (device or Alexa sessionId, agent_id) -> HA conversation_id.

    When the request carries an Alexa ``deviceId`` the key is the Echo, so a
    new Alexa session from the same Echo keeps the conversation alive for
    ``context_ttl_seconds``. Without a device id it falls back to the
    ``sessionId`` and the shorter ``session_ttl_seconds``.
    """

    def __init__(
        self,
        *,
        ttl_seconds: int = 600,
        context_ttl_seconds: int = 300,
        max_entries: int = 256,
        mono_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self._session_ttl = float(ttl_seconds)
        self._context_ttl = float(context_ttl_seconds)
        self._max_entries = max_entries
        self._mono_fn = mono_fn
        self._entries: OrderedDict[tuple[str, str], tuple[str, float, float]] = OrderedDict()

    def _prune(self, now_mono: float) -> None:
        expired = [
            key
            for key, (_, updated, ttl) in self._entries.items()
            if updated <= now_mono - ttl
        ]
        for key in expired:
            del self._entries[key]

    def _scope(self, session_id: str | None, device_id: str | None) -> tuple[str, float] | None:
        if device_id:
            return f"device:{device_id}", self._context_ttl
        if session_id:
            return f"session:{session_id}", self._session_ttl
        return None

    def get(
        self, session_id: str | None, agent_id: str, device_id: str | None = None
    ) -> str | None:
        scope = self._scope(session_id, device_id)
        if scope is None:
            return None
        scope_key, ttl = scope
        now_mono = self._mono_fn()
        self._prune(now_mono)
        key = (scope_key, agent_id)
        item = self._entries.get(key)
        if item is None:
            return None
        conv_id = item[0]
        self._entries.move_to_end(key)
        self._entries[key] = (conv_id, now_mono, ttl)
        return conv_id

    def set(
        self,
        session_id: str | None,
        agent_id: str,
        conversation_id: str | None,
        device_id: str | None = None,
    ) -> None:
        if not conversation_id:
            return
        scope = self._scope(session_id, device_id)
        if scope is None:
            return
        scope_key, ttl = scope
        now_mono = self._mono_fn()
        self._prune(now_mono)
        key = (scope_key, agent_id)
        self._entries[key] = (conversation_id, now_mono, ttl)
        self._entries.move_to_end(key)
        while len(self._entries) > self._max_entries:
            self._entries.popitem(last=False)

    def delete_session(self, session_id: str | None) -> None:
        if not session_id:
            return
        scopes = {f"session:{session_id}"}
        keys = [key for key in self._entries if key[0] in scopes]
        for key in keys:
            del self._entries[key]

    def delete_context(self, session_id: str | None, device_id: str | None = None) -> None:
        scopes: set[str] = set()
        if device_id:
            scopes.add(f"device:{device_id}")
        if session_id:
            scopes.add(f"session:{session_id}")
        if not scopes:
            return
        keys = [key for key in self._entries if key[0] in scopes]
        for key in keys:
            del self._entries[key]
