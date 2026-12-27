"""Minimal webOS TV stub used only by the disposable container proof.

It registers the two services the package calls (webostv.button and
webostv.command), a controllable media_player entity, and helpers to set a
scenario and read back the recorded calls.
"""

from __future__ import annotations

from homeassistant.core import HomeAssistant, SupportsResponse
from homeassistant.exceptions import HomeAssistantError
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.typing import ConfigType

from . import state

DOMAIN = "webostv"


def async_register_services(hass: HomeAssistant) -> None:
    """Register the stub services once."""
    if hass.services.has_service(DOMAIN, "button"):
        return

    def tv():
        return state.ENTITIES.get("tv")

    async def button(call) -> None:
        data = dict(call.data)
        # The real webostv.button schema uses cv.string for the button name.
        data["button"] = cv.string(data.get("button"))
        state.CALLS.append({"service": "webostv.button", "data": data})

    async def command(call):
        data = dict(call.data)
        state.CALLS.append({"service": "webostv.command", "data": data})
        entity = tv()
        # HA registers webostv.command through
        # async_register_platform_entity_service, so its response is always
        # keyed by entity id. Mirror that shape here so the script is proven
        # against the real response and not a convenient flat one.
        entity_id = data.get("entity_id")
        if isinstance(entity_id, (list, tuple)):
            entity_id = entity_id[0] if entity_id else None
        if entity_id is None and entity is not None:
            entity_id = entity.entity_id
        name = data.get("command")
        if (
            name == "system.launcher/close"
            and entity is not None
            and not entity.app_running
        ):
            # Mismo error que el televisor real cuando la app no esta corriendo.
            raise HomeAssistantError(
                "Communication error while calling async_command for device "
                "Stub TV: {'type': 'error', 'id': 12, "
                "'error': '403 access denied', 'payload': {}}"
            )
        if (
            name == "system.launcher/launch"
            and entity is not None
            and entity.launch_403
        ):
            # Un 403 en launch no es benigno: debe seguir en el log.
            raise HomeAssistantError(
                "Communication error while calling async_command for device "
                "Stub TV: {'type': 'error', 'id': 12, "
                "'error': '403 access denied', 'payload': {}}"
            )
        if name == "com.webos.service.tvpower/power/getPowerState":
            if entity is not None and entity.fail_power_state > 0:
                entity.fail_power_state -= 1
                raise HomeAssistantError("no responde getPowerState")
            payload = {
                "state": entity.power_state if entity is not None else "Power Off",
                "returnValue": True,
            }
        elif name == "com.webos.service.tvpower/power/turnOffScreen":
            if entity is not None and entity.power_state == "Screen Off":
                raise HomeAssistantError("screen already off")
            if entity is not None:
                entity.set_power_state("Screen Off")
            payload = {"returnValue": True}
        elif name == "system.launcher/launch":
            # El televisor real deja "source" en YouTube cuando la app queda
            # al frente, incluso si muestra el selector de perfil.
            if entity is not None:
                entity.set_source("YouTube")
            payload = {"returnValue": True}
        elif name == "com.webos.service.tvpower/power/turnOnScreen":
            if entity is not None and entity.power_state != "Screen Off":
                raise HomeAssistantError("screen already on")
            if entity is not None:
                entity.set_power_state("Active")
            payload = {"returnValue": True}
        else:
            payload = {"returnValue": True}
        return {entity_id: payload}

    async def select_sound_output(call) -> None:
        data = dict(call.data)
        state.CALLS.append({"service": "webostv.select_sound_output", "data": data})
        entity = tv()
        if entity is not None and entity.fail_sound_output:
            # El televisor real puede rechazar el cambio (por ejemplo, sin
            # barra emparejada). El script debe seguir y no repetir la llamada.
            raise HomeAssistantError("no se pudo cambiar la salida de sonido")
        if entity is not None:
            entity.set_sound_output(data.get("sound_output"))

    async def stub_set(call) -> None:
        entity = tv()
        if entity is not None:
            entity.apply(dict(call.data))

    async def stub_reset(call) -> None:
        state.CALLS.clear()
        entity = tv()
        if entity is not None:
            entity.reset()

    async def stub_calls(call):
        return {"calls": list(state.CALLS)}

    hass.services.async_register(DOMAIN, "button", button)
    hass.services.async_register(
        DOMAIN, "command", command, supports_response=SupportsResponse.OPTIONAL
    )
    hass.services.async_register(DOMAIN, "select_sound_output", select_sound_output)
    hass.services.async_register(DOMAIN, "stub_set", stub_set)
    hass.services.async_register(DOMAIN, "stub_reset", stub_reset)
    hass.services.async_register(
        DOMAIN, "stub_calls", stub_calls, supports_response=SupportsResponse.ONLY
    )


async def async_setup(hass: HomeAssistant, config: ConfigType) -> bool:
    """Register the stub services."""
    async_register_services(hass)
    return True
