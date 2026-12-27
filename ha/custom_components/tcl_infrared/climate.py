"""Climate entity for a TCL air conditioner driven by an infrared emitter."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from typing import Any

from homeassistant.components.climate import (
    ATTR_FAN_MODE,
    ATTR_HVAC_MODE,
    FAN_AUTO,
    FAN_HIGH,
    FAN_LOW,
    FAN_MEDIUM,
    ClimateEntity,
    ClimateEntityFeature,
    HVACMode,
)
from homeassistant.components.infrared import InfraredEmitterConsumerEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import (
    ATTR_TEMPERATURE,
    STATE_UNAVAILABLE,
    STATE_UNKNOWN,
    UnitOfTemperature,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback
from homeassistant.helpers.restore_state import ExtraStoredData, RestoreEntity

from .command import MAX_TEMP, MIN_TEMP, TclCommand, TclFan, TclMode
from .const import (
    CONF_INFRARED_EMITTER_ENTITY_ID,
    DEFAULT_FAN_MODE,
    DEFAULT_TEMPERATURE,
    FAN_MODES,
    HVAC_MODES,
)
from .entity import TclInfraredEntity

PARALLEL_UPDATES = 1

# 2026.12 renamed the target temperature attributes to their native names. The
# integration targets that version but the same tests run against 2026.10, where
# only the old names exist.
_HAS_NATIVE_TEMPERATURE = hasattr(ClimateEntity, "native_target_temperature")
_TARGET_TEMPERATURE_ATTR = (
    "_attr_native_target_temperature"
    if _HAS_NATIVE_TEMPERATURE
    else "_attr_target_temperature"
)

HA_MODE_TO_TCL: dict[HVACMode, TclMode] = {
    HVACMode.HEAT: TclMode.HEAT,
    HVACMode.COOL: TclMode.COOL,
    HVACMode.DRY: TclMode.DRY,
    HVACMode.FAN_ONLY: TclMode.FAN_ONLY,
    HVACMode.AUTO: TclMode.AUTO,
}
HA_FAN_TO_TCL: dict[str, TclFan] = {
    FAN_AUTO: TclFan.AUTO,
    FAN_LOW: TclFan.LOW,
    FAN_MEDIUM: TclFan.MEDIUM,
    FAN_HIGH: TclFan.HIGH,
}


@dataclass
class TclExtraStoredData(ExtraStoredData):
    """Extra data restored with the entity.

    The visible state is only off, so the last mode the unit was actively in has
    to be stored separately to power it back on with the same mode.
    """

    last_active_hvac_mode: str

    def as_dict(self) -> dict[str, Any]:
        """Return a serializable representation."""
        return {"last_active_hvac_mode": self.last_active_hvac_mode}


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up the climate entity from a config entry."""
    async_add_entities(
        [TclClimateEntity(entry, entry.data[CONF_INFRARED_EMITTER_ENTITY_ID])]
    )


class TclClimateEntity(
    TclInfraredEntity,
    InfraredEmitterConsumerEntity,
    ClimateEntity,
    RestoreEntity,
):
    """A TCL air conditioner controlled through an infrared emitter."""

    _attr_name = None
    _attr_should_poll = False
    _attr_assumed_state = True
    if _HAS_NATIVE_TEMPERATURE:
        _attr_native_temperature_unit = UnitOfTemperature.CELSIUS
    else:
        _attr_temperature_unit = UnitOfTemperature.CELSIUS
    _attr_target_temperature_step = 1.0
    _attr_min_temp = float(MIN_TEMP)
    _attr_max_temp = float(MAX_TEMP)
    _attr_supported_features = (
        ClimateEntityFeature.TARGET_TEMPERATURE
        | ClimateEntityFeature.FAN_MODE
        | ClimateEntityFeature.TURN_ON
        | ClimateEntityFeature.TURN_OFF
    )

    def __init__(self, entry: ConfigEntry, emitter_entity_id: str) -> None:
        """Initialize the entity with its defaults."""
        super().__init__(entry)
        self._infrared_emitter_entity_id = emitter_entity_id
        self._attr_hvac_modes = list(HVAC_MODES)
        self._attr_fan_modes = list(FAN_MODES)
        self._attr_hvac_mode = HVACMode.OFF
        self._set_target_temperature(float(DEFAULT_TEMPERATURE))
        self._attr_fan_mode = DEFAULT_FAN_MODE
        self._last_active_hvac_mode = HVACMode.COOL
        self._send_lock = asyncio.Lock()

    def _get_target_temperature(self) -> float:
        """Return the target temperature on either attribute generation."""
        value = getattr(self, _TARGET_TEMPERATURE_ATTR, None)
        return float(value or DEFAULT_TEMPERATURE)

    def _set_target_temperature(self, temperature: float) -> None:
        """Set the target temperature on either attribute generation."""
        setattr(self, _TARGET_TEMPERATURE_ATTR, temperature)

    @property
    def extra_restore_state_data(self) -> TclExtraStoredData:
        """Return the mode the unit was last actively in."""
        return TclExtraStoredData(
            last_active_hvac_mode=self._last_active_hvac_mode.value
        )

    async def async_added_to_hass(self) -> None:
        """Restore the assumed state without sending anything to the unit."""
        await super().async_added_to_hass()

        last_state = await self.async_get_last_state()
        if last_state is not None and last_state.state not in (
            STATE_UNAVAILABLE,
            STATE_UNKNOWN,
        ):
            if last_state.state in self.hvac_modes:
                self._attr_hvac_mode = HVACMode(last_state.state)
            if (fan_mode := last_state.attributes.get(ATTR_FAN_MODE)) in FAN_MODES:
                self._attr_fan_mode = fan_mode
            temperature = last_state.attributes.get(ATTR_TEMPERATURE)
            if isinstance(temperature, (int, float)) and (
                MIN_TEMP <= round(temperature) <= MAX_TEMP
            ):
                self._set_target_temperature(float(round(temperature)))

            if self._attr_hvac_mode is not HVACMode.OFF:
                self._last_active_hvac_mode = self._attr_hvac_mode

        extra_data = await self.async_get_last_extra_data()
        if extra_data is not None and (
            restored_mode := extra_data.as_dict().get("last_active_hvac_mode")
        ) in [mode.value for mode in self.hvac_modes if mode is not HVACMode.OFF]:
            self._last_active_hvac_mode = HVACMode(restored_mode)

    def _command_for(
        self,
        *,
        hvac_mode: HVACMode,
        temperature: int,
        fan_mode: str,
    ) -> TclCommand:
        """Build the single frame carrying the requested state."""
        if hvac_mode is HVACMode.OFF:
            return TclCommand(power=False)
        return TclCommand(
            power=True,
            mode=HA_MODE_TO_TCL[hvac_mode],
            temperature=temperature,
            fan=HA_FAN_TO_TCL[fan_mode],
        )

    async def _async_send(
        self,
        *,
        hvac_mode: HVACMode,
        temperature: int,
        fan_mode: str,
    ) -> None:
        """Send one order and let a failure propagate before any state change."""
        command = self._command_for(
            hvac_mode=hvac_mode, temperature=temperature, fan_mode=fan_mode
        )
        async with self._send_lock:
            await self._send_command(command)

    async def async_set_hvac_mode(self, hvac_mode: HVACMode) -> None:
        """Set the HVAC mode and send a single order."""
        temperature = int(self._get_target_temperature())
        fan_mode = self._attr_fan_mode or DEFAULT_FAN_MODE

        await self._async_send(
            hvac_mode=hvac_mode, temperature=temperature, fan_mode=fan_mode
        )

        if hvac_mode is not HVACMode.OFF:
            self._last_active_hvac_mode = hvac_mode
        self._attr_hvac_mode = hvac_mode
        self.async_write_ha_state()

    async def async_turn_on(self) -> None:
        """Turn on in the last mode that was not off, cool when there is none."""
        await self.async_set_hvac_mode(self._last_active_hvac_mode)

    async def async_turn_off(self) -> None:
        """Turn off with the fixed off frame."""
        await self.async_set_hvac_mode(HVACMode.OFF)

    async def async_set_temperature(self, **kwargs: Any) -> None:
        """Set the temperature, switching mode in the same single order."""
        temperature = round(kwargs[ATTR_TEMPERATURE])
        if not MIN_TEMP <= temperature <= MAX_TEMP:
            raise ValueError("temperature must be between 16 and 30")

        hvac_mode: HVACMode | None = kwargs.get(ATTR_HVAC_MODE)
        if hvac_mode is not None:
            self._valid_mode_or_raise("hvac", hvac_mode, self.hvac_modes)

        effective_mode = hvac_mode or self._attr_hvac_mode or HVACMode.OFF
        fan_mode = self._attr_fan_mode or DEFAULT_FAN_MODE

        if effective_mode is HVACMode.OFF and hvac_mode is None:
            # The unit is off and no frame was requested: only remember the value
            # for the next order.
            self._set_target_temperature(float(temperature))
            self.async_write_ha_state()
            return

        await self._async_send(
            hvac_mode=effective_mode,
            temperature=temperature,
            fan_mode=fan_mode,
        )

        if hvac_mode is not None:
            self._attr_hvac_mode = hvac_mode
        if effective_mode is not HVACMode.OFF:
            self._last_active_hvac_mode = effective_mode
        self._set_target_temperature(float(temperature))
        self.async_write_ha_state()

    async def async_set_fan_mode(self, fan_mode: str) -> None:
        """Set the fan speed, sending only when the unit is on."""
        hvac_mode = self._attr_hvac_mode or HVACMode.OFF
        temperature = int(self._get_target_temperature())

        if hvac_mode is HVACMode.OFF:
            self._attr_fan_mode = fan_mode
            self.async_write_ha_state()
            return

        await self._async_send(
            hvac_mode=hvac_mode, temperature=temperature, fan_mode=fan_mode
        )

        self._attr_fan_mode = fan_mode
        self.async_write_ha_state()
