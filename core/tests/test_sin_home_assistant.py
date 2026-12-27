"""Home Assistant opcional: sin él no hay casa ni avisos por HA; la memoria es local."""

from __future__ import annotations

from datetime import datetime
import json
import logging
from pathlib import Path
import re
from zoneinfo import ZoneInfo

import pytest

from nucleo.avisos import Avisos
from nucleo import server as servidor
from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll
from nucleo.gemini_live import interaction_body
from nucleo.live import session_body
from nucleo.recordatorios import PERDIDO_S, Recordatorios
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, request
from test_gemini import FakeGemini, wait_until


def _minimo(
    tmp: Path, *, proveedor: str = "gemini", url: str = "http://127.0.0.1:9", extra: str = "", lugar: str = ""
) -> Path:
    tmp.mkdir(parents=True, exist_ok=True)
    clave = tmp / "clave"
    clave.write_text("clave-de-prueba-ficticia\n", encoding="utf-8")
    clave.chmod(0o600)
    if proveedor == "gemini":
        tabla = f"""
[gemini]
key_file = {str(clave)!r}
base_url = {url!r}
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
{f'place = "{lugar}"' if lugar else ""}
"""
    else:
        tabla = f"""
[live]
provider = "openai"

[openai]
key_file = {str(clave)!r}
base_url = {url!r}
voice = "luciernaga"
max_seconds = 120
attach_backoff_ms = [0]

[sideband]
settle_ms = 0
max_wait_ms = 0
"""
    path = tmp / "config.toml"
    path.write_text(
        f"""
[server]
host = "127.0.0.1"
port = 0
data_dir = {str(tmp / "data")!r}
heartbeat_ms = 1000

[budget]
day_limit_usd = "2"
total_limit_usd = "20"
timezone = "America/Santiago"
{tabla}
{extra}
""",
        encoding="utf-8",
    )
    return path


async def test_con_el_toml_minimo_hay_sesion_y_recordatorio(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    clientes_ha: list[tuple] = []
    monkeypatch.setattr(servidor, "HomeAssistant", lambda *a, **k: clientes_ha.append(a))
    gemini = await FakeGemini().start()
    server = CoreServer(load_config(_minimo(tmp_path, url=gemini.url)))
    try:
        await server.start()
        token = enroll(server.config.data_dir, "tablet")

        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        assert json.loads(body)["home_assistant"] == "missing"

        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        session_id = json.loads(body)["session_id"]

        async def herramienta(call_id: str, name: str, arguments: dict) -> dict:
            status, body, _headers = await request(
                server,
                "POST",
                f"/v1/live/session/{session_id}/tool",
                token=token,
                json_body={"call_id": call_id, "name": name, "arguments": arguments},
            )
            assert status == 200
            return json.loads(body)

        creado = await herramienta(
            "c1", "crear_recordatorio", {"tipo": "temporizador", "en_minutos": 5}
        )
        assert creado["is_error"] is False
        status, body, _headers = await request(server, "GET", "/v1/recordatorios", token=token)
        assert status == 200
        assert [r["tipo"] for r in json.loads(body)["recordatorios"]] == ["temporizador"]

        no_existe = {"result": "No tengo esa herramienta.", "is_error": True}
        assert await herramienta("c2", "recordar", {"texto": "El té va sin azúcar"}) == {
            "result": "Lo anoto.",
            "is_error": False,
        }
        assert await herramienta("c3", "olvidar", {"texto": "azúcar"}) == {
            "result": "Listo, borré: El té va sin azúcar",
            "is_error": False,
        }
        assert await herramienta("c4", "luz", {"area": "living", "estado": "off"}) == no_existe
        assert (await herramienta("c5", "dispositivo", {"nombre": "sala", "accion": "estado"}))["is_error"]
        assert server._memoria_casa.reintentos == set()

        status, _body, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/close", token=token
        )
        assert status == 202
        assert clientes_ha == []
    finally:
        await server.stop()
        await gemini.stop()


async def test_sin_home_assistant_las_notas_guardadas_llegan_a_la_instruccion(
    tmp_path: Path,
) -> None:
    gemini = await FakeGemini().start()
    config = load_config(_minimo(tmp_path, url=gemini.url))
    config.data_dir.mkdir(parents=True, exist_ok=True)
    (config.data_dir / "memoria.json").write_text(
        '{"version": 1, "notas": ["2026-01-01: El té va sin azúcar"]}', encoding="utf-8"
    )
    server = CoreServer(config)
    try:
        await server.start()
        await wait_until(lambda: server._preparer is not None and server._preparer.prepared_id is not None)
        cuerpo = gemini.requests[-1]["body"]
        assert "El té va sin azúcar" in cuerpo["system_instruction"]
    finally:
        await server.stop()
        await gemini.stop()


async def test_sin_home_assistant_un_call_id_repetido_no_vuelve_a_olvidar(
    tmp_path: Path,
) -> None:
    gemini = await FakeGemini().start()
    server = CoreServer(load_config(_minimo(tmp_path, url=gemini.url)))
    try:
        await server.start()
        token = enroll(server.config.data_dir, "tablet")
        _status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        session_id = json.loads(body)["session_id"]

        async def herramienta(call_id: str, name: str, texto: str) -> dict:
            _status, body, _headers = await request(
                server,
                "POST",
                f"/v1/live/session/{session_id}/tool",
                token=token,
                json_body={"call_id": call_id, "name": name, "arguments": {"texto": texto}},
            )
            return json.loads(body)

        await herramienta("c1", "recordar", "El té va sin azúcar")
        primero = await herramienta("c2", "olvidar", "azúcar")
        assert primero["result"] == "Listo, borré: El té va sin azúcar"
        assert await herramienta("c2", "olvidar", "azúcar") == primero
    finally:
        await server.stop()
        await gemini.stop()


_HABLA_DE_LA_CASA = re.compile(
    r"\b(casa|luz|luces|tele|aparatos?|dispositivos?|automatización)\b",
    re.IGNORECASE,
)


def test_sin_home_assistant_gemini_no_oye_de_la_casa(tmp_path: Path) -> None:
    config = load_config(_minimo(tmp_path, extra="[encargos]\nenabled = true\n"))
    cuerpo = interaction_body(config, ["Una nota que sí viaja."])
    assert [tool.get("name", tool["type"]) for tool in cuerpo["tools"]] == [
        "encargar",
        "consultar_encargos",
        "cancelar_encargo",
        "crear_recordatorio",
        "consultar_recordatorios",
        "cancelar_recordatorio",
        "terminar_conversacion",
        "no_es_para_mi",
        "recordar",
        "olvidar",
        "google_search",
    ]
    texto = json.dumps(cuerpo, ensure_ascii=False)
    assert _HABLA_DE_LA_CASA.findall(texto) == []
    assert "Una nota que sí viaja." in cuerpo["system_instruction"]


def test_sin_home_assistant_el_lugar_configurado_sigue_llegando(tmp_path: Path) -> None:
    config = load_config(_minimo(tmp_path, lugar="Ciudad, País"))
    prompt = interaction_body(config)["system_instruction"]
    assert "Ciudad, País" in prompt
    assert _HABLA_DE_LA_CASA.findall(prompt) == []


def test_sin_home_assistant_openai_no_oye_de_la_casa(tmp_path: Path) -> None:
    config = load_config(_minimo(tmp_path, proveedor="openai"))
    texto = json.dumps(session_body(config, "v=0"), ensure_ascii=False)
    assert _HABLA_DE_LA_CASA.findall(texto) == []


@pytest.mark.parametrize(
    ("seccion", "tabla"),
    [
        ("luces", '[luces]\nliving = "switch.ejemplo_living"\n'),
        ("dispositivos", '[dispositivos.sala]\ntipo = "interruptor"\nentidad = "switch.ejemplo_sala"\n'),
    ],
)
def test_casa_sin_home_assistant_nombra_la_seccion_que_falta(
    tmp_path: Path, seccion: str, tabla: str
) -> None:
    path = _minimo(tmp_path, extra=tabla)
    with pytest.raises(ConfigError, match=rf"falta la tabla home_assistant.*\[{seccion}\]"):
        load_config(path)


def test_home_assistant_que_no_es_una_tabla_sigue_siendo_error(tmp_path: Path) -> None:
    path = _minimo(tmp_path)
    path.write_text("home_assistant = 1\n" + path.read_text())
    with pytest.raises(ConfigError, match="falta la tabla home_assistant"):
        load_config(path)


@pytest.mark.parametrize(
    ("tipo", "estado"), [("temporizador", "sonando"), ("alarma", "sonando"), ("recordatorio", "vencido")]
)
async def test_sin_home_assistant_el_vencimiento_llega_a_la_tablet(
    tmp_path: Path, tipo: str, estado: str
) -> None:
    ahora = [1_800_000_000.0]
    config = load_config(_minimo(tmp_path))
    store = Recordatorios(config.data_dir, clock=lambda: ahora[0], timezone=config.timezone)
    store.crear(tipo, texto="el té", en_minutos=1)
    ahora[0] += 60
    avisos = Avisos(config, lambda: store, lambda: pytest.fail("no hay Home Assistant"))
    [aviso] = store.avisos()

    await avisos.enviar(aviso)

    [publica] = store.proximas()["recordatorios"]
    assert publica["estado"] == estado
    ahora[0] += 3600
    assert store.avisos() == []
    assert store.consultar() == []


def _lineas_perdido(caplog: pytest.LogCaptureFixture) -> list[str]:
    return [r.getMessage() for r in caplog.records if "aviso perdido" in r.getMessage()]


def _tocaba(epoch: int, zona: str) -> str:
    return datetime.fromtimestamp(epoch, ZoneInfo(zona)).isoformat()


def _almacen(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, ahora: list[float]
) -> tuple[Recordatorios, str]:
    monkeypatch.setattr(logging.getLogger("nucleo"), "propagate", True)
    config = load_config(_minimo(tmp_path))
    store = Recordatorios(config.data_dir, clock=lambda: ahora[0], timezone=config.timezone)
    return store, config.timezone


def test_cada_recordatorio_perdido_de_un_grupo_queda_en_el_registro(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store, zona = _almacen(tmp_path, monkeypatch, ahora)
    creados = [
        store.crear("recordatorio", texto=f"regar la planta {n}", en_minutos=n)[0]
        for n in (1, 2, 3)
    ]
    ahora[0] += 180 + PERDIDO_S + 1

    with caplog.at_level(logging.INFO, logger="nucleo"):
        [aviso] = store.avisos()

    assert aviso["cuantos"] == 3
    lineas = _lineas_perdido(caplog)
    assert len(lineas) == 3
    for creado, linea in zip(creados, lineas):
        assert f"{creado['id']}:{creado['proxima']}" in linea
        assert _tocaba(creado["proxima"], zona) in linea
    assert "regar la planta" not in caplog.text


async def test_con_el_disco_lleno_el_perdido_queda_en_el_registro_una_vez(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store, zona = _almacen(tmp_path, monkeypatch, ahora)
    creado, _ = store.crear("recordatorio", texto="regar las plantas", en_minutos=1)
    ahora[0] += 60 + PERDIDO_S + 1
    config = load_config(tmp_path / "config.toml")
    avisos = Avisos(config, lambda: store, lambda: pytest.fail("no hay Home Assistant"))

    def disco_lleno(datos: dict) -> None:
        raise OSError("disco lleno")

    escribir = store._escribir
    monkeypatch.setattr(store, "_escribir", disco_lleno)
    with caplog.at_level(logging.INFO, logger="nucleo"):
        for aviso in store.avisos():
            await avisos.enviar(aviso)
        monkeypatch.setattr(store, "_escribir", escribir)
        for _ in range(3):
            ahora[0] += 3600
            for aviso in store.avisos():
                await avisos.enviar(aviso)

    [linea] = _lineas_perdido(caplog)
    assert f"{creado['id']}:{creado['proxima']}" in linea
    assert _tocaba(creado["proxima"], zona) in linea
    assert "regar las plantas" not in caplog.text


def test_un_envio_fallido_que_pasa_a_perdido_queda_en_el_registro(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store, zona = _almacen(tmp_path, monkeypatch, ahora)
    creado, _ = store.crear("recordatorio", texto="regar las plantas", en_minutos=1)
    ahora[0] += 60
    [aviso] = store.avisos()
    ahora[0] += PERDIDO_S + 1

    with caplog.at_level(logging.INFO, logger="nucleo"):
        store.fallar(aviso["ocurrencia"], envio=aviso["envio"])

    [linea] = _lineas_perdido(caplog)
    assert f"{creado['id']}:{creado['proxima']}" in linea
    assert _tocaba(creado["proxima"], zona) in linea
    assert "regar las plantas" not in caplog.text


def test_una_hora_que_no_se_puede_escribir_no_impide_guardar_el_perdido(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    ahora = [1_800_000_000.0]
    store, _zona = _almacen(tmp_path, monkeypatch, ahora)
    creado, _ = store.crear("recordatorio", texto="regar las plantas", en_minutos=1)
    datos = json.loads(store.ruta.read_text(encoding="utf-8"))
    datos["items"][0]["ocurrencias"][0]["due"] = -1_000_000_000_000
    store.ruta.write_text(json.dumps(datos), encoding="utf-8")

    with caplog.at_level(logging.INFO, logger="nucleo"):
        [aviso] = store.avisos()

    assert aviso["perdido"] is True
    assert json.loads(store.ruta.read_text(encoding="utf-8"))["perdidos"]
    [linea] = _lineas_perdido(caplog)
    assert f"{creado['id']}:{creado['proxima']}" in linea
    assert "-1000000000000" in linea


async def test_sin_home_assistant_un_aviso_perdido_no_queda_pendiente(tmp_path: Path) -> None:
    ahora = [1_800_000_000.0]
    config = load_config(_minimo(tmp_path))
    store = Recordatorios(config.data_dir, clock=lambda: ahora[0], timezone=config.timezone)
    store.crear("alarma", en_minutos=1)
    ahora[0] += 60 + PERDIDO_S + 1
    avisos = Avisos(config, lambda: store, lambda: pytest.fail("no hay Home Assistant"))
    [aviso] = store.avisos()
    assert aviso["perdido"] is True

    await avisos.enviar(aviso)

    ahora[0] += 3600
    assert store.avisos() == []
