"""Fixtures for the TCL infrared integration tests."""

from __future__ import annotations

import pathlib
import sys

import pytest

pytest_plugins = ["pytest_homeassistant_custom_component"]

HA_DIR = pathlib.Path(__file__).resolve().parents[1]
COMPONENT_DIR = HA_DIR / "custom_components" / "tcl_infrared"

sys.path.insert(0, str(HA_DIR))


@pytest.fixture(autouse=True)
def auto_enable_custom_integrations(enable_custom_integrations: None) -> None:
    """Load the integration from ha/custom_components in every test."""


@pytest.fixture
def hass_config_dir(hass_tmp_config_dir: str) -> str:
    """Add the TCL integration to a copy of the Home Assistant test config."""
    custom_components = pathlib.Path(hass_tmp_config_dir) / "custom_components"
    custom_components.mkdir(parents=True, exist_ok=True)
    link = custom_components / "tcl_infrared"
    if not link.exists():
        link.symlink_to(COMPONENT_DIR, target_is_directory=True)
    return hass_tmp_config_dir
