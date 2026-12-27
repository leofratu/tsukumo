"""Contrato mínimo de Jarvis Core. Estas pruebas se escribieron antes del servicio."""

from __future__ import annotations

import asyncio
import hashlib
import json
import re
import ssl
import subprocess
import sys
from decimal import Decimal
from pathlib import Path

import aiohttp
import pytest
from aiohttp import web

from nucleo.budget import AUDIO_USD_PER_MIN, INIT_SECONDS, VIDEO_USD_PER_MIN, session_cost
from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll, revoke
from nucleo.ha import HomeAssistant
from nucleo.luz import aplicar_luz, interpretar
from nucleo.server import CoreServer
from nucleo.tlsutil import pin_of_certificate

HOY = "2026-12-22"
OPENAI_KEY = "sk-test-jarvis-core-DO-NOT-LEAK-9f3a7c"
HA_TOKEN = "ha-test-jarvis-core-DO-NOT-LEAK-b71e"
OFFER_AUDIO = (
    "v=0\r\n"
    "o=- 1 1 IN IP4 127.0.0.1\r\n"
    "s=-\r\n"
    "t=0 0\r\n"
    "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
)
OFFER_VIDEO = OFFER_AUDIO + "m=video 9 UDP/TLS/RTP/SAVPF 102\r\n"
ANSWER = "v=0\r\ns=answer\r\n"


def today() -> str:
    return HOY


def yesterday() -> str:
    return "2026-12-21"


def ssl_context() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


def write_secret(path: Path, text: str, mode: int = 0o600) -> None:
    path.write_text(text + "\n")
    path.chmod(mode)


DEFAULT_LIGHTS = {
    "living": "switch.ejemplo_living",
    "cocina": "switch.ejemplo_cocina",
    "dormitorio": "switch.ejemplo_dormitorio",
}


def _toml_key(key: str) -> str:
    if re.fullmatch(r"[A-Za-z0-9_-]+", key):
        return key
    return json.dumps(key, ensure_ascii=False)


def sin_bucle_de_avisos_de_encargos(server: CoreServer) -> None:
    """Antes de start(), si la prueba va a cambiar el almacén de encargos.

    El bucle de avisos se quedaría con el anterior, con su propio reloj, sobre la
    misma carpeta.
    """
    assert not server.url and server._encargos is not None
    server._encargos.avisar = False


def write_config(tmp: Path, **overrides: object) -> Path:
    tmp.mkdir(parents=True, exist_ok=True)
    data = tmp / "data"
    data.mkdir(exist_ok=True)
    secrets = tmp / "secrets"
    secrets.mkdir(exist_ok=True)
    key = secrets / "openai_key"
    ha = secrets / "ha_token"
    write_secret(key, str(overrides.pop("openai_key", OPENAI_KEY)))
    write_secret(ha, str(overrides.pop("ha_token", HA_TOKEN)))
    values: dict[str, object] = {
        "host": "127.0.0.1",
        "port": 0,
        "data_dir": data,
        "heartbeat_ms": 1000,
        "openai_base_url": "http://127.0.0.1:9",
        "voice": "luciernaga",
        "max_seconds": 120,
        "attach_backoff_ms": [0, 0, 0],
        "ha_url": "http://127.0.0.1:9",
        "control_flag_entity": "input_boolean.asistente_control",
        "ha_timeout_seconds": 5,
        "day_limit_usd": "2",
        "total_limit_usd": "20",
        "timezone": "America/Santiago",
        "settle_ms": 0,
        "max_wait_ms": 0,
        "live_provider": "openai",
        "luces": dict(DEFAULT_LIGHTS),
    }
    include_confirm = "confirm_seconds" in overrides
    values.update(overrides)
    backoff = values["attach_backoff_ms"]
    assert isinstance(backoff, list)
    luces = values.pop("luces")
    confirm = values.pop("confirm_seconds", None) if include_confirm else None
    if luces is None:
        luces_block = ""
    else:
        rows = "\n".join(f"{_toml_key(str(name))} = {entity!r}" for name, entity in dict(luces).items())
        luces_block = f"[luces]\n{rows}\n" if rows else "[luces]\n"
    confirm_line = f"confirm_seconds = {confirm}\n" if include_confirm else ""
    text = f"""
[server]
host = {values["host"]!r}
port = {values["port"]}
data_dir = {str(values["data_dir"])!r}
heartbeat_ms = {values["heartbeat_ms"]}

[live]
provider = {values["live_provider"]!r}

[openai]
key_file = {str(key)!r}
base_url = {values["openai_base_url"]!r}
voice = {values["voice"]!r}
max_seconds = {values["max_seconds"]}
attach_backoff_ms = {backoff}

[home_assistant]
url = {values["ha_url"]!r}
token_file = {str(ha)!r}
control_flag_entity = {values["control_flag_entity"]!r}
timeout_seconds = {values["ha_timeout_seconds"]}
{confirm_line}
{luces_block}
[budget]
day_limit_usd = {values["day_limit_usd"]!r}
total_limit_usd = {values["total_limit_usd"]!r}
timezone = {values["timezone"]!r}

[sideband]
settle_ms = {values["settle_ms"]}
max_wait_ms = {values["max_wait_ms"]}
"""
    path = tmp / "config.toml"
    path.write_text(text)
    return path


def seed_budget(path: Path, day_spent: str, total_spent: str, day_key: str | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "day_key": day_key or today(),
        "day_spent_usd": day_spent,
        "total_spent_usd": total_spent,
        "sessions": [],
    }
    path.write_text(json.dumps(payload) + "\n")


class FakeOpenAI:
    def __init__(self) -> None:
        self.requests: list[dict] = []
        self.attach_auths: list[str] = []
        self.attach_count = 0
        self.attach_503s = 0
        self.skip_attaches = 0
        self.replay: list[dict] = []
        self.ack_close = True
        self.fail_status: int | None = None
        self.split_create = False
        self.create_pause = 0.02
        self.answer = ANSWER
        self.received: list[dict] = []
        self.events: list[dict] = []
        self.ws_ready = __import__("asyncio").Event()
        self._ws: web.WebSocketResponse | None = None
        self._runner: web.AppRunner | None = None
        self.url = ""
        self.on_request = None

    async def start(self) -> FakeOpenAI:
        app = web.Application()
        app.router.add_post("/v1/live/sessions", self._create)
        app.router.add_get("/v1/live/sessions/{session_id}/attach", self._attach)
        runner = web.AppRunner(app, access_log=None)
        await runner.setup()
        site = web.TCPSite(runner, "127.0.0.1", 0)
        await site.start()
        self._runner = runner
        port = runner.addresses[0][1]
        self.url = f"http://127.0.0.1:{port}"
        return self

    async def stop(self) -> None:
        if self._ws is not None and not self._ws.closed:
            await self._ws.close()
        if self._runner is not None:
            await self._runner.cleanup()

    async def send(self, event: dict) -> None:
        await self.ws_ready.wait()
        assert self._ws is not None
        await self._ws.send_json(event)

    async def cut(self) -> None:
        socket = self._ws
        if socket is not None and not socket.closed:
            await socket.close()

    async def _create(self, request: web.Request) -> web.Response:
        body = await request.json()
        self.requests.append(
            {"body": body, "auth": request.headers.get("Authorization", "")}
        )
        if self.on_request is not None:
            self.on_request()
        if self.fail_status is not None:
            return web.json_response({"error": "nope"}, status=self.fail_status)
        payload = {
            "session": {"id": "live_test_1"},
            "transport": {"type": "webrtc", "sdp": self.answer},
        }
        if not self.split_create:
            return web.json_response(payload, status=201)
        raw = json.dumps(payload).encode("utf-8")
        half = max(1, len(raw) // 2)
        response = web.StreamResponse(status=201, headers={"Content-Type": "application/json"})
        await response.prepare(request)
        await response.write(raw[:half])
        await asyncio.sleep(self.create_pause)
        await response.write(raw[half:])
        await response.write_eof()
        return response

    async def _attach(self, request: web.Request) -> web.StreamResponse:
        self.attach_count += 1
        self.attach_auths.append(request.headers.get("Authorization", ""))
        if self.attach_count <= self.attach_503s or self.skip_attaches > 0:
            if self.attach_count > self.attach_503s:
                self.skip_attaches -= 1
            return web.Response(status=503, text="initializing")
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        self._ws = ws
        self.ws_ready.set()
        backlog = self.replay if self.attach_count > 1 else self.events
        for event in backlog:
            await ws.send_json(event)
        async for msg in ws:
            if msg.type == web.WSMsgType.TEXT:
                payload = json.loads(msg.data)
                self.received.append(payload)
                if payload.get("type") == "session.close" and self.ack_close:
                    await ws.send_json({"type": "session.closed", "reason": "close_requested"})
            elif msg.type in (
                web.WSMsgType.CLOSE,
                web.WSMsgType.CLOSING,
                web.WSMsgType.CLOSED,
                web.WSMsgType.ERROR,
            ):
                break
        return ws


class FakeHA:
    def __init__(self) -> None:
        self.calls: list[tuple] = []
        self.control = "on"
        self.confirm = True
        self.delay = 0.0
        self.entity_delay: dict[str, float] = {}
        self.delay_after_command = 0.0
        self.posted: set[str] = set()
        self.service_delay = 0.0
        self.memoria: list[str] = []
        self.olvidadas_exactas: list[str] = []
        self.memoria_fail = False
        self.script_fail = False
        self.script_effect = True
        self.memoria_script_hook = None
        self.gate: asyncio.Event | None = None
        self.lag = 0
        self._lag_left: dict[str, int] = {}
        self._previous: dict[str, str] = {}
        self.states = {
            "switch.ejemplo_living": "on",
            "switch.ejemplo_cocina": "off",
            "switch.ejemplo_dormitorio": "off",
        }
        self._runner: web.AppRunner | None = None
        self.url = ""

    async def start(self) -> FakeHA:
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

    def _authorized(self, request: web.Request) -> bool:
        return request.headers.get("Authorization") == f"Bearer {HA_TOKEN}"

    async def _state(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.Response(status=401, text="unauthorized")
        entity = request.match_info["entity_id"]
        self.calls.append(("GET", entity))
        if self.gate is not None:
            await self.gate.wait()
        delay = self.entity_delay.get(entity, self.delay)
        if self.delay_after_command and entity in self.posted:
            delay = max(delay, self.delay_after_command)
        if delay:
            await asyncio.sleep(delay)
        if entity == "sensor.asistente_memoria":
            if self.memoria_fail:
                return web.Response(status=503, text="no")
            return web.json_response(
                {
                    "entity_id": entity,
                    "state": str(len(self.memoria)),
                    "attributes": {"notas": list(self.memoria)},
                }
            )
        if entity == "input_boolean.asistente_control":
            state = self.control
        else:
            state = self.states.get(entity, "unavailable")
            left = self._lag_left.get(entity, 0)
            if left > 0:
                self._lag_left[entity] = left - 1
                state = self._previous.get(entity, state)
        return web.json_response({"entity_id": entity, "state": state})

    async def _service(self, request: web.Request) -> web.Response:
        if not self._authorized(request):
            return web.Response(status=401, text="unauthorized")
        domain = request.match_info["domain"]
        service = request.match_info["service"]
        body = await request.json()
        entity = body.get("entity_id")
        self.calls.append(("POST", domain, service, entity))
        if isinstance(entity, str):
            self.posted.add(entity)
        if self.service_delay:
            await asyncio.sleep(self.service_delay)
        if domain == "script":
            if self.script_fail:
                return web.Response(status=500, text="no")
            if self.memoria_script_hook is not None:
                await self.memoria_script_hook(service, body)
            if service == "asistente_olvidar_exacta":
                if self.script_effect:
                    objetivo = body.get("nota")
                    if isinstance(objetivo, str) and objetivo.strip():
                        self.olvidadas_exactas.append(objetivo.strip())
                        self.memoria = [nota for nota in self.memoria if nota != objetivo.strip()]
                return web.json_response([])
            texto = body.get("texto")
            if self.script_effect and isinstance(texto, str) and texto.strip():
                limpio = texto.strip()
                if service == "asistente_recordar":
                    repetida = any(
                        nota.split(": ", 1)[-1].strip().casefold() == limpio.casefold()
                        for nota in self.memoria
                    )
                    if not repetida:
                        self.memoria.append(f"{today()}: {limpio}")
                elif service == "asistente_olvidar":
                    self.memoria = [
                        nota for nota in self.memoria if limpio.casefold() not in nota.casefold()
                    ]
            return web.json_response([])
        if (
            self.confirm
            and domain in ("light", "switch")
            and isinstance(entity, str)
            and entity in self.states
        ):
            self._previous[entity] = self.states[entity]
            self._lag_left[entity] = self.lag
            self.states[entity] = "on" if service == "turn_on" else "off"
        return web.json_response([])

    async def _other(self, request: web.Request) -> web.Response:
        self.calls.append(("OTHER", request.method, request.path))
        return web.Response(status=500, text="ruta no permitida")


async def start_core(tmp: Path, **overrides: object) -> tuple[CoreServer, Path]:
    path = write_config(tmp, **overrides)
    server = CoreServer(load_config(path))
    await server.start()
    return server, path


async def request(
    server: CoreServer,
    method: str,
    route: str,
    *,
    token: str | None,
    json_body=None,
    timeout_s: float = 5,
):
    headers = {}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    timeout = aiohttp.ClientTimeout(total=timeout_s)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.request(
            method,
            f"{server.url}{route}",
            headers=headers,
            json=json_body,
            ssl=ssl_context(),
        ) as resp:
            text = await resp.text()
            return resp.status, text, dict(resp.headers)


def assert_secret_absent(blobs: list[str]) -> None:
    for blob in blobs:
        assert OPENAI_KEY not in blob
        assert HA_TOKEN not in blob


def test_spki_pin_matches_certificate_bytes(tmp_path: Path) -> None:
    from cryptography import x509
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

    from nucleo.tlsutil import load_or_create

    cert_path, _key_path = load_or_create(tmp_path, "127.0.0.1")
    cert = x509.load_pem_x509_certificate(cert_path.read_bytes())
    spki = cert.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
    manual = "sha256/" + __import__("base64").b64encode(hashlib.sha256(spki).digest()).decode("ascii")
    assert pin_of_certificate(cert) == manual
    assert manual.startswith("sha256/")
    assert manual.endswith("=") or len(manual) > len("sha256/")


def test_loose_secret_is_refused_without_echoing_it(tmp_path: Path) -> None:
    path = write_config(tmp_path)
    key = tmp_path / "secrets" / "openai_key"
    key.chmod(0o644)
    with pytest.raises(ConfigError) as caught:
        load_config(path)
    assert OPENAI_KEY not in str(caught.value)


def test_cli_enroll_stores_only_the_hash(tmp_path: Path) -> None:
    result = subprocess.run(
        [sys.executable, "-m", "nucleo", "--enroll", "tablet", "--data", str(tmp_path)],
        check=True,
        capture_output=True,
        text=True,
        timeout=20,
    )
    match = re.search(r"^token=([0-9a-f]{64})$", result.stdout, re.M)
    assert match
    token = match.group(1)
    stored = (tmp_path / "devices.json").read_text()
    assert token not in stored
    raw_hash = hashlib.sha256(bytes.fromhex(token)).hexdigest()
    assert raw_hash in stored
    assert hashlib.sha256(token.encode()).hexdigest() not in stored
    mode = (tmp_path / "devices.json").stat().st_mode & 0o777
    assert mode == 0o600
    revoked = subprocess.run(
        [sys.executable, "-m", "nucleo", "--revoke", "tablet", "--data", str(tmp_path)],
        check=True,
        capture_output=True,
        text=True,
        timeout=20,
    )
    assert "revoked=tablet" in revoked.stdout
    assert token not in (tmp_path / "devices.json").read_text()


def test_cli_rejects_unspecified_host(tmp_path: Path) -> None:
    for host in ("0.0.0.0", "::", "::ffff:0.0.0.0"):
        result = subprocess.run(
            [
                sys.executable,
                "-m",
                "nucleo",
                "--config",
                str(write_config(tmp_path / host)),
                "--host",
                host,
            ],
            capture_output=True,
            text=True,
            timeout=20,
        )
        assert result.returncode != 0


def test_session_cost_uses_worst_rate_plus_initialization() -> None:
    audio = session_cost(OFFER_AUDIO, 120)
    video = session_cost(OFFER_VIDEO, 120)
    seconds = Decimal(120 + INIT_SECONDS)
    assert audio == (seconds * AUDIO_USD_PER_MIN / Decimal(60)).quantize(Decimal("0.000001"))
    assert video == (seconds * VIDEO_USD_PER_MIN / Decimal(60)).quantize(Decimal("0.000001"))
    assert audio == Decimal("0.112500")
    assert video == Decimal("0.157500")


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("Oye Jarvis, apaga la luz del living", ("living", "off")),
        ("enciende la luz de la cocina", ("cocina", "on")),
        ("prende la luz del dormitorio", ("dormitorio", "on")),
        ("apaga la luz del computador", ("computador", "off")),
        ("apaga la tele y apaga la luz del living", ("living", "off")),
        ("hola", None),
    ],
)
def test_interpretar(text: str, expected) -> None:
    assert interpretar(text) == expected


async def _lights(ha: FakeHA):
    session = aiohttp.ClientSession()
    client = HomeAssistant(
        session,
        ha.url,
        HA_TOKEN,
        "input_boolean.asistente_control",
        5,
        (*DEFAULT_LIGHTS.values(), "light.ejemplo_patio"),
    )
    return session, client


async def test_tool_rejects_entity_outside_the_whitelist() -> None:
    ha = await FakeHA().start()
    session, client = await _lights(ha)
    try:
        for area in (
            "input_boolean.prueba_computador",
            "light.living",
            "switch.pc_ejemplo",
            "quincho",
        ):
            result = await aplicar_luz(client, area, "off", lights=DEFAULT_LIGHTS)
            assert result.ok is False
            assert "permitida" in result.spoken
        assert ha.calls == []
        assert all("OTHER" not in call for call in ha.calls)
    finally:
        await session.close()
        await ha.stop()


async def test_tool_speaks_success_only_after_the_state_changes() -> None:
    ha = await FakeHA().start()
    session, client = await _lights(ha)
    try:
        result = await aplicar_luz(client, "living", "off", lights=DEFAULT_LIGHTS, confirm_seconds=1)
        assert result.ok is True
        assert result.entity_id == "switch.ejemplo_living"
        assert result.spoken == "Listo, apagué la luz del living."
        assert "prueba" not in result.spoken
        assert ("POST", "switch", "turn_off", "switch.ejemplo_living") in ha.calls
        confirm_at = max(i for i, call in enumerate(ha.calls) if call[0] == "GET")
        post_at = ha.calls.index(("POST", "switch", "turn_off", "switch.ejemplo_living"))
        assert post_at < confirm_at
        ha.confirm = False
        ha.states["switch.ejemplo_cocina"] = "off"
        denied = await aplicar_luz(client, "cocina", "on", lights=DEFAULT_LIGHTS, confirm_seconds=0.3)
        assert denied.ok is False
        assert denied.spoken == "No pude confirmar el cambio de la luz."
        assert not denied.spoken.startswith("Listo")
    finally:
        await session.close()
        await ha.stop()


def test_luces_come_from_config_and_bad_tables_do_not_start(tmp_path: Path) -> None:
    loaded = load_config(
        write_config(
            tmp_path / "ok",
            luces={"living": "switch.ejemplo_living", "cocina": "light.ejemplo_cocina"},
        )
    )
    assert dict(loaded.lights) == {
        "living": "switch.ejemplo_living",
        "cocina": "light.ejemplo_cocina",
    }
    assert loaded.confirm_seconds == 3.0
    capped = load_config(write_config(tmp_path / "cap", confirm_seconds=0.4, luces={"patio": "light.ejemplo_patio"}))
    assert capped.confirm_seconds == 0.4
    assert list(capped.lights) == ["patio"]

    rejected: list[dict[str, object]] = [
        {"luces": {"living": "sensor.ejemplo"}},
        {"luces": {"living": "input_boolean.prueba_luz_living"}},
        {"luces": {"living": "switch.ejemplo", "cocina": "switch.ejemplo"}},
        {"luces": {"Luz Living": "switch.ejemplo"}},
        {"luces": {"living": "switch."}},
        {"luces": {"living": "switch.Ejemplo"}},
        {"luces": {"living": "light.foo.bar"}},
        {"luces": {"": "switch.ejemplo"}},
        {"confirm_seconds": -1, "luces": {"living": "switch.ejemplo_living"}},
        {"confirm_seconds": 0, "luces": {"living": "switch.ejemplo_living"}},
    ]
    for index, overrides in enumerate(rejected):
        with pytest.raises(ConfigError):
            load_config(write_config(tmp_path / f"bad-{index}", **overrides))


async def test_light_confirms_with_retries_and_never_claims_an_unseen_change() -> None:
    ha = await FakeHA().start()
    session, client = await _lights(ha)
    lights = dict(DEFAULT_LIGHTS)
    try:
        ha.states["switch.ejemplo_living"] = "off"
        already = await aplicar_luz(
            client, "living", "off", lights=lights, confirm_seconds=1
        )
        assert already.ok is True
        assert already.spoken == "La luz del living ya estaba apagada."
        assert not any(call[0] == "POST" for call in ha.calls)

        ha.calls.clear()
        ha.states["switch.ejemplo_living"] = "unavailable"
        quiet = await aplicar_luz(client, "living", "on", lights=lights, confirm_seconds=1)
        assert quiet.ok is False
        assert quiet.spoken == "La luz del living no responde."
        assert not any(call[0] == "POST" for call in ha.calls)

        ha.calls.clear()
        ha.states["switch.ejemplo_living"] = "on"
        ha.lag = 2
        changed = await aplicar_luz(client, "living", "off", lights=lights, confirm_seconds=1)
        assert changed.ok is True
        assert changed.spoken == "Listo, apagué la luz del living."
        assert ("POST", "switch", "turn_off", "switch.ejemplo_living") in ha.calls
        post_at = ha.calls.index(("POST", "switch", "turn_off", "switch.ejemplo_living"))
        later = [call for call in ha.calls[post_at + 1 :] if call[0] == "GET"]
        assert len(later) >= 3

        ha.calls.clear()
        ha.lag = 0
        ha.confirm = False
        ha.states["switch.ejemplo_cocina"] = "off"
        missed = await aplicar_luz(client, "cocina", "on", lights=lights, confirm_seconds=0.3)
        assert missed.ok is False
        assert missed.spoken == "No pude confirmar el cambio de la luz."
        assert not missed.spoken.startswith("Listo")

        ha.calls.clear()
        blocked = await aplicar_luz(client, "switch.ejemplo_living", "off", lights=lights, confirm_seconds=0.2)
        assert blocked.ok is False
        assert "permitida" in blocked.spoken
        assert ha.calls == []

        ha.confirm = True
        ha.states["light.ejemplo_patio"] = "off"
        patio = {"patio": "light.ejemplo_patio"}
        turned = await aplicar_luz(client, "patio", "on", lights=patio, confirm_seconds=1)
        assert turned.ok is True
        assert turned.spoken == "Listo, encendí la luz de patio."
        assert ("POST", "light", "turn_on", "light.ejemplo_patio") in ha.calls
    finally:
        await session.close()
        await ha.stop()


async def test_tool_does_not_call_ha_when_control_is_off() -> None:
    ha = await FakeHA().start()
    ha.control = "off"
    session, client = await _lights(ha)
    try:
        result = await aplicar_luz(client, "living", "off", lights=DEFAULT_LIGHTS)
        assert result.ok is False
        assert result.spoken == "El control de la casa está desactivado."
        assert not any(call[0] == "POST" for call in ha.calls)
    finally:
        await session.close()
        await ha.stop()


async def test_health_pin_sse_and_revocation(tmp_path: Path) -> None:
    server, path = await start_core(tmp_path)
    try:
        cfg = load_config(path)
        first = pin_of_certificate_from_file(cfg.data_dir / "cert.pem")
        assert server.pin == first
        assert (cfg.data_dir / "key.pem").stat().st_mode & 0o777 == 0o600
        token = enroll(cfg.data_dir, "tablet")
        status, body, _headers = await request(server, "GET", "/v1/health", token=token)
        assert status == 200
        health = json.loads(body)
        assert health["ok"] is True
        assert health["version"] == "0.0.1"
        assert health["openai"] == "configured"
        assert health["home_assistant"] == "configured"
        status, chunk, headers = await open_events(server, token)
        assert status == 200
        assert headers["Content-Type"].startswith("text/event-stream")
        assert b": heartbeat" in chunk
        missing, _chunk, _headers = await open_events(server, None)
        assert missing == 401
        wrong, _chunk, _headers = await open_events(server, "ab" * 32)
        assert wrong == 401
        revoke(cfg.data_dir, "tablet")
        revoked, chunk, _headers = await open_events(server, token)
        assert revoked == 401
        assert token.encode() not in chunk
        assert OPENAI_KEY.encode() not in chunk
    finally:
        await server.stop()
    again = CoreServer(load_config(path))
    await again.start()
    try:
        assert again.pin == server.pin
    finally:
        await again.stop()


def pin_of_certificate_from_file(path: Path) -> str:
    from cryptography import x509

    return pin_of_certificate(x509.load_pem_x509_certificate(path.read_bytes()))


async def open_events(
    server: CoreServer, token: str | None
) -> tuple[int, bytes, dict[str, str]]:
    headers = {"Accept": "text/event-stream"}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    timeout = aiohttp.ClientTimeout(total=5, sock_read=5)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(
            f"{server.url}/v1/live/events",
            headers=headers,
            ssl=ssl_context(),
        ) as resp:
            chunk = await resp.content.readuntil(b": heartbeat\n\n")
            return resp.status, chunk, dict(resp.headers)


async def read_sse_heartbeat(server: CoreServer, token: str) -> str:
    timeout = aiohttp.ClientTimeout(total=5, sock_read=5)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(
            f"{server.url}/v1/live/events",
            headers={"Authorization": f"Bearer {token}", "Accept": "text/event-stream"},
            ssl=ssl_context(),
        ) as resp:
            assert resp.status == 200
            chunk = await resp.content.readuntil(b": heartbeat\n\n")
            return chunk.decode("utf-8")


async def first_blocks(server: CoreServer, token: str) -> list[bytes]:
    """Lo que Core manda al aceptar la conexión, hasta el primer latido."""
    timeout = aiohttp.ClientTimeout(total=5, sock_read=5)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(
            f"{server.url}/v1/live/events",
            headers={"Authorization": f"Bearer {token}"},
            ssl=ssl_context(),
        ) as resp:
            assert resp.status == 200
            blocks: list[bytes] = []
            while not blocks or blocks[-1] not in (b": heartbeat\n\n", b""):
                blocks.append(await resp.content.readuntil(b"\n\n"))
            return blocks


def voice_block(provider: str) -> bytes:
    data = f'{{"type":"voice","provider":"{provider}","dialect":"{provider}","idioma":"es"}}'
    return f"event: voice\ndata: {data}\n\n".encode()


async def test_cada_conexion_de_eventos_dice_una_vez_quien_presta_la_voz(tmp_path: Path) -> None:
    server, path = await start_core(tmp_path)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        esperado = [voice_block(server.config.live_provider), b": heartbeat\n\n"]
        assert await first_blocks(server, token) == esperado
        assert await first_blocks(server, token) == esperado
    finally:
        await server.stop()


async def test_un_token_revocado_recibe_el_cierre_y_no_la_voz(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, path = await start_core(tmp_path)
    try:
        data_dir = load_config(path).data_dir
        token = enroll(data_dir, "tablet")
        preparar = web.StreamResponse.prepare
        revocados: list[str] = []

        async def revocar_al_aceptar(response: web.StreamResponse, request: web.BaseRequest):
            # Revocado entre la autorización de la petición y la primera escritura.
            writer = await preparar(response, request)
            if not revocados:  # aiohttp vuelve a llamar a prepare al terminar
                revoke(data_dir, "tablet")
                revocados.append("tablet")
            return writer

        monkeypatch.setattr(web.StreamResponse, "prepare", revocar_al_aceptar)
        _status, chunk, _headers = await open_events(server, token)
        assert chunk == b'event: close\ndata: {"type":"close","reason":"revoked"}\n\n'
    finally:
        await server.stop()


async def test_sse_heartbeat_arrives_immediately(tmp_path: Path) -> None:
    server, path = await start_core(tmp_path)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        body = await read_sse_heartbeat(server, token)
        assert ": heartbeat" in body
    finally:
        await server.stop()


async def test_reserve_happens_before_openai_and_answer_hides_the_key(
    tmp_path: Path, caplog: pytest.LogCaptureFixture, capsys: pytest.CaptureFixture[str]
) -> None:
    caplog.set_level("DEBUG")
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    seen: list[Decimal] = []
    server, path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
    )
    cfg = load_config(path)
    budget_path = cfg.data_dir / "budget.json"

    def on_request() -> None:
        seen.append(Decimal(json.loads(budget_path.read_text())["day_spent_usd"]))

    fake.on_request = on_request
    try:
        token = enroll(cfg.data_dir, "tablet")
        status, body, headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO, "client_version": "test"},
        )
        assert status == 201
        payload = json.loads(body)
        assert payload["session_id"] == "live_test_1"
        assert payload["answer_sdp"] == ANSWER
        assert payload["max_seconds"] == 120
        assert seen == [Decimal("0.112500")]
        assert Decimal(json.loads(budget_path.read_text())["total_spent_usd"]) == Decimal("0.112500")
        sent = fake.requests[0]["body"]
        assert sent["session"]["model"] == "gpt-live-1.2"
        assert sent["session"]["store"] is False
        assert sent["session"]["audio"]["output"]["voice"] == "luciernaga"
        assert sent["session"]["delegation"] == {"type": "client"}
        channel = sent["session"]["client"]["data_channel"]
        assert channel["allowed_client_events"] == []
        assert channel["allowed_server_events"] == [
            {"type": "session.started"},
            {"type": "session.closed"},
            {"type": "session.output_transcript.delta"},
        ]
        assert all(isinstance(item, dict) for item in channel["allowed_server_events"])
        assert sent["transport"] == {"type": "webrtc", "sdp": OFFER_AUDIO}
        assert "México" in sent["session"]["instructions"]
        assert fake.requests[0]["auth"] == f"Bearer {OPENAI_KEY}"
        assert fake.attach_count == 1
        assert fake.attach_auths == [f"Bearer {OPENAI_KEY}"]
        captured = capsys.readouterr()
        blobs = [
            body,
            json.dumps(dict(headers)),
            caplog.text,
            captured.out,
            captured.err,
            budget_path.read_text(),
            (cfg.data_dir / "devices.json").read_text(),
        ]
        assert_secret_absent(blobs)
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_budget_exhausted_is_402_and_does_not_call_openai(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    cfg = load_config(path)
    seed_budget(cfg.data_dir / "budget.json", "2.000000", "2.000000")
    before = (cfg.data_dir / "budget.json").read_text()
    try:
        token = enroll(cfg.data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 402
        assert "answer_sdp" not in body
        assert fake.requests == []
        assert fake.attach_count == 0
        assert (cfg.data_dir / "budget.json").read_text() == before
        assert OPENAI_KEY not in body
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_openai_5xx_keeps_the_reservation(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.fail_status = 500
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    cfg = load_config(path)
    try:
        token = enroll(cfg.data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        assert "answer_sdp" not in body
        assert OPENAI_KEY not in body
        spent = Decimal(json.loads((cfg.data_dir / "budget.json").read_text())["day_spent_usd"])
        assert spent == session_cost(OFFER_AUDIO, 120)
        assert fake.attach_count == 0
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_sideband_retries_503_before_returning_the_answer(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.attach_503s = 2
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_VIDEO},
        )
        assert status == 201
        assert json.loads(body)["answer_sdp"] == ANSWER
        assert fake.attach_count == 3
        spent = Decimal(
            json.loads((load_config(path).data_dir / "budget.json").read_text())["day_spent_usd"]
        )
        assert spent == Decimal("0.157500")
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_sideband_failure_returns_502_without_the_answer(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.attach_503s = 9
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        assert ANSWER not in body
        assert "answer_sdp" not in body
        spent = Decimal(
            json.loads((load_config(path).data_dir / "budget.json").read_text())["day_spent_usd"]
        )
        assert spent == Decimal("0.112500")
        saved = json.loads((load_config(path).data_dir / "budget.json").read_text())
        assert saved["sessions"]
        assert saved["sessions"][0]["video"] is False
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_echoed_key_in_the_answer_is_not_returned(tmp_path: Path, caplog: pytest.LogCaptureFixture) -> None:
    caplog.set_level("DEBUG")
    fake = await FakeOpenAI().start()
    fake.answer = f"v=0\r\n{OPENAI_KEY}\r\n"
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, body, headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        assert_secret_absent([body, json.dumps(dict(headers)), caplog.text])
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_sideband_turns_the_living_light_off_after_confirming(
    tmp_path: Path,
) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        await fake.send(
            {
                "type": "session.input_transcript.delta",
                "event_id": "in1",
                "delta": "Oye Jarvis, apaga la luz del living",
                "start_ms": 0,
                "end_ms": 1800,
            }
        )
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del1",
                "offset_ms": 1800,
                "delegation": {"id": "item_luz", "type": "delegation", "target": "client"},
            }
        )
        for _ in range(50):
            if any(item.get("type") == "session.commentary.append" for item in fake.received):
                break
            await __import__("asyncio").sleep(0.05)
        commentary = [
            item for item in fake.received if item.get("type") == "session.commentary.append"
        ]
        assert commentary
        assert commentary[0]["delegation_id"] == "item_luz"
        assert commentary[0]["content"] == "Listo, apagué la luz del living."
        assert "prueba" not in commentary[0]["content"]
        assert ("POST", "switch", "turn_off", "switch.ejemplo_living") in ha.calls
        assert not any(call[0] == "OTHER" for call in ha.calls)
        thinking = [item for item in fake.received if item.get("type") == "session.thinking.append"]
        assert thinking
        assert thinking[0]["content"] == ""
        assert thinking[0]["delegation_id"] == "item_luz"
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_revoked_device_does_not_run_the_tool(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    cfg = load_config(path)
    try:
        token = enroll(cfg.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        revoke(cfg.data_dir, "tablet")
        await fake.send(
            {
                "type": "session.input_transcript.delta",
                "event_id": "in2",
                "delta": "apaga la luz del living",
                "start_ms": 0,
                "end_ms": 1000,
            }
        )
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del2",
                "offset_ms": 1000,
                "delegation": {"id": "item_tarde", "type": "delegation", "target": "client"},
            }
        )
        await __import__("asyncio").sleep(0.2)
        assert not any(call[0] == "POST" for call in ha.calls)
        denied, _text, _headers = await request(server, "GET", "/v1/live/events", token=token)
        assert denied == 401
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_day_spent_resets_but_the_total_does_not(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    cfg = load_config(path)
    seed_budget(cfg.data_dir / "budget.json", "2.000000", "4.000000", day_key=yesterday())
    try:
        token = enroll(cfg.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        saved = json.loads((cfg.data_dir / "budget.json").read_text())
        assert saved["day_key"] == today()
        assert Decimal(saved["day_spent_usd"]) == Decimal("0.112500")
        assert Decimal(saved["total_spent_usd"]) == Decimal("4.112500")
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


def test_devices_file_is_private(tmp_path: Path) -> None:
    enroll(tmp_path, "tablet")
    mode = (tmp_path / "devices.json").stat().st_mode & 0o777
    assert mode == 0o600


async def test_openai_create_accepts_a_body_split_in_two_chunks(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, _path = await start_core(
        tmp_path / "openai_partido",
        openai_base_url=fake.url,
        ha_url=ha.url,
    )
    try:
        fake.split_create = True
        token = enroll(server.config.data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        assert json.loads(body)["session_id"] == "live_test_1"
        assert len(fake.requests) == 1
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()
