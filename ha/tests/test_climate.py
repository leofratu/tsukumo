"""Tests for the TCL climate entity and its config flow."""

from __future__ import annotations

from typing import Any

import pytest
from custom_components.tcl_infrared.climate import TclClimateEntity, TclExtraStoredData
from custom_components.tcl_infrared.command import OFF_FRAME
from homeassistant.components.infrared import (
    InfraredEmitterEntity,
    InfraredEmitterEntityDescription,
)
from homeassistant.components.infrared.const import DATA_COMPONENT
from homeassistant.config_entries import ConfigEntryState
from homeassistant.const import ATTR_TEMPERATURE, STATE_UNAVAILABLE
from homeassistant.core import HomeAssistant, State
from homeassistant.exceptions import HomeAssistantError
from homeassistant.setup import async_setup_component
from pytest_homeassistant_custom_component.common import MockConfigEntry

DOMAIN = "tcl_infrared"
EMITTER_ID = "infrared.fake_emitter"


class FakeEmitter(InfraredEmitterEntity):
    """An infrared emitter that records the commands it is given."""

    _attr_name = "Fake emitter"
    _attr_unique_id = "fake_emitter"
    entity_description = InfraredEmitterEntityDescription(key="fake")

    def __init__(self) -> None:
        self.commands: list[Any] = []
        self.fail = False

    async def async_send_command(self, command: Any) -> None:
        if self.fail:
            raise HomeAssistantError("emitter failed")
        self.commands.append(command)


async def _setup(
    hass: HomeAssistant, *, title: str = "Polar"
) -> tuple[MockConfigEntry, FakeEmitter]:
    assert await async_setup_component(hass, "infrared", {})
    emitter = FakeEmitter()
    component = hass.data[DATA_COMPONENT]
    await component.async_add_entities([emitter])
    await hass.async_block_till_done()

    entry = MockConfigEntry(
        domain=DOMAIN,
        title=title,
        data={"name": title, "infrared_emitter_entity_id": emitter.entity_id},
    )
    entry.add_to_hass(hass)
    assert await hass.config_entries.async_setup(entry.entry_id)
    await hass.async_block_till_done()
    assert entry.state is ConfigEntryState.LOADED
    return entry, emitter


async def test_initial_state_without_history(hass: HomeAssistant) -> None:
    """Without history the entity starts off at 24 C with fan auto."""
    _, emitter = await _setup(hass)
    state = hass.states.get("climate.polar")
    assert state is not None
    assert state.state == "off"
    assert state.attributes["temperature"] == 24
    assert state.attributes["fan_mode"] == "auto"
    assert state.attributes["hvac_modes"] == [
        "off",
        "heat",
        "cool",
        "dry",
        "fan_only",
        "auto",
    ]
    assert emitter.commands == []


@pytest.mark.parametrize(
    ("service", "data", "expected"),
    [
        ("turn_on", {}, "23cb2601002403070000000088cb"),
        ("turn_off", {}, OFF_FRAME.hex()),
        ("set_hvac_mode", {"hvac_mode": "cool"}, "23cb2601002403070000000088cb"),
        ("set_hvac_mode", {"hvac_mode": "heat"}, "23cb2601002401070000000088c9"),
    ],
)
async def test_each_service_sends_one_order(
    hass: HomeAssistant, service: str, data: dict[str, Any], expected: str
) -> None:
    """Every service call produces exactly one frame with the expected bytes."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate", service, data, target={"entity_id": "climate.polar"}, blocking=True
    )
    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame.hex() == expected


async def test_fan_mode_sends_one_order_when_on(hass: HomeAssistant) -> None:
    """A fan speed change on a running unit sends a single full frame."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_hvac_mode",
        {"hvac_mode": "cool"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    emitter.commands.clear()
    await hass.services.async_call(
        "climate",
        "set_fan_mode",
        {"fan_mode": "high"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame.hex() == "23cb2601002403070500000088d0"
    assert hass.states.get("climate.polar").attributes["fan_mode"] == "high"


async def test_fan_mode_while_off_sends_nothing(hass: HomeAssistant) -> None:
    """With the unit off the fan speed is only remembered."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_fan_mode",
        {"fan_mode": "low"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    assert emitter.commands == []
    assert hass.states.get("climate.polar").attributes["fan_mode"] == "low"


async def test_temperature_while_off_is_saved_without_sending(
    hass: HomeAssistant,
) -> None:
    """A temperature change with the unit off only changes the state."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_temperature",
        {ATTR_TEMPERATURE: 21},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    assert emitter.commands == []
    assert hass.states.get("climate.polar").attributes["temperature"] == 21


async def test_temperature_and_mode_are_one_order(hass: HomeAssistant) -> None:
    """set_temperature with hvac_mode sends one full frame."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_temperature",
        {ATTR_TEMPERATURE: 21, "hvac_mode": "cool"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame.hex() == "23cb26010024030a0000000088ce"
    state = hass.states.get("climate.polar")
    assert state.state == "cool"
    assert state.attributes["temperature"] == 21


async def test_turn_on_uses_last_active_mode(hass: HomeAssistant) -> None:
    """After heat then off, turn_on powers on in heat."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_hvac_mode",
        {"hvac_mode": "heat"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    await hass.services.async_call(
        "climate",
        "turn_off",
        {},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    emitter.commands.clear()
    await hass.services.async_call(
        "climate",
        "turn_on",
        {},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame.hex() == "23cb2601002401070000000088c9"
    assert hass.states.get("climate.polar").state == "heat"


async def test_failed_send_keeps_previous_state(hass: HomeAssistant) -> None:
    """A send error leaves the state and raises HomeAssistantError."""
    _, emitter = await _setup(hass)
    emitter.fail = True
    with pytest.raises(HomeAssistantError):
        await hass.services.async_call(
            "climate",
            "set_hvac_mode",
            {"hvac_mode": "cool"},
            target={"entity_id": "climate.polar"},
            blocking=True,
        )
    assert hass.states.get("climate.polar").state == "off"


async def test_unavailable_emitter_makes_entity_unavailable(
    hass: HomeAssistant,
) -> None:
    """The climate entity follows the emitter availability."""
    _, emitter = await _setup(hass)
    hass.states.async_set(emitter.entity_id, STATE_UNAVAILABLE)
    await hass.async_block_till_done()
    assert hass.states.get("climate.polar").state == STATE_UNAVAILABLE

    hass.states.async_set(emitter.entity_id, "2026-12-21T10:00:00+00:00")
    await hass.async_block_till_done()
    assert hass.states.get("climate.polar").state == "off"


async def test_restore_does_not_send(hass: HomeAssistant) -> None:
    """Restoring the last state never sends a frame."""
    entry = MockConfigEntry(
        domain=DOMAIN,
        title="Polar",
        data={"name": "Polar", "infrared_emitter_entity_id": EMITTER_ID},
    )
    entity = TclClimateEntity(entry, EMITTER_ID)
    entity.hass = hass
    entity.entity_id = "climate.polar"

    sent: list[Any] = []

    async def fake_send(command: Any) -> None:
        sent.append(command)

    async def last_state() -> State:
        return State(
            "climate.polar",
            "heat",
            {"temperature": 26, "fan_mode": "high"},
        )

    async def last_extra() -> TclExtraStoredData:
        return TclExtraStoredData(last_active_hvac_mode="heat")

    entity._send_command = fake_send  # type: ignore[method-assign]
    entity.async_get_last_state = last_state  # type: ignore[method-assign]
    entity.async_get_last_extra_data = last_extra  # type: ignore[method-assign]
    entity.async_write_ha_state = lambda: None  # type: ignore[method-assign]

    await entity.async_added_to_hass()

    assert sent == []
    assert entity.hvac_mode == "heat"
    assert entity.target_temperature == 26
    assert entity.fan_mode == "high"


async def test_config_flow_creates_named_entry(hass: HomeAssistant) -> None:
    """The user name becomes the device name and the entity id."""
    assert await async_setup_component(hass, "infrared", {})
    emitter = FakeEmitter()
    await hass.data[DATA_COMPONENT].async_add_entities([emitter])
    await hass.async_block_till_done()

    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": "user"}
    )
    assert result["type"] == "form"

    result = await hass.config_entries.flow.async_configure(
        result["flow_id"],
        {"name": "Polar", "infrared_emitter_entity_id": emitter.entity_id},
    )
    assert result["type"] == "create_entry"
    assert result["title"] == "Polar"
    assert result["data"]["name"] == "Polar"


async def test_config_flow_rejects_duplicate_emitter(hass: HomeAssistant) -> None:
    """Two entries cannot share one emitter."""
    await _setup(hass)
    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": "user"}
    )
    result = await hass.config_entries.flow.async_configure(
        result["flow_id"],
        {"name": "Kitchen", "infrared_emitter_entity_id": EMITTER_ID},
    )
    assert result["type"] == "abort"
    assert result["reason"] == "already_configured"


async def test_config_flow_without_emitters(hass: HomeAssistant) -> None:
    """Without an emitter the flow aborts with a clear reason."""
    assert await async_setup_component(hass, "infrared", {})
    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": "user"}
    )
    assert result["type"] == "abort"
    assert result["reason"] == "no_infrared_emitters"


async def test_config_flow_requires_name(hass: HomeAssistant) -> None:
    """An empty name shows the form again with an error."""
    assert await async_setup_component(hass, "infrared", {})
    emitter = FakeEmitter()
    await hass.data[DATA_COMPONENT].async_add_entities([emitter])
    await hass.async_block_till_done()

    result = await hass.config_entries.flow.async_init(
        DOMAIN, context={"source": "user"}
    )
    result = await hass.config_entries.flow.async_configure(
        result["flow_id"],
        {"name": "  ", "infrared_emitter_entity_id": emitter.entity_id},
    )
    assert result["type"] == "form"
    assert result["errors"] == {"base": "name_required"}


def _entidad(hass: HomeAssistant) -> TclClimateEntity:
    entry = MockConfigEntry(
        domain=DOMAIN,
        title="Polar",
        data={"name": "Polar", "infrared_emitter_entity_id": EMITTER_ID},
    )
    entity = TclClimateEntity(entry, EMITTER_ID)
    entity.hass = hass
    entity.entity_id = "climate.polar"
    return entity


async def test_restore_ignores_state_fan_and_temperature_out_of_table(
    hass: HomeAssistant,
) -> None:
    """Un estado viejo incoherente deja los valores por defecto."""
    entity = _entidad(hass)
    enviados: list[Any] = []

    async def fake_send(command: Any) -> None:
        enviados.append(command)

    async def last_state() -> State:
        return State(
            "climate.polar",
            "enfriando",
            {"temperature": 40, "fan_mode": "turbo"},
        )

    async def last_extra() -> None:
        return None

    entity._send_command = fake_send  # type: ignore[method-assign]
    entity.async_get_last_state = last_state  # type: ignore[method-assign]
    entity.async_get_last_extra_data = last_extra  # type: ignore[method-assign]
    entity.async_write_ha_state = lambda: None  # type: ignore[method-assign]

    await entity.async_added_to_hass()

    assert enviados == []
    assert entity.hvac_mode == "off"
    assert entity.fan_mode == "auto"
    assert entity.target_temperature == 24
    assert entity._last_active_hvac_mode == "cool"


async def test_restore_with_last_state_off_keeps_the_stored_mode(
    hass: HomeAssistant,
) -> None:
    """Apagado no pisa el ultimo modo activo guardado aparte."""
    entity = _entidad(hass)

    async def last_state() -> State:
        return State(
            "climate.polar",
            "off",
            {"temperature": 27, "fan_mode": "low"},
        )

    async def last_extra() -> TclExtraStoredData:
        return TclExtraStoredData(last_active_hvac_mode="heat")

    entity.async_get_last_state = last_state  # type: ignore[method-assign]
    entity.async_get_last_extra_data = last_extra  # type: ignore[method-assign]
    entity.async_write_ha_state = lambda: None  # type: ignore[method-assign]

    await entity.async_added_to_hass()

    assert entity.hvac_mode == "off"
    assert entity.fan_mode == "low"
    assert entity.target_temperature == 27
    assert entity._last_active_hvac_mode == "heat"


async def test_temperature_with_the_unit_on_keeps_the_mode(hass: HomeAssistant) -> None:
    """Sin hvac_mode se envia el frame con el modo actual y no se cambia."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_hvac_mode",
        {"hvac_mode": "cool"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    emitter.commands.clear()

    await hass.services.async_call(
        "climate",
        "set_temperature",
        {ATTR_TEMPERATURE: 22},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )

    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame.hex() == "23cb2601002403090000000088cd"
    assert hass.states.get("climate.polar").state == "cool"
    assert hass.states.get("climate.polar").attributes["temperature"] == 22


async def test_temperature_can_turn_the_unit_off_in_the_same_order(
    hass: HomeAssistant,
) -> None:
    """Un hvac_mode off en set_temperature envia el frame de apagado."""
    _, emitter = await _setup(hass)
    await hass.services.async_call(
        "climate",
        "set_hvac_mode",
        {"hvac_mode": "cool"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )
    emitter.commands.clear()

    await hass.services.async_call(
        "climate",
        "set_temperature",
        {ATTR_TEMPERATURE: 22, "hvac_mode": "off"},
        target={"entity_id": "climate.polar"},
        blocking=True,
    )

    assert len(emitter.commands) == 1
    assert emitter.commands[0].frame == OFF_FRAME
    assert hass.states.get("climate.polar").state == "off"

    emitter.commands.clear()
    await hass.services.async_call(
        "climate", "turn_on", {}, target={"entity_id": "climate.polar"}, blocking=True
    )
    assert emitter.commands[0].frame.hex() == "23cb2601002403090000000088cd"


async def test_temperature_out_of_range_raises_before_sending(
    hass: HomeAssistant,
) -> None:
    """La entidad rechaza 31 C sin enviar nada."""
    entity = _entidad(hass)
    with pytest.raises(ValueError):
        await entity.async_set_temperature(temperature=31)


def test_both_temperature_attribute_generations_are_supported(hass: HomeAssistant) -> None:
    """Con la generacion nativa se usa el atributo nativo."""
    import importlib

    import custom_components.tcl_infrared.climate as climate_module
    from homeassistant.components.climate import ClimateEntity

    original = getattr(ClimateEntity, "native_target_temperature", None)
    ClimateEntity.native_target_temperature = property(lambda self: None)
    try:
        recargado = importlib.reload(climate_module)
        assert recargado._HAS_NATIVE_TEMPERATURE is True
        assert recargado._TARGET_TEMPERATURE_ATTR == "_attr_native_target_temperature"
    finally:
        if original is None:
            del ClimateEntity.native_target_temperature
        else:
            ClimateEntity.native_target_temperature = original
        importlib.reload(climate_module)
