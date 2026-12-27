"""An Echo-like media_player stub for the Bluetooth source proof.

It exposes a source list (the paired Bluetooth devices) and supports
media_player.select_source, recording every call in the same shared list the
webOS stub uses so the proof can check call order.
"""

from __future__ import annotations

from homeassistant.components.media_player import (
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
)
from homeassistant.const import STATE_ON
from homeassistant.exceptions import HomeAssistantError

from custom_components.webostv.state import CALLS


def _record(entity_id: str, service: str, **extra) -> None:
    CALLS.append({"service": service, "data": {"entity_id": entity_id, **extra}})


async def async_setup_platform(
    hass, config, async_add_entities, discovery_info=None
) -> None:
    """Add the single stub Echo and its helpers."""
    entity = StubEcho()
    async_add_entities([entity])

    if hass.services.has_service("echo", "stub_set"):
        return

    async def stub_set(call) -> None:
        entity.apply(dict(call.data))

    async def stub_reset(call) -> None:
        CALLS.clear()

    hass.services.async_register("echo", "stub_set", stub_set)
    hass.services.async_register("echo", "stub_reset", stub_reset)


class StubEcho(MediaPlayerEntity):
    """A fake Echo whose Bluetooth source can be selected by a script."""

    _attr_name = "Echo"
    _attr_unique_id = "stub_echo"
    _attr_should_poll = False
    _attr_supported_features = MediaPlayerEntityFeature.SELECT_SOURCE
    _attr_state = STATE_ON

    def __init__(self) -> None:
        self._attr_source_list = ["TV", "LG TV[Tele]", "Phone"]
        self._attr_source = "TV"
        self.fail_select = False

    def apply(self, data: dict) -> None:
        if "source_list" in data:
            self._attr_source_list = list(data["source_list"])
        if "source" in data:
            self._attr_source = data["source"]
        if "fail_select" in data:
            self.fail_select = bool(data["fail_select"])
        self.async_write_ha_state()

    async def async_select_source(self, source: str) -> None:
        _record(self.entity_id, "media_player.select_source", source=source)
        if self.fail_select:
            raise HomeAssistantError("no se pudo conectar el altavoz")
        self._attr_source = source
        self.async_write_ha_state()
