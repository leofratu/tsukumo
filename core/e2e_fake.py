"""Falsos locales para la prueba. Escuchan solo en 127.0.0.1 y no salen a la red.

Sin argumentos imita el Live de OpenAI. Con el argumento `gemini` imita la
creación de una interacción, el cambio de SDP y el Home Assistant de la luz.
"""

from __future__ import annotations

import asyncio
import json
import signal
import sys

from aiohttp import web

ANSWER = "v=0\r\ns=answer\r\n"
GEMINI_ANSWER = "v=0\r\ns=gemini-answer\r\n"
HA_TOKEN = "ha-e2e-jarvis-core-DO-NOT-LEAK-77ab"
GEMINI_CREATE_ID = "v1_" + ("Ab12" * 18) + "xyz"
_STATES = {
    "switch.ejemplo_living": "on",
    "switch.ejemplo_cocina": "off",
    "switch.ejemplo_dormitorio": "off",
    "input_boolean.asistente_control": "on",
}


def gemini_created_body() -> dict:
    return {
        "id": GEMINI_CREATE_ID,
        "status": "idle",
        "object": "interaction",
        "model": "gemini-live-1",
    }


def validate_create(body: object, authorization: str) -> str | None:
    if not isinstance(body, dict) or not body:
        return "falta el cuerpo"
    if not isinstance(authorization, str) or not authorization.startswith("Bearer "):
        return "falta la autorización"
    token = authorization.removeprefix("Bearer ").strip()
    if len(token) < 8:
        return "falta la autorización"
    session = body.get("session")
    if not isinstance(session, dict):
        return "falta session"
    if session.get("model") != "gpt-live-1.2":
        return "modelo inesperado"
    if session.get("store") is not False:
        return "store tiene que ser false"
    if session.get("delegation") != {"type": "client"}:
        return "delegation tiene que ser client"
    audio = session.get("audio")
    voice = audio.get("output", {}).get("voice") if isinstance(audio, dict) else None
    if voice not in ("luciernaga", "destello"):
        return "falta la voz"
    client = session.get("client")
    channel = client.get("data_channel") if isinstance(client, dict) else None
    if not isinstance(channel, dict):
        return "falta el canal"
    if channel.get("allowed_client_events") != []:
        return "el canal no está cerrado"
    events = channel.get("allowed_server_events")
    if not isinstance(events, list) or not events:
        return "faltan los eventos del canal"
    if not all(isinstance(item, dict) and isinstance(item.get("type"), str) for item in events):
        return "faltan los eventos del canal"
    for banned in ("max_seconds", "max_duration_s", "expires_at"):
        if banned in session:
            return "la creación no acepta un tope de duración"
    transport = body.get("transport")
    if not isinstance(transport, dict) or transport.get("type") != "webrtc":
        return "el transporte tiene que ser webrtc"
    sdp = transport.get("sdp")
    if not isinstance(sdp, str) or not sdp.startswith("v=0"):
        return "falta la oferta"
    return None


async def _create(request: web.Request) -> web.Response:
    raw = await request.read()
    try:
        body = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        body = {}
    problem = validate_create(body, request.headers.get("Authorization", ""))
    if problem is not None:
        return web.json_response({"error": problem}, status=400)
    return web.json_response(
        {
            "session": {"id": "live_e2e_1"},
            "transport": {"type": "webrtc", "sdp": ANSWER},
        },
        status=201,
    )


async def _attach(request: web.Request) -> web.StreamResponse:
    ws = web.WebSocketResponse()
    await ws.prepare(request)
    async for msg in ws:
        if msg.type == web.WSMsgType.TEXT:
            try:
                event = json.loads(msg.data)
            except json.JSONDecodeError:
                continue
            if isinstance(event, dict) and event.get("type") == "session.close":
                await ws.send_json({"type": "session.closed", "reason": "close_requested"})
            continue
        if msg.type in (
            web.WSMsgType.CLOSE,
            web.WSMsgType.CLOSING,
            web.WSMsgType.CLOSED,
            web.WSMsgType.ERROR,
        ):
            break
    return ws


def _gemini_problem(body: object, api_key: str) -> str | None:
    if not isinstance(api_key, str) or len(api_key.strip()) < 8:
        return "falta la clave"
    if not isinstance(body, dict):
        return "falta el cuerpo"
    if body.get("model") != "gemini-live-1":
        return "modelo inesperado"
    if body.get("store") is not False:
        return "store tiene que ser false"
    tools = body.get("tools")
    if not isinstance(tools, list) or not tools:
        return "falta la herramienta"
    config = body.get("generation_config")
    speech = config.get("speech_config") if isinstance(config, dict) else None
    if not isinstance(speech, list) or not speech:
        return "falta la voz"
    for banned in ("max_seconds", "max_duration_s", "expires_at"):
        if banned in body:
            return "la creación no acepta un tope de duración"
    return None


async def _gemini_create(request: web.Request) -> web.Response:
    raw = await request.read()
    try:
        body = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        body = {}
    problem = _gemini_problem(body, request.headers.get("x-goog-api-key", ""))
    if problem is not None:
        return web.json_response({"error": problem}, status=400)
    return web.json_response(gemini_created_body())


async def _gemini_webrtc(request: web.Request) -> web.Response:
    raw = await request.read()
    try:
        body = json.loads(raw) if raw else {}
    except json.JSONDecodeError:
        body = {}
    offer = body.get("offer_sdp") if isinstance(body, dict) else None
    if not isinstance(offer, str) or not offer.startswith("v=0"):
        return web.json_response({"error": "falta la oferta"}, status=400)
    if request.headers.get("x-goog-api-key", "").strip() == "":
        return web.json_response({"error": "falta la clave"}, status=400)
    return web.json_response({"answer_sdp": GEMINI_ANSWER})


def _ha_authorized(request: web.Request) -> bool:
    return request.headers.get("Authorization") == f"Bearer {HA_TOKEN}"


async def _ha_state(request: web.Request) -> web.Response:
    if not _ha_authorized(request):
        return web.Response(status=401, text="unauthorized")
    entity = request.match_info["entity_id"]
    state = _STATES.get(entity, "unavailable")
    return web.json_response({"entity_id": entity, "state": state})


async def _ha_service(request: web.Request) -> web.Response:
    if not _ha_authorized(request):
        return web.Response(status=401, text="unauthorized")
    service = request.match_info["service"]
    try:
        body = await request.json()
    except json.JSONDecodeError:
        body = {}
    domain = request.match_info["domain"]
    entity = body.get("entity_id") if isinstance(body, dict) else None
    if (
        domain in ("light", "switch")
        and service in ("turn_on", "turn_off")
        and isinstance(entity, str)
        and entity in _STATES
    ):
        _STATES[entity] = "on" if service == "turn_on" else "off"
    return web.json_response([])


async def _main() -> None:
    mode = sys.argv[1] if len(sys.argv) > 1 else "openai"
    app = web.Application()
    if mode == "openai":
        app.router.add_post("/v1/live/sessions", _create)
        app.router.add_get("/v1/live/sessions/{session_id}/attach", _attach)
    elif mode == "gemini":
        app.router.add_post("/v1beta/interactions", _gemini_create)
        app.router.add_post("/v1beta/interactions/{interaction_id}:webrtc", _gemini_webrtc)
        app.router.add_get("/api/states/{entity_id}", _ha_state)
        app.router.add_post("/api/services/{domain}/{service}", _ha_service)
    else:
        raise SystemExit(f"modo desconocido: {mode}")
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = runner.addresses[0][1]
    sys.stdout.write(f"url=http://127.0.0.1:{port}\nlistening=1\n")
    sys.stdout.flush()
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for caught in (signal.SIGINT, signal.SIGTERM):
        loop.add_signal_handler(caught, stop.set)
    try:
        await stop.wait()
    finally:
        await runner.cleanup()


if __name__ == "__main__":
    asyncio.run(_main())
