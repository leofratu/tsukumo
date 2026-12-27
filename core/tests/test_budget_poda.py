"""`budget.json` poda las sesiones cerradas viejas sin tocar el gasto."""

from __future__ import annotations

from dataclasses import replace
from datetime import datetime
from decimal import Decimal
import json
from pathlib import Path
from zoneinfo import ZoneInfo

import pytest

from test_core import OFFER_AUDIO, FakeHA, FakeOpenAI, request, start_core
from test_gemini import FakeGemini, wait_until
from test_gemini_apertura import _budget, _open, _start

from nucleo.budget import Budget
from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.server import CoreServer

SANTIAGO = ZoneInfo("America/Santiago")


async def _close(server: CoreServer, token: str, session_id: str) -> None:
    status, _body, _headers = await request(
        server, "POST", f"/v1/live/session/{session_id}/close", token=token
    )
    assert status == 202


async def _open_id(server: CoreServer, token: str) -> str:
    status, body, _headers = await _open(server, token)
    assert status == 201
    return json.loads(body)["session_id"]


async def test_las_sesiones_cerradas_se_podan_y_el_gasto_sobrevive_al_reinicio(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("nucleo.budget.CLOSED_SESSIONS_KEPT", 2, raising=False)
    fake = await FakeGemini().start()
    server, token = await _start(tmp_path / "poda", fake)
    try:
        ids = []
        for _ in range(3):
            session_id = await _open_id(server, token)
            await _close(server, token, session_id)
            ids.append(session_id)
        saved = _budget(server)
        assert [item["session_id"] for item in saved["sessions"]] == ids[1:]
        assert [item["status"] for item in saved["sessions"]] == ["closed", "closed"]
        assert saved["day_spent_usd"] == "0.310500"
        assert saved["total_spent_usd"] == "0.310500"

        await server.stop()
        server = CoreServer(server.config)
        await server.start()
        session_id = await _open_id(server, token)
        saved = _budget(server)
        assert saved["total_spent_usd"] == "0.414000"
        assert saved["day_spent_usd"] == "0.414000"
        assert [item["session_id"] for item in saved["sessions"]] == [*ids[1:], session_id]
    finally:
        await server.stop()
        await fake.stop()


async def test_una_sesion_cortada_por_la_parada_de_core_no_se_da_por_cerrada(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _start(tmp_path / "parada", fake)
    try:
        await _open_id(server, token)
        await server.stop()
        assert [item["status"] for item in _budget(server)["sessions"]] == ["open"]
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize(("ack_close", "expected"), [(True, "closed"), (False, "open")])
async def test_openai_solo_cierra_el_registro_con_cierre_confirmado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, ack_close: bool, expected: str
) -> None:
    # El POST no espera al cupo: la prueba lo espera ella, antes de mirar el registro.
    monkeypatch.setattr("nucleo.server._CLOSE_HTTP_S", 0.1)
    fake = await FakeOpenAI().start()
    fake.ack_close = ack_close
    ha = await FakeHA().start()
    server, path = await start_core(tmp_path, openai_base_url=fake.url, ha_url=ha.url)
    # Sin confirmación el cupo dura toda la ventana; la configuración no admite menos de 15 s.
    server.config = replace(server.config, max_seconds=2)
    try:
        token = enroll(load_config(path).data_dir, "tablet")
        status, body, _headers = await request(
            server,
            "POST",
            "/v1/live/session",
            token=token,
            json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
        )
        assert status == 201
        session_id = json.loads(body)["session_id"]
        status, _body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/{session_id}/close",
            token=token,
        )
        assert status == 202
        await wait_until(lambda: not server._slots, timeout=20)
        assert [item["status"] for item in _budget(server)["sessions"]] == [expected]
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


def _record(session_id: str, status: str) -> dict:
    return {
        "session_id": session_id,
        "device": "tablet",
        "charged_usd": "0.103500",
        "max_seconds": 120,
        "video": False,
        "status": status,
    }


def _clock(monkeypatch: pytest.MonkeyPatch, now: datetime) -> None:
    class Frozen(datetime):
        @classmethod
        def now(cls, tz=None):
            return now if tz is None else now.astimezone(tz)

    monkeypatch.setattr("nucleo.budget.datetime", Frozen)


@pytest.mark.parametrize("status", ["webrtc_failed", "attach_failed", "rejected", "closed"])
async def test_cerrar_una_sesion_que_no_esta_abierta_no_la_cambia_ni_poda(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, status: str
) -> None:
    monkeypatch.setattr("nucleo.budget.CLOSED_SESSIONS_KEPT", 1)
    path = tmp_path / "budget.json"
    seeded = {
        "day_key": "2026-11-15",
        "day_spent_usd": "0.207000",
        "total_spent_usd": "4.000000",
        "sessions": [_record("vieja", "closed"), _record("otra", status)],
    }
    path.write_text(json.dumps(seeded), encoding="utf-8")

    await Budget(path, Decimal("2"), Decimal("20"), "America/Santiago").close("otra")

    assert json.loads(path.read_text(encoding="utf-8")) == seeded


@pytest.mark.parametrize(
    "now",
    [
        datetime(2026, 11, 15, 12, 0, tzinfo=SANTIAGO),
        datetime(2026, 11, 16, 0, 0, 1, tzinfo=SANTIAGO),
        datetime(2026, 12, 1, 0, 0, 1, tzinfo=SANTIAGO),
    ],
    ids=["mismo_dia", "dia_siguiente", "mes_siguiente"],
)
async def test_podar_no_cambia_el_gasto_ni_los_registros_sin_cierre(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, now: datetime
) -> None:
    monkeypatch.setattr("nucleo.budget.CLOSED_SESSIONS_KEPT", 1)
    _clock(monkeypatch, now)
    path = tmp_path / "budget.json"
    unknown_close = [
        _record("abierta", "open"),
        _record("sin_respuesta", "webrtc_failed"),
        _record("sin_sideband", "attach_failed"),
        _record("con_fuga", "rejected"),
    ]
    seeded = {
        "day_key": "2026-11-15",
        "day_spent_usd": "0.621000",
        "total_spent_usd": "4.000000",
        "sessions": [
            _record("vieja", "closed"),
            *unknown_close,
            _record("termina", "open"),
        ],
    }
    path.write_text(json.dumps(seeded), encoding="utf-8")

    def budget() -> Budget:
        return Budget(path, Decimal("2"), Decimal("20"), "America/Santiago")

    before = await budget().remaining()
    await budget().close("termina")

    saved = json.loads(path.read_text(encoding="utf-8"))
    assert {key: saved[key] for key in seeded if key != "sessions"} == {
        key: seeded[key] for key in seeded if key != "sessions"
    }
    assert saved["sessions"] == [*unknown_close, _record("termina", "closed")]
    assert await budget().remaining() == before

    outcome = await budget().renew(
        session_id="abierta",
        cost=Decimal("0.092000"),
        max_seconds=240,
        gate=lambda: "open",
        commit=lambda: None,
    )
    assert outcome == "ok"
    saved = json.loads(path.read_text(encoding="utf-8"))
    assert saved["sessions"][0]["charged_usd"] == "0.195500"
    assert saved["total_spent_usd"] == "4.092000"
