"""Tablas de voz: qué configuración carga y con qué mensaje se rechaza cada una."""

from __future__ import annotations

import logging
import tomllib
from pathlib import Path

import pytest

from nucleo import config as config_module
from nucleo.config import ConfigError, load_config
from nucleo.voz.registro import PROVEEDORES

COMUN = {
    "server": {"host": '"192.0.2.10"', "port": "8443", "data_dir": '"/tmp/no-usado"', "heartbeat_ms": "15000"},
    "budget": {"day_limit_usd": '"2"', "total_limit_usd": '"10"', "timezone": '"America/Santiago"'},
}
GEMINI = {
    "key_file": "CLAVE",
    "base_url": '"https://gemini.example"',
    "model": '"gemini-live-1"',
    "voice": '"Fola"',
    "language": '"es-MX"',
    "max_seconds": "90",
}
OPENAI = {
    "key_file": "CLAVE",
    "base_url": '"https://openai.example/"',
    "voice": '"destello"',
    "max_seconds": "60",
    "attach_backoff_ms": "[0, 5]",
}
SIDEBAND = {"settle_ms": "7", "max_wait_ms": "9"}
FALTA = None


def _cargar(tmp_path: Path, provider: str, cambios: dict | None = None):
    """`cambios`: tabla -> None (se quita), texto (valor suelto) o {clave: valor | None}."""
    clave = tmp_path / "clave"
    clave.write_text("valor-de-prueba\n", encoding="utf-8")
    clave.chmod(0o600)
    tablas: dict = {nombre: dict(tabla) for nombre, tabla in COMUN.items()}
    tablas["live"] = {"provider": f'"{provider}"'}
    tablas[provider] = dict(GEMINI if provider == "gemini" else OPENAI)
    tablas["sideband"] = dict(SIDEBAND)
    for nombre, cambio in (cambios or {}).items():
        if isinstance(cambio, dict):
            tabla = tablas.setdefault(nombre, {})
            for key, value in cambio.items():
                if value is FALTA:
                    tabla.pop(key, None)
                else:
                    tabla[key] = value
        elif cambio is FALTA:
            tablas.pop(nombre, None)
        else:
            tablas[nombre] = cambio
    sueltos = [f"{n} = {v}" for n, v in tablas.items() if isinstance(v, str)]
    cuerpo = [
        f"[{n}]\n" + "".join(f"{k} = {v}\n" for k, v in t.items()) for n, t in tablas.items() if isinstance(t, dict)
    ]
    texto = "\n".join(sueltos + cuerpo).replace("CLAVE", repr(str(clave)))
    tomllib.loads(texto)
    path = tmp_path / "config.toml"
    path.write_text(texto, encoding="utf-8")
    return load_config(path)


def _gemini(config) -> dict:
    return {
        "key": config.voz.key,
        "base_url": config.voz.base_url,
        "model": config.voz.model,
        "voice": config.voz.voice,
        "language": config.voz.language,
        "place": config.voz.place,
        "thinking_level": config.voz.thinking_level,
        "google_search": config.voz.google_search,
    }


def _openai(config) -> dict:
    return {
        "key": config.voz.key,
        "base_url": config.voz.base_url,
        "voice": config.voz.voice,
        "attach_backoff_ms": config.voz.attach_backoff_ms,
        "settle_ms": config.voz.settle_ms,
        "max_wait_ms": config.voz.max_wait_ms,
    }


GEMINI_LEIDO = {
    "key": "valor-de-prueba",
    "base_url": "https://gemini.example",
    "model": "gemini-live-1",
    "voice": "Fola",
    "language": "es-MX",
    "place": "",
    "thinking_level": "minimal",
    "google_search": True,
}
OPENAI_LEIDO = {
    "key": "valor-de-prueba",
    "base_url": "https://openai.example",
    "voice": "destello",
    "attach_backoff_ms": (0, 5),
    "settle_ms": 7,
    "max_wait_ms": 9,
}


@pytest.mark.parametrize(
    ("cambios", "distinto"),
    [
        ({}, {}),
        ({"sideband": FALTA}, {}),
        ({"openai": {"cualquier_cosa": "1", "key_file": '"/no/existe"'}}, {}),
        ({"live": FALTA}, {}),
        (
            {"gemini": {"place": '"  Ciudad  "', "thinking_level": '"high"', "google_search": "false"}},
            {"place": "Ciudad", "thinking_level": "high", "google_search": False},
        ),
        ({"gemini": {"base_url": '"http://127.0.0.1:9"'}}, {"base_url": "http://127.0.0.1:9"}),
    ],
)
def test_gemini_valido(tmp_path: Path, cambios: dict, distinto: dict) -> None:
    config = _cargar(tmp_path, "gemini", cambios)
    assert config.live_provider == "gemini"
    assert config.max_seconds == 90
    assert _gemini(config) == GEMINI_LEIDO | distinto


@pytest.mark.parametrize("cambios", [{}, {"gemini": {"cualquier_cosa": "1", "key_file": '"/no/existe"'}}])
def test_openai_valido(tmp_path: Path, cambios: dict) -> None:
    config = _cargar(tmp_path, "openai", cambios)
    assert config.live_provider == "openai"
    assert config.max_seconds == 60
    assert _openai(config) == OPENAI_LEIDO


def test_las_claves_de_voz_no_salen_en_repr(tmp_path: Path) -> None:
    for provider in ("gemini", "openai"):
        assert "valor-de-prueba" not in repr(_cargar(tmp_path, provider))


@pytest.mark.parametrize("nivel", ["low", "medium", "high"])
def test_thinking_level_alto_avisa(tmp_path: Path, caplog: pytest.LogCaptureFixture, nivel: str) -> None:
    with caplog.at_level(logging.WARNING):
        _cargar(tmp_path, "gemini", {"gemini": {"thinking_level": f'"{nivel}"'}})
    assert [(r.name, r.getMessage()) for r in caplog.records] == [
        (
            "nucleo.config",
            f"gemini.thinking_level={nivel}: medido contra la API el 2026-12-21, "
            "con low, medium o high nunca llega function_call; usa minimal",
        )
    ]


CLAVES_GEMINI = "base_url, google_search, key_file, language, max_seconds, model, place, thinking_level, voice"
CLAVES_OPENAI = "attach_backoff_ms, base_url, key_file, max_seconds, voice"
ACTUALES = ("gemini", "openai")
TABLAS_DE_NUEVOS = {
    tabla for nombre, p in PROVEEDORES.items() if nombre not in ACTUALES for tabla in (nombre, *p.tablas_extra)
}
CLAVES_RAIZ = ", ".join(
    sorted(
        TABLAS_DE_NUEVOS
        | {"budget", "dispositivos", "encargos", "gemini", "home_assistant", "live", "luces", "memoria"}
        | {"openai", "recordatorios", "server", "sideband"}
    )
)


def mensaje_de_proveedor(registrados) -> str:
    """El rechazo de `live.provider`: los actuales, en su orden, y los demás donde estén registrados."""
    nombres = list(ACTUALES)
    for lugar, nombre in enumerate(registrados):
        if nombre not in ACTUALES:
            nombres.insert(lugar, nombre)
    *primeros, ultimo = nombres
    union = "u" if ultimo.startswith(("o", "ho")) else "o"
    return f"live.provider tiene que ser {', '.join(primeros)} {union} {ultimo}"


PROVEEDOR_INVALIDO = mensaje_de_proveedor(PROVEEDORES)


def _g(**claves) -> tuple[str, dict]:
    return "gemini", {"gemini": claves}


def _o(**claves) -> tuple[str, dict]:
    return "openai", {"openai": claves}


INVALIDAS = [
    (("gemini", {"live": '"x"'}), "live tiene que ser una tabla"),
    (("gemini", {"live": {"provider": '"otro"'}}), PROVEEDOR_INVALIDO),
    (("gemini", {"live": {"provider": "1"}}), PROVEEDOR_INVALIDO),
    (("gemini", {"gemini": FALTA}), "falta la tabla gemini"),
    (("gemini", {"gemini": '"x"'}), "falta la tabla gemini"),
    (_g(key_file=FALTA), "gemini.key_file tiene que ser texto"),
    (_g(key_file='"/no/existe"'), "gemini.key_file: no se pudo leer un archivo de secreto: /no/existe"),
    (_g(base_url=FALTA), "gemini.base_url tiene que ser texto"),
    (_g(base_url='"http://gemini.example"'), "gemini.base_url tiene que ser https o http en loopback"),
    (_g(model=FALTA), "gemini.model tiene que ser texto"),
    (_g(model='"otro"'), "gemini.model tiene que ser gemini-live-1"),
    (_g(voice=FALTA), "gemini.voice tiene que ser texto"),
    (_g(language='" "'), "gemini.language tiene que ser texto"),
    (_g(place="1"), "gemini.place tiene que ser texto"),
    (_g(place='"a\\nb"'), "gemini.place no puede tener saltos de línea ni caracteres de control"),
    (_g(place=f'"{"a" * 81}"'), "gemini.place no puede pasar de 80 caracteres"),
    (_g(thinking_level='"mucho"'), "gemini.thinking_level tiene que ser minimal, low, medium o high"),
    (_g(google_search='"si"'), "gemini.google_search tiene que ser true o false"),
    (_g(max_seconds=FALTA), "gemini.max_seconds tiene que ser un entero >= 15"),
    (_g(max_seconds="14"), "gemini.max_seconds tiene que ser un entero >= 15"),
    (_g(sobra="1"), f'gemini: clave desconocida "sobra"; claves válidas: {CLAVES_GEMINI}'),
    (("gemini", {"sideband": '"x"'}), "sideband tiene que ser una tabla"),
    (("gemini", {"sideband": {"settle_ms": "-1"}}), "sideband.settle_ms tiene que ser un entero >= 0"),
    (("gemini", {"sideband": {"max_wait_ms": FALTA}}), "sideband.max_wait_ms tiene que ser un entero >= 0"),
    (
        ("gemini", {"sideband": {"sobra": "1"}}),
        'sideband: clave desconocida "sobra"; claves válidas: max_wait_ms, settle_ms',
    ),
    # Con dos errores, cuál se dice primero.
    (
        ("gemini", {"sideband": {"settle_ms": "-1"}, "gemini": {"key_file": FALTA}}),
        "sideband.settle_ms tiene que ser un entero >= 0",
    ),
    (_g(model='"otro"', base_url=FALTA), "gemini.base_url tiene que ser texto"),
    (_g(sobra="1", max_seconds=FALTA), "gemini.max_seconds tiene que ser un entero >= 15"),
    (("gemini", {"openai": '"x"'}), "openai tiene que ser una tabla"),
    (("openai", {"gemini": '"x"'}), "gemini tiene que ser una tabla"),
    (("gemini", {"gemini": {"sobra": "1"}, "openai": '"x"'}), f'gemini: clave desconocida "sobra"; claves válidas: {CLAVES_GEMINI}'),
    (("gemini", {"zzz": {}}), f'configuración: clave desconocida "zzz"; claves válidas: {CLAVES_RAIZ}'),
    (("openai", {"zzz": {}}), f'configuración: clave desconocida "zzz"; claves válidas: {CLAVES_RAIZ}'),
    (("openai", {"openai": FALTA}), "falta la tabla openai"),
    (("openai", {"sideband": FALTA}), "falta la tabla sideband"),
    (("openai", {"openai": FALTA, "sideband": FALTA}), "falta la tabla openai"),
    (_o(key_file=FALTA), "openai.key_file tiene que ser texto"),
    (_o(base_url='"ftp://x"'), "openai.base_url tiene que ser https o http en loopback"),
    (_o(voice=FALTA), "openai.voice tiene que ser texto"),
    (_o(voice='"otra"'), "openai.voice tiene que ser luciernaga o destello"),
    (_o(max_seconds="true"), "openai.max_seconds tiene que ser un entero >= 15"),
    (_o(attach_backoff_ms=FALTA), "openai.attach_backoff_ms tiene que ser una lista"),
    (_o(attach_backoff_ms="[]"), "openai.attach_backoff_ms tiene que ser una lista"),
    (_o(attach_backoff_ms="[-1]"), "openai.attach_backoff_ms tiene que ser enteros >= 0"),
    (("openai", {"sideband": {"settle_ms": FALTA}}), "sideband.settle_ms tiene que ser un entero >= 0"),
    (("openai", {"sideband": {"max_wait_ms": '"1"'}}), "sideband.max_wait_ms tiene que ser un entero >= 0"),
    (_o(sobra="1"), f'openai: clave desconocida "sobra"; claves válidas: {CLAVES_OPENAI}'),
    (
        ("openai", {"sideband": {"sobra": "1"}}),
        'sideband: clave desconocida "sobra"; claves válidas: max_wait_ms, settle_ms',
    ),
    (
        ("openai", {"openai": {"sobra": "1"}, "sideband": {"settle_ms": "-1"}}),
        "sideband.settle_ms tiene que ser un entero >= 0",
    ),
    # La voz se valida antes que [server] y [budget].
    (("gemini", {"gemini": {"voice": FALTA}, "budget": {"timezone": FALTA}}), "gemini.voice tiene que ser texto"),
]


@pytest.mark.parametrize(("caso", "mensaje"), INVALIDAS)
def test_voz_invalida(tmp_path: Path, caso: tuple[str, dict], mensaje: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, *caso)
    assert str(caught.value) == mensaje


@pytest.mark.parametrize("unico", ["gemini", "openai"])
def test_con_un_solo_proveedor_el_mensaje_lo_nombra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, unico: str
) -> None:
    monkeypatch.setattr(config_module, "PROVEEDORES", {unico: config_module.PROVEEDORES[unico]})
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, "gemini", {"live": {"provider": '"otro"'}})
    assert str(caught.value) == f"live.provider tiene que ser {unico}"
