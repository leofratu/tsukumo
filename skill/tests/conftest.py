"""Shared offline PKI, signed Alexa envelope, and fake HA server fixtures."""

from __future__ import annotations

import asyncio
import base64
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
from typing import Any

from aiohttp import web
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, padding, rsa
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from cryptography.x509.verification import Store
import pytest

from skill_voz.config import (
    AlexaConfig,
    Config,
    HomeAssistantConfig,
    LimitsConfig,
    ServerConfig,
)
from skill_voz.youtube import YouTubeTvConfig

BASE_NOW = datetime(2026, 12, 9, 23, 0, 0, tzinfo=timezone.utc)
DEFAULT_CERT_URL = "https://s3.amazonaws.com/echo.api/echo-api-cert-test.pem"
TEST_SKILL_ID = "amzn1.ask.skill.00000000-0000-0000-0000-000000000001"
KNOWN_DEVICE_ID = "amzn1.ask.device.00000000000000000000000000000001"
KNOWN_DEVICE_2_ID = "amzn1.ask.device.00000000000000000000000000000002"
KNOWN_DEVICE_3_ID = "amzn1.ask.device.00000000000000000000000000000003"
UNKNOWN_DEVICE_ID = "amzn1.ask.device.99999999999999999999999999999999"
TEST_HA_TOKEN = "TEST_ONLY_NON_SECRET_TOKEN_ABC123"
TEST_ENDPOINT_PATH = "/alexa/test_endpoint_secret_path_01"


def _gen_rsa_key() -> rsa.RSAPrivateKey:
    return rsa.generate_private_key(public_exponent=65537, key_size=2048)


def _name(cn: str) -> x509.Name:
    return x509.Name(
        [
            x509.NameAttribute(NameOID.COUNTRY_NAME, "US"),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Skill Test PKI"),
            x509.NameAttribute(NameOID.COMMON_NAME, cn),
        ]
    )


@dataclass
class TestPKI:
    __test__ = False
    root_key: rsa.RSAPrivateKey
    root_cert: x509.Certificate
    inter_key: rsa.RSAPrivateKey
    inter_cert: x509.Certificate
    leaf_key: rsa.RSAPrivateKey
    leaf_cert: x509.Certificate
    leaf_pem_chain: bytes
    trust_store: Store

    def issue_leaf(
        self,
        *,
        san_names: list[str] | None = None,
        not_before: datetime | None = None,
        not_after: datetime | None = None,
        signer_key: rsa.RSAPrivateKey | None = None,
        signer_cert: x509.Certificate | None = None,
        include_san: bool = True,
        use_ec_key: bool = False,
        include_key_usage: bool = True,
        key_usage_digital_signature: bool = True,
        key_usage_key_encipherment: bool = False,
    ) -> tuple[rsa.RSAPrivateKey | ec.EllipticCurvePrivateKey, x509.Certificate, bytes]:
        key: rsa.RSAPrivateKey | ec.EllipticCurvePrivateKey = (
            ec.generate_private_key(ec.SECP256R1()) if use_ec_key else _gen_rsa_key()
        )
        issuer_key = signer_key or self.inter_key
        issuer_cert = signer_cert or self.inter_cert
        nb = not_before or (BASE_NOW - timedelta(days=1))
        na = not_after or (BASE_NOW + timedelta(days=30))
        names = ["echo-api.amazon.com"] if san_names is None else san_names

        builder = (
            x509.CertificateBuilder()
            .subject_name(_name(names[0] if names else "no-san.example.com"))
            .issuer_name(issuer_cert.subject)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(nb)
            .not_valid_after(na)
            .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
            .add_extension(
                x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]),
                critical=False,
            )
            .add_extension(
                x509.SubjectKeyIdentifier.from_public_key(key.public_key()),
                critical=False,
            )
            .add_extension(
                x509.AuthorityKeyIdentifier.from_issuer_public_key(issuer_key.public_key()),
                critical=False,
            )
        )
        if include_key_usage:
            builder = builder.add_extension(
                x509.KeyUsage(
                    digital_signature=key_usage_digital_signature,
                    content_commitment=False,
                    key_encipherment=key_usage_key_encipherment,
                    data_encipherment=False,
                    key_agreement=False,
                    key_cert_sign=False,
                    crl_sign=False,
                    encipher_only=False,
                    decipher_only=False,
                ),
                critical=True,
            )
        if include_san:
            builder = builder.add_extension(
                x509.SubjectAlternativeName([x509.DNSName(n) for n in names]),
                critical=False,
            )

        cert = builder.sign(issuer_key, hashes.SHA256())
        chain = cert.public_bytes(serialization.Encoding.PEM) + issuer_cert.public_bytes(
            serialization.Encoding.PEM
        )
        return key, cert, chain


def build_test_pki(now: datetime = BASE_NOW) -> TestPKI:
    root_key = _gen_rsa_key()
    root_name = _name("Skill Test Root CA")
    root_cert = (
        x509.CertificateBuilder()
        .subject_name(root_name)
        .issuer_name(root_name)
        .public_key(root_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=30))
        .not_valid_after(now + timedelta(days=365))
        .add_extension(x509.BasicConstraints(ca=True, path_length=1), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=False,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(
            x509.SubjectKeyIdentifier.from_public_key(root_key.public_key()),
            critical=False,
        )
        .sign(root_key, hashes.SHA256())
    )

    inter_key = _gen_rsa_key()
    inter_cert = (
        x509.CertificateBuilder()
        .subject_name(_name("Skill Test Intermediate CA"))
        .issuer_name(root_cert.subject)
        .public_key(inter_key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(days=15))
        .not_valid_after(now + timedelta(days=180))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=False,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(
            x509.SubjectKeyIdentifier.from_public_key(inter_key.public_key()),
            critical=False,
        )
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(root_key.public_key()),
            critical=False,
        )
        .sign(root_key, hashes.SHA256())
    )

    pki = TestPKI(
        root_key=root_key,
        root_cert=root_cert,
        inter_key=inter_key,
        inter_cert=inter_cert,
        leaf_key=root_key,  # replaced immediately below
        leaf_cert=root_cert,
        leaf_pem_chain=b"",
        trust_store=Store([root_cert]),
    )
    leaf_key, leaf_cert, leaf_chain = pki.issue_leaf()
    assert isinstance(leaf_key, rsa.RSAPrivateKey)
    pki.leaf_key = leaf_key
    pki.leaf_cert = leaf_cert
    pki.leaf_pem_chain = leaf_chain
    return pki


@pytest.fixture(scope="session")
def pki() -> TestPKI:
    return build_test_pki(BASE_NOW)


class FakeCertFetcher:
    def __init__(self, chains: dict[str, bytes]) -> None:
        self.chains = dict(chains)
        self.calls: list[str] = []

    async def __call__(self, url: str, timeout: float, max_bytes: int) -> bytes:
        self.calls.append(url)
        if url not in self.chains:
            from skill_voz.verifier import VerificationError

            raise VerificationError("cert_fetch_failed")
        data = self.chains[url]
        if len(data) > max_bytes:
            from skill_voz.verifier import VerificationError

            raise VerificationError("cert_too_large")
        return data


@dataclass
class FakeClock:
    utc: datetime = BASE_NOW
    mono: float = 1000.0

    def now(self) -> datetime:
        return self.utc

    def monotonic(self) -> float:
        return self.mono

    def advance(self, seconds: float) -> None:
        self.mono += seconds
        self.utc = self.utc + timedelta(seconds=seconds)


def make_envelope(
    *,
    request_type: str = "IntentRequest",
    request_id: str = "amzn1.echo-api.request.req-1",
    timestamp: datetime = BASE_NOW,
    skill_id: str = TEST_SKILL_ID,
    session_id: str = "amzn1.echo-api.session.sess-1",
    device_id: str | None = KNOWN_DEVICE_ID,
    intent_name: str = "AskIntent",
    query: str | None = "hola jarvis",
    include_session: bool = True,
    api_endpoint: str | None = None,
    api_access_token: str | None = None,
) -> dict[str, Any]:
    req: dict[str, Any] = {
        "type": request_type,
        "requestId": request_id,
        "timestamp": timestamp.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "locale": "es-US",
    }
    if request_type == "IntentRequest":
        slots: dict[str, Any] = {}
        if query is not None:
            slots["query"] = {"name": "query", "value": query}
        req["intent"] = {"name": intent_name, "slots": slots}

    system: dict[str, Any] = {"application": {"applicationId": skill_id}}
    if device_id is not None:
        system["device"] = {"deviceId": device_id}
    if api_endpoint is not None:
        system["apiEndpoint"] = api_endpoint
    if api_access_token is not None:
        system["apiAccessToken"] = api_access_token

    env: dict[str, Any] = {
        "version": "1.0",
        "context": {"System": system},
        "request": req,
    }
    if include_session:
        env["session"] = {
            "new": True,
            "sessionId": session_id,
            "application": {"applicationId": skill_id},
        }
    return env


def sign_request(
    envelope: dict[str, Any] | bytes,
    signing_key: rsa.RSAPrivateKey,
    *,
    cert_url: str = DEFAULT_CERT_URL,
) -> tuple[bytes, dict[str, str]]:
    raw = (
        envelope
        if isinstance(envelope, bytes)
        else json.dumps(envelope, ensure_ascii=False).encode("utf-8")
    )
    sig = signing_key.sign(raw, padding.PKCS1v15(), hashes.SHA256())
    headers = {
        "Content-Type": "application/json",
        "SignatureCertChainUrl": cert_url,
        "Signature-256": base64.b64encode(sig).decode("ascii"),
    }
    return raw, headers


@dataclass
class FakeHAState:
    control_state: str = "off"
    control_status: int = 200
    control_delay: float = 0.0
    process_status: int = 200
    process_delay: float = 0.0
    process_gate: asyncio.Event | None = None
    process_reply: Any = "Listo desde Home Assistant."
    process_response_type: str = "action_done"
    process_data: dict[str, Any] | None = None
    process_handler: Any = None
    process_invalid_body: bool = False
    aviso_status: int = 200
    aviso_delay: float = 0.0
    aviso_event: asyncio.Event = field(default_factory=asyncio.Event)
    state_requests: list[dict[str, Any]] = field(default_factory=list)
    process_requests: list[dict[str, Any]] = field(default_factory=list)
    aviso_requests: list[dict[str, Any]] = field(default_factory=list)
    _conv_counter: int = 0

    def next_conv_id(self) -> str:
        self._conv_counter += 1
        return f"ha-conv-{self._conv_counter}"


def create_fake_ha_app(state: FakeHAState) -> web.Application:
    app = web.Application()

    async def get_state(request: web.Request) -> web.Response:
        state.state_requests.append(
            {
                "entity_id": request.match_info["entity_id"],
                "auth": request.headers.get("Authorization"),
            }
        )
        if state.control_delay > 0:
            await asyncio.sleep(state.control_delay)
        if state.control_status != 200:
            return web.Response(status=state.control_status)
        return web.json_response(
            {
                "entity_id": request.match_info["entity_id"],
                "state": state.control_state,
            }
        )

    async def process_conv(request: web.Request) -> web.Response:
        body = await request.json()
        state.process_requests.append(
            {
                "auth": request.headers.get("Authorization"),
                "body": body,
            }
        )
        if state.process_handler is not None:
            return await state.process_handler(request, body)
        if state.process_gate is not None:
            await state.process_gate.wait()
        if state.process_delay > 0:
            await asyncio.sleep(state.process_delay)
        if state.process_status != 200:
            return web.Response(status=state.process_status)
        if state.process_invalid_body:
            return web.Response(text="not-json", content_type="text/plain")
        conv_id = body.get("conversation_id") or state.next_conv_id()
        reply = state.process_reply
        if callable(reply):  # pragma: no cover
            reply = reply(body)
        resp_block: dict[str, Any] = {
            "speech": {"plain": {"speech": reply, "extra_data": None}},
            "response_type": state.process_response_type,
        }
        if state.process_data is not None:
            resp_block["data"] = state.process_data
        return web.json_response(
            {
                "response": resp_block,
                "conversation_id": conv_id,
            }
        )

    async def script_turn_on(request: web.Request) -> web.Response:
        body = await request.json()
        state.aviso_requests.append(
            {
                "auth": request.headers.get("Authorization"),
                "body": body,
            }
        )
        if state.aviso_delay > 0:
            await asyncio.sleep(state.aviso_delay)
        state.aviso_event.set()
        if state.aviso_status != 200:
            return web.Response(status=state.aviso_status)
        return web.json_response([])

    app.router.add_get("/api/states/{entity_id}", get_state)
    app.router.add_post("/api/conversation/process", process_conv)
    app.router.add_post("/api/services/script/turn_on", script_turn_on)
    return app


def make_test_config(
    *,
    ha_url: str = "http://127.0.0.1:8123",
    deadline_seconds: float = 6.5,
    min_ha_timeout_seconds: float = 1.0,
    max_concurrent_requests: int = 16,
    rate_limit_per_minute: int = 30,
    cert_fetch_rate_limit_per_minute: int = 10,
    max_body_bytes: int = 65536,
    session_ttl_seconds: int = 600,
    youtube_tv: YouTubeTvConfig | None = None,
    alexa: AlexaConfig | None = None,
    **extra_limits: Any,
) -> Config:
    return Config(
        server=ServerConfig(
            port=8765,
            path=TEST_ENDPOINT_PATH,
            max_body_bytes=max_body_bytes,
        ),
        alexa=alexa or AlexaConfig(skill_id=TEST_SKILL_ID),
        home_assistant=HomeAssistantConfig(
            url=ha_url,
            token=TEST_HA_TOKEN,
            chat_agent_id="conversation.jarvis_chat",
            control_agent_id="conversation.jarvis_control",
        ),
        limits=LimitsConfig(
            deadline_seconds=deadline_seconds,
            min_ha_timeout_seconds=min_ha_timeout_seconds,
            max_concurrent_requests=max_concurrent_requests,
            rate_limit_per_minute=rate_limit_per_minute,
            cert_fetch_rate_limit_per_minute=cert_fetch_rate_limit_per_minute,
            session_ttl_seconds=session_ttl_seconds,
            **extra_limits,
        ),
        devices={
            KNOWN_DEVICE_ID: "living",
            KNOWN_DEVICE_2_ID: "dormitorio",
            KNOWN_DEVICE_3_ID: "cocina",
        },
        youtube_tv=youtube_tv or YouTubeTvConfig(),
    )


def write_token_file(tmp_path: Path, content: str = TEST_HA_TOKEN, mode: int = 0o600) -> Path:
    token_file = tmp_path / "ha_token"
    token_file.write_text(content, encoding="utf-8")
    token_file.chmod(mode)
    return token_file
