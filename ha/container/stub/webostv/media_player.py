"""A controllable media_player entity for the webOS TV stub."""

from __future__ import annotations

import asyncio
import time

from homeassistant.components.media_player import (
    MediaPlayerEntity,
    MediaPlayerEntityFeature,
)
from homeassistant.const import STATE_OFF, STATE_ON

from . import async_register_services
from .state import CALLS, ENTITIES

# Sin TURN_ON (bit 128). HA lo exige para media_player.turn_on y, si falta,
# lanza ServiceNotSupported antes de llamar al metodo de la entidad.
_FEATURES_SIN_TURN_ON = (
    MediaPlayerEntityFeature.SELECT_SOURCE
    | MediaPlayerEntityFeature.PLAY
    | MediaPlayerEntityFeature.PAUSE
    | MediaPlayerEntityFeature.STOP
    | MediaPlayerEntityFeature.NEXT_TRACK
    | MediaPlayerEntityFeature.PREVIOUS_TRACK
    | MediaPlayerEntityFeature.VOLUME_MUTE
    | MediaPlayerEntityFeature.VOLUME_SET
    | MediaPlayerEntityFeature.TURN_OFF
)


async def async_setup_platform(
    hass, config, async_add_entities, discovery_info=None
) -> None:
    """Add the single stub TV."""
    async_register_services(hass)
    entity = StubTv()
    ENTITIES["tv"] = entity
    async_add_entities([entity])


class StubTv(MediaPlayerEntity):
    """A fake webOS TV whose calls are recorded."""

    _attr_name = "Stub TV"
    _attr_unique_id = "stub_tv"
    _attr_should_poll = False
    _attr_supported_features = _FEATURES_SIN_TURN_ON

    def __init__(self) -> None:
        self._tv_state = STATE_ON
        self._power = "Active"
        self._attr_source_list = [
            "Netflix",
            "YouTube",
            "HDMI 1",
            "Disney+",
            "José & más",
        ]
        self._attr_source = "Netflix"
        self._attr_volume_level = 0.5
        # Atributo que el script espera tras select_sound_output para no leer
        # un volumen de la salida anterior.
        self._attr_extra_state_attributes = {"sound_output": "tv_speaker"}
        self.never_on = False
        self.never_off = False
        # La app abierta esta "corriendo" salvo que la prueba diga lo
        # contrario: entonces close responde 403 como el televisor real.
        self.app_running = True
        self.launch_403 = False
        self.fail_sound_output = False
        self.fail_power_state = 0
        self._turn_on_never = False
        self._turn_on_after = 0.0
        self._turn_on_wait = 0.0
        self._writing_state = False
        # HA lee supported_features dos veces en la misma comprobacion.
        self._unsupported_logged_at = 0.0

    @property
    def state(self) -> str:
        return self._tv_state

    @property
    def power_state(self) -> str:
        return self._power

    def set_power_state(self, value: str) -> None:
        self._power = value
        self.async_write_ha_state()

    def set_source(self, value: str) -> None:
        self._attr_source = value
        self.async_write_ha_state()

    def set_sound_output(self, value: str) -> None:
        self._attr_extra_state_attributes = {
            **self._attr_extra_state_attributes,
            "sound_output": value,
        }
        self.async_write_ha_state()

    def reset(self) -> None:
        # Vuelve a los valores por defecto para que cada prueba parta de la
        # misma salida (tv_speaker) y volumen (0.5).
        self.set_sound_output("tv_speaker")
        self._attr_volume_level = 0.5
        self.async_write_ha_state()

    def apply(self, data: dict) -> None:
        if "state" in data:
            self._tv_state = data["state"]
        if "power_state" in data:
            self._power = data["power_state"]
        if "source_list" in data:
            self._attr_source_list = list(data["source_list"])
        if "volume_level" in data:
            value = data["volume_level"]
            self._attr_volume_level = None if value is None else float(value)
        if "sound_output" in data:
            self.set_sound_output(data["sound_output"])
        if "never_on" in data:
            self.never_on = bool(data["never_on"])
        if "never_off" in data:
            self.never_off = bool(data["never_off"])
        if "app_running" in data:
            self.app_running = bool(data["app_running"])
        if "launch_403" in data:
            self.launch_403 = bool(data["launch_403"])
        if "fail_sound_output" in data:
            self.fail_sound_output = bool(data["fail_sound_output"])
        if "fail_power_state" in data:
            self.fail_power_state = int(data["fail_power_state"])
        if "soporta_turn_on" in data:
            # Mientras no esta soportado, supported_features no lleva TURN_ON.
            # HA rechaza el servicio antes del metodo, como la integracion real.
            self._turn_on_never = not bool(data["soporta_turn_on"])
            self._turn_on_after = 0.0
        if "turn_on_delay" in data:
            # El bit falta al principio y vuelve tras unos segundos.
            self._turn_on_never = False
            self._turn_on_after = time.monotonic() + float(data["turn_on_delay"])
        if "turn_on_wait" in data:
            # Retardo entre la llamada y el cambio a on, para observar un
            # reinicio de reproducir a mitad del encendido.
            self._turn_on_wait = float(data["turn_on_wait"])
        self.async_write_ha_state()

    def _turn_on_ready(self) -> bool:
        if self._turn_on_never:
            return False
        return time.monotonic() >= self._turn_on_after

    @property
    def supported_features(self) -> MediaPlayerEntityFeature:
        """Incluye TURN_ON solo cuando la accion ya esta soportada."""
        if self._turn_on_ready():
            return _FEATURES_SIN_TURN_ON | MediaPlayerEntityFeature.TURN_ON
        # El metodo no se ejecuta: HA lanza ServiceNotSupported al ver el bit
        # apagado. El proof cuenta ese rechazo aqui, no al guardar el estado.
        if not self._writing_state:
            now = time.monotonic()
            if now - self._unsupported_logged_at > 0.01:
                self._unsupported_logged_at = now
                self._record("media_player.turn_on")
        return _FEATURES_SIN_TURN_ON

    def async_write_ha_state(self) -> None:
        self._writing_state = True
        try:
            super().async_write_ha_state()
        finally:
            self._writing_state = False

    def _record(self, service: str, **extra) -> None:
        CALLS.append(
            {"service": service, "data": {"entity_id": self.entity_id, **extra}}
        )

    async def async_turn_on(self) -> None:
        self._record("media_player.turn_on")
        # Si HA llamo igual con el bit apagado, no encender: el rechazo real
        # ocurre antes, en la comprobacion de supported_features.
        if not self._turn_on_ready():
            return
        if not self.never_on:
            if self._turn_on_wait > 0:
                await asyncio.sleep(self._turn_on_wait)
            self._tv_state = STATE_ON
            self._power = "Active"
            self.async_write_ha_state()

    async def async_turn_off(self) -> None:
        self._record("media_player.turn_off")
        if not self.never_off:
            self._tv_state = STATE_OFF
            self._power = "Power Off"
            self.async_write_ha_state()

    async def async_select_source(self, source: str) -> None:
        self._record("media_player.select_source", source=source)
        self._attr_source = source
        self.async_write_ha_state()

    async def async_media_play(self) -> None:
        self._record("media_player.media_play")

    async def async_media_pause(self) -> None:
        self._record("media_player.media_pause")

    async def async_media_stop(self) -> None:
        self._record("media_player.media_stop")

    async def async_media_next_track(self) -> None:
        self._record("media_player.media_next_track")

    async def async_media_previous_track(self) -> None:
        self._record("media_player.media_previous_track")

    async def async_volume_mute(self, is_volume_muted: bool) -> None:
        self._record("media_player.volume_mute", is_volume_muted=is_volume_muted)

    async def async_set_volume_level(self, volume: float) -> None:
        self._record("media_player.volume_set", volume_level=volume)
        self._attr_volume_level = volume
        self.async_write_ha_state()
