"""Renovación por tramos de la sesión de Gemini y despedida."""

from __future__ import annotations

import asyncio
from contextlib import contextmanager
import hashlib
import json
from dataclasses import replace
from decimal import Decimal
from pathlib import Path

import pytest

from nucleo.budget import Budget, gemini_renewal_cost, gemini_session_cost
from nucleo.devices import enroll, revoke
from test_core import FakeHA, FakeOpenAI, OFFER_AUDIO, request, start_core, today, yesterday
from test_gemini import FakeGemini, _gemini_server
from test_review import SseStream


def _digest(token: str) -> str:
    return hashlib.sha256(bytes.fromhex(token)).hexdigest()


class _Req:
    """Petición mínima para ejercitar el handler sin red ni orden impredecible."""

    def __init__(self, token: str, session_id: str, body: dict | None = None) -> None:
        self.headers = {"Authorization": f"Bearer {token}"}
        self.match_info = {"session_id": session_id}
        self._body = {} if body is None else body

    async def json(self) -> dict:
        return self._body


async def _open(server, token: str) -> str:
    status, body, _headers = await request(
        server,
        "POST",
        "/v1/live/session",
        token=token,
        json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
    )
    assert status == 201
    return json.loads(body)["session_id"]


@contextmanager
def _reloj_detenido():
    """Detiene el reloj del bucle: lo que tarde la máquina no gasta el tramo.

    Devuelve `[ahora]`; cambiarlo es la única forma de que avance. Con el
    reloj detenido ningún `sleep` con plazo termina.
    """
    reloj = [asyncio.get_running_loop().time()]
    with pytest.MonkeyPatch.context() as parche:
        parche.setattr(asyncio.get_running_loop(), "time", lambda: reloj[0])
        yield reloj


def _por_vencer(server, token: str, session_id: str) -> None:
    """Deja el tramo dentro de la ventana en que `renew` ya lo extiende."""
    slot = server._owned_slot(session_id, _digest(token))
    assert slot is not None
    slot.expires_at = asyncio.get_running_loop().time() + 0.4


async def _renew(server, token: str, session_id: str):
    return await request(
        server,
        "POST",
        f"/v1/live/session/{session_id}/renew",
        token=token,
        json_body={},
    )


def _budget(server) -> dict:
    return json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))


async def test_renew_extends_past_the_first_tramo(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido() as reloj:
            status, body, _headers = await request(
                server,
                "POST",
                "/v1/live/session",
                token=token,
                json_body={"mode": "station", "offer_sdp": OFFER_AUDIO},
            )
            assert status == 201
            payload = json.loads(body)
            assert payload["renewable"] is True
            session_id = payload["session_id"]
            _por_vencer(server, token, session_id)
            status, body, _headers = await _renew(server, token, session_id)
            assert status == 200
            assert json.loads(body) == {"max_seconds": 2}
            slot = server._owned_slot(session_id, _digest(token))
            assert slot is not None
            expires = slot.expires_at
            # Pasa el vencimiento del primer tramo y la vigilancia corre.
            reloj[0] += 1.1
            for _ in range(3):
                await asyncio.sleep(0)
            assert asyncio.get_running_loop().time() < expires
            assert server._owned_slot(session_id, _digest(token)) is not None
            assert server._tool_allowed(slot) is True
    finally:
        await server.stop()
        await fake.stop()


async def test_without_renewing_the_session_expires(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    stream = SseStream(server, token, sock_read=5)
    try:
        await stream.open()
        session_id = await _open(server, token)
        blob = await stream.read_until(lambda data: b"event: close" in data, 30)
        assert b"event: close" in blob
        assert server._owned_slot(session_id, _digest(token)) is None
    finally:
        await stream.close()
        await server.stop()
        await fake.stop()


async def test_402_keeps_the_current_expiration(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            slot = server._owned_slot(session_id, _digest(token))
            assert slot is not None
            expires = slot.expires_at
            server._budget.day_limit = Decimal("0.000001")
            status, body, _headers = await _renew(server, token, session_id)
            assert status == 402
            assert json.loads(body) == {"error": "budget"}
            assert slot.expires_at == expires
            assert server._owned_slot(session_id, _digest(token)) is not None
    finally:
        await server.stop()
        await fake.stop()


async def test_two_simultaneous_renewals_charge_once(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            before = Decimal(_budget(server)["day_spent_usd"])
            first, second = await asyncio.gather(
                _renew(server, token, session_id),
                _renew(server, token, session_id),
            )
            assert first[0] == 200
            assert second[0] == 200
            assert json.loads(first[1])["max_seconds"] == 2
            assert json.loads(second[1])["max_seconds"] == 2
            after = Decimal(_budget(server)["day_spent_usd"])
            assert after - before == gemini_renewal_cost(1)
            records = _budget(server)["sessions"]
            assert records[-1]["max_seconds"] == 2
    finally:
        await server.stop()
        await fake.stop()


async def test_renew_after_close_and_revocation(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        session_id = await _open(server, token)
        status, _body, _headers = await request(
            server, "POST", f"/v1/live/session/{session_id}/close", token=token, json_body={}
        )
        assert status == 202
        status, body, _headers = await _renew(server, token, session_id)
        assert status == 404
        assert json.loads(body) == {"error": "not_found"}

        session_id = await _open(server, token)
        before = Decimal(_budget(server)["day_spent_usd"])
        revoke(server.config.data_dir, "tablet")
        status, _body, _headers = await _renew(server, token, session_id)
        assert status == 401
        assert Decimal(_budget(server)["day_spent_usd"]) == before
    finally:
        await server.stop()
        await fake.stop()


async def test_revocation_while_waiting_for_renew_lock_returns_404(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            slot = server._owned_slot(session_id, _digest(token))
            assert slot is not None
            holding = asyncio.Event()
            release = asyncio.Event()

            async def hold_lock() -> None:
                async with slot.renew_lock:
                    holding.set()
                    await release.wait()

            holder = asyncio.create_task(hold_lock())
            await holding.wait()
            before = Decimal(_budget(server)["day_spent_usd"])
            pending = asyncio.create_task(server._renew(_Req(token, session_id)))
            await asyncio.sleep(0)
            assert not pending.done()
            revoke(server.config.data_dir, "tablet")
            release.set()
            response = await pending
            await holder
            assert response.status == 404
            assert Decimal(_budget(server)["day_spent_usd"]) == before
    finally:
        await server.stop()
        await fake.stop()


async def test_another_token_cannot_renew(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        session_id = await _open(server, token)
        other = enroll(server.config.data_dir, "otra")
        status, body, _headers = await _renew(server, other, session_id)
        assert status == 404
        assert json.loads(body) == {"error": "not_found"}
    finally:
        await server.stop()
        await fake.stop()


async def test_renewal_crosses_the_daily_cap_at_midnight(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            path = server.config.data_dir / "budget.json"
            data = json.loads(path.read_text(encoding="utf-8"))
            total = data["total_spent_usd"]
            data["day_key"] = yesterday()
            data["day_spent_usd"] = "2.000000"
            path.write_text(json.dumps(data) + "\n")
            status, body, _headers = await _renew(server, token, session_id)
            assert status == 200
            assert json.loads(body)["max_seconds"] == 2
            spent = _budget(server)
            assert spent["day_key"] == today()
            assert Decimal(spent["day_spent_usd"]) == gemini_renewal_cost(1)
            assert spent["total_spent_usd"] == str(Decimal(total) + gemini_renewal_cost(1))
    finally:
        await server.stop()
        await fake.stop()


def test_interaction_body_declares_terminar_conversacion_only_for_gemini(tmp_path: Path) -> None:
    from nucleo.config import load_config
    from nucleo.gemini_live import interaction_body
    from test_gemini import _gemini_toml

    cfg = load_config(
        _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
    )
    body = interaction_body(cfg)
    names = [tool.get("name") for tool in body["tools"]]
    assert "terminar_conversacion" in names
    tool = next(item for item in body["tools"] if item.get("name") == "terminar_conversacion")
    assert tool["type"] == "function"
    assert tool["parameters"] == {"type": "object", "properties": {}}
    assert "terminar_conversacion" in body["system_instruction"]
    assert "despide" in body["system_instruction"]


async def test_renew_writes_the_charge_and_the_record_atomically(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            writes = 0
            original = server._budget._write

            def counting(data: dict) -> None:
                nonlocal writes
                writes += 1
                original(data)

            server._budget._write = counting
            status, body, _headers = await _renew(server, token, session_id)
            assert status == 200
            assert json.loads(body)["max_seconds"] == 2
            assert writes == 1
            record = next(
                item for item in _budget(server)["sessions"] if item["session_id"] == session_id
            )
            assert Decimal(record["charged_usd"]) == (
                gemini_session_cost(OFFER_AUDIO, 1) + gemini_renewal_cost(1)
            )
            assert record["max_seconds"] == 2
    finally:
        await server.stop()
        await fake.stop()


async def test_expired_renew_returns_409_without_charging(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=30)
    try:
        session_id = await _open(server, token)
        slot = server._owned_slot(session_id, _digest(token))
        assert slot is not None
        before = Decimal(_budget(server)["day_spent_usd"])
        slot.expires_at = asyncio.get_running_loop().time() - 1
        response = await server._renew(_Req(token, session_id))
        assert response.status == 409
        assert Decimal(_budget(server)["day_spent_usd"]) == before
        assert json.loads(response.text) == {"error": "expired"}
    finally:
        await server.stop()
        await fake.stop()


async def test_cancelled_renew_loses_and_duplicates_nothing(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    server, token = await _gemini_server(tmp_path, fake)
    server.config = replace(server.config, max_seconds=1)
    try:
        with _reloj_detenido():
            session_id = await _open(server, token)
            _por_vencer(server, token, session_id)
            slot = server._owned_slot(session_id, _digest(token))
            assert slot is not None
            expires = slot.expires_at
            total = slot.max_seconds_total
            before = Decimal(_budget(server)["day_spent_usd"])
            async with server._budget._lock:
                pending = asyncio.create_task(server._renew(_Req(token, session_id)))
                await asyncio.sleep(0)
                assert not pending.done()
                pending.cancel()
                with pytest.raises(asyncio.CancelledError):
                    await pending
            assert slot.expires_at == expires
            assert slot.max_seconds_total == total
            assert Decimal(_budget(server)["day_spent_usd"]) == before
    finally:
        await server.stop()
        await fake.stop()


async def test_budget_renew_checks_state_and_records_in_one_write(tmp_path: Path) -> None:
    budget = Budget(
        tmp_path / "budget.json", Decimal("2"), Decimal("20"), "America/Santiago"
    )
    await budget.remember(
        session_id="s1", device="tablet", cost=Decimal("0.100000"), max_seconds=1, video=False
    )
    writes = 0
    original = budget._write

    def counting(data: dict) -> None:
        nonlocal writes
        writes += 1
        original(data)

    budget._write = counting
    outcome = await budget.renew(
        session_id="s1",
        cost=Decimal("0.010000"),
        max_seconds=2,
        gate=lambda: "closed",
        commit=lambda: None,
    )
    assert outcome == "closed"
    assert writes == 0
    outcome = await budget.renew(
        session_id="desconocida",
        cost=Decimal("0.010000"),
        max_seconds=2,
        gate=lambda: "open",
        commit=lambda: None,
    )
    assert outcome == "closed"
    assert writes == 0
    outcome = await budget.renew(
        session_id="s1",
        cost=Decimal("0.010000"),
        max_seconds=2,
        gate=lambda: "expired",
        commit=lambda: None,
    )
    assert outcome == "expired"
    assert writes == 0
    outcome = await budget.renew(
        session_id="s1",
        cost=Decimal("0.010000"),
        max_seconds=2,
        gate=lambda: "open",
        commit=lambda: None,
    )
    assert outcome == "ok"
    assert writes == 1
    data = json.loads((tmp_path / "budget.json").read_text(encoding="utf-8"))
    assert data["sessions"][0]["charged_usd"] == "0.110000"
    assert data["sessions"][0]["max_seconds"] == 2


async def test_tool_results_are_bounded_without_blocking_long_sessions(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    server.config = replace(server.config, max_seconds=30)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        for index in range(64):
            estado = "off" if index % 2 == 0 else "on"
            status, _body, _headers = await request(
                server,
                "POST",
                route,
                token=token,
                json_body={
                    "call_id": f"c{index}",
                    "name": "luz",
                    "arguments": {"area": "living", "estado": estado},
                },
            )
            assert status == 200
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={
                "call_id": "c64",
                "name": "luz",
                "arguments": {"area": "living", "estado": "on"},
            },
        )
        assert status == 200
        slot = server._owned_slot(session_id, _digest(token))
        assert slot is not None
        assert len(slot.tool_results) == 64
        assert "c0" not in slot.tool_results
        assert "c64" in slot.tool_results
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_recent_luz_call_is_not_repeated_to_ha_after_many_tools(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    server.config = replace(server.config, max_seconds=30)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        for index in range(64):
            estado = "off" if index % 2 == 0 else "on"
            status, _body, _headers = await request(
                server,
                "POST",
                route,
                token=token,
                json_body={
                    "call_id": f"c{index}",
                    "name": "luz",
                    "arguments": {"area": "living", "estado": estado},
                },
            )
            assert status == 200
        posts = len([call for call in ha.calls if call[0] == "POST"])
        assert posts == 64
        status, body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={
                "call_id": "c63",
                "name": "luz",
                "arguments": {"area": "living", "estado": "on"},
            },
        )
        assert status == 200
        assert json.loads(body)["is_error"] is False
        assert len([call for call in ha.calls if call[0] == "POST"]) == posts
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_invalid_calls_do_not_evict_valid_tool_results(tmp_path: Path) -> None:
    fake = await FakeGemini().start()
    ha = await FakeHA().start()
    server, token = await _gemini_server(tmp_path, fake, ha)
    server.config = replace(server.config, max_seconds=30)
    try:
        session_id = await _open(server, token)
        route = f"/v1/live/session/{session_id}/tool"
        status, _body, _headers = await request(
            server,
            "POST",
            route,
            token=token,
            json_body={
                "call_id": "keep",
                "name": "luz",
                "arguments": {"area": "living", "estado": "off"},
            },
        )
        assert status == 200
        for index in range(64):
            status, _body, _headers = await request(
                server,
                "POST",
                route,
                token=token,
                json_body={"call_id": f"bad{index}", "name": "no", "arguments": {}},
            )
            assert status == 200
        slot = server._owned_slot(session_id, _digest(token))
        assert slot is not None
        assert "keep" in slot.tool_results
        assert "bad0" not in slot.tool_results
    finally:
        await server.stop()
        await fake.stop()
        await ha.stop()


async def test_openai_session_is_not_renewable(tmp_path: Path) -> None:
    fake = await FakeOpenAI().start()
    server, _path = await start_core(tmp_path, openai_base_url=fake.url)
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
        payload = json.loads(body)
        assert "renewable" not in payload
        status, body, _headers = await _renew(server, token, payload["session_id"])
        assert status == 404
        assert json.loads(body) == {"error": "not_found"}
    finally:
        await server.stop()
        await fake.stop()


@pytest.mark.parametrize("ruta", ["tool", "renew"])
async def test_sin_credencial_no_se_sabe_si_el_proveedor_admite_la_ruta(
    tmp_path: Path, ruta: str
) -> None:
    server, _path = await start_core(tmp_path)
    try:
        sin_admitir = replace(server.config, live_provider="openai")
        for config in (server.config, sin_admitir):
            server.config = config
            for token in (None, "token-que-no-existe"):
                status, _body, _headers = await request(
                    server, "POST", f"/v1/live/session/ajena/{ruta}", token=token, json_body={}
                )
                assert status == 401
        status, body, _headers = await request(
            server,
            "POST",
            f"/v1/live/session/ajena/{ruta}",
            token=enroll(server.config.data_dir, "tablet"),
            json_body={},
        )
        assert (status, json.loads(body)) == (404, {"error": "not_found"})
    finally:
        await server.stop()
