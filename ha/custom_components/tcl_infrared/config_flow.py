"""Config flow for the TCL infrared integration."""

from __future__ import annotations

from typing import Any

import probatio
from homeassistant.components.infrared import DOMAIN as INFRARED_DOMAIN
from homeassistant.components.infrared import async_get_emitters
from homeassistant.config_entries import ConfigFlow, ConfigFlowResult
from homeassistant.core import HomeAssistant
from homeassistant.helpers.selector import EntitySelector, EntitySelectorConfig

from .const import CONF_INFRARED_EMITTER_ENTITY_ID, CONF_NAME, DOMAIN


def _user_schema(hass: HomeAssistant) -> probatio.Schema:
    """Return the name and emitter selection schema."""
    return probatio.Schema(
        {
            probatio.Required(CONF_NAME): str,
            probatio.Required(CONF_INFRARED_EMITTER_ENTITY_ID): EntitySelector(
                EntitySelectorConfig(
                    domain=INFRARED_DOMAIN,
                    include_entities=async_get_emitters(hass),
                )
            ),
        }
    )


class TclInfraredConfigFlow(ConfigFlow, domain=DOMAIN):
    """Handle setup of a TCL air conditioner."""

    VERSION = 1

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> ConfigFlowResult:
        """Ask for the device name and the infrared emitter to use."""
        if not async_get_emitters(self.hass):
            return self.async_abort(reason="no_infrared_emitters")

        errors: dict[str, str] = {}
        if user_input is not None:
            name = user_input[CONF_NAME].strip()
            emitter_id = user_input[CONF_INFRARED_EMITTER_ENTITY_ID]
            self._async_abort_entries_match(
                {CONF_INFRARED_EMITTER_ENTITY_ID: emitter_id}
            )
            if not name:
                errors["base"] = "name_required"
            else:
                return self.async_create_entry(
                    title=name,
                    data={
                        CONF_NAME: name,
                        CONF_INFRARED_EMITTER_ENTITY_ID: emitter_id,
                    },
                )

        return self.async_show_form(
            step_id="user",
            data_schema=_user_schema(self.hass),
            errors=errors,
        )
