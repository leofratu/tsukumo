"""Core falso local para probar `prueba_callar.py` sin Google ni la casa.

Habla el mismo contrato HTTP que Core (`POST /v1/live/session`, `/close`) y
responde el SDP con un peer aiortc real en loopback. Los eventos que manda
dependen del modo pedido:

- `directed`: `output.audio.start` y un transcript de usuario.
- `function`: una `function_call` de `luz`.
- `listening`: solo el transcript de usuario, sin respuesta.
- `silent`: nada después de `interaction.connected`.
- `close_early`: transcript y cierra el peer antes de terminar la cola.

También lleva la cuenta de las rutas recibidas: el test comprueba que el banco
nunca llama a `/tool`. Solo escucha en 127.0.0.1 y usa un certificado
autofirmado temporal cuyo pin SPKI se entrega al test.
"""

from __future__ import annotations

import asyncio
import base64
import datetime as dt
import hashlib
import json
import ssl
import tempfile
from pathlib import Path

from aiohttp import web

SESSION_ID = "live_fake_1"


def make_certificate(directory: Path) -> tuple[Path, Path, str]:
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "127.0.0.1")])
    now = dt.datetime.now(dt.timezone.utc)
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - dt.timedelta(minutes=5))
        .not_valid_after(now + dt.timedelta(days=1))
        .sign(key, hashes.SHA256())
    )
    cert_path = directory / "cert.pem"
    key_path = directory / "key.pem"
    cert_path.write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
    key_path.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    spki = key.public_key().public_bytes(
        serialization.Encoding.DER,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )
    pin = "sha256/" + base64.b64encode(hashlib.sha256(spki).digest()).decode("ascii")
    return cert_path, key_path, pin


class FakeCore:
    def __init__(
        self,
        mode: str,
        token: str = "a" * 64,
        busy_first: bool = False,
        fail_first: bool = False,
        quota: bool = False,
        quota_status: int = 429,
        close_status: int = 202,
        strip_foundation: bool = False,
        command_delay_s: float = 0.0,
        call_name: str = "luz",
        call_arguments: dict | None = None,
    ) -> None:
        self.mode = mode
        self.token = token
        self.busy_first = busy_first
        self.fail_first = fail_first
        self.quota = quota
        self.quota_status = quota_status
        self.close_status = close_status
        self.strip_foundation = strip_foundation
        self.command_delay_s = command_delay_s
        self.call_name = call_name
        self.call_arguments = call_arguments if call_arguments is not None else {"area": "cocina", "estado": "on"}
        self.requests: list[str] = []
        self.tool_hits = 0
        self.client_messages: list[str] = []
        self.cert_dir = tempfile.TemporaryDirectory()
        self._cert, self._key, self.pin = make_certificate(Path(self.cert_dir.name))
        self._runner: web.AppRunner | None = None
        self.port = 0
        self._peers: list[object] = []

    async def start(self) -> None:
        app = web.Application()
        app.router.add_post("/v1/live/session", self._session)
        app.router.add_post("/v1/live/session/{session_id}/close", self._close)
        app.router.add_post("/v1/live/session/{session_id}/renew", self._renew)
        app.router.add_post("/v1/live/session/{session_id}/tool", self._tool)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(str(self._cert), str(self._key))
        self._runner = web.AppRunner(app, access_log=None)
        await self._runner.setup()
        site = web.TCPSite(self._runner, "127.0.0.1", 0, ssl_context=context)
        await site.start()
        self.port = self._runner.addresses[0][1]

    async def stop(self) -> None:
        for peer in self._peers:
            try:
                await peer.close()
            except Exception:
                pass
        if self._runner is not None:
            await self._runner.cleanup()
        self.cert_dir.cleanup()

    def base_url(self) -> str:
        return f"https://127.0.0.1:{self.port}"

    def _authorized(self, request: web.Request) -> bool:
        return request.headers.get("Authorization") == f"Bearer {self.token}"

    async def _tool(self, request: web.Request) -> web.Response:
        self.tool_hits += 1
        return web.json_response({"is_error": True, "result": "no"}, status=400)

    async def _renew(self, request: web.Request) -> web.Response:
        self.requests.append("renew")
        return web.json_response({"max_seconds": 60})

    async def _close(self, request: web.Request) -> web.Response:
        self.requests.append("close")
        for peer in self._peers:
            try:
                await peer.close()
            except Exception:
                pass
        self._peers.clear()
        if self.close_status != 202:
            return web.json_response({"error": "close_failed"}, status=self.close_status)
        return web.json_response({"ok": True}, status=202)

    async def _session(self, request: web.Request) -> web.Response:
        from aiortc import RTCPeerConnection, RTCSessionDescription

        self.requests.append("session")
        if not self._authorized(request):
            return web.json_response({"error": "unauthorized"}, status=401)
        if self.quota:
            error = "budget" if self.quota_status == 402 else "provider_quota"
            return web.json_response({"error": error}, status=self.quota_status)
        if self.busy_first:
            self.busy_first = False
            return web.json_response({"error": "busy"}, status=409)
        if self.fail_first:
            self.fail_first = False
            return web.json_response({"error": "upstream"}, status=503)
        try:
            body = await request.json()
        except (json.JSONDecodeError, ValueError):
            return web.json_response({"error": "bad_request"}, status=400)
        if not isinstance(body, dict) or body.get("mode") != "station":
            return web.json_response({"error": "bad_request"}, status=400)
        if body.get("provider") != "gemini":
            return web.json_response({"error": "provider_mismatch"}, status=409)
        offer = body.get("offer_sdp")
        if not isinstance(offer, str) or not offer.startswith("v=0"):
            return web.json_response({"error": "bad_request"}, status=400)

        peer = RTCPeerConnection()
        self._peers.append(peer)
        events = peer.createDataChannel("events")
        events.on("message")(lambda message: self.client_messages.append(message))
        opened = asyncio.Event()

        @peer.on("datachannel")
        def _incoming(channel) -> None:
            channel.on("message")(lambda message: self.client_messages.append(message))

        @peer.on("track")
        def _track(remote):
            async def drain() -> None:
                try:
                    while True:
                        await remote.recv()
                except Exception:
                    return

            asyncio.ensure_future(drain())

        await peer.setRemoteDescription(RTCSessionDescription(sdp=offer, type="offer"))
        answer = await peer.createAnswer()
        await peer.setLocalDescription(answer)
        await self._wait_gathered(peer)

        @events.on("open")
        def _open() -> None:
            opened.set()
            asyncio.ensure_future(self._schedule_events(events, opened, peer))

        answer_sdp = peer.localDescription.sdp
        if self.strip_foundation:
            answer_sdp = _without_foundation(answer_sdp)
        return web.json_response(
            {
                "session_id": SESSION_ID,
                "answer_sdp": answer_sdp,
                "max_seconds": 60,
                "provider": "gemini",
                "renewable": True,
            },
            status=201,
        )

    @staticmethod
    def _transcript(channel, transcript_id: str, source: str, text: str) -> None:
        channel.send(
            json.dumps(
                {
                    "event_type": "output.transcript.start",
                    "transcript_id": transcript_id,
                    "source": source,
                }
            )
        )
        channel.send(
            json.dumps(
                {
                    "event_type": "output.transcript.delta",
                    "transcript_id": transcript_id,
                    "text": text,
                    "transcription_type": "final",
                }
            )
        )
        channel.send(json.dumps({"event_type": "output.transcript.stop", "transcript_id": transcript_id}))

    async def _schedule_events(self, channel, opened: asyncio.Event, peer) -> None:
        try:
            await asyncio.wait_for(opened.wait(), timeout=5)
            # Un instante después de abrir: el cliente tiene que registrar su
            # manejador antes de que llegue el primer evento.
            await asyncio.sleep(0.5)
            channel.send(json.dumps({"event_type": "interaction.connected"}))
            if self.mode == "close_early":
                await asyncio.sleep(0.4)
                channel.send(
                    json.dumps(
                        {
                            "event_type": "output.transcript.text",
                            "source": "user",
                            "text": "una frase que sí se oyó",
                        }
                    )
                )
                await asyncio.sleep(0.2)
                await peer.close()
                return
            if self.mode == "silent":
                return
            await asyncio.sleep(1.2)
            if self.mode == "listening":
                self._transcript(channel, "tr_l", "user", "dos personas hablando de la entrega")
            elif self.mode == "directed":
                self._transcript(channel, "tr_d", "user", "Oye Jarvis, prende la luz")
                channel.send(json.dumps({"event_type": "output.audio.start", "stream_id": "s1"}))
                await asyncio.sleep(0.4)
                self._transcript(channel, "tr_a", "assistant", "Listo.")
            elif self.mode in ("function", "not_addressed", "mixta"):
                if self.mode in ("not_addressed", "mixta"):
                    self._transcript(channel, "tr_user", "user", "otra persona hablando")
                    channel.send(
                        json.dumps(
                            {
                                "event_type": "function_call",
                                "call_id": "ajeno1",
                                "name": "no_es_para_mi",
                                "arguments": {},
                            }
                        )
                    )
                if self.mode != "not_addressed":
                    if self.mode == "mixta" and self.command_delay_s > 0:
                        await asyncio.sleep(self.command_delay_s)
                    self._transcript(channel, "tr_cmd", "user", "Oye Jarvis, prende la luz de la cocina")
                    channel.send(
                        json.dumps(
                            {
                                "event_type": "function_call",
                                "call_id": "call_1",
                                "name": self.call_name,
                                "arguments": self.call_arguments,
                            }
                        )
                    )
        except Exception:
            return

    async def _wait_gathered(self, peer) -> None:
        deadline = asyncio.get_running_loop().time() + 5
        while peer.iceGatheringState != "complete":
            if asyncio.get_running_loop().time() > deadline:
                return
            await asyncio.sleep(0.02)


def _without_foundation(sdp: str) -> str:
    """Quita la foundation de cada candidato para imitar a Google."""
    lines = []
    for line in sdp.split("\n"):
        prefix = ""
        body = line
        if body.startswith("a=candidate:"):
            prefix, body = "a=candidate:", body[len("a=candidate:"):]
        elif body.startswith("candidate:"):
            prefix, body = "candidate:", body[len("candidate:"):]
        else:
            lines.append(line)
            continue
        fields = body.split(" ")
        if len(fields) >= 3 and fields[0].isdigit() and fields[1].isdigit():
            lines.append(prefix + " ".join(fields[1:]))
        else:
            lines.append(line)
    return "\n".join(lines)
