"""Constants for the TCL infrared integration."""

from __future__ import annotations

from homeassistant.components.climate import HVACMode

DOMAIN = "tcl_infrared"

CONF_NAME = "name"
CONF_INFRARED_EMITTER_ENTITY_ID = "infrared_emitter_entity_id"

DEFAULT_TEMPERATURE = 24
DEFAULT_FAN_MODE = "auto"

HVAC_MODES = [
    HVACMode.OFF,
    HVACMode.HEAT,
    HVACMode.COOL,
    HVACMode.DRY,
    HVACMode.FAN_ONLY,
    HVACMode.AUTO,
]

FAN_MODES = ["auto", "low", "medium", "high"]
