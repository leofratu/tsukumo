"""Direcciones de la configuración sin host o con un puerto imposible."""

from __future__ import annotations

from pathlib import Path
import traceback

import pytest

from nucleo.config import ConfigError, load_config

from test_config_voz import _cargar, _g
from test_core import write_config

MALAS = [
    "https://api.example:99999",
    "https://api.example:81a3",
    "https://api.example:-1",
    "https://api.example:0",
    "http://localhost:99999",
    "https://:8123",
    "https://usuario:CLAVE-EN-URL@:8123",
    # Sin la arroba, lo que sigue a los dos puntos se lee como puerto.
    "https://usuario:CLAVE-EN-URL",
    "https://[",
    "https://[x]",
    "https://api\\.example",
]


def _rechazo(cargar, clave: str) -> None:
    with pytest.raises(ConfigError) as error:
        cargar()
    assert str(error.value) == (
        f"{clave} tiene que tener un host y un puerto de 1 a 65535 válidos,"
        " como https://host:8123 o https://[::1]:8123"
    )
    assert "CLAVE-EN-URL" not in "".join(traceback.format_exception(error.value))


@pytest.mark.parametrize("url", MALAS)
@pytest.mark.parametrize(
    "campo,clave", [("openai_base_url", "openai.base_url"), ("ha_url", "home_assistant.url")]
)
def test_una_direccion_imposible_no_arranca(tmp_path: Path, campo: str, clave: str, url: str) -> None:
    ruta = write_config(tmp_path, **{campo: url})
    _rechazo(lambda: load_config(ruta), clave)


@pytest.mark.parametrize("url", ["https://api.example:99999", "https://:8123"])
def test_la_direccion_de_gemini_se_mira_igual(tmp_path: Path, url: str) -> None:
    _rechazo(lambda: _cargar(tmp_path, *_g(base_url=f'"{url}"')), "gemini.base_url")


@pytest.mark.parametrize(
    "url", ["https://[::1]:8123", "https://[::1]", "http://[::1]:8123", "https://api.example:65535"]
)
def test_las_direcciones_correctas_siguen_valiendo(tmp_path: Path, url: str) -> None:
    assert load_config(write_config(tmp_path, ha_url=url)).ha_url == url
