"""A second media_player from another integration, to test target validation."""

from __future__ import annotations

from homeassistant.components.media_player import MediaPlayerEntity
from homeassistant.const import STATE_ON


async def async_setup_platform(
    hass, config, async_add_entities, discovery_info=None
) -> None:
    """Add the other-integration TV."""
    async_add_entities([OtherTv()])


class OtherTv(MediaPlayerEntity):
    """A minimal media_player not provided by webostv."""

    _attr_name = "Other TV"
    _attr_unique_id = "other_tv"
    _attr_should_poll = False
    _attr_state = STATE_ON
