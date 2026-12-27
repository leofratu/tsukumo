"""Un test por hallazgo de la revisión del PR 40. Escritos antes del arreglo."""

from __future__ import annotations

import asyncio
from dataclasses import replace
from datetime import datetime
import json
import os
import sys
import time
from decimal import Decimal
from pathlib import Path
from zoneinfo import ZoneInfo

import aiohttp
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

from nucleo import live as live_module
from nucleo.budget import Budget
from nucleo.config import ConfigError, load_config
from nucleo.devices import enroll, revoke
from nucleo.fsutil import write_private
from nucleo.live import LiveClient, attach_url, run_sideband
from nucleo.luz import interpretar
from nucleo.redact import install as install_redactor
from nucleo.server import CoreServer, assert_host
from nucleo.tlsutil import load_or_create
from test_core import (
    HA_TOKEN,
    OPENAI_KEY,
    OFFER_AUDIO,
    FakeHA,
    FakeOpenAI,
    request,
    ssl_context,
    start_core,
    write_config,
)

ROOT = Path(__file__).resolve().parents[1]
SANTIAGO = ZoneInfo("America/Santiago")
SECRET = "sk-secret-12345678"


async def _wait_for(predicate, timeout: float) -> bool:
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while loop.time() < deadline:
        if predicate():
            return True
        await asyncio.sleep(0.02)
    return False


def _closes(fake: FakeOpenAI) -> list[dict]:
    return [item for item in fake.received if item.get("type") == "session.close"]


class SseStream:
    def __init__(self, server: CoreServer, token: str, sock_read: float | None = None) -> None:
        self._server = server
        self._token = token
        self._sock_read = sock_read
        self._session: aiohttp.ClientSession | None = None
        self._response: aiohttp.ClientResponse | None = None
        self.chunks: list[bytes] = []

    async def open(self) -> None:
        timeout = aiohttp.ClientTimeout(total=None, sock_read=self._sock_read)
        self._session = aiohttp.ClientSession(timeout=timeout)
        self._response = await self._session.get(
            f"{self._server.url}/v1/live/events",
            headers={"Authorization": f"Bearer {self._token}", "Accept": "text/event-stream"},
            ssl=ssl_context(),
        )
        assert self._response.status == 200
        await self.read_until(lambda blob: b": heartbeat" in blob, 20)

    async def read_until(self, predicate, timeout: float) -> bytes:
        assert self._response is not None
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        while loop.time() < deadline:
            # El plazo lo pone esta espera: un `sock_read` vencido deja el
            # flujo inservible y el evento ya no se puede leer.
            try:
                chunk = await asyncio.wait_for(
                    self._response.content.read(1024), deadline - loop.time()
                )
            except TimeoutError:
                continue
            if not chunk:
                break
            self.chunks.append(chunk)
            blob = b"".join(self.chunks)
            if predicate(blob):
                return blob
        return b"".join(self.chunks)

    async def close(self) -> None:
        if self._response is not None:
            self._response.close()
            self._response = None
        if self._session is not None:
            await self._session.close()
            self._session = None


async def test_a1_core_cierra_al_tope_al_revocar_y_al_detener(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path / "cap", openai_base_url=fake.url, max_seconds=120)
    server.config = replace(server.config, max_seconds=1)
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        assert await _wait_for(lambda: bool(_closes(fake)), 3)
        close = _closes(fake)[0]
        assert close["type"] == "session.close"
        assert set(close) <= {"type", "event_id"}
        session = fake.requests[0]["body"]["session"]
        assert "max_seconds" not in session
        assert "max_duration_s" not in session
        assert "expires_at" not in session
    finally:
        await server.stop()
        await fake.stop()

    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path / "revoke", openai_base_url=fake.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        revoke(server.config.data_dir, "tablet")
        assert await _wait_for(lambda: bool(_closes(fake)), 2)
    finally:
        await server.stop()
        await fake.stop()

    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path / "stop", openai_base_url=fake.url)
    token = enroll(server.config.data_dir, "tablet")
    status, _body, _headers = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    assert status == 201
    await server.stop()
    assert _closes(fake)
    await fake.stop()


def test_a1_la_caida_del_sideband_queda_como_riesgo() -> None:
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    assert "hangup" in readme
    assert "SIP" in readme
    assert "WebRTC" in readme
    live = (ROOT / "nucleo" / "live.py").read_text(encoding="utf-8")
    server = (ROOT / "nucleo" / "server.py").read_text(encoding="utf-8")
    assert "/hangup" not in live
    assert "/hangup" not in server


async def test_a2_sse_y_sideband_siguen_el_hash_del_token(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(
        tmp_path, openai_base_url=fake.url, heartbeat_ms=200
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        stream = SseStream(server, token)
        await stream.open()
        revoke(server.config.data_dir, "tablet")
        enroll(server.config.data_dir, "tablet")
        body = await stream.read_until(lambda blob: b'"close"' in blob or b'"revoked"' in blob, 20)
        await stream.close()
        assert b'"close"' in body or b'"revoked"' in body
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del_robada",
                "offset_ms": 1000,
                "delegation": {"id": "item_robada", "type": "delegation", "target": "client"},
            }
        )
        await _wait_for(lambda: bool(_closes(fake)), 20)
        assert _closes(fake)
        denied, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body={"mode": "station", "offer_sdp": OFFER_AUDIO})
        assert denied == 401
    finally:
        await server.stop()
        await fake.stop()


async def test_a3_una_sesion_por_dispositivo_y_rate_limit(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path / "busy", openai_base_url=fake.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        first, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        second, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert first == 201
        assert second == 409
        assert len(fake.requests) == 1
    finally:
        await server.stop()
        await fake.stop()

    fake = await FakeOpenAI().start()
    fake.fail_status = 500
    server, _path = await start_core(tmp_path / "rate", openai_base_url=fake.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        statuses = []
        for _ in range(7):
            status, _text, _headers = await request(
                server, "POST", "/v1/live/session", token=token, json_body=body
            )
            statuses.append(status)
        assert statuses[-1] == 429
        assert len(fake.requests) < 7
    finally:
        await server.stop()
        await fake.stop()


def test_a4_redacta_loggers_hijos_y_excepciones(caplog: pytest.LogCaptureFixture) -> None:
    import logging

    caplog.set_level(logging.DEBUG)
    install_redactor([SECRET])
    logging.getLogger("nucleo.live").error("clave %s", SECRET)
    try:
        raise RuntimeError(f"boom {SECRET}")
    except RuntimeError:
        logging.getLogger("asyncio").exception("fallo de transporte")
    assert SECRET not in caplog.text
    assert "[redacted]" in caplog.text


def test_a5_usuario_no_root_y_caps_en_el_despliegue() -> None:
    dockerfile = (ROOT / "Dockerfile").read_text(encoding="utf-8")
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    assert "CORE_UID" in dockerfile
    assert "USER" in dockerfile
    assert "--cap-drop=ALL" in readme
    assert "no-new-privileges" in readme
    assert "--network host" in readme
    assert "LAN" in readme


async def test_m1_un_delta_consumido_no_se_repite_y_se_ordena(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url)
    ha = await FakeHA().start()
    server.config = replace(server.config, ha_url=ha.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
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
                "event_id": "late",
                "delta": "luz del living",
                "start_ms": 200,
                "end_ms": 1500,
            }
        )
        await fake.send(
            {
                "type": "session.input_transcript.delta",
                "event_id": "early",
                "delta": "apaga la ",
                "start_ms": 0,
                "end_ms": 200,
            }
        )
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del_cruzada",
                "offset_ms": 1000,
                "delegation": {"id": "item_1", "type": "delegation", "target": "client"},
            }
        )
        assert await _wait_for(
            lambda: any(item.get("type") == "session.commentary.append" for item in fake.received),
            2,
        )
        first = [
            item for item in fake.received if item.get("type") == "session.commentary.append"
        ][0]
        assert first["content"] == "Listo, apagué la luz del living."
        posts = [call for call in ha.calls if call[0] == "POST"]
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del_vacia",
                "offset_ms": 5000,
                "delegation": {"id": "item_2", "type": "delegation", "target": "client"},
            }
        )
        assert await _wait_for(
            lambda: sum(item.get("type") == "session.commentary.append" for item in fake.received) >= 2,
            2,
        )
        second = [
            item for item in fake.received if item.get("type") == "session.commentary.append"
        ][1]
        assert second["content"] == "No hay un pedido nuevo."
        assert [call for call in ha.calls if call[0] == "POST"] == posts
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


def test_m1_el_buffer_de_deltas_tiene_tope() -> None:
    from nucleo.live import bound_deltas

    items = [{"start_ms": index, "end_ms": index, "delta": "x"} for index in range(500)]
    trimmed = bound_deltas(items)
    assert len(trimmed) <= 128
    assert trimmed[-1]["start_ms"] == 499


async def test_m2_thinking_antes_del_settle_y_no_pierde_eventos(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    # La demora del aviso se mide dentro de Core, desde que interpreta el pedido
    # hasta que el envío termina: la red y el servidor falso no cuentan.
    recibido: dict[str, float] = {}
    avisado: dict[str, float] = {}
    leer = live_module._event_from
    enviar = live_module._send

    def leer_y_anotar(message):
        event = leer(message)
        if event is not None and event.get("type") == "session.delegation.created":
            recibido.setdefault(event["delegation"]["id"], time.monotonic())
        return event

    async def anotar_y_enviar(ws, payload):
        await enviar(ws, payload)
        if payload.get("type") == "session.thinking.append":
            avisado.setdefault(payload["delegation_id"], time.monotonic())

    monkeypatch.setattr(live_module, "_event_from", leer_y_anotar)
    monkeypatch.setattr(live_module, "_send", anotar_y_enviar)
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url, settle_ms=3000, max_wait_ms=3500)
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        loop = asyncio.get_running_loop()
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del_a",
                "offset_ms": 1000,
                "delegation": {"id": "item_a", "type": "delegation", "target": "client"},
            }
        )
        await asyncio.sleep(0.05)
        await fake.send(
            {
                "type": "session.delegation.created",
                "event_id": "del_b",
                "offset_ms": 2000,
                "delegation": {"id": "item_b", "type": "delegation", "target": "client"},
            }
        )
        deadline = loop.time() + 20
        commentaries: list[dict] = []
        while loop.time() < deadline:
            thinking = [item for item in fake.received if item.get("type") == "session.thinking.append"]
            commentaries = [item for item in fake.received if item.get("type") == "session.commentary.append"]
            if thinking and len(commentaries) >= 2:
                break
            await asyncio.sleep(0.02)
        assert thinking
        assert avisado["item_a"] - recibido["item_a"] < 0.3
        assert len(commentaries) >= 2
        assert {item["delegation_id"] for item in commentaries} >= {"item_a", "item_b"}
    finally:
        await server.stop()
        await fake.stop()


async def test_m3_release_no_borra_el_gasto_del_dia_nuevo(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    class Frozen(datetime):
        current = datetime(2026, 12, 20, 23, 59, 59, tzinfo=SANTIAGO)

        @classmethod
        def now(cls, tz=None):
            if tz is None:
                return cls.current
            return cls.current.astimezone(tz)

    monkeypatch.setattr("nucleo.budget.datetime", Frozen)
    budget = Budget(tmp_path / "budget.json", Decimal("2"), Decimal("20"), "America/Santiago")
    first = await budget.reserve(Decimal("0.112500"))
    assert first == "2026-12-20"
    Frozen.current = datetime(2026, 12, 21, 0, 0, 1, tzinfo=SANTIAGO)
    second = await budget.reserve(Decimal("0.112500"))
    assert second == "2026-12-21"
    await budget.release(Decimal("0.112500"), "2026-12-20")
    saved = json.loads((tmp_path / "budget.json").read_text(encoding="utf-8"))
    assert Decimal(saved["day_spent_usd"]) == Decimal("0.112500")
    assert Decimal(saved["total_spent_usd"]) == Decimal("0.112500")


def test_m4_rechaza_host_que_no_es_una_ip_literal() -> None:
    for host in ("0", "0.0", "0.0.0", "localhost"):
        with pytest.raises(ValueError):
            assert_host(host)
    assert assert_host("127.0.0.1") == "127.0.0.1"
    assert assert_host("192.0.2.10") == "192.0.2.10"


def _nft_rules(text: str) -> list[str]:
    body = text.split("chain input", 1)[1]
    rules: list[str] = []
    for line in body.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or stripped.startswith("type ") or stripped in {"{", "}"}:
            continue
        rules.append(stripped)
    return rules


def test_m5_nft_vacia_la_tabla_y_documenta_ha_y_ssh() -> None:
    text = (ROOT / "deploy" / "core-port.nft").read_text(encoding="utf-8")
    assert "flush table inet nucleo" in text or "destroy table inet nucleo" in text
    assert "8123" in text
    assert "22" in text
    assert "Home Assistant" in text or "SSH" in text
    assert "<IP_DE_LA_TABLET>" in text
    assert "<IP_LAN_DE_CORE>" in text
    rules = _nft_rules(text)
    assert rules[0] == 'iif "lo" accept'
    port_rules = [line for line in rules if "8443" in line]
    assert len(port_rules) == 2
    assert all("ip daddr <IP_LAN_DE_CORE>" in line for line in port_rules)
    assert not any(line.strip() == "tcp dport 8443 drop" for line in text.splitlines())


def test_m6_archivos_privados_nacen_en_0600_y_hacen_fsync(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    seen: list[int] = []
    real_chmod = os.chmod

    def spy_chmod(path, mode, follow_symlinks=True):
        if str(path).endswith(("key.pem", "devices.json")):
            seen.append(Path(path).stat().st_mode & 0o777)
        return real_chmod(path, mode, follow_symlinks=follow_symlinks)

    fsyncs: list[int] = []
    monkeypatch.setattr(os, "chmod", spy_chmod)
    monkeypatch.setattr(os, "fsync", lambda fd: fsyncs.append(fd))
    previous = os.umask(0)
    try:
        _cert, key = load_or_create(tmp_path, "127.0.0.1")
        assert key.stat().st_mode & 0o777 == 0o600
        enroll(tmp_path, "tablet")
        assert (tmp_path / "devices.json").stat().st_mode & 0o777 == 0o600
        assert fsyncs
        assert seen
        assert all(mode == 0o600 for mode in seen)
        key.chmod(0o644)
        with pytest.raises(ValueError):
            load_or_create(tmp_path, "127.0.0.1")
    finally:
        os.umask(previous)


async def test_m7_close_responde_202_y_empuja_close_por_sse(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url, heartbeat_ms=1000)
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        session_id = json.loads(body)["session_id"]
        stream = SseStream(server, token)
        await stream.open()
        closed, _text, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/close", token=token
        )
        again, _text, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/close", token=token
        )
        missing, _text, _headers = await request(
            server, "POST", "/v1/live/session/live_no_existe/close", token=token
        )
        assert closed == 202
        assert again == 202
        assert missing == 202
        assert await _wait_for(lambda: bool(_closes(fake)), 20)
        sse = await stream.read_until(
            lambda blob: b"event: close" in blob or b'"close"' in blob, 20
        )
        await stream.close()
        assert b"event: close" in sse or b'"type":"close"' in sse or b'"type": "close"' in sse
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize(
    "text",
    [
        "no quiero apagar la luz del living",
        "apaga la tele y dime si la luz del living está encendida",
    ],
)
def test_b1_no_apaga_por_negacion_ni_por_otra_clausula(text: str) -> None:
    assert interpretar(text) is None


def test_b2_session_id_voz_y_http_fuera_de_loopback(tmp_path: Path) -> None:
    with pytest.raises(ValueError):
        attach_url("https://api.openai.com", "../live_1")
    with pytest.raises(ValueError):
        attach_url("https://api.openai.com", "live_1?x=1")
    assert attach_url("https://api.openai.com", "live_123").endswith(
        "/v1/live/sessions/live_123/attach"
    )
    remote = write_config(tmp_path / "remote", openai_base_url="http://192.0.2.9")
    with pytest.raises(ConfigError):
        load_config(remote)
    ha = write_config(tmp_path / "ha", ha_url="http://192.168.1.5:8123")
    with pytest.raises(ConfigError):
        load_config(ha)
    voice = write_config(tmp_path / "voice", voice="marin")
    with pytest.raises(ConfigError):
        load_config(voice)
    allowed = load_config(write_config(tmp_path / "ok", voice="destello", ha_url="http://127.0.0.1:8123"))
    assert allowed.voz.voice == "destello"


async def test_b3_attach_video_excepcion_y_enrolamiento(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.attach_503s = 9
    server, path = await start_core(tmp_path / "attach", openai_base_url=fake.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        sneaky = OFFER_AUDIO + "a=fmtp:111 apt=m=video\r\n"
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": sneaky},
        )
        assert status == 502
        saved = json.loads((load_config(path).data_dir / "budget.json").read_text(encoding="utf-8"))
        assert saved["sessions"]
        assert saved["sessions"][0]["video"] is False
        assert Decimal(saved["day_spent_usd"]) == Decimal("0.112500")
        assert saved["sessions"][0]["status"] == "attach_failed"
    finally:
        await server.stop()
        await fake.stop()

    class Broken:
        closed = True

        async def receive(self, timeout: float = 0):
            raise RuntimeError("fallo de receive")

        async def send_json(self, payload: dict) -> None:
            raise RuntimeError("fallo de send_json")

        async def close(self) -> None:
            return None

    cfg = load_config(write_config(tmp_path / "boom"))
    result = await run_sideband(
        Broken(),
        ha=object(),
        config=cfg,
        device_name="tablet",
        control_entity="input_boolean.asistente_control",
    )
    assert result is False
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    assert "no expira" in readme or "sin expiración" in readme or "sin expiracion" in readme


def test_b4_el_cliente_de_prueba_no_vive_en_produccion() -> None:
    import nucleo.luz as luz

    assert not hasattr(luz, "_HttpLights")


async def test_b4_el_total_y_las_reservas_concurrentes(tmp_path: Path) -> None:
    total = Budget(tmp_path / "total.json", Decimal("100"), Decimal("20"), "America/Santiago")
    assert await total.reserve(Decimal("20"))
    assert await total.reserve(Decimal("1")) is None
    race = Budget(tmp_path / "race.json", Decimal("2"), Decimal("20"), "America/Santiago")
    results = await asyncio.gather(race.reserve(Decimal("2")), race.reserve(Decimal("2")))
    assert sum(item is not None for item in results) == 1


def test_b4_repr_esconde_los_secretos(tmp_path: Path) -> None:
    loaded = load_config(write_config(tmp_path))
    rendered = repr(loaded)
    assert OPENAI_KEY not in rendered
    assert HA_TOKEN not in rendered
    assert "openai_key=" not in rendered


def test_b4_el_falso_valida_el_alta_de_openai() -> None:
    from e2e_fake import validate_create

    good = {
        "session": {
            "model": "gpt-live-1.2",
            "store": False,
            "delegation": {"type": "client"},
            "audio": {"output": {"voice": "luciernaga"}},
            "client": {
                "data_channel": {
                    "allowed_client_events": [],
                    "allowed_server_events": [
                        {"type": "session.started"},
                        {"type": "session.closed"},
                    ],
                }
            },
        },
        "transport": {"type": "webrtc", "sdp": OFFER_AUDIO},
    }
    assert validate_create({}, "")
    assert validate_create(good, "Bearer sk-test-123456") is None


def _delegation(event_id: str, item_id: str, offset_ms: int) -> dict:
    return {
        "type": "session.delegation.created",
        "event_id": event_id,
        "offset_ms": offset_ms,
        "delegation": {"id": item_id, "type": "delegation", "target": "client"},
    }


def _commentaries(fake: FakeOpenAI) -> list[dict]:
    return [item for item in fake.received if item.get("type") == "session.commentary.append"]


async def test_r2_a1_heartbeat_en_el_sideband(tmp_path: Path) -> None:
    seen: dict[str, object] = {}

    class Session:
        async def ws_connect(self, url: str, headers: dict | None = None, heartbeat: float | None = None):
            seen["url"] = url
            seen["heartbeat"] = heartbeat
            return object()

    client = LiveClient(Session(), load_config(write_config(tmp_path)))
    socket = await client.attach("live_abc")
    assert socket is not None
    heartbeat = seen["heartbeat"]
    assert isinstance(heartbeat, (int, float))
    assert 15 <= heartbeat <= 30


async def test_r2_a1_corte_largo_readjunta_y_pide_session_close(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    fake.replay = [_delegation("del_replay", "item_replay", 3000)]
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
        attach_backoff_ms=[3200],
        max_seconds=30,
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        fake.skip_attaches = 1
        await fake.cut()
        assert await _wait_for(lambda: bool(_closes(fake)) and fake.attach_count >= 2, 6)
        close = _closes(fake)[0]
        assert set(close) <= {"type", "event_id"}
        await asyncio.sleep(0.3)
        assert [call for call in ha.calls if call[0] == "POST"] == []
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_r2_a1_corte_corto_deduplica_el_replay(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    fake.replay = [
        _delegation("del_ya_vista", "item_viejo", 1000),
        _delegation("del_nueva", "item_nueva", 4000),
    ]
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
        attach_backoff_ms=[0, 0, 0],
        max_seconds=30,
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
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
                "event_id": "d_living",
                "delta": "apaga la luz del living",
                "start_ms": 0,
                "end_ms": 5000,
            }
        )
        await fake.send(_delegation("del_ya_vista", "item_viejo", 1000))
        assert await _wait_for(lambda: len(_commentaries(fake)) >= 1, 2)
        await fake.cut()
        assert await _wait_for(
            lambda: any(item.get("delegation_id") == "item_nueva" for item in _commentaries(fake)),
            2,
        )
        viejos = [item for item in _commentaries(fake) if item.get("delegation_id") == "item_viejo"]
        assert len(viejos) == 1
        posts = [call for call in ha.calls if call[0] == "POST"]
        assert len(posts) == 1
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_r2_a1_sin_cierre_el_slot_sigue_en_409(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        attach_backoff_ms=[0, 0, 0],
        max_seconds=15,
    )
    server.config = replace(server.config, max_seconds=2)
    try:
        token = enroll(server.config.data_dir, "tablet")
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        first, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert first == 201
        fake.skip_attaches = 4
        await fake.cut()
        await asyncio.sleep(0.3)
        busy, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert busy == 409
        assert await _wait_for(lambda: not any(not slot.finished for slot in server._slots), 4)
        fake.skip_attaches = 0
        again, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert again == 201
    finally:
        await server.stop()
        await fake.stop()


def test_r2_a1_el_readme_exige_el_tope_de_la_plataforma() -> None:
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    deploy = readme.split("## Despliegue", 1)[1]
    assert "límite de gasto duro" in deploy
    assert "plataforma" in deploy


async def test_r2_m1_attach_fallido_conserva_la_reserva(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.attach_503s = 9
    server, path = await start_core(tmp_path, openai_base_url=fake.url)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 502
        saved = json.loads((load_config(path).data_dir / "budget.json").read_text(encoding="utf-8"))
        assert Decimal(saved["day_spent_usd"]) == Decimal("0.112500")
        assert saved["sessions"][0]["status"] == "attach_failed"
        assert saved["sessions"][0]["charged_usd"] == "0.112500"
    finally:
        await server.stop()
        await fake.stop()


async def test_r2_m1_la_rama_leaks_queda_registrada(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    fake.answer = f"v=0\r\n{OPENAI_KEY}\r\n"
    server, path = await start_core(tmp_path, openai_base_url=fake.url)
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
        assert OPENAI_KEY not in body
        saved = json.loads((load_config(path).data_dir / "budget.json").read_text(encoding="utf-8"))
        assert saved["sessions"][0]["status"] == "rejected"
        assert Decimal(saved["day_spent_usd"]) == Decimal("0.112500")
        assert OPENAI_KEY not in json.dumps(saved)
    finally:
        await server.stop()
        await fake.stop()


def test_r2_m2_nft_portable_y_bloquea_ipv6() -> None:
    text = (ROOT / "deploy" / "core-port.nft").read_text(encoding="utf-8")
    assert not any(line.strip().startswith("destroy") for line in text.splitlines())
    assert "flush table inet nucleo" in text
    assert "table inet nucleo" in text
    assert "ether saddr <MAC_DE_LA_TABLET>" in text
    assert "ip6 saddr" in text
    assert "8123" in text
    assert "22" in text


async def test_r2_m3_el_settle_no_invierte_la_cola(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
        settle_ms=800,
        max_wait_ms=2000,
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
        status, _body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        await fake.send(_delegation("del_a", "item_a", 1000))
        assert await _wait_for(
            lambda: any(item.get("delegation_id") == "item_a" and item.get("type") == "session.thinking.append" for item in fake.received),
            2,
        )
        await fake.send(_delegation("del_b", "item_b", 2000))
        await fake.send(_delegation("del_d", "item_d", 3000))
        assert await _wait_for(
            lambda: any(item.get("delegation_id") == "item_b" and item.get("type") == "session.thinking.append" for item in fake.received),
            2,
        )
        await fake.send(
            {
                "type": "session.input_transcript.delta",
                "event_id": "d_cocina",
                "delta": "enciende la luz de la cocina",
                "start_ms": 2100,
                "end_ms": 2900,
            }
        )
        await fake.send(_delegation("del_c", "item_c", 4000))
        assert await _wait_for(lambda: len(_commentaries(fake)) >= 4, 3)
        by_id = {item["delegation_id"]: item["content"] for item in _commentaries(fake)}
        assert "encendí" in by_id["item_d"]
        assert by_id["item_c"] == "No hay un pedido nuevo."
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_r2_m3_session_closed_termina_el_sideband(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url, max_seconds=30)
    try:
        token = enroll(server.config.data_dir, "tablet")
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        first, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert first == 201
        await fake.send({"type": "session.closed", "event_id": "fin", "reason": "client"})
        assert await _wait_for(lambda: not any(not slot.finished for slot in server._slots), 2)
        second, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert second == 201
    finally:
        await server.stop()
        await fake.stop()


async def test_r2_m4_remember_falla_y_libera_el_slot(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    async def boom(self, **kwargs: object) -> None:
        raise OSError("disco lleno")

    monkeypatch.setattr("nucleo.budget.Budget.remember", boom)
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url)
    try:
        token = enroll(server.config.data_dir, "tablet")
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        status, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert status >= 500
        again, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert again != 409
        assert not any(not slot.finished for slot in server._slots)
        assert fake._ws is None or fake._ws.closed
    finally:
        await server.stop()
        await fake.stop()


async def test_r2_m4_stop_manda_session_close_en_cinco_segundos(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    ha.delay = 30
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
        ha_timeout_seconds=5,
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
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
                "event_id": "d_stop",
                "delta": "apaga la luz del living",
                "start_ms": 0,
                "end_ms": 800,
            }
        )
        await fake.send(_delegation("del_stop", "item_stop", 1000))
        assert await _wait_for(lambda: any(call[0] == "GET" for call in ha.calls), 2)
        started = asyncio.get_running_loop().time()
        await server.stop()
        assert asyncio.get_running_loop().time() - started < 6
        assert _closes(fake)
    finally:
        await fake.stop()
        await ha.stop()


async def test_r2_m5_sse_ocioso_detecta_revocacion(tmp_path: Path) -> None:
    server, _path = await start_core(tmp_path, heartbeat_ms=15000)
    try:
        token = enroll(server.config.data_dir, "tablet")
        stream = SseStream(server, token)
        await stream.open()
        started = asyncio.get_running_loop().time()
        revoke(server.config.data_dir, "tablet")
        body = await stream.read_until(lambda blob: b"event: close" in blob, 2.5)
        elapsed = asyncio.get_running_loop().time() - started
        await stream.close()
        assert elapsed <= 2
        assert b"event: close" in body
        assert b"event: revoked" not in body
        assert b'"reason":"revoked"' in body
    finally:
        await server.stop()


def test_r2_b1_el_contenedor_no_corre_con_gid_root() -> None:
    dockerfile = (ROOT / "Dockerfile").read_text(encoding="utf-8")
    readme = (ROOT / "README.md").read_text(encoding="utf-8")
    assert "ARG CORE_GID=10001" in dockerfile
    assert "USER ${CORE_UID}:${CORE_GID}" in dockerfile
    assert 'CORE_GID="$(id -g)"' in readme


def test_r2_b2_acepta_oye_y_hey_jarvis() -> None:
    assert interpretar("oye jarvis, apaga la luz del living") == ("living", "off")
    assert interpretar("Hey Jarvis, apaga la luz del living") == ("living", "off")
    assert interpretar("hey jarvis enciende la luz de la cocina") == ("cocina", "on")


async def test_r2_b2_no_llama_a_ha_si_muere_el_socket(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    ha = await FakeHA().start()
    server, _path = await start_core(
        tmp_path,
        openai_base_url=fake.url,
        ha_url=ha.url,
        settle_ms=1500,
        max_wait_ms=2000,
        attach_backoff_ms=[0, 0, 0],
    )
    try:
        token = enroll(server.config.data_dir, "tablet")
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
                "event_id": "d_muere",
                "delta": "apaga la luz del living",
                "start_ms": 0,
                "end_ms": 800,
            }
        )
        await fake.send(_delegation("del_muere", "item_muere", 1000))
        await asyncio.sleep(0.1)
        fake.skip_attaches = 4
        await fake.cut()
        await asyncio.sleep(0.8)
        assert [call for call in ha.calls if call[0] == "POST"] == []
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


def test_r2_b3_el_temporal_queda_en_0600(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    residual = tmp_path / "nota.tmp"
    residual.write_bytes(b"viejo")
    residual.chmod(0o644)
    seen: dict[str, int] = {}
    real_replace = os.replace

    def spy(src, dst):
        seen["mode"] = Path(src).stat().st_mode & 0o777
        return real_replace(src, dst)

    monkeypatch.setattr(os, "replace", spy)
    write_private(tmp_path / "nota", b"secreto")
    assert seen["mode"] == 0o600


async def test_r2_b3_no_conserva_slots_ni_claves_vacias(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url, max_seconds=30)
    try:
        token = enroll(server.config.data_dir, "tablet")
        stream = SseStream(server, token)
        await stream.open()
        await stream.close()
        assert await _wait_for(lambda: not any(not queues for queues in server._subscribers.values()), 2)
        body = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        status, _text, _headers = await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert status == 201
        server._attempts["stale"] = [0.0]
        await fake.send({"type": "session.closed", "event_id": "fin_b3", "reason": "client"})
        assert await _wait_for(lambda: not server._slots, 2)
        await request(server, "POST", "/v1/live/session", token=token, json_body=body)
        assert "stale" not in server._attempts
    finally:
        await server.stop()
        await fake.stop()


def test_r2_b4_validate_create_exige_voz_y_canal() -> None:
    from e2e_fake import validate_create

    bare = {
        "session": {
            "model": "gpt-live-1.2",
            "store": False,
            "delegation": {"type": "client"},
        },
        "transport": {"type": "webrtc", "sdp": OFFER_AUDIO},
    }
    assert validate_create(bare, "Bearer sk-test-123456")
