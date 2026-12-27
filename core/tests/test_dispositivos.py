"""La herramienta `dispositivo`: lista cerrada, acciones por tipo y confirmación."""

from __future__ import annotations

import asyncio
import json
import tempfile
import time
from dataclasses import replace
from pathlib import Path

from aiohttp import web
import pytest

from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll, revoke
from nucleo.catalogo import dispositivo
from nucleo.dispositivos import (
    DEDUP_S,
    Dispositivo,
    Resultado,
    SessionState,
    ejecutar,
    presupuesto,
    servicios,
    _TIPOS,
)
from nucleo.gemini_live import funcion
from nucleo.server import CoreServer
from e2e_fake import GEMINI_CREATE_ID
from test_core import HA_TOKEN, OFFER_AUDIO, request, write_secret
from test_gemini import FakeGemini

CONTROL = "input_boolean.asistente_control"
TELE = "media_player.sala"
LIGHT = "switch.ejemplo_living"


class FakeLink:
    """Home Assistant falso a nivel de métodos del cliente."""

    def __init__(self) -> None:
        self.data: dict[str, dict] = {CONTROL: {"state": "on", "attributes": {}}}
        self.calls: list[tuple] = []
        self.script_results: dict[str, dict] = {}
        self.service_ok = True
        self.mutate = None

    async def read(self, entity: str, timeout_s: float | None = None) -> dict | None:
        self.calls.append(("read", entity, timeout_s))
        return self.data.get(entity)

    async def service(
        self, domain: str, service: str, data: dict, timeout_s: float | None = None, envio=None
    ) -> bool:
        self.calls.append(("service", domain, service, data))
        if envio is not None:
            envio.sent = True
        if self.mutate is not None:
            self.mutate(self, domain, service, data)
        return self.service_ok

    async def script(
        self, name: str, data: dict, timeout_s: float | None = None, envio=None
    ) -> dict | None:
        self.calls.append(("script", name, data, timeout_s))
        if envio is not None:
            envio.sent = True
        return self.script_results.get(name)


def sensors(**overrides: dict) -> dict[str, Dispositivo]:
    devices = {
        "sala": Dispositivo("sala", "interruptor", "switch.sala"),
        "clima": Dispositivo("clima", "clima", "climate.clima"),
        "riego": Dispositivo("riego", "riego", "valve.riego"),
        "opcion": Dispositivo("opcion", "opcion", "select.opcion"),
        "boton": Dispositivo("boton", "boton", "button.boton"),
        "sensor": Dispositivo("sensor", "sensor", "sensor.sensor"),
        "parlante": Dispositivo("parlante", "parlante", "media_player.parlante"),
        "tele": Dispositivo("tele", "tele", TELE),
        "automatizacion": Dispositivo("automatizacion", "automatizacion", "automation.automatizacion"),
    }
    devices.update(overrides)
    return devices


def state(value: str, **attributes) -> dict:
    return {"state": value, "attributes": attributes}


async def run(link: FakeLink, nombre: str, accion: str, valor: str | None = None, **kwargs):
    kwargs.setdefault("devices", sensors())
    return await ejecutar(link, nombre, accion, valor, **kwargs)


def services(link: FakeLink) -> list[tuple]:
    return [call for call in link.calls if call[0] == "service"]


def scripts(link: FakeLink) -> list[tuple]:
    return [call[:3] for call in link.calls if call[0] == "script"]


# --- declaración de la herramienta -------------------------------------------


def test_tipos_y_acciones_es_la_lista_cerrada() -> None:
    assert _TIPOS["interruptor"] == ("encender", "apagar", "estado")
    assert "temperatura" in _TIPOS["clima"]
    assert _TIPOS["boton"] == ("pulsar",)
    assert "youtube" in _TIPOS["tele"]


def test_la_herramienta_lista_las_acciones_por_nombre() -> None:
    tool = funcion(dispositivo(sensors()))
    assert tool["name"] == "dispositivo"
    props = tool["parameters"]["properties"]
    assert props["nombre"]["enum"] == list(sensors())
    assert "sala" in tool["description"]
    assert "encender" in tool["description"]
    assert "youtube" in tool["description"]
    assert "valor" not in tool["parameters"]["required"]
    assert props["confirmado"]["type"] == "boolean"
    assert "de viva voz" in tool["description"]
    assert "nunca por iniciativa propia" in props["confirmado"]["description"]


def test_la_herramienta_avisa_que_un_dispositivo_es_de_solo_envio() -> None:
    devices = sensors(polar=Dispositivo("polar", "clima", "climate.polar", opciones={"solo_envio": True}))
    tool = funcion(dispositivo(devices))
    assert "polar" in tool["description"]
    assert "solo envío" in tool["description"]
    assert "no se confirma el resultado" in tool["description"]


def test_sin_dispositivos_no_se_declara_la_herramienta() -> None:
    from nucleo.gemini_live import interaction_body

    cfg = _load(_config(_scratch("declara"), dispositivos=()))
    names = [tool.get("name") for tool in interaction_body(cfg)["tools"]]
    assert "dispositivo" not in names
    cfg = _load(_config(_scratch("declara2"), dispositivos=(("sala", {"tipo": "interruptor", "entidad": "switch.sala"}),)))
    tools = interaction_body(cfg)["tools"]
    assert tools[0]["name"] == "luz"
    assert tools[1]["name"] == "dispositivo"


# --- configuración -----------------------------------------------------------


def _scratch(name: str) -> Path:
    return Path(tempfile.mkdtemp(prefix=f"nucleo-{name}-"))


def _device_block(name: str, values: dict) -> str:
    rows = [f'[dispositivos.{name}]']
    for key, value in values.items():
        literal = ("true" if value else "false") if isinstance(value, bool) else repr(value)
        rows.append(f"{key} = {literal}")
    return "\n".join(rows)


def _config(tmp: Path, dispositivos, provider: str = "gemini") -> Path:
    tmp.mkdir(parents=True, exist_ok=True)
    data = tmp / "data"
    data.mkdir(exist_ok=True)
    secrets = tmp / "secrets"
    secrets.mkdir(exist_ok=True)
    write_secret(secrets / "ha_token", HA_TOKEN)
    write_secret(secrets / "gemini_key", "AIza-test-DO-NOT-LEAK")
    blocks = "\n".join(_device_block(name, values) for name, values in dispositivos)
    text = f"""
[server]
host = "127.0.0.1"
port = 0
data_dir = {str(data)!r}
heartbeat_ms = 1000

[live]
provider = {provider!r}

[gemini]
key_file = {str(secrets / "gemini_key")!r}
base_url = "http://127.0.0.1:9"
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120

[home_assistant]
url = "http://127.0.0.1:9"
token_file = {str(secrets / "ha_token")!r}
control_flag_entity = {CONTROL!r}
timeout_seconds = 5

[budget]
day_limit_usd = "2"
total_limit_usd = "20"
timezone = "America/Santiago"

[luces]
living = {LIGHT!r}

{blocks}
"""
    path = tmp / "config.toml"
    path.write_text(text, encoding="utf-8")
    return path


def _load(path: Path):
    return load_config(path)


def test_la_configuracion_valida_tipos_y_dominios() -> None:
    cfg = _load(
        _config(
            _scratch("config-ok"),
            dispositivos=(
                ("sala", {"tipo": "interruptor", "entidad": "switch.sala", "confirmar": ["encender"]}),
                ("clima", {"tipo": "clima", "entidad": "climate.clima"}),
                ("polar", {"tipo": "clima", "entidad": "climate.polar", "solo_envio": True}),
                ("sensor", {"tipo": "sensor", "entidad": "binary_sensor.puerta"}),
                ("tele", {"tipo": "tele", "entidad": TELE}),
                ("riego", {"tipo": "automatizacion", "entidad": "automation.riego", "solo_estado": True}),
                ("despertar", {"tipo": "automatizacion", "entidad": "automation.despertar", "confirmar": ["desactivar"]}),
            ),
        )
    )
    assert cfg.dispositivos["sala"].tipo == "interruptor"
    assert cfg.dispositivos["sala"].confirmar == frozenset({"encender"})
    assert cfg.dispositivos["sensor"].entidad == "binary_sensor.puerta"
    assert cfg.dispositivos["tele"].entidad == TELE
    assert cfg.dispositivos["riego"].opciones["solo_estado"] is True
    assert cfg.dispositivos["polar"].opciones["solo_envio"] is True
    assert cfg.dispositivos["despertar"].confirmar == frozenset({"desactivar"})


def test_configuracion_invalida_no_arranca() -> None:
    bad = [
        (("sala", {"tipo": "interruptor", "entidad": "sensor.sala"}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.sala"}), ("otra", {"tipo": "interruptor", "entidad": "switch.sala"})),
        (("sala", {"tipo": "desconocido", "entidad": "switch.sala"}),),
        (("sala", {"entidad": "switch.sala"}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.Sala"}),),
        (("sala", {"tipo": "boton", "entidad": "button.sala", "confirmar": ["encender"]}),),
        (("Sala", {"tipo": "interruptor", "entidad": "switch.sala"}),),
        (("sala", {"tipo": "tele", "entidad": "switch.sala"}),),
        (("auto", {"tipo": "automatizacion", "entidad": "automation.auto", "solo_estado": "si"}),),
        (("auto", {"tipo": "automatizacion", "entidad": "automation.auto", "solo_estado": 1}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.sala", "solo_estado": True}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.sala", "solo_estado": False}),),
        (("polar", {"tipo": "clima", "entidad": "climate.polar", "solo_envio": "si"}),),
        (("polar", {"tipo": "clima", "entidad": "climate.polar", "solo_envio": 1}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.sala", "solo_envio": True}),),
        (("sala", {"tipo": "interruptor", "entidad": "switch.sala", "solo_envio": False}),),
        (
            (
                "polar",
                {
                    "tipo": "clima",
                    "entidad": "climate.polar",
                    "solo_envio": True,
                    "solo_estado": True,
                },
            ),
        ),
        (
            ("auto", {"tipo": "automatizacion", "entidad": "automation.auto", "solo_estado": True, "confirmar": ["desactivar"]}),
        ),
        (("auto", {"tipo": "automatizacion", "entidad": "automation.auto", "solo_estado": True, "confirmar": []}),),
    ]
    for index, dispositivos in enumerate(bad):
        try:
            _load(_config(_scratch(f"config-bad-{index}"), dispositivos=dispositivos))
        except ConfigError:
            continue
        raise AssertionError(f"configuración inválida aceptada: {dispositivos}")


# --- interruptor -------------------------------------------------------------


async def test_interruptor_enciende_y_confirma() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("off")
    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__(data["entity_id"], state("on"))
    result = await run(link, "sala", "encender")
    assert result is not None and result.ok is True
    assert result.spoken == "Listo, encendí sala."
    assert ("service", "switch", "turn_on", {"entity_id": "switch.sala"}) in services(link)
    assert any(call[0] == "read" and call[1] == CONTROL for call in link.calls)
    assert "switch.sala" not in result.spoken


async def test_interruptor_no_dice_listo_si_no_confirma() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("off")
    result = await run(link, "sala", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "Lo mandé, pero no pude confirmarlo."


async def test_interruptor_apagado_ya_estaba_y_unavailable() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("off")
    already = await run(link, "sala", "apagar")
    assert already is not None and already.spoken == "sala ya estaba apagado."
    assert services(link) == []

    link.data["switch.sala"] = state("unavailable")
    quiet = await run(link, "sala", "encender")
    assert quiet is not None and quiet.spoken == "sala no responde."
    assert services(link) == []


async def test_interruptor_estado() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("on")
    result = await run(link, "sala", "estado")
    assert result is not None and result.spoken == "sala está encendido."


# --- clima -------------------------------------------------------------------


def climatizado() -> dict:
    return state(
        "off",
        hvac_modes=["off", "cool", "heat"],
        min_temp=16,
        max_temp=30,
        fan_modes=["auto", "high"],
        temperature=22,
    )


async def test_clima_enciende_con_turn_on_y_verifica() -> None:
    link = FakeLink()
    link.data["climate.clima"] = climatizado()
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__(
        "climate.clima", state("cool", hvac_modes=["off", "cool", "heat"])
    )
    result = await run(link, "clima", "encender")
    assert result is not None and result.ok is True
    assert ("service", "climate", "turn_on", {"entity_id": "climate.clima"}) in services(link)


async def test_clima_modo_y_ventilador() -> None:
    link = FakeLink()
    link.data["climate.clima"] = climatizado()
    link.mutate = lambda fake, _d, service, data: fake.data.__setitem__(
        "climate.clima", state(data.get("hvac_mode", "off"), fan_modes=["auto", "high"], fan_mode=data.get("fan_mode"))
    )
    mode = await run(link, "clima", "modo", "COOL")
    assert mode is not None and mode.ok is True
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.clima", "hvac_mode": "cool"}) in services(link)
    fan = await run(link, "clima", "ventilador", "HIGH")
    assert fan is not None and fan.ok is True
    assert ("service", "climate", "set_fan_mode", {"entity_id": "climate.clima", "fan_mode": "high"}) in services(link)


async def test_clima_temperatura_respeta_el_rango() -> None:
    link = FakeLink()
    link.data["climate.clima"] = climatizado()
    too_hot = await run(link, "clima", "temperatura", "35")
    assert too_hot is not None and too_hot.ok is False
    assert "entre 16 y 30" in too_hot.spoken
    assert services(link) == []

    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__(
        "climate.clima", state("cool", min_temp=16, max_temp=30, temperature=data["temperature"])
    )
    ok = await run(link, "clima", "temperatura", "24")
    assert ok is not None and ok.ok is True
    assert ("service", "climate", "set_temperature", {"entity_id": "climate.clima", "temperature": 24.0}) in services(link)


async def test_clima_temperatura_sin_limites_usa_rango_de_respaldo() -> None:
    link = FakeLink()
    link.data["climate.clima"] = state("cool", temperature=22)
    too_hot = await run(link, "clima", "temperatura", "999")
    assert too_hot is not None and too_hot.ok is False
    assert "entre 10 y 35" in too_hot.spoken
    assert services(link) == []

    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__(
        "climate.clima", state("cool", temperature=data["temperature"])
    )
    ok = await run(link, "clima", "temperatura", "24")
    assert ok is not None and ok.ok is True
    assert ("service", "climate", "set_temperature", {"entity_id": "climate.clima", "temperature": 24.0}) in services(link)


async def test_clima_temperatura_rechaza_nan_e_infinito() -> None:
    link = FakeLink()
    link.data["climate.clima"] = climatizado()
    for value in ("nan", "inf", "-inf", "Infinity"):
        result = await run(link, "clima", "temperatura", value)
        assert result is not None and result.ok is False
        assert result.spoken == "Falta la temperatura de clima."
    assert services(link) == []


async def test_clima_rechaza_modo_desconocido() -> None:
    link = FakeLink()
    link.data["climate.clima"] = climatizado()
    result = await run(link, "clima", "modo", "turbo")
    assert result is not None and result.ok is False
    assert services(link) == []


# --- clima de solo envío -----------------------------------------------------


def de_solo_envio() -> dict[str, Dispositivo]:
    return sensors(polar=Dispositivo("polar", "clima", "climate.polar", opciones={"solo_envio": True}))


async def test_solo_envio_enciende_aunque_el_estado_asumido_ya_sea_ese() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    result = await run(link, "polar", "encender", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de encender."
    assert ("service", "climate", "turn_on", {"entity_id": "climate.polar"}) in services(link)


async def test_solo_envio_apaga_aunque_el_estado_asumido_ya_sea_apagado() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "apagar", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de apagar."
    assert ("service", "climate", "turn_off", {"entity_id": "climate.polar"}) in services(link)


async def test_solo_envio_no_espera_confirmacion_y_no_afirma_el_resultado() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    result = await run(link, "polar", "encender", devices=de_solo_envio(), confirm_seconds=0.05)
    assert result is not None and result.ok is True
    assert result.spoken.startswith("Le mandé")
    assert "Listo" not in result.spoken
    assert "encendí" not in result.spoken


async def test_solo_envio_estado_dice_que_es_lo_ultimo_mandado() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", temperature=22)
    on = await run(link, "polar", "estado", devices=de_solo_envio())
    assert on is not None
    assert on.spoken == "Lo último que le mandé a polar fue modo frío a 22 grados; no puedo confirmarlo."

    link.data["climate.polar"] = state("off", temperature=22)
    off = await run(link, "polar", "estado", devices=de_solo_envio())
    assert off is not None
    assert off.spoken == "Lo último que le mandé a polar fue apagar; no puedo confirmar que siga así."


async def test_solo_envio_temperatura_con_el_aparato_apagado_pide_frio_o_calor() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "temperatura", "24", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "frío o calor" in result.spoken
    assert services(link) == []


async def test_solo_envio_temperatura_encendido_manda_sin_afirmar() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", min_temp=16, max_temp=30, temperature=22)
    result = await run(link, "polar", "temperatura", "24", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de 24 grados."
    assert ("service", "climate", "set_temperature", {"entity_id": "climate.polar", "temperature": 24.0}) in services(link)


async def test_solo_envio_temperatura_con_modo_manda_una_sola_orden() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("off", min_temp=16, max_temp=30, temperature=22)
    result = await run(link, "polar", "temperatura", "frío 16", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de modo frío a 16 grados."
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 16.0},
        )
    ]


async def test_solo_envio_modo_en_espanol_y_una_sola_trama_si_trae_temperatura() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("off", **climatizado()["attributes"])
    mode = await run(link, "polar", "modo", "frío", devices=de_solo_envio())
    assert mode is not None and mode.ok is True
    assert mode.spoken == "Le mandé a polar la orden de modo frío."
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.polar", "hvac_mode": "cool"}) in services(link)

    link.calls.clear()
    combined = await run(link, "polar", "modo", "frío 16", devices=de_solo_envio())
    assert combined is not None and combined.ok is True
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 16.0},
        )
    ]


async def test_solo_envio_encender_con_modo_y_temperatura_manda_una_sola_orden() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "encender", "frío 16", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de encender en frío a 16 grados."
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 16.0},
        )
    ]


async def test_solo_envio_no_envia_si_la_entidad_no_esta_disponible() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unavailable")
    for accion in ("encender", "apagar"):
        result = await run(link, "polar", accion, devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert result.spoken == "polar no responde."
    assert services(link) == []

    del link.data["climate.polar"]
    for accion in ("encender", "apagar"):
        result = await run(link, "polar", accion, devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert result.spoken == "polar no responde."
    assert services(link) == []


async def test_solo_envio_unknown_y_off_si_se_envian() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unknown", **climatizado()["attributes"])
    on = await run(link, "polar", "encender", devices=de_solo_envio())
    assert on is not None and on.ok is True
    assert ("service", "climate", "turn_on", {"entity_id": "climate.polar"}) in services(link)

    link.calls.clear()
    link.data["climate.polar"] = climatizado()
    off = await run(link, "polar", "apagar", devices=de_solo_envio())
    assert off is not None and off.ok is True
    assert ("service", "climate", "turn_off", {"entity_id": "climate.polar"}) in services(link)


async def test_solo_envio_encender_con_temperatura_usa_el_modo_asumido() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", min_temp=16, max_temp=30, temperature=22)
    result = await run(link, "polar", "encender", "22", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert result.spoken == "Le mandé a polar la orden de encender en frío a 22 grados."
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 22.0},
        )
    ]


async def test_solo_envio_encender_con_temperatura_apagado_pregunta_frio_o_calor() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "encender", "22", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "frío o calor" in result.spoken
    assert services(link) == []


async def test_solo_envio_encender_con_valor_incomprensible_lo_dice_y_no_envia() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    result = await run(link, "polar", "encender", "pronto", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "No entendí" in result.spoken
    assert services(link) == []


async def test_solo_envio_error_de_home_assistant_no_afirma_nada() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    link.service_ok = False
    result = await run(link, "polar", "apagar", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert result.spoken == "No pude mandar la orden a polar."


async def test_solo_envio_valida_el_rango_de_temperatura() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("off", **climatizado()["attributes"])
    too_hot = await run(link, "polar", "temperatura", "35", devices=de_solo_envio())
    assert too_hot is not None and too_hot.ok is False
    assert "entre 16 y 30" in too_hot.spoken
    assert services(link) == []


async def test_solo_envio_modo_ignora_texto_que_no_entiende() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "modo", "no frío", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "No entendí" in result.spoken
    assert services(link) == []


async def test_solo_envio_temperatura_ignora_texto_que_no_entiende() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    result = await run(link, "polar", "temperatura", "rápido 22", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "No entendí" in result.spoken
    assert services(link) == []


async def test_solo_envio_modo_acepta_calefaccion_y_automatico() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state(
        "off", hvac_modes=["off", "cool", "heat", "auto"], min_temp=16, max_temp=30, temperature=22
    )
    heat = await run(link, "polar", "modo", "calefacción", devices=de_solo_envio())
    assert heat is not None and heat.ok is True
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.polar", "hvac_mode": "heat"}) in services(link)

    link.calls.clear()
    auto = await run(link, "polar", "modo", "automatico", devices=de_solo_envio())
    assert auto is not None and auto.ok is True
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.polar", "hvac_mode": "auto"}) in services(link)


async def test_solo_envio_temperatura_con_calefaccion_usa_ese_modo() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state(
        "cool", hvac_modes=["off", "cool", "heat"], min_temp=16, max_temp=30, temperature=22
    )
    result = await run(link, "polar", "temperatura", "calefaccion 22", devices=de_solo_envio())
    assert result is not None and result.ok is True
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "heat", "temperature": 22.0},
        )
    ]


async def test_solo_envio_modo_que_no_esta_en_el_aparato_no_se_envia() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    result = await run(link, "polar", "modo", "auto", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "no tiene ese modo" in result.spoken
    assert services(link) == []


async def test_solo_envio_encender_con_temperatura_en_unknown_o_standby_pregunta() -> None:
    for raw in (
        state("unknown", min_temp=16, max_temp=30),
        state("standby", hvac_modes=["off", "cool", "heat", "standby"], min_temp=16, max_temp=30),
    ):
        link = FakeLink()
        link.data["climate.polar"] = raw
        result = await run(link, "polar", "encender", "22", devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert "frío o calor" in result.spoken
        assert services(link) == []


async def test_solo_envio_temperatura_en_unknown_pregunta_frio_o_calor() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unknown", min_temp=16, max_temp=30, temperature=22)
    result = await run(link, "polar", "temperatura", "24", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "frío o calor" in result.spoken
    assert services(link) == []


async def test_solo_envio_dos_modos_distintos_no_entiende_y_no_envia() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    for accion, valor in (("modo", "frío calor"), ("temperatura", "frío calor 22")):
        result = await run(link, "polar", accion, valor, devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert "No entendí" in result.spoken
    assert services(link) == []


async def test_solo_envio_dos_temperaturas_distintas_no_entiende_y_no_envia() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    result = await run(link, "polar", "temperatura", "frío 20 25", devices=de_solo_envio())
    assert result is not None and result.ok is False
    assert "No entendí" in result.spoken
    assert services(link) == []


async def test_solo_envio_repetir_el_mismo_valor_no_es_error() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("cool", **climatizado()["attributes"])
    mode = await run(link, "polar", "modo", "frío frío", devices=de_solo_envio())
    assert mode is not None and mode.ok is True
    link.calls.clear()
    temperature = await run(link, "polar", "temperatura", "frío 20 20", devices=de_solo_envio())
    assert temperature is not None and temperature.ok is True
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 20.0},
        )
    ]


async def test_confirmar_temperatura_sin_modo_en_apagado_pide_frio_o_calor() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    devices = sensors(
        polar=Dispositivo(
            "polar",
            "clima",
            "climate.polar",
            opciones={"solo_envio": True},
            confirmar=frozenset({"temperatura"}),
        )
    )
    result = await ejecutar(
        link, "polar", "temperatura", "24", devices=devices, state=SessionState()
    )
    assert result is not None and result.ok is False
    assert "frío o calor" in result.spoken
    assert "falta confirmar" not in result.spoken
    assert services(link) == []


async def test_confirmar_ventilador_en_unknown_se_acepta() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unknown", **climatizado()["attributes"])
    devices = sensors(
        polar=Dispositivo(
            "polar",
            "clima",
            "climate.polar",
            opciones={"solo_envio": True},
            confirmar=frozenset({"ventilador"}),
        )
    )
    result = await ejecutar(
        link, "polar", "ventilador", "high", devices=devices, state=SessionState()
    )
    assert result is not None and result.ok is True
    assert "falta confirmar" in result.spoken
    assert services(link) == []


async def test_confirmar_con_solo_envio_valida_frio_y_temperatura() -> None:
    link = FakeLink()
    link.data["climate.polar"] = climatizado()
    devices = sensors(
        polar=Dispositivo(
            "polar",
            "clima",
            "climate.polar",
            opciones={"solo_envio": True},
            confirmar=frozenset({"modo", "temperatura"}),
        )
    )
    session = SessionState()
    now = [100.0]
    mode = await ejecutar(link, "polar", "modo", "frío", devices=devices, state=session, now=lambda: now[0])
    assert mode is not None and mode.ok is True
    assert "falta confirmar" in mode.spoken
    temperature = await ejecutar(
        link, "polar", "temperatura", "frío 16", devices=devices, state=session, now=lambda: now[0]
    )
    assert temperature is not None and temperature.ok is True
    assert "falta confirmar" in temperature.spoken
    assert services(link) == []

    now[0] += 2
    done = await ejecutar(
        link,
        "polar",
        "temperatura",
        "frío 16",
        confirmado=True,
        devices=devices,
        state=session,
        now=lambda: now[0],
    )
    assert done is not None and done.ok is True
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 16.0},
        )
    ]


async def test_solo_envio_modo_y_temperatura_en_unknown_se_envian() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unknown", **climatizado()["attributes"])
    mode = await run(link, "polar", "modo", "frío", devices=de_solo_envio())
    assert mode is not None and mode.ok is True
    assert ("service", "climate", "set_hvac_mode", {"entity_id": "climate.polar", "hvac_mode": "cool"}) in services(link)

    link.calls.clear()
    link.data["climate.polar"] = state("unknown", **climatizado()["attributes"])
    temperature = await run(link, "polar", "temperatura", "frío 16", devices=de_solo_envio())
    assert temperature is not None and temperature.ok is True
    assert services(link) == [
        (
            "service",
            "climate",
            "set_temperature",
            {"entity_id": "climate.polar", "hvac_mode": "cool", "temperature": 16.0},
        )
    ]


async def test_solo_envio_modo_y_temperatura_sin_disponible_no_se_envian() -> None:
    link = FakeLink()
    link.data["climate.polar"] = state("unavailable")
    for accion, valor in (("modo", "frío"), ("temperatura", "frío 16")):
        result = await run(link, "polar", accion, valor, devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert result.spoken == "polar no responde."
    assert services(link) == []

    del link.data["climate.polar"]
    for accion, valor in (("modo", "frío"), ("temperatura", "frío 16")):
        result = await run(link, "polar", accion, valor, devices=de_solo_envio())
        assert result is not None and result.ok is False
        assert result.spoken == "polar no responde."
    assert services(link) == []


# --- riego, opción, botón y sensor ------------------------------------------


async def test_riego_abre_y_cierra() -> None:
    link = FakeLink()
    link.data["valve.riego"] = state("closed")
    link.mutate = lambda fake, _d, service, _data: fake.data.__setitem__(
        "valve.riego", state("open" if service == "open_valve" else "closed")
    )
    opened = await run(link, "riego", "abrir")
    assert opened is not None and opened.spoken == "Listo, abrí riego."
    closed = await run(link, "riego", "cerrar")
    assert closed is not None and closed.spoken == "Listo, cerré riego."


async def test_riego_refleja_opening_y_closing_en_el_estado() -> None:
    link = FakeLink()
    link.data["valve.riego"] = state("opening")
    opening = await run(link, "riego", "estado")
    assert opening is not None and opening.spoken == "riego está abriéndose."
    link.data["valve.riego"] = state("closing")
    closing = await run(link, "riego", "estado")
    assert closing is not None and closing.spoken == "riego está cerrándose."


async def test_riego_confirma_mientras_sigue_abriendo_o_cerrando() -> None:
    link = FakeLink()
    link.data["valve.riego"] = state("closed")
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__("valve.riego", state("opening"))
    opened = await run(link, "riego", "abrir")
    assert opened is not None and opened.ok is True
    assert opened.spoken == "Listo, abrí riego."

    link.data["valve.riego"] = state("open")
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__("valve.riego", state("closing"))
    closed = await run(link, "riego", "cerrar")
    assert closed is not None and closed.ok is True
    assert closed.spoken == "Listo, cerré riego."


async def test_opcion_compara_sin_mayusculas_ni_acentos() -> None:
    link = FakeLink()
    link.data["select.opcion"] = state("Series", options=["Películas", "Series"])
    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__(
        "select.opcion", state(data["option"], options=["Películas", "Series"])
    )
    result = await run(link, "opcion", "elegir", "peliculas")
    assert result is not None and result.ok is True
    assert ("service", "select", "select_option", {"entity_id": "select.opcion", "option": "Películas"}) in services(link)
    assert result.spoken == "Listo, elegí Películas en opcion."

    missing = await run(link, "opcion", "elegir", "deportes")
    assert missing is not None and missing.ok is False


async def test_boton_pulsa_y_no_inventa_confirmacion() -> None:
    link = FakeLink()
    link.data["button.boton"] = state("unknown")
    result = await run(link, "boton", "pulsar")
    assert result is not None and result.ok is True
    assert result.spoken == "Pulsé boton."
    assert ("service", "button", "press", {"entity_id": "button.boton"}) in services(link)


async def test_boton_acepta_la_marca_de_tiempo_y_rechaza_unavailable() -> None:
    link = FakeLink()
    link.data["button.boton"] = state("2026-12-20T12:00:00+00:00")
    stamped = await run(link, "boton", "pulsar")
    assert stamped is not None and stamped.ok is True

    link.data["button.boton"] = state("unavailable")
    quiet = await run(link, "boton", "pulsar")
    assert quiet is not None and quiet.ok is False
    assert quiet.spoken == "boton no responde."
    assert len(services(link)) == 1


async def test_sensor_lee_estado_con_unidad() -> None:
    link = FakeLink()
    link.data["sensor.sensor"] = state("23.5", unit_of_measurement="°C")
    result = await run(link, "sensor", "estado")
    assert result is not None and result.ok is True
    assert result.spoken == "sensor marca 23.5 °C."


# --- parlante ----------------------------------------------------------------


async def test_parlante_volumen_y_play() -> None:
    link = FakeLink()
    link.data["media_player.parlante"] = state("paused", volume_level=0.3)
    link.mutate = lambda fake, _d, service, data: fake.data.__setitem__(
        "media_player.parlante",
        state("playing" if service == "media_play" else "paused", volume_level=data.get("volume_level", 0.3)),
    )
    volume = await run(link, "parlante", "volumen", "55")
    assert volume is not None and volume.ok is True
    assert ("service", "media_player", "volume_set", {"entity_id": "media_player.parlante", "volume_level": 0.55}) in services(link)
    play = await run(link, "parlante", "play")
    assert play is not None and play.ok is True
    assert ("service", "media_player", "media_play", {"entity_id": "media_player.parlante"}) in services(link)

    out = await run(link, "parlante", "volumen", "150")
    assert out is not None and out.ok is False
    assert "0 a 100" in out.spoken


# --- tele --------------------------------------------------------------------


def tele_link() -> FakeLink:
    link = FakeLink()
    link.data[TELE] = state("on")
    link.script_results.update(
        {
            "asistente_tele_reproductor": {"resultado": "listo", "accion": "encender", "motivo": ""},
            "asistente_tele_abrir": {"resultado": "listo", "fuente": "Netflix", "motivo": "", "candidatos": []},
            "asistente_tele_youtube": {"resultado": "listo", "busqueda": "gatitos", "video": "", "url": "", "motivo": ""},
            "asistente_tele_boton": {"resultado": "listo", "boton": "ENTER", "pulsaciones": 1, "motivo": ""},
            "asistente_tele_pantalla": {"resultado": "listo", "estado": "apagar", "motivo": ""},
            "asistente_volumen": {"resultado": "listo", "nivel": 30, "objetivo": 30, "intentos": 1, "motivo": ""},
        }
    )
    return link


async def test_tele_llama_los_scripts_con_respuesta() -> None:
    link = tele_link()
    on = await run(link, "tele", "encender")
    assert on is not None and on.ok is True
    assert ("script", "asistente_tele_reproductor", {"entidad": TELE, "accion": "encender"}) in scripts(link)
    abrir = await run(link, "tele", "abrir", "Netflix")
    assert abrir is not None and abrir.ok is True
    assert ("script", "asistente_tele_abrir", {"entidad": TELE, "nombre": "Netflix"}) in scripts(link)
    youtube = await run(link, "tele", "youtube", "gatitos")
    assert youtube is not None and youtube.ok is True
    assert ("script", "asistente_tele_youtube", {"entidad": TELE, "busqueda": "gatitos", "video": ""}) in scripts(link)
    boton = await run(link, "tele", "boton", "ENTER")
    assert boton is not None and boton.ok is True
    assert ("script", "asistente_tele_boton", {"entidad": TELE, "boton": "ENTER"}) in scripts(link)
    pantalla = await run(link, "tele", "pantalla", "apagar")
    assert pantalla is not None and pantalla.ok is True
    assert ("script", "asistente_tele_pantalla", {"entidad": TELE, "estado": "apagar"}) in scripts(link)
    volumen = await run(link, "tele", "volumen", "30")
    assert volumen is not None and volumen.ok is True
    assert ("script", "asistente_volumen", {"entidad": TELE, "nivel": 30}) in scripts(link)
    subir = await run(link, "tele", "subir_volumen")
    assert subir is not None and subir.ok is True
    assert ("script", "asistente_volumen", {"entidad": TELE, "cambio": 10}) in scripts(link)


async def test_tele_fallo_del_script_no_dice_listo() -> None:
    link = tele_link()
    link.script_results["asistente_tele_reproductor"] = {"resultado": "fallo", "accion": "encender", "motivo": "el televisor no se encendio"}
    result = await run(link, "tele", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "No pude encender la tele."


# --- automatizacion ----------------------------------------------------------


def automatico(**overrides) -> dict[str, Dispositivo]:
    base = Dispositivo("automatizacion", "automatizacion", "automation.automatizacion")
    return sensors(automatizacion=replace(base, **overrides))


def test_automatizacion_solo_admite_los_servicios_turn() -> None:
    assert _TIPOS["automatizacion"] == ("activar", "desactivar", "estado")
    assert servicios("automatizacion") == {("automation", "turn_on"), ("automation", "turn_off")}
    assert presupuesto("automatizacion") == 10.0


async def test_automatizacion_activa_y_confirma() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("off")
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__(
        "automation.automatizacion", state("on")
    )
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is True
    assert result.spoken == "Listo, activé automatizacion."
    assert services(link) == [("service", "automation", "turn_on", {"entity_id": "automation.automatizacion"})]


async def test_automatizacion_desactiva_y_confirma() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("on")
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__(
        "automation.automatizacion", state("off")
    )
    result = await run(link, "automatizacion", "desactivar")
    assert result is not None and result.ok is True
    assert result.spoken == "Listo, desactivé automatizacion."
    assert services(link) == [("service", "automation", "turn_off", {"entity_id": "automation.automatizacion"})]


async def test_automatizacion_ya_estaba_no_manda_nada() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("on")
    activa = await run(link, "automatizacion", "activar")
    assert activa is not None and activa.spoken == "automatizacion ya estaba activada."
    link.data["automation.automatizacion"] = state("off")
    inactiva = await run(link, "automatizacion", "desactivar")
    assert inactiva is not None and inactiva.spoken == "automatizacion ya estaba desactivada."
    assert services(link) == []


async def test_automatizacion_estado() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("on")
    on = await run(link, "automatizacion", "estado")
    assert on is not None and on.spoken == "automatizacion está activada."
    link.data["automation.automatizacion"] = state("off")
    off = await run(link, "automatizacion", "estado")
    assert off is not None and off.spoken == "automatizacion está desactivada."


async def test_automatizacion_no_disponible_no_responde() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("unavailable")
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is False
    assert result.spoken == "automatizacion no responde."
    assert services(link) == []


async def test_automatizacion_error_de_ha_no_dice_listo() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("off")
    link.service_ok = False
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is False
    assert result.spoken == "No pude activar automatizacion."


async def test_automatizacion_sin_confirmacion_del_estado() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("off")
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is False
    assert result.spoken == "Lo mandé, pero no pude confirmarlo."


async def test_automatizacion_sin_estado_al_confirmar_no_responde() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("off")

    def apagar(fake, _d, _s, _data):
        fake.data["automation.automatizacion"] = state("unavailable")

    link.mutate = apagar
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is False
    assert result.spoken == "automatizacion no responde."


async def test_automatizacion_exige_control_encendido() -> None:
    link = FakeLink()
    link.data[CONTROL] = state("off")
    link.data["automation.automatizacion"] = state("off")
    result = await run(link, "automatizacion", "activar")
    assert result is not None and result.ok is False
    assert result.spoken == "El control de la casa está desactivado."
    assert services(link) == []


async def test_solo_estado_rechaza_activar_y_desactivar_sin_mandar_nada() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("off")
    session = SessionState()
    devices = automatico(opciones={"solo_estado": True})
    for accion in ("activar", "desactivar"):
        for confirmado in (False, True):
            result = await ejecutar(
                link, "automatizacion", accion, confirmado=confirmado, devices=devices, state=session
            )
            assert result is not None and result.ok is False
            assert result.spoken == "automatizacion solo se consulta; no se puede activar ni desactivar."
    assert session.pending == {}
    assert services(link) == []
    assert link.calls == []


async def test_solo_estado_permite_estado() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("on")
    result = await run(link, "automatizacion", "estado", devices=automatico(opciones={"solo_estado": True}))
    assert result is not None and result.spoken == "automatizacion está activada."


async def test_confirmar_desactivar_pide_confirmacion() -> None:
    link = FakeLink()
    link.data["automation.automatizacion"] = state("on")
    link.mutate = lambda fake, _d, _s, _data: fake.data.__setitem__(
        "automation.automatizacion", state("off")
    )
    devices = automatico(confirmar=frozenset({"desactivar"}))
    session = SessionState()
    now = [10.0]
    first = await ejecutar(link, "automatizacion", "desactivar", devices=devices, state=session, now=lambda: now[0])
    assert first is not None and "falta confirmar" in first.spoken
    assert services(link) == []
    now[0] += 2
    done = await ejecutar(
        link, "automatizacion", "desactivar", confirmado=True, devices=devices, state=session, now=lambda: now[0]
    )
    assert done is not None and done.spoken == "Listo, desactivé automatizacion."
    assert services(link) == [("service", "automation", "turn_off", {"entity_id": "automation.automatizacion"})]


def test_la_herramienta_marca_automatizacion_de_solo_consulta() -> None:
    devices = automatico(opciones={"solo_estado": True})
    tool = funcion(dispositivo(devices))
    assert "solo consulta" in tool["description"]
    assert "no se puede ejecutar a mano" in tool["description"]
    assert "activar" in tool["description"] and "desactivar" in tool["description"]


def test_las_instrucciones_dicen_que_una_automatizacion_no_se_ejecuta_a_mano() -> None:
    from nucleo.prompt import instructions

    text = instructions(False)
    assert "automatización" in text
    assert "no se ejecuta a mano" in text


# --- rechazos y control ------------------------------------------------------


async def test_accion_que_no_corresponde_al_tipo() -> None:
    link = FakeLink()
    result = await run(link, "sensor", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "No puedo hacer esa acción con sensor."
    assert link.calls == []


async def test_nombre_fuera_de_la_lista() -> None:
    link = FakeLink()
    result = await run(link, "switch.sala", "encender")
    assert result is not None and result.ok is False
    assert result.spoken == "Ese dispositivo no está en la lista."
    assert link.calls == []


async def test_todo_exige_control_encendido_tambien_las_lecturas() -> None:
    link = FakeLink()
    link.data[CONTROL] = state("off")
    link.data["switch.sala"] = state("on")
    for accion in ("encender", "estado"):
        result = await run(link, "sala", accion)
        assert result is not None and result.ok is False
        assert result.spoken == "El control de la casa está desactivado."
    assert services(link) == []


# --- confirmación ------------------------------------------------------------


def confirmable() -> dict[str, Dispositivo]:
    return sensors(sala=Dispositivo("sala", "interruptor", "switch.sala", confirmar=frozenset({"apagar"})))


async def test_confirmar_pide_confirmacion_y_ejecuta_una_sola_vez() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("on")
    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__("switch.sala", state("off"))
    session = SessionState()
    devices = confirmable()
    now = [100.0]
    first = await ejecutar(link, "sala", "apagar", devices=devices, state=session, now=lambda: now[0])
    assert first is not None and first.ok is True
    assert "falta confirmar" in first.spoken
    assert services(link) == []

    too_soon = await ejecutar(
        link, "sala", "apagar", confirmado=True, devices=devices, state=session, now=lambda: now[0] + 1
    )
    assert too_soon is not None and "falta confirmar" in too_soon.spoken
    assert services(link) == []

    now[0] += 2
    done = await ejecutar(
        link, "sala", "apagar", confirmado=True, devices=devices, state=session, now=lambda: now[0]
    )
    assert done is not None and done.ok is True
    assert done.spoken == "Listo, apagué sala."
    assert len(services(link)) == 1

    again = await ejecutar(
        link, "sala", "apagar", confirmado=True, devices=devices, state=session, now=lambda: now[0]
    )
    assert again is not None and "falta confirmar" in again.spoken
    assert len(services(link)) == 1

    now[0] += 61
    expired = await ejecutar(
        link, "sala", "apagar", confirmado=True, devices=devices, state=session, now=lambda: now[0]
    )
    assert expired is not None and "falta confirmar" in expired.spoken
    assert len(services(link)) == 1


async def test_no_pide_confirmacion_con_el_control_apagado() -> None:
    link = FakeLink()
    link.data[CONTROL] = state("off")
    link.data["switch.sala"] = state("on")
    session = SessionState()
    result = await ejecutar(link, "sala", "apagar", devices=confirmable(), state=session)
    assert result is not None and result.ok is False
    assert result.spoken == "El control de la casa está desactivado."
    assert session.pending == {}
    assert services(link) == []


async def test_no_pide_confirmacion_con_un_valor_invalido() -> None:
    link = FakeLink()
    link.data["select.opcion"] = state("Series", options=["Películas", "Series"])
    devices = sensors(opcion=Dispositivo("opcion", "opcion", "select.opcion", confirmar=frozenset({"elegir"})))
    session = SessionState()
    result = await ejecutar(link, "opcion", "elegir", "deportes", devices=devices, state=session)
    assert result is not None and result.ok is False
    assert result.spoken == "opcion no tiene esa opción."
    assert session.pending == {}
    assert services(link) == []


async def test_confirmar_con_otro_valor_vuelve_a_pedir_confirmacion() -> None:
    link = FakeLink()
    link.data["select.opcion"] = state("Series", options=["Películas", "Series"])
    link.mutate = lambda fake, _d, _s, data: fake.data.__setitem__(
        "select.opcion", state(data["option"], options=["Películas", "Series"])
    )
    devices = sensors(opcion=Dispositivo("opcion", "opcion", "select.opcion", confirmar=frozenset({"elegir"})))
    session = SessionState()
    now = [200.0]
    first = await ejecutar(link, "opcion", "elegir", "Series", devices=devices, state=session, now=lambda: now[0])
    assert first is not None and "falta confirmar" in first.spoken
    now[0] += 3
    other = await ejecutar(
        link, "opcion", "elegir", "Películas", confirmado=True, devices=devices, state=session, now=lambda: now[0]
    )
    assert other is not None and "falta confirmar" in other.spoken
    assert session.pending["opcion"][0] == "elegir"
    assert session.pending["opcion"][1] == "peliculas"
    assert services(link) == []


async def test_confirmar_modo_con_el_clima_no_disponible_dice_que_no_responde() -> None:
    link = FakeLink()
    link.data["climate.clima"] = state("unavailable")
    devices = sensors(clima=Dispositivo("clima", "clima", "climate.clima", confirmar=frozenset({"encender", "modo"})))
    session = SessionState()
    result = await ejecutar(link, "clima", "modo", "heat", devices=devices, state=session)
    assert result is not None and result.ok is False
    assert result.spoken == "clima no responde."
    assert session.pending == {}
    assert services(link) == []


async def test_un_si_que_cae_con_el_aparato_caido_descarta_el_pendiente() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("on")
    session = SessionState()
    now = [100.0]
    kwargs = {"devices": confirmable(), "state": session, "now": lambda: now[0]}
    await ejecutar(link, "sala", "apagar", **kwargs)

    link.data["switch.sala"] = state("unavailable")
    now[0] += 5
    caido = await ejecutar(link, "sala", "apagar", confirmado=True, **kwargs)
    assert caido is not None and caido.spoken == "sala no responde."

    link.data["switch.sala"] = state("on")
    now[0] += 25
    again = await ejecutar(link, "sala", "apagar", confirmado=True, **kwargs)
    assert again is not None and "falta confirmar" in again.spoken
    assert services(link) == []


async def test_un_bloqueo_sin_confirmado_no_borra_el_pendiente() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("on")
    session = SessionState()
    now = [100.0]
    kwargs = {"devices": confirmable(), "state": session, "now": lambda: now[0]}
    await ejecutar(link, "sala", "apagar", **kwargs)
    pendiente = dict(session.pending)

    link.data["switch.sala"] = state("unavailable")
    now[0] += 5
    caido = await ejecutar(link, "sala", "apagar", **kwargs)
    assert caido is not None and caido.spoken == "sala no responde."
    assert session.pending == pendiente


# --- duplicados --------------------------------------------------------------


async def test_orden_repetible_no_se_ejecuta_dos_veces_en_menos_de_dos_segundos() -> None:
    link = FakeLink()
    link.data["button.boton"] = state("unknown")
    session = SessionState()
    now = [50.0]
    first = await ejecutar(link, "boton", "pulsar", devices=sensors(), state=session, now=lambda: now[0])
    now[0] += 0.5
    second = await ejecutar(link, "boton", "pulsar", devices=sensors(), state=session, now=lambda: now[0])
    assert first == second
    assert len(services(link)) == 1

    now[0] += 2
    third = await ejecutar(link, "boton", "pulsar", devices=sensors(), state=session, now=lambda: now[0])
    assert third is not None and third.ok is True
    assert len(services(link)) == 2


async def test_lo_idempotente_puede_repetirse() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("on")
    session = SessionState()
    now = [10.0]
    await ejecutar(link, "sala", "encender", devices=sensors(), state=session, now=lambda: now[0])
    now[0] += 0.2
    await ejecutar(link, "sala", "encender", devices=sensors(), state=session, now=lambda: now[0])
    assert len(link.calls) > 0


# --- cliente HA con lista blanca --------------------------------------------


async def test_el_cliente_ha_solo_usa_la_lista_blanca() -> None:
    from nucleo.ha import HomeAssistant

    fake = await FakeHAHttp().start()
    try:
        async with __import__("aiohttp").ClientSession() as session:
            client = HomeAssistant(
                session,
                fake.url,
                HA_TOKEN,
                CONTROL,
                5,
                ["switch.sala", CONTROL, TELE],
                services={("switch", "turn_on")},
                scripts={"asistente_tele_boton"},
            )
            assert await client.read("switch.sala") == {"state": "off", "attributes": {}}
            assert await client.read("switch.otra") is None
            assert await client.service("switch", "turn_on", {"entity_id": "switch.otra"}) is False
            assert await client.service("switch", "turn_on", {"entity_id": CONTROL}) is False
            assert await client.service("switch", "turn_on", {"entity_id": "switch.sala"}) is True
            assert await client.script("asistente_tele_boton", {"entidad": TELE, "boton": "ENTER"}) == {
                "resultado": "listo"
            }
            assert await client.script("asistente_tele_boton", {"entidad": "media_player.otra"}) is None
            assert await client.script("script.prohibido", {"entidad": TELE}) is None
        assert not any("OTHER" in call for call in fake.calls)
    finally:
        await fake.stop()


async def test_el_script_no_se_recorta_al_timeout_de_ha() -> None:
    from nucleo.ha import HomeAssistant

    fake = await FakeHAHttp().start()
    fake.script_delay = 0.5
    try:
        async with __import__("aiohttp").ClientSession() as session:
            client = HomeAssistant(
                session,
                fake.url,
                HA_TOKEN,
                CONTROL,
                0.1,
                [CONTROL, TELE],
                scripts={"asistente_tele_boton"},
            )
            answer = await client.script("asistente_tele_boton", {"entidad": TELE, "boton": "ENTER"}, timeout_s=5)
            assert answer == {"resultado": "listo"}
    finally:
        await fake.stop()


async def test_la_lectura_si_se_recorta_al_timeout_de_ha() -> None:
    from nucleo.ha import HomeAssistant

    fake = await FakeHAHttp().start()
    fake.state_delay = 0.5
    try:
        async with __import__("aiohttp").ClientSession() as session:
            client = HomeAssistant(session, fake.url, HA_TOKEN, CONTROL, 0.1, [CONTROL, "switch.sala"])
            assert await client.read("switch.sala", timeout_s=5) is None
    finally:
        await fake.stop()


class FakeHAHttp:
    def __init__(self) -> None:
        self.calls: list[tuple] = []
        self._runner: web.AppRunner | None = None
        self.url = ""
        self.state_delay = 0.0
        self.script_delay = 0.0
        self.states = {"switch.sala": {"state": "off", "attributes": {}}}
        self.script_responses = {"asistente_tele_boton": {"resultado": "listo"}}

    async def start(self) -> FakeHAHttp:
        app = web.Application()
        app.router.add_get("/api/states/{entity_id}", self._state)
        app.router.add_post("/api/services/{domain}/{service}", self._service)
        app.router.add_route("*", "/{tail:.*}", self._other)
        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        self._runner = runner
        self.url = f"http://127.0.0.1:{runner.addresses[0][1]}"
        return self

    async def stop(self) -> None:
        if self._runner is not None:
            await self._runner.cleanup()

    async def _state(self, request: web.Request) -> web.Response:
        entity = request.match_info["entity_id"]
        self.calls.append(("GET", entity))
        if self.state_delay:
            await asyncio.sleep(self.state_delay)
        payload = self.states.get(entity)
        if payload is None:
            return web.Response(status=404)
        return web.json_response({"entity_id": entity, **payload})

    async def _service(self, request: web.Request) -> web.Response:
        domain = request.match_info["domain"]
        service = request.match_info["service"]
        body = await request.json()
        self.calls.append(("POST", domain, service, request.query.get("return_response")))
        if domain == "script":
            await asyncio.sleep(self.script_delay)
            response = self.script_responses.get(service)
            return web.json_response({"changed_states": [], "service_response": response})
        return web.json_response([])

    async def _other(self, request: web.Request) -> web.Response:
        self.calls.append(("OTHER", request.method, request.path))
        return web.Response(status=500)


# --- servidor: presupuesto por tipo y paralelismo ----------------------------


class FakeTeleHttpHA(FakeHAHttp):
    def __init__(self) -> None:
        super().__init__()
        self.states.update(
            {
                CONTROL: {"state": "on", "attributes": {}},
                TELE: {"state": "on", "attributes": {}},
            }
        )
        self.script_responses.update(
            {
                "asistente_tele_reproductor": {"resultado": "listo", "accion": "encender", "motivo": ""},
            }
        )

    async def _service(self, request: web.Request) -> web.Response:
        domain = request.match_info["domain"]
        if domain == "script":
            service = request.match_info["service"]
            body = await request.json()
            self.calls.append(("POST", domain, service, request.query.get("return_response")))
            await asyncio.sleep(self.script_delay)
            return web.json_response(
                {"changed_states": [], "service_response": self.script_responses.get(service, {"resultado": "listo"})}
            )
        return await super()._service(request)


async def _gemini_server(tmp: Path, gemini: FakeGemini, ha: FakeHAHttp) -> tuple[CoreServer, str]:
    path = _config(
        tmp,
        dispositivos=(
            ("sala", {"tipo": "interruptor", "entidad": "switch.sala"}),
            ("tele", {"tipo": "tele", "entidad": TELE}),
        ),
    )
    text = path.read_text(encoding="utf-8")
    text = text.replace("http://127.0.0.1:9", gemini.url, 1)
    text = text.replace("http://127.0.0.1:9", ha.url, 1)
    path.write_text(text, encoding="utf-8")
    server = CoreServer(load_config(path))
    await server.start()
    token = enroll(server.config.data_dir, "tablet")
    return server, token


async def _open(server: CoreServer, token: str) -> str:
    status, body, _headers = await request(
        server, "POST", "/v1/live/session", token=token, json_body={"mode": "station", "offer_sdp": OFFER_AUDIO}
    )
    assert status == 201
    return json.loads(body)["session_id"]


async def test_una_tele_lenta_no_bloquea_una_luz(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    ha.script_delay = 1.5
    server, token = await _gemini_server(tmp_path, gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        tele = asyncio.create_task(
            request(
                server,
                "POST",
                route,
                token=token,
                json_body={"call_id": "tele", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "encender"}},
                timeout_s=10,
            )
        )
        await asyncio.sleep(0.2)
        started = time.monotonic()
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={"call_id": "luz", "name": "luz", "arguments": {"area": "living", "estado": "off"}},
            timeout_s=10,
        )
        elapsed = time.monotonic() - started
        assert status == 200 and elapsed < 0.8
        status, body, _headers = await tele
        assert status == 200
        assert json.loads(body)["is_error"] is False
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_el_servidor_deduplica_la_misma_orden_con_call_id_distinto(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "dedup", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        args = {"nombre": "tele", "accion": "boton", "valor": "ENTER"}
        _s, first, _h = await request(
            server, "POST", route, token=token,
            json_body={"call_id": "a", "name": "dispositivo", "arguments": args},
        )
        _s, second, _h = await request(
            server, "POST", route, token=token,
            json_body={"call_id": "b", "name": "dispositivo", "arguments": args},
        )
        assert json.loads(first) == json.loads(second)
        botones = [call for call in ha.calls if call[0] == "POST" and call[1] == "script" and call[2] == "asistente_tele_boton"]
        assert len(botones) == 1
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_dos_ordenes_distintas_al_mismo_aparato_corren_a_la_vez(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    ha.script_delay = 0.3
    server, token = await _gemini_server(tmp_path / "concurrentes", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        primera = asyncio.create_task(
            request(
                server, "POST", route, token=token, timeout_s=10,
                json_body={"call_id": "a", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "boton", "valor": "ENTER"}},
            )
        )
        segunda = asyncio.create_task(
            request(
                server, "POST", route, token=token, timeout_s=10,
                json_body={"call_id": "b", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "boton", "valor": "BACK"}},
            )
        )
        status_a, body_a, _h = await primera
        status_b, body_b, _h = await segunda
        assert status_a == 200 and status_b == 200
        assert json.loads(body_a)["is_error"] is False
        assert json.loads(body_b)["is_error"] is False
        botones = [call for call in ha.calls if call[0] == "POST" and call[1] == "script" and call[2] == "asistente_tele_boton"]
        assert len(botones) == 2
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_cerrar_la_sesion_a_mitad_de_una_orden_corta_la_siguiente(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    ha.script_delay = 0.8
    server, token = await _gemini_server(tmp_path / "cierre", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        primera = asyncio.create_task(
            request(
                server, "POST", route, token=token, timeout_s=10,
                json_body={"call_id": "a", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "encender"}},
            )
        )
        await asyncio.sleep(0.2)
        segunda = asyncio.create_task(
            request(
                server, "POST", route, token=token, timeout_s=10,
                json_body={"call_id": "b", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "pausa"}},
            )
        )
        await asyncio.sleep(0.1)
        revoke(server.config.data_dir, "tablet")
        status_b, body_b, _h = await segunda
        assert status_b == 409
        await primera
        reproducir = [
            call for call in ha.calls
            if call[0] == "POST" and call[1] == "script" and call[2] == "asistente_tele_reproductor"
        ]
        assert len(reproducir) == 1
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_nombres_desconocidos_comparten_un_solo_candado(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "candados", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        for index in range(3):
            status, _body, _h = await request(
                server, "POST", route, token=token,
                json_body={"call_id": f"fantasma{index}", "name": "dispositivo", "arguments": {"nombre": f"fantasma{index}", "accion": "encender"}},
            )
            assert status == 200
        assert len(server._slots[0].tool_locks) == 1
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_herramienta_desconocida_no_ejecuta_nada_en_la_casa(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "desconocida", gemini, ha)
    try:
        session_id = await _open(server, token)
        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/tool",
            token=token,
            json_body={"call_id": "ajeno1", "name": "no_es_para_mi", "arguments": {}},
        )
        assert status == 200
        payload = json.loads(body)
        assert payload["is_error"] is True
        assert payload["result"] == "No tengo esa herramienta."
        assert not any(call[0] == "POST" for call in ha.calls)
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_argumentos_hostiles_llegan_como_pedido_invalido(tmp_path: Path) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "hostiles", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        casos = (
            {"nombre": ["tele"], "accion": "encender"},
            {"nombre": "tele", "accion": "encender", "valor": 30},
            {"nombre": "tele", "accion": "encender", "confirmado": "si"},
            {"nombre": "tele", "accion": "encender", "extra": 1},
        )
        for index, arguments in enumerate(casos):
            status, body, _h = await request(
                server, "POST", route, token=token,
                json_body={"call_id": f"hostil{index}", "name": "dispositivo", "arguments": arguments},
            )
            assert status == 200
            assert json.loads(body) == {"result": "No entendí ese pedido.", "is_error": True}
        assert not [call for call in ha.calls if call[0] == "POST" and call[1] == "script"]
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_el_log_no_copia_nombres_fuera_de_la_configuracion(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    import logging

    caplog.set_level(logging.INFO)
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "log", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        caplog.clear()
        status, _body, _h = await request(
            server, "POST", route, token=token,
            json_body={"call_id": "log1", "name": "dispositivo", "arguments": {"nombre": "fantasma\ninyectado", "accion": "encender\nraro"}},
        )
        assert status == 200
        assert "pieza=?" in caplog.text
        assert "estado=?" in caplog.text
        assert "inyectado" not in caplog.text
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


async def test_orden_que_ya_no_alcanza_responde_ocupado_sin_mandarla(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.herramientas as server_mod

    monkeypatch.setattr(server_mod, "presupuesto_dispositivo", lambda _tipo: 0.0)
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "ocupado", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        status, body, _h = await request(
            server, "POST", route, token=token,
            json_body={"call_id": "ocupado", "name": "dispositivo", "arguments": {"nombre": "tele", "accion": "encender"}},
        )
        assert status == 200
        assert json.loads(body) == {"result": "El aparato sigue ocupado. No mandé la orden.", "is_error": True}
        assert not [call for call in ha.calls if call[0] == "POST" and call[1] == "script"]
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()


# --- revisión PR 44: deadline de herramienta contra sesión viva --------------


async def test_deadline_vencido_con_sesion_viva_no_expira_la_sesion() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("off")
    original = link.read

    async def slow_read(entity, timeout_s=None):
        await asyncio.sleep(0.02 if entity == CONTROL else 0.06)
        return await original(entity, timeout_s)

    link.read = slow_read
    deadline = asyncio.get_running_loop().time() + 0.07

    async def alive() -> bool:
        return True

    result = await run(link, "sala", "encender", deadline=deadline, before_command=alive)
    assert result is not None, "un deadline vencido no puede parecer una sesión expirada"
    assert result.ok is False
    assert "No pude" in result.spoken


async def test_deadline_vencido_en_un_script_tampoco_expira_la_sesion() -> None:
    link = FakeLink()
    deadline = asyncio.get_running_loop().time() - 0.01

    async def alive() -> bool:
        return True

    result = await run(link, "tele", "boton", "ENTER", deadline=deadline, before_command=alive)
    assert result is not None, "un script sin tiempo no puede parecer una sesión expirada"
    assert result.ok is False
    assert "No pude" in result.spoken
    assert scripts(link) == []


async def test_sesion_vencida_sigue_devolviendo_none_para_el_409() -> None:
    link = FakeLink()
    link.data["switch.sala"] = state("off")

    async def revocada() -> bool:
        return False

    result = await run(link, "sala", "encender", before_command=revocada)
    assert result is None
    assert services(link) == []


# --- revisión PR 44: session.recent -----------------------------------------


async def test_session_recent_cachea_lo_ya_enviado_aunque_falle() -> None:
    link = FakeLink()
    link.data["button.boton"] = state("on")
    link.service_ok = False
    session = SessionState()
    failed = await run(link, "boton", "pulsar", state=session)
    assert failed is not None and failed.ok is False
    assert ("boton", "pulsar", "") in session.recent

    retried = await run(link, "boton", "pulsar", state=session)
    assert retried is not None and retried.ok is False
    assert len(services(link)) == 1


class _ScriptSinRespuesta(FakeLink):
    async def script(self, name: str, data: dict, timeout_s: float | None = None, envio=None) -> dict | None:
        self.calls.append(("script", name, data, timeout_s))
        await asyncio.sleep((timeout_s or 0) + 0.01)
        if envio is not None:
            envio.sent = True
            envio.sin_respuesta = True
        return None


async def test_subir_volumen_sin_respuesta_no_se_repite() -> None:
    link = _ScriptSinRespuesta()
    session = SessionState()
    clock = [0.0]
    loop = asyncio.get_running_loop()
    first = await run(
        link,
        "tele",
        "subir_volumen",
        state=session,
        now=lambda: clock[0],
        deadline=loop.time() + 0.05,
    )
    assert first is not None and first.ok is False
    assert first.spoken == "Lo mandé, pero no pude confirmarlo."

    clock[0] = 0.5
    again = await run(
        link,
        "tele",
        "subir_volumen",
        state=session,
        now=lambda: clock[0],
        deadline=loop.time() + 0.05,
    )
    assert again is not None and again.spoken == "Lo mandé, pero no pude confirmarlo."
    assert len(scripts(link)) == 1


async def test_control_apagado_no_bloquea_el_reintento() -> None:
    link = FakeLink()
    link.script_results["asistente_volumen"] = {"resultado": "listo"}
    session = SessionState()
    clock = [0.0]
    link.data[CONTROL] = state("off")
    first = await run(link, "tele", "subir_volumen", state=session, now=lambda: clock[0])
    assert first is not None and first.ok is False
    assert scripts(link) == []
    assert session.recent == {}

    clock[0] = 1.0
    link.data[CONTROL] = state("on")
    second = await run(link, "tele", "subir_volumen", state=session, now=lambda: clock[0])
    assert second is not None and second.ok is True
    assert len(scripts(link)) == 1


async def test_session_recent_purga_lo_vencido_al_escribir() -> None:
    link = FakeLink()
    link.data["button.boton"] = state("on")
    session = SessionState()
    session.recent[("tele", "abrir", "viejo")] = (
        100.0 - DEDUP_S - 1.0,
        Resultado(True, "viejo"),
    )
    session.recent[("tele", "abrir", "fresco")] = (
        100.0 - DEDUP_S / 2,
        Resultado(True, "fresco"),
    )
    result = await run(link, "boton", "pulsar", state=session, now=lambda: 100.0)
    assert result is not None and result.ok is True
    assert ("tele", "abrir", "viejo") not in session.recent
    assert ("tele", "abrir", "fresco") in session.recent
    assert session.recent[("boton", "pulsar", "")][0] == 100.0


# --- revisión PR 44: defensa en profundidad de la entidad de control ---------


async def test_ha_turn_y_script_rechazan_la_entidad_de_control() -> None:
    from aiohttp import ClientSession

    from nucleo.ha import HomeAssistant

    fake = await FakeHAHttp().start()
    fake.states["switch.asistente_control"] = {"state": "on", "attributes": {}}
    fake.script_responses["asistente_volumen"] = {"resultado": "listo"}
    control = "switch.asistente_control"
    try:
        async with ClientSession() as session:
            client = HomeAssistant(
                session,
                fake.url,
                HA_TOKEN,
                control,
                5,
                [control, TELE],
                services={("switch", "turn_on")},
                scripts={"asistente_volumen"},
            )
            assert await client.turn(control, True) is False
            assert await client.script("asistente_volumen", {"entidad": control}) is None
        assert [call for call in fake.calls if call[0] == "POST"] == []
    finally:
        await fake.stop()


def test_control_flag_entity_no_puede_ser_luz_ni_dispositivo() -> None:
    base = _config(
        _scratch("control-choque"),
        dispositivos=(("sala", {"tipo": "interruptor", "entidad": "switch.sala"}),),
    )
    text = base.read_text(encoding="utf-8")
    for index, entity in enumerate((LIGHT, "switch.sala")):
        path = base.with_name(f"config-choque-{index}.toml")
        path.write_text(
            text.replace(
                f"control_flag_entity = {CONTROL!r}",
                f"control_flag_entity = {entity!r}",
            ),
            encoding="utf-8",
        )
        with pytest.raises(ConfigError):
            _load(path)


async def test_deadline_de_herramienta_no_responde_409_con_sesion_viva(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    gemini = await FakeGemini().start()
    ha = await FakeTeleHttpHA().start()
    server, token = await _gemini_server(tmp_path / "deadline-http", gemini, ha)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"

        async def sin_resultado(*_args, **_kwargs):
            return None

        monkeypatch.setattr(server._herramientas, "_run_tool", sin_resultado)
        status, body, _h = await request(
            server, "POST", route, token=token,
            json_body={
                "call_id": "a",
                "name": "dispositivo",
                "arguments": {"nombre": "sala", "accion": "encender"},
            },
        )
        payload = json.loads(body)
        assert status == 200
        assert payload["is_error"] is True
        assert payload["result"] == "No pude terminar esa orden a tiempo."

        # La sesión se cierra con el pedido ya adentro. Cerrada de antemano,
        # la vigilancia la retira en 50 ms y la respuesta pasa a ser 404.
        buscar = server._owned_slot

        def buscar_y_cerrar(*args):
            slot = buscar(*args)
            slot.close_requested.set()
            return slot

        monkeypatch.setattr(server, "_owned_slot", buscar_y_cerrar)
        status, body, _h = await request(
            server, "POST", route, token=token,
            json_body={
                "call_id": "b",
                "name": "dispositivo",
                "arguments": {"nombre": "sala", "accion": "encender"},
            },
        )
        assert status == 409
        assert json.loads(body) == {"error": "expired"}
    finally:
        await server.stop()
        await gemini.stop()
        await ha.stop()
