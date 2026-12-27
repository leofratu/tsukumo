"""Offline demo of the real skill_voz request path.

Signs Alexa requests with a local test certificate (the same helpers as
skill/tests). A deterministic scripted conversation agent stands in for the
model and applies a fixed device action for each utterance. Nothing here
disables signature verification.
"""

from __future__ import annotations

import asyncio
from datetime import datetime, timedelta, timezone
import json
import sys
from pathlib import Path
from typing import Any

import aiohttp
from aiohttp import web

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "skill"))

from skill_voz.server import create_app  # noqa: E402
from tests.conftest import (  # noqa: E402
    DEFAULT_CERT_URL,
    KNOWN_DEVICE_ID,
    TEST_ENDPOINT_PATH,
    UNKNOWN_DEVICE_ID,
    FakeCertFetcher,
    build_test_pki,
    make_envelope,
    make_test_config,
    sign_request,
)

CHAT = "conversation.jarvis_chat"
CONTROL = "conversation.jarvis_control"
LIGHT = "input_boolean.demo_luz_sala"
KITCHEN = "input_boolean.demo_luz_cocina"
TV = "media_player.stub_tv"


class Devices:
    """Stub booleans plus a television stub. The scripted agent mutates them."""

    def __init__(self) -> None:
        self.control = "off"
        self.lights = {LIGHT: "off", KITCHEN: "off"}
        self.tv_state = "off"
        self.volume = 20
        self.source = "HDMI 1"
        self.last_agent = ""
        self.last_actions: list[str] = []

    def snapshot(self) -> str:
        return (
            f"{LIGHT}={self.lights[LIGHT]} {KITCHEN}={self.lights[KITCHEN]} "
            f"tv={self.tv_state} volume={self.volume} source={self.source}"
        )


DEVICES = Devices()

# Utterance -> (reply in Spanish, reply in English, actions). The reply is
# spoken by the stub; actions are applied by the stub, not by the skill.
SCRIPT: dict[str, tuple[str, str, list[tuple[str, ...]]]] = {
    "hola": (
        "Hola. Puedo conversar. El control de dispositivos está apagado.",
        "Hi. I can chat. Device control is off.",
        [],
    ),
    "enciende la luz de la sala": (
        "Listo, encendí la luz de la sala.",
        "Done, I turned on the living-room light.",
        [("turn_on", LIGHT)],
    ),
    "sube el volumen del televisor a 30": (
        "Listo, volumen 30.",
        "Done, volume 30.",
        [("turn_on", TV), ("volume_set", TV, "30")],
    ),
    "abre youtube en el televisor": (
        "Listo, YouTube.",
        "Done, YouTube.",
        [("select_source", TV, "YouTube")],
    ),
    "cómo estás": (
        "Bien. El control está apagado, así que no toco dispositivos.",
        "Fine. Control is off, so I don't touch devices.",
        [],
    ),
}

STEPS: list[dict[str, str]] = [
    {
        "utterance": "hola",
        "translation": "Hi",
        "device": UNKNOWN_DEVICE_ID,
        "control": "off",
        "agent": "Chat",
    },
    {
        "utterance": "enciende la luz de la sala",
        "translation": "Turn on the living-room light",
        "device": KNOWN_DEVICE_ID,
        "control": "on",
        "agent": "Control",
    },
    {
        "utterance": "sube el volumen del televisor a 30",
        "translation": "Set the TV volume to 30",
        "device": KNOWN_DEVICE_ID,
        "control": "on",
        "agent": "Control",
    },
    {
        "utterance": "abre youtube en el televisor",
        "translation": "Open YouTube on the TV",
        "device": KNOWN_DEVICE_ID,
        "control": "on",
        "agent": "Control",
    },
    {
        "utterance": "cómo estás",
        "translation": "How are you?",
        "device": KNOWN_DEVICE_ID,
        "control": "off",
        "agent": "Chat",
    },
]


def _apply(action: tuple[str, ...]) -> str:
    kind = action[0]
    target = action[1]
    if kind == "turn_on" and target in DEVICES.lights:
        DEVICES.lights[target] = "on"
        return f"input_boolean.turn_on {target}"
    if kind == "turn_on" and target == TV:
        DEVICES.tv_state = "on"
        return f"media_player.turn_on {TV}"
    if kind == "volume_set" and target == TV:
        DEVICES.volume = int(action[2])
        DEVICES.tv_state = "on"
        return f"media_player.volume_set {TV} {action[2]}"
    if kind == "select_source" and target == TV:
        DEVICES.source = action[2]
        DEVICES.tv_state = "on"
        return f"media_player.select_source {TV} {action[2]}"
    raise RuntimeError(f"unknown demo action {action!r}")


def _stub_app() -> web.Application:
    app = web.Application()

    async def get_state(request: web.Request) -> web.Response:
        entity_id = request.match_info["entity_id"]
        if entity_id == "input_boolean.asistente_control":
            return web.json_response({"entity_id": entity_id, "state": DEVICES.control})
        if entity_id == CHAT:
            return web.json_response(
                {
                    "entity_id": entity_id,
                    "state": "2026-12-18T12:00:00+00:00",
                    "attributes": {"supported_features": 0},
                }
            )
        return web.json_response({"entity_id": entity_id, "state": "unknown"})

    async def process(request: web.Request) -> web.Response:
        body = await request.json()
        text = str(body.get("text", ""))
        agent_id = str(body.get("agent_id", ""))
        DEVICES.last_agent = "Control" if agent_id == CONTROL else "Chat"
        reply, _reply_en, actions = SCRIPT[text]
        DEVICES.last_actions = [_apply(action) for action in actions]
        return web.json_response(
            {
                "response": {
                    "speech": {"plain": {"speech": reply}},
                    "response_type": "action_done",
                },
                "conversation_id": "demo-conv-1",
            }
        )

    app.router.add_get("/api/states/{entity_id}", get_state)
    app.router.add_post("/api/conversation/process", process)
    return app


def _issue_leaf_for_now(pki: Any, now: datetime) -> None:
    leaf_key, _leaf_cert, leaf_chain = pki.issue_leaf(
        not_before=now - timedelta(days=1),
        not_after=now + timedelta(days=2),
    )
    pki.leaf_key = leaf_key
    pki.leaf_pem_chain = leaf_chain


async def _serve(app: web.Application) -> tuple[web.AppRunner, str]:
    runner = web.AppRunner(app)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    sockets = site._server.sockets  # type: ignore[attr-defined]
    port = sockets[0].getsockname()[1]
    return runner, f"http://127.0.0.1:{port}"


async def main() -> int:
    now = datetime.now(timezone.utc)
    pki = build_test_pki(now)
    _issue_leaf_for_now(pki, now)

    stub_runner, stub_url = await _serve(_stub_app())
    cfg = make_test_config(ha_url=stub_url)
    skill = create_app(
        cfg,
        trust_store=pki.trust_store,
        cert_fetcher=FakeCertFetcher({DEFAULT_CERT_URL: pki.leaf_pem_chain}),
    )
    skill_runner, skill_url = await _serve(skill)

    print("Tsukumo demo")
    print("scripted conversation agent (replaces the model); signature verification on")
    print("devices: two stub booleans and a television stub")
    print()

    failed = False
    try:
        async with aiohttp.ClientSession() as session:
            for index, step in enumerate(STEPS, start=1):
                DEVICES.control = step["control"]
                DEVICES.last_actions = []
                DEVICES.last_agent = ""
                envelope = make_envelope(
                    request_id=f"demo-req-{index}",
                    session_id=f"demo-session-{index}",
                    device_id=step["device"],
                    query=step["utterance"],
                    timestamp=now,
                )
                raw, headers = sign_request(envelope, pki.leaf_key)
                async with session.post(
                    skill_url + TEST_ENDPOINT_PATH,
                    data=raw,
                    headers=headers,
                ) as resp:
                    body = await resp.read()
                    status = resp.status
                speech = ""
                if status == 200 and body:
                    payload = json.loads(body)
                    speech = (
                        payload.get("response", {})
                        .get("outputSpeech", {})
                        .get("text", "")
                    )
                action = "; ".join(DEVICES.last_actions) if DEVICES.last_actions else "(none)"
                agent = DEVICES.last_agent or "(none)"
                reply_en = SCRIPT[step["utterance"]][1]
                echo = "unknown" if step["device"] == UNKNOWN_DEVICE_ID else "listed"
                print(f"utterance: “{step['utterance']}” — \"{step['translation']}\"")
                print(f"context: echo={echo} control_switch={step['control']}")
                print(f"agent: {agent}")
                print(f"action: {action}")
                print(f"reply: “{speech}” — \"{reply_en}\"")
                print(f"state: {DEVICES.snapshot()}")
                print()
                if status != 200 or agent != step["agent"] or not speech:
                    failed = True
    finally:
        await skill_runner.cleanup()
        await stub_runner.cleanup()

    if failed:
        print("demo failed: signature, agent selection or reply did not match")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
