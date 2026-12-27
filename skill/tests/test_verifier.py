"""Unit tests for AlexaRequestVerifier and cross-check against ask-sdk-webservice-support."""

from __future__ import annotations

import asyncio
import base64
from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
import sys
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, patch

from aiohttp import web
from aiohttp.test_utils import TestClient, TestServer
from ask_sdk_webservice_support.verifier import (
    RequestVerifier as OfficialRequestVerifier,
    TimestampVerifier as OfficialTimestampVerifier,
    VerificationException as OfficialVerificationException,
)
from certvalidator import CertificateValidator, ValidationContext
from cryptography import x509
from cryptography.hazmat.primitives import serialization
from multidict import CIMultiDict
import pytest

from skill_voz.verifier import (
    CERT_CHAIN_DOMAIN,
    AlexaRequestVerifier,
    VerificationError,
    _extract_application_ids,
    _utc_now,
    default_trust_store,
    make_aiohttp_cert_fetcher,
    validate_cert_url,
)

from .conftest import (
    BASE_NOW,
    DEFAULT_CERT_URL,
    TEST_SKILL_ID,
    FakeCertFetcher,
    FakeClock,
    TestPKI,
    build_test_pki,
    make_envelope,
    sign_request,
)


def _make_verifier(
    pki: TestPKI,
    chains: dict[str, bytes] | None = None,
    clock: FakeClock | None = None,
    **kwargs: Any,
) -> tuple[AlexaRequestVerifier, FakeCertFetcher, FakeClock]:
    clk = clock or FakeClock()
    fetcher = FakeCertFetcher(chains if chains is not None else {DEFAULT_CERT_URL: pki.leaf_pem_chain})
    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=fetcher,
        trust_store=pki.trust_store,
        now_fn=clk.now,
        mono_fn=clk.monotonic,
        **kwargs,
    )
    return verifier, fetcher, clk


@pytest.mark.parametrize(
    "bad_url",
    [
        "",
        "http://s3.amazonaws.com/echo.api/echo-api-cert.pem",
        "https://evil.example.com/echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com.evil.com/echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com/echo.api/../secret.pem",
        "https://s3.amazonaws.com/echo.api/%2e%2e/secret.pem",
        "https://s3.amazonaws.com/echo.api/",
        "https://s3.amazonaws.com/echo.api",
        "https://s3.amazonaws.com//echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com:8443/echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com:80/echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com:abc/echo.api/echo-api-cert.pem",
        "https://user@s3.amazonaws.com/echo.api/echo-api-cert.pem",
        "https://s3.amazonaws.com/echo.api/cert.pem\n",
        "https://s3.amazonaws.com/echo.api/foo\\bar.pem",
        "https://s3.amazonaws.com/other/echo-api-cert.pem",
    ],
)
def test_validate_cert_url_rejects_bad_forms(bad_url: str) -> None:
    with pytest.raises(VerificationError) as exc_info:
        validate_cert_url(bad_url)
    assert exc_info.value.reason == "invalid_cert_url"


@pytest.mark.parametrize(
    ("good_url", "expected_canonical"),
    [
        (
            "https://s3.amazonaws.com/echo.api/echo-api-cert.pem",
            "https://s3.amazonaws.com/echo.api/echo-api-cert.pem",
        ),
        (
            "HTTPS://S3.AMAZONAWS.COM:443/echo.api/echo-api-cert-10.pem",
            "https://s3.amazonaws.com/echo.api/echo-api-cert-10.pem",
        ),
        (
            "https://s3.amazonaws.com/echo.api/../echo.api/echo-api-cert.pem",
            "https://s3.amazonaws.com/echo.api/echo-api-cert.pem",
        ),
    ],
)
def test_validate_cert_url_accepts_valid_forms(
    good_url: str, expected_canonical: str
) -> None:
    assert validate_cert_url(good_url) == expected_canonical


async def test_verify_happy_path_and_cert_caching(pki: TestPKI) -> None:
    verifier, fetcher, clock = _make_verifier(pki, cert_cache_ttl_seconds=60)
    raw1, headers1 = sign_request(make_envelope(request_id="req-1"), pki.leaf_key)
    env1 = await verifier.verify(headers1, raw1)
    assert env1["request"]["requestId"] == "req-1"
    assert len(fetcher.calls) == 1

    # Second request uses cached cert
    raw2, headers2 = sign_request(make_envelope(request_id="req-2"), pki.leaf_key)
    await verifier.verify(headers2, raw2)
    assert len(fetcher.calls) == 1

    # Advance past cache TTL -> refetches
    clock.advance(61)
    raw3, headers3 = sign_request(
        make_envelope(request_id="req-3", timestamp=clock.now()), pki.leaf_key
    )
    await verifier.verify(headers3, raw3)
    assert len(fetcher.calls) == 2


async def test_rejects_missing_headers_and_legacy_sha1_header(pki: TestPKI) -> None:
    verifier, _, _ = _make_verifier(pki)
    raw, headers = sign_request(make_envelope(), pki.leaf_key)

    with pytest.raises(VerificationError, match="missing_headers"):
        await verifier.verify({}, raw)

    # Legacy Signature (SHA-1) without Signature-256 must be rejected
    legacy_headers = {
        "SignatureCertChainUrl": headers["SignatureCertChainUrl"],
        "Signature": headers["Signature-256"],
    }
    with pytest.raises(VerificationError, match="missing_headers"):
        await verifier.verify(legacy_headers, raw)


async def test_rejects_expired_not_yet_valid_wrong_san_untrusted_and_ec_certs(
    pki: TestPKI,
) -> None:
    # Expired leaf
    exp_key, _, exp_chain = pki.issue_leaf(
        not_before=BASE_NOW - timedelta(days=10),
        not_after=BASE_NOW - timedelta(seconds=1),
    )
    exp_url = "https://s3.amazonaws.com/echo.api/expired.pem"
    verifier, _, _ = _make_verifier(pki, {exp_url: exp_chain})
    raw, headers = sign_request(make_envelope(), exp_key, cert_url=exp_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="cert_expired"):
        await verifier.verify(headers, raw)

    # Not yet valid leaf
    fut_key, _, fut_chain = pki.issue_leaf(
        not_before=BASE_NOW + timedelta(minutes=5),
        not_after=BASE_NOW + timedelta(days=10),
    )
    fut_url = "https://s3.amazonaws.com/echo.api/future.pem"
    verifier, _, _ = _make_verifier(pki, {fut_url: fut_chain})
    raw, headers = sign_request(make_envelope(), fut_key, cert_url=fut_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="cert_expired"):
        await verifier.verify(headers, raw)

    # Wrong SAN
    bad_san_key, _, bad_san_chain = pki.issue_leaf(san_names=["other.example.com"])
    bad_san_url = "https://s3.amazonaws.com/echo.api/badsan.pem"
    verifier, _, _ = _make_verifier(pki, {bad_san_url: bad_san_chain})
    raw, headers = sign_request(make_envelope(), bad_san_key, cert_url=bad_san_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="invalid_san"):
        await verifier.verify(headers, raw)

    # Wildcard SAN must not bypass exact echo-api.amazon.com check
    wild_key, _, wild_chain = pki.issue_leaf(san_names=["*.amazon.com"])
    wild_url = "https://s3.amazonaws.com/echo.api/wildcard.pem"
    verifier, _, _ = _make_verifier(pki, {wild_url: wild_chain})
    raw, headers = sign_request(make_envelope(), wild_key, cert_url=wild_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="invalid_san"):
        await verifier.verify(headers, raw)

    # Missing SAN extension
    nosan_key, _, nosan_chain = pki.issue_leaf(include_san=False)
    nosan_url = "https://s3.amazonaws.com/echo.api/nosan.pem"
    verifier, _, _ = _make_verifier(pki, {nosan_url: nosan_chain})
    raw, headers = sign_request(make_envelope(), nosan_key, cert_url=nosan_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="invalid_san"):
        await verifier.verify(headers, raw)

    # Untrusted root CA
    rogue_pki = build_test_pki(BASE_NOW)
    rogue_url = "https://s3.amazonaws.com/echo.api/rogue.pem"
    verifier, _, _ = _make_verifier(pki, {rogue_url: rogue_pki.leaf_pem_chain})
    raw, headers = sign_request(make_envelope(), rogue_pki.leaf_key, cert_url=rogue_url)
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        await verifier.verify(headers, raw)

    # Non-RSA leaf key (ECDSA)
    _, _, ec_chain = pki.issue_leaf(use_ec_key=True)
    ec_url = "https://s3.amazonaws.com/echo.api/ec.pem"
    verifier, _, _ = _make_verifier(pki, {ec_url: ec_chain})
    raw, headers = sign_request(make_envelope(), pki.leaf_key, cert_url=ec_url)
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        await verifier.verify(headers, raw)

    # Corrupt PEM & oversized PEM
    corrupt_url = "https://s3.amazonaws.com/echo.api/corrupt.pem"
    verifier, _, _ = _make_verifier(pki, {corrupt_url: b"not a pem"})
    raw, headers = sign_request(make_envelope(), pki.leaf_key, cert_url=corrupt_url)
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        await verifier.verify(headers, raw)

    big_url = "https://s3.amazonaws.com/echo.api/big.pem"
    verifier, _, _ = _make_verifier(pki, {big_url: b"x" * 70000}, cert_max_bytes=1024)
    raw, headers = sign_request(make_envelope(), pki.leaf_key, cert_url=big_url)
    with pytest.raises(VerificationError, match="cert_too_large"):
        await verifier.verify(headers, raw)


async def test_rejects_bad_signature_and_altered_body(pki: TestPKI) -> None:
    verifier, _, _ = _make_verifier(pki)
    raw, headers = sign_request(make_envelope(), pki.leaf_key)

    # Corrupt base64
    bad_b64 = dict(headers)
    bad_b64["Signature-256"] = "!!!not-base64!!!"
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(bad_b64, raw)

    # Wrong signature bytes
    wrong_sig = dict(headers)
    wrong_sig["Signature-256"] = base64.b64encode(b"0" * 256).decode("ascii")
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(wrong_sig, raw)

    # Body altered after signing (single trailing space)
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(headers, raw + b" ")


async def test_rejects_bad_timestamp_skill_id_duplicate_and_rate_limit(pki: TestPKI) -> None:
    verifier, _, clock = _make_verifier(
        pki,
        rate_limit_per_minute=20,
        dedup_ttl_seconds=600,
        dedup_max_entries=2,
    )

    # Old timestamp (>150s)
    raw, headers = sign_request(
        make_envelope(request_id="old", timestamp=BASE_NOW - timedelta(seconds=151)),
        pki.leaf_key,
    )
    with pytest.raises(VerificationError, match="invalid_timestamp"):
        await verifier.verify(headers, raw)

    # Future timestamp (>150s)
    raw, headers = sign_request(
        make_envelope(request_id="fut", timestamp=BASE_NOW + timedelta(seconds=151)),
        pki.leaf_key,
    )
    with pytest.raises(VerificationError, match="invalid_timestamp"):
        await verifier.verify(headers, raw)

    # Naive timestamp (no timezone)
    naive_env = make_envelope(request_id="naive")
    naive_env["request"]["timestamp"] = "2026-12-09T23:00:00"
    raw, headers = sign_request(naive_env, pki.leaf_key)
    with pytest.raises(VerificationError, match="invalid_timestamp"):
        await verifier.verify(headers, raw)

    # Wrong skill id
    raw, headers = sign_request(
        make_envelope(request_id="wrong-skill", skill_id="amzn1.ask.skill.other"),
        pki.leaf_key,
    )
    with pytest.raises(VerificationError, match="invalid_skill_id"):
        await verifier.verify(headers, raw)

    # Missing skill id
    no_skill = make_envelope(request_id="no-skill", include_session=False)
    no_skill["context"]["System"].pop("application")
    raw, headers = sign_request(no_skill, pki.leaf_key)
    with pytest.raises(VerificationError, match="invalid_skill_id"):
        await verifier.verify(headers, raw)

    # Invalid JSON signed with valid key
    raw, headers = sign_request(b"{not-valid-json", pki.leaf_key)
    with pytest.raises(VerificationError, match="invalid_json"):
        await verifier.verify(headers, raw)

    # Missing requestId
    no_req_id = make_envelope()
    no_req_id["request"].pop("requestId")
    raw, headers = sign_request(no_req_id, pki.leaf_key)
    with pytest.raises(VerificationError, match="missing_request_id"):
        await verifier.verify(headers, raw)

    # Duplicate requestId rejected within 10 minutes
    raw1, headers1 = sign_request(make_envelope(request_id="dup-1"), pki.leaf_key)
    await verifier.verify(headers1, raw1)
    with pytest.raises(VerificationError, match="duplicate_request_id"):
        await verifier.verify(headers1, raw1)

    # Bounded dedup cache evicts oldest when dedup_max_entries=2 is exceeded
    for rid in ("dup-2", "dup-3"):
        r_raw, r_hdr = sign_request(make_envelope(request_id=rid), pki.leaf_key)
        await verifier.verify(r_hdr, r_raw)
    # dup-1 was evicted by capacity, so reusing it succeeds
    await verifier.verify(headers1, raw1)

    # After 10+ minutes, same requestId is accepted again
    clock.advance(601)
    raw1_later, headers1_later = sign_request(
        make_envelope(request_id="dup-1", timestamp=clock.now()), pki.leaf_key
    )
    await verifier.verify(headers1_later, raw1_later)

    # Mismatched applicationId between session and context -> rejected
    mismatch = make_envelope(request_id="mismatch-app", timestamp=clock.now())
    mismatch["session"]["application"]["applicationId"] = "amzn1.ask.skill.other"
    raw_mm, hdr_mm = sign_request(mismatch, pki.leaf_key)
    with pytest.raises(VerificationError, match="invalid_skill_id"):
        await verifier.verify(hdr_mm, raw_mm)

    # Non-string applicationId in session -> rejected
    bad_app = make_envelope(request_id="bad-app", timestamp=clock.now())
    bad_app["session"]["application"]["applicationId"] = 123
    raw_ba, hdr_ba = sign_request(bad_app, pki.leaf_key)
    with pytest.raises(VerificationError, match="invalid_skill_id"):
        await verifier.verify(hdr_ba, raw_ba)

    # remaining_timeout <= 0 on uncached cert -> cert_fetch_failed
    raw_to, hdr_to = sign_request(
        make_envelope(request_id="cert-to", timestamp=clock.now()),
        pki.leaf_key,
        cert_url="https://s3.amazonaws.com/echo.api/uncached-timeout.pem",
    )
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await verifier.verify(hdr_to, raw_to, remaining_timeout=0.0)


async def test_verified_rate_limit_not_starved_by_junk_or_replays(pki: TestPKI) -> None:
    verifier, _, clock = _make_verifier(
        pki,
        rate_limit_per_minute=2,
    )

    # 5 junk requests (bad sig) do not consume the verified budget of 2
    valid_raw, valid_hdrs = sign_request(make_envelope(request_id="real-1"), pki.leaf_key)
    for _ in range(5):
        with pytest.raises(VerificationError, match="invalid_signature"):
            await verifier.verify(valid_hdrs, valid_raw + b" ")

    # First verified request succeeds (1/2)
    await verifier.verify(valid_hdrs, valid_raw)

    # Replaying real-1 fails duplicate_request_id without consuming verified budget
    with pytest.raises(VerificationError, match="duplicate_request_id"):
        await verifier.verify(valid_hdrs, valid_raw)

    # Second distinct verified request succeeds (2/2)
    raw2, hdrs2 = sign_request(make_envelope(request_id="real-2"), pki.leaf_key)
    await verifier.verify(hdrs2, raw2)

    # Third distinct verified request hits the verified rate limit
    raw3, hdrs3 = sign_request(make_envelope(request_id="real-3"), pki.leaf_key)
    with pytest.raises(VerificationError, match="rate_limited"):
        await verifier.verify(hdrs3, raw3)

    # After 60s window expires, real-3 (which was not recorded in dedup) succeeds
    clock.advance(61)
    raw3_later, hdrs3_later = sign_request(
        make_envelope(request_id="real-3", timestamp=clock.now()), pki.leaf_key
    )
    await verifier.verify(hdrs3_later, raw3_later)


async def test_aiohttp_cert_fetcher_size_status_and_no_redirects(pki: TestPKI) -> None:
    async def _ok(_r: web.Request) -> web.Response:
        return web.Response(body=pki.leaf_pem_chain)

    async def _big(_r: web.Request) -> web.Response:
        return web.Response(body=b"A" * 2048)

    async def _big_stream(request: web.Request) -> web.StreamResponse:
        resp = web.StreamResponse(status=200)
        await resp.prepare(request)
        await resp.write(b"A" * 400)
        await resp.write(b"B" * 400)
        await resp.write_eof()
        return resp

    async def _redir(_r: web.Request) -> web.Response:
        raise web.HTTPFound("/ok")

    async def _err(_r: web.Request) -> web.Response:
        return web.Response(status=500)

    app = web.Application()
    app.router.add_get("/ok", _ok)
    app.router.add_get("/big", _big)
    app.router.add_get("/big_stream", _big_stream)
    app.router.add_get("/redir", _redir)
    app.router.add_get("/err", _err)

    async with TestClient(TestServer(app)) as client:
        fetcher = make_aiohttp_cert_fetcher(client.session)
        base = str(client.make_url(""))
        data = await fetcher(f"{base}/ok", 2.0, 65536)
        assert data == pki.leaf_pem_chain

        with pytest.raises(VerificationError, match="cert_too_large"):
            await fetcher(f"{base}/big", 2.0, 512)

        with pytest.raises(VerificationError, match="cert_too_large"):
            await fetcher(f"{base}/big_stream", 2.0, 512)

        with pytest.raises(VerificationError, match="cert_fetch_failed"):
            await fetcher(f"{base}/redir", 2.0, 65536)

        with pytest.raises(VerificationError, match="cert_fetch_failed"):
            await fetcher(f"{base}/err", 2.0, 65536)

        with pytest.raises(VerificationError, match="cert_fetch_failed"):
            await fetcher("http://127.0.0.1:1/unreachable", 0.5, 65536)


def test_default_trust_store_loads_system_or_certifi() -> None:
    store = default_trust_store()
    assert store is not None


async def test_cross_check_against_official_ask_sdk_verifier(pki: TestPKI) -> None:
    """Cross-check skill_voz verifier against Amazon's ask-sdk-webservice-support."""
    root_der = pki.root_cert.public_bytes(serialization.Encoding.DER)

    def _offline_validate_cert_chain(
        _self: OfficialRequestVerifier, cert_chain: bytes
    ) -> None:
        from asn1crypto import pem as asn1_pem
        from certvalidator.errors import PathError, ValidationError

        end_cert = None
        intermediates = []
        for _, _, der in asn1_pem.unarmor(cert_chain, multiple=True):
            if end_cert is None:
                end_cert = der
            else:
                intermediates.append(der)
        ctx = ValidationContext(trust_roots=[root_der], moment=BASE_NOW)
        try:
            CertificateValidator(
                end_cert, intermediates, validation_context=ctx
            ).validate_usage(key_usage={"digital_signature"})
        except (PathError, ValidationError) as exc:
            raise OfficialVerificationException("Certificate chain is not valid", exc) from exc

    chains: dict[str, bytes] = {DEFAULT_CERT_URL: pki.leaf_pem_chain}
    exp_key, _, exp_chain = pki.issue_leaf(
        not_before=BASE_NOW - timedelta(days=10),
        not_after=BASE_NOW - timedelta(hours=1),
    )
    exp_url = "https://s3.amazonaws.com/echo.api/official-exp.pem"
    chains[exp_url] = exp_chain

    badsan_key, _, badsan_chain = pki.issue_leaf(san_names=["wrong.example.com"])
    badsan_url = "https://s3.amazonaws.com/echo.api/official-badsan.pem"
    chains[badsan_url] = badsan_chain

    rogue_pki = build_test_pki(BASE_NOW)
    rogue_url = "https://s3.amazonaws.com/echo.api/official-rogue.pem"
    chains[rogue_url] = rogue_pki.leaf_pem_chain

    our_verifier, _, _ = _make_verifier(pki, chains)
    official_sig = OfficialRequestVerifier()
    official_ts = OfficialTimestampVerifier()

    def _run_official(headers: dict[str, str], raw: bytes) -> bool:
        deserialized = None
        try:
            parsed = json.loads(raw.decode("utf-8"))
            req = parsed.get("request", {})
            ts = datetime.fromisoformat(req["timestamp"]) if "timestamp" in req else None
            deserialized = SimpleNamespace(
                request=SimpleNamespace(timestamp=ts, object_type=req.get("type"))
            )
        except Exception:
            pass
        with (
            patch.object(
                OfficialRequestVerifier,
                "_load_cert_chain",
                side_effect=lambda url: chains[url],
            ),
            patch.object(
                OfficialRequestVerifier,
                "_validate_cert_chain",
                _offline_validate_cert_chain,
            ),
            patch("ask_sdk_webservice_support.verifier.datetime") as dt_mock,
        ):
            dt_mock.utcnow.return_value = BASE_NOW.replace(tzinfo=None)
            dt_mock.now.return_value = BASE_NOW
            try:
                official_sig.verify(headers, raw.decode("utf-8"), deserialized)
                if deserialized is not None:
                    official_ts.verify(headers, raw.decode("utf-8"), deserialized)
                return True
            except OfficialVerificationException:
                return False

    async def _run_ours(headers: dict[str, str], raw: bytes) -> bool:
        try:
            await our_verifier.verify(headers, raw)
            return True
        except VerificationError:
            return False

    valid_raw, valid_headers = sign_request(
        make_envelope(request_id="xcheck-valid"), pki.leaf_key
    )
    exp_raw, exp_headers = sign_request(
        make_envelope(request_id="xcheck-exp"), exp_key, cert_url=exp_url  # type: ignore[arg-type]
    )
    badsan_raw, badsan_headers = sign_request(
        make_envelope(request_id="xcheck-badsan"), badsan_key, cert_url=badsan_url  # type: ignore[arg-type]
    )
    rogue_raw, rogue_headers = sign_request(
        make_envelope(request_id="xcheck-rogue"), rogue_pki.leaf_key, cert_url=rogue_url
    )
    old_raw, old_headers = sign_request(
        make_envelope(request_id="xcheck-old", timestamp=BASE_NOW - timedelta(seconds=200)),
        pki.leaf_key,
    )
    fut_raw, fut_headers = sign_request(
        make_envelope(request_id="xcheck-fut", timestamp=BASE_NOW + timedelta(seconds=200)),
        pki.leaf_key,
    )
    badurl_raw, badurl_headers = sign_request(
        make_envelope(request_id="xcheck-badurl"),
        pki.leaf_key,
        cert_url="http://s3.amazonaws.com/echo.api/echo-api-cert.pem",
    )

    cases = [
        ("valid", valid_headers, valid_raw, True),
        ("altered_body", valid_headers, valid_raw + b" ", False),
        ("expired_cert", exp_headers, exp_raw, False),
        ("wrong_san", badsan_headers, badsan_raw, False),
        ("untrusted_chain", rogue_headers, rogue_raw, False),
        ("old_timestamp", old_headers, old_raw, False),
        ("future_timestamp", fut_headers, fut_raw, False),
        ("bad_url", badurl_headers, badurl_raw, False),
    ]

    for label, hdrs, body, expected in cases:
        ours_ok = await _run_ours(hdrs, body)
        official_ok = _run_official(hdrs, body)
        assert ours_ok is expected, f"skill_voz mismatch on {label}"
        assert official_ok is expected, f"ask-sdk mismatch on {label}"
        assert ours_ok == official_ok, f"disagreement on {label}"


async def test_f1_cheap_rejects_skip_cert_fetch(pki: TestPKI) -> None:
    """F1: invalid base64, implausible RSA length, and empty body reject before cert fetch."""
    verifier, fetcher, _ = _make_verifier(pki)
    raw, headers = sign_request(make_envelope(request_id="cheap-1"), pki.leaf_key)

    # Corrupt base64 -> rejected before any cert fetch
    bad_b64 = dict(headers)
    bad_b64["Signature-256"] = "!!!not-base64!!!"
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(bad_b64, raw)
    assert fetcher.calls == []

    # Implausibly short RSA signature (16 bytes) -> rejected before any cert fetch
    short_sig = dict(headers)
    short_sig["Signature-256"] = base64.b64encode(b"x" * 16).decode("ascii")
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(short_sig, raw)
    assert fetcher.calls == []

    # Implausibly long RSA signature (2048 bytes) -> rejected before any cert fetch
    long_sig = dict(headers)
    long_sig["Signature-256"] = base64.b64encode(b"x" * 2048).decode("ascii")
    with pytest.raises(VerificationError, match="invalid_signature"):
        await verifier.verify(long_sig, raw)
    assert fetcher.calls == []

    # Empty body -> rejected before any cert fetch
    with pytest.raises(VerificationError, match="empty_body"):
        await verifier.verify(headers, b"")
    assert fetcher.calls == []


async def test_f1_uncached_cert_fetch_rate_limit_singleflight_and_negative_cache(
    pki: TestPKI,
) -> None:
    """F1: singleflight, 60s negative cache, uncached fetch limiter; cached certs unaffected."""
    clock = FakeClock()
    fetch_calls: list[str] = []
    release_fetch = asyncio.Event()
    fetch_started = asyncio.Event()

    async def _slow_fetcher(url: str, _timeout: float, _max_bytes: int) -> bytes:
        fetch_calls.append(url)
        if url == DEFAULT_CERT_URL:
            fetch_started.set()
            await release_fetch.wait()
            return pki.leaf_pem_chain
        raise VerificationError("cert_fetch_failed")

    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=_slow_fetcher,
        trust_store=pki.trust_store,
        cert_fetch_rate_limit_per_minute=2,
        cert_negative_cache_ttl_seconds=60,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    assert not hasattr(verifier, "check_pre_verify_rate_limit")

    # 1. Singleflight: 4 concurrent requests for the same uncached URL trigger 1 fetch
    reqs = [
        sign_request(make_envelope(request_id=f"sf-{i}"), pki.leaf_key)
        for i in range(4)
    ]
    tasks = [asyncio.create_task(verifier.verify(hdrs, raw)) for raw, hdrs in reqs]
    await fetch_started.wait()
    await asyncio.sleep(0.02)
    assert fetch_calls == [DEFAULT_CERT_URL]
    release_fetch.set()
    results = await asyncio.gather(*tasks)
    assert len(results) == 4
    assert fetch_calls == [DEFAULT_CERT_URL]  # 1/2 fetch tokens consumed

    # 2. Negative cache (60s): failing URL is fetched once, cached as failure for 60s
    bad_url_1 = "https://s3.amazonaws.com/echo.api/missing-1.pem"
    raw_bad1, hdrs_bad1 = sign_request(
        make_envelope(request_id="neg-1"), pki.leaf_key, cert_url=bad_url_1
    )
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await verifier.verify(hdrs_bad1, raw_bad1)
    assert len(fetch_calls) == 2  # 2/2 fetch tokens consumed

    # Repeated request within 60s hits negative cache (no extra fetch!)
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await verifier.verify(hdrs_bad1, raw_bad1)
    assert len(fetch_calls) == 2

    # 3. Uncached cert fetch limiter: 3rd distinct uncached URL is rate-limited
    bad_url_2 = "https://s3.amazonaws.com/echo.api/missing-2.pem"
    raw_bad2, hdrs_bad2 = sign_request(
        make_envelope(request_id="rl-uncached"), pki.leaf_key, cert_url=bad_url_2
    )
    with pytest.raises(VerificationError, match="cert_fetch_rate_limited"):
        await verifier.verify(hdrs_bad2, raw_bad2)
    assert len(fetch_calls) == 2

    # Legitimate request with ALREADY CACHED cert still succeeds even while fetch limiter is full!
    raw_ok, hdrs_ok = sign_request(make_envelope(request_id="cached-ok"), pki.leaf_key)
    env_ok = await verifier.verify(hdrs_ok, raw_ok)
    assert env_ok["request"]["requestId"] == "cached-ok"

    # 4. After 61s, negative cache expires and fetch limiter window resets
    clock.advance(61)
    raw_bad1_later, hdrs_bad1_later = sign_request(
        make_envelope(request_id="neg-1-retry", timestamp=clock.now()),
        pki.leaf_key,
        cert_url=bad_url_1,
    )
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await verifier.verify(hdrs_bad1_later, raw_bad1_later)
    assert len(fetch_calls) == 3

    # 5. Sole waiter timing out on a slow fetch cancels cleanly and does not poison negative cache
    slow_url = "https://s3.amazonaws.com/echo.api/slow-timeout.pem"
    slow_calls = 0

    async def _timeout_then_ok(url: str, _timeout: float, _max_bytes: int) -> bytes:
        nonlocal slow_calls
        slow_calls += 1
        if slow_calls == 1:
            await asyncio.sleep(5.0)
        return pki.leaf_pem_chain

    v_slow = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=_timeout_then_ok,
        trust_store=pki.trust_store,
        cert_fetch_timeout_seconds=0.05,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )
    raw_s1, hdrs_s1 = sign_request(
        make_envelope(request_id="slow-1", timestamp=clock.now()),
        pki.leaf_key,
        cert_url=slow_url,
    )
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await v_slow.verify(hdrs_s1, raw_s1, remaining_timeout=0.05)

    # Next request retries immediately (not negative-cached on local waiter timeout) and succeeds
    raw_s2, hdrs_s2 = sign_request(
        make_envelope(request_id="slow-2", timestamp=clock.now()),
        pki.leaf_key,
        cert_url=slow_url,
    )
    env_s2 = await v_slow.verify(hdrs_s2, raw_s2)
    assert env_s2["request"]["requestId"] == "slow-2"
    assert slow_calls == 2


@pytest.mark.parametrize(
    "bad_url",
    [
        "https://s3.amazonaws.com/echo.api/cert.pem?bust=1",
        "https://s3.amazonaws.com/echo.api/cert.pem?",
        "https://s3.amazonaws.com/echo.api/cert.pem#frag",
        "https://s3.amazonaws.com/echo.api/cert.pem#",
        "https://s3.amazonaws.com/echo.api/cert.pem;foo=1",
        "https://s3.amazonaws.com/echo.api/a;..\\..\\other",
        "https://s3.amazonaws.com:/echo.api/cert.pem",
        "https://s3.amazonaws.com///echo.api/cert.pem",
        "https://s3.amazonaws.com/echo.api/c\u00e9rt.pem",
        "https://s3.amazonaws.com/echo.api/cert.pem/",
        "https://s3.amazonaws.com/echo.api/cert%3Ffoo.pem",
        "https://s3.amazonaws.com/echo.api/cert%23foo.pem",
        "https://s3.amazonaws.com/echo.api/cert%00.pem",
        "https://s3.amazonaws.com/%2fecho.api/cert.pem",
    ],
)
def test_validate_cert_url_f3_rejects_additional_bad_forms(bad_url: str) -> None:
    """F3: reject query, fragment, params, empty port, triple slash, non-ASCII, trailing slash."""
    with pytest.raises(VerificationError) as exc_info:
        validate_cert_url(bad_url)
    assert exc_info.value.reason == "invalid_cert_url"


async def test_validate_cert_url_f3_canonicalizes_and_verify_uses_canonical(
    pki: TestPKI,
) -> None:
    """F3: validate_cert_url returns canonical URL and verify() uses it for fetch and cache."""
    assert (
        validate_cert_url("HTTPS://S3.AMAZONAWS.COM:443/echo.api/./echo-api-cert-test.pem")
        == DEFAULT_CERT_URL
    )
    assert (
        validate_cert_url(
            "https://s3.amazonaws.com/echo.api/../echo.api/echo-api-cert-test.pem"
        )
        == DEFAULT_CERT_URL
    )

    verifier, fetcher, _ = _make_verifier(pki)
    # Request 1 uses uppercase host + :443 -> fetcher receives canonical URL
    raw1, hdrs1 = sign_request(
        make_envelope(request_id="canon-1"),
        pki.leaf_key,
        cert_url="HTTPS://S3.AMAZONAWS.COM:443/echo.api/echo-api-cert-test.pem",
    )
    await verifier.verify(hdrs1, raw1)
    assert fetcher.calls == [DEFAULT_CERT_URL]

    # Request 2 uses dot-segment equivalent -> hits cache (no second fetch!)
    raw2, hdrs2 = sign_request(
        make_envelope(request_id="canon-2"),
        pki.leaf_key,
        cert_url="https://s3.amazonaws.com/echo.api/./echo-api-cert-test.pem",
    )
    await verifier.verify(hdrs2, raw2)
    assert fetcher.calls == [DEFAULT_CERT_URL]


async def test_f7_key_usage_digital_signature_and_extension_errors(pki: TestPKI) -> None:
    """F7: require KeyUsage.digital_signature when present; catch DuplicateExtension/ValueError."""
    # 1. KeyUsage with digital_signature=False, key_encipherment=True -> invalid_cert_chain
    ku_key, _, ku_chain = pki.issue_leaf(
        include_key_usage=True,
        key_usage_digital_signature=False,
        key_usage_key_encipherment=True,
    )
    ku_url = "https://s3.amazonaws.com/echo.api/no-digsig.pem"
    verifier, _, _ = _make_verifier(pki, {ku_url: ku_chain})
    raw, hdrs = sign_request(make_envelope(request_id="ku-bad"), ku_key, cert_url=ku_url)  # type: ignore[arg-type]
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        await verifier.verify(hdrs, raw)

    # 2. Leaf without KeyUsage extension -> allowed
    noku_key, _, noku_chain = pki.issue_leaf(include_key_usage=False)
    noku_url = "https://s3.amazonaws.com/echo.api/no-ku.pem"
    verifier2, _, _ = _make_verifier(pki, {noku_url: noku_chain})
    raw2, hdrs2 = sign_request(
        make_envelope(request_id="ku-absent"), noku_key, cert_url=noku_url  # type: ignore[arg-type]
    )
    env = await verifier2.verify(hdrs2, raw2)
    assert env["request"]["requestId"] == "ku-absent"

    # 3. DuplicateExtension / ValueError when reading leaf extensions -> invalid_cert_chain
    fake_leaf = MagicMock()
    fake_leaf.not_valid_before_utc = BASE_NOW - timedelta(days=1)
    fake_leaf.not_valid_after_utc = BASE_NOW + timedelta(days=1)
    fake_leaf.extensions.get_extension_for_oid.side_effect = x509.DuplicateExtension(
        "dup", x509.oid.ExtensionOID.SUBJECT_ALTERNATIVE_NAME
    )
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        verifier._validate_cert_chain([fake_leaf], BASE_NOW)

    fake_leaf.extensions.get_extension_for_oid.side_effect = ValueError("malformed ext")
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        verifier._validate_cert_chain([fake_leaf], BASE_NOW)


def test_f7_default_trust_store_per_cert_parsing(pki: TestPKI, tmp_path: Path) -> None:
    """F7: parse CA bundle per certificate, skip unparseable ones, fail if none load."""
    valid_pem = pki.root_cert.public_bytes(serialization.Encoding.PEM)
    corrupt_pem = b"-----BEGIN CERTIFICATE-----\nNOTVALIDBASE64!!!\n-----END CERTIFICATE-----\n"

    mixed_bundle = tmp_path / "mixed.pem"
    mixed_bundle.write_bytes(corrupt_pem + b"\n" + valid_pem)

    with patch("certifi.where", return_value=str(mixed_bundle)):
        store = default_trust_store()
    assert store is not None

    only_bad_bundle = tmp_path / "bad.pem"
    only_bad_bundle.write_bytes(corrupt_pem)
    with patch("certifi.where", return_value=str(only_bad_bundle)):
        with pytest.raises(RuntimeError, match="No certificates loaded"):
            default_trust_store()


async def test_f9_rejects_duplicate_signature_headers(pki: TestPKI) -> None:
    """F9: duplicate SignatureCertChainUrl or Signature-256 headers -> invalid_headers."""
    verifier, fetcher, _ = _make_verifier(pki)
    raw, headers = sign_request(make_envelope(request_id="dup-hdr"), pki.leaf_key)

    dup_url = CIMultiDict(
        [
            ("SignatureCertChainUrl", "https://evil.example.com/echo.api/x.pem"),
            ("SignatureCertChainUrl", headers["SignatureCertChainUrl"]),
            ("Signature-256", headers["Signature-256"]),
        ]
    )
    with pytest.raises(VerificationError, match="invalid_headers"):
        await verifier.verify(dup_url, raw)
    assert fetcher.calls == []

    dup_sig = CIMultiDict(
        [
            ("SignatureCertChainUrl", headers["SignatureCertChainUrl"]),
            ("Signature-256", "AAAA"),
            ("signature-256", headers["Signature-256"]),
        ]
    )
    with pytest.raises(VerificationError, match="invalid_headers"):
        await verifier.verify(dup_sig, raw)
    assert fetcher.calls == []


async def test_known_good_cert_url_bypasses_exhausted_fetch_limiter_on_refresh(
    pki: TestPKI,
) -> None:
    """Known-good cert URL still refreshes even when junk exhausted the uncached fetch limiter."""
    clock = FakeClock()
    chains = {DEFAULT_CERT_URL: pki.leaf_pem_chain}
    verifier, fetcher, _ = _make_verifier(
        pki,
        chains=chains,
        clock=clock,
        cert_cache_ttl_seconds=60,
        cert_fetch_rate_limit_per_minute=3,
    )

    # 1. Prime DEFAULT_CERT_URL as known-good
    raw1, hdrs1 = sign_request(
        make_envelope(request_id="kg-prime", timestamp=clock.now()), pki.leaf_key
    )
    await verifier.verify(hdrs1, raw1)
    assert fetcher.calls == [DEFAULT_CERT_URL]

    # 2. Advance past cert_cache_ttl_seconds so DEFAULT_CERT_URL needs a refresh
    clock.advance(61)

    # 3. Exhaust the uncached fetch limiter with 3 random junk cert URLs + 256-byte sigs
    junk_sig = base64.b64encode(b"\xab" * 256).decode("ascii")
    for idx in range(3):
        junk_hdrs = {
            "SignatureCertChainUrl": f"https://s3.amazonaws.com/echo.api/junk-{idx}.pem",
            "Signature-256": junk_sig,
        }
        with pytest.raises(VerificationError, match="cert_fetch_failed"):
            await verifier.verify(junk_hdrs, b"{}")

    # Confirm an unknown 4th URL is rate-limited
    with pytest.raises(VerificationError, match="cert_fetch_rate_limited"):
        await verifier.verify(
            {
                "SignatureCertChainUrl": "https://s3.amazonaws.com/echo.api/junk-3.pem",
                "Signature-256": junk_sig,
            },
            b"{}",
        )

    # 4. Known-good DEFAULT_CERT_URL bypasses fetch limiter, refetches, and verifies
    raw2, hdrs2 = sign_request(
        make_envelope(request_id="kg-refresh", timestamp=clock.now()), pki.leaf_key
    )
    env = await verifier.verify(hdrs2, raw2)
    assert env["request"]["requestId"] == "kg-refresh"
    assert fetcher.calls.count(DEFAULT_CERT_URL) == 2


async def test_known_good_cert_url_transient_failure_not_negatively_cached(
    pki: TestPKI,
) -> None:
    """Transient fetch error on a known-good cert URL fails that request only (no negative cache)."""
    clock = FakeClock()
    calls = 0
    fail_next = False

    async def _flaky_fetcher(url: str, _timeout: float, _max_bytes: int) -> bytes:
        nonlocal calls, fail_next
        calls += 1
        if fail_next:
            fail_next = False
            raise VerificationError("cert_fetch_failed")
        return pki.leaf_pem_chain

    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=_flaky_fetcher,
        trust_store=pki.trust_store,
        cert_cache_ttl_seconds=60,
        cert_negative_cache_ttl_seconds=60,
        now_fn=clock.now,
        mono_fn=clock.monotonic,
    )

    # 1. Prime DEFAULT_CERT_URL as known-good
    raw1, hdrs1 = sign_request(
        make_envelope(request_id="kg-flaky-1", timestamp=clock.now()), pki.leaf_key
    )
    await verifier.verify(hdrs1, raw1)
    assert calls == 1

    # 2. Expire cache and trigger a single transient S3 fetch failure
    clock.advance(61)
    fail_next = True
    raw2, hdrs2 = sign_request(
        make_envelope(request_id="kg-flaky-2", timestamp=clock.now()), pki.leaf_key
    )
    with pytest.raises(VerificationError, match="cert_fetch_failed"):
        await verifier.verify(hdrs2, raw2)
    assert calls == 2

    # 3. Immediate next request (within 60s) retries and succeeds (not negatively cached)
    clock.advance(1)
    raw3, hdrs3 = sign_request(
        make_envelope(request_id="kg-flaky-3", timestamp=clock.now()), pki.leaf_key
    )
    env = await verifier.verify(hdrs3, raw3)
    assert env["request"]["requestId"] == "kg-flaky-3"
    assert calls == 3


async def test_known_good_cert_urls_bounded_to_8(pki: TestPKI) -> None:
    """Known-good cert URL set is bounded to 8 entries (oldest evicted)."""
    clock = FakeClock()
    urls = [f"https://s3.amazonaws.com/echo.api/cert-{i}.pem" for i in range(9)]
    chains = {u: pki.leaf_pem_chain for u in urls}
    verifier, _, _ = _make_verifier(
        pki,
        chains=chains,
        clock=clock,
        cert_cache_ttl_seconds=60,
        cert_fetch_rate_limit_per_minute=10,
    )

    # Validate 9 distinct URLs -> urls[0] evicted, urls[1..8] retained
    for idx, url in enumerate(urls):
        raw, hdrs = sign_request(
            make_envelope(request_id=f"kg-cap-{idx}", timestamp=clock.now()),
            pki.leaf_key,
            cert_url=url,
        )
        await verifier.verify(hdrs, raw)

    # Expire all cached certs and reset rate limit window
    clock.advance(61)

    # Exhaust uncached fetch limiter (10/min) with bogus URLs
    junk_sig = base64.b64encode(b"\xcd" * 256).decode("ascii")
    for idx in range(10):
        with pytest.raises(VerificationError, match="cert_fetch_failed"):
            await verifier.verify(
                {
                    "SignatureCertChainUrl": f"https://s3.amazonaws.com/echo.api/cap-junk-{idx}.pem",
                    "Signature-256": junk_sig,
                },
                b"{}",
            )

    # urls[8] is still in the 8 known-good URLs -> bypasses limiter and succeeds
    raw_keep, hdrs_keep = sign_request(
        make_envelope(request_id="kg-keep", timestamp=clock.now()),
        pki.leaf_key,
        cert_url=urls[8],
    )
    await verifier.verify(hdrs_keep, raw_keep)

    # urls[0] was evicted -> subject to exhausted fetch limiter
    raw_evict, hdrs_evict = sign_request(
        make_envelope(request_id="kg-evict", timestamp=clock.now()),
        pki.leaf_key,
        cert_url=urls[0],
    )
    with pytest.raises(VerificationError, match="cert_fetch_rate_limited"):
        await verifier.verify(hdrs_evict, raw_evict)


def test_extract_application_ids_skips_malformed_sections() -> None:
    assert _extract_application_ids({}) == []
    assert _extract_application_ids({"session": {"application": {}}}) == []
    assert _extract_application_ids({"context": {}}) == []
    assert _extract_application_ids({"context": {"System": {}}}) == []
    assert _extract_application_ids(
        {
            "session": {"application": {"applicationId": "amzn1.ask.skill.a"}},
            "context": {"System": {"application": {"applicationId": "amzn1.ask.skill.b"}}},
        }
    ) == ["amzn1.ask.skill.a", "amzn1.ask.skill.b"]


def test_extract_application_ids_rejects_blank_context_id() -> None:
    with pytest.raises(VerificationError) as exc_info:
        _extract_application_ids(
            {"context": {"System": {"application": {"applicationId": ""}}}}
        )
    assert exc_info.value.reason == "invalid_skill_id"


def test_validate_cert_url_rejects_non_canonical_decoded_path() -> None:
    with pytest.raises(VerificationError) as exc_info:
        validate_cert_url("https://s3.amazonaws.com/echo.api/foo%40bar.pem")
    assert exc_info.value.reason == "invalid_cert_url"


def test_parse_envelope_rejects_non_mapping_request() -> None:
    with pytest.raises(VerificationError) as exc_info:
        AlexaRequestVerifier._parse_envelope(b"[]")
    assert exc_info.value.reason == "invalid_json"
    with pytest.raises(VerificationError) as exc_info:
        AlexaRequestVerifier._parse_envelope(b'{"request": 1}')
    assert exc_info.value.reason == "invalid_json"


def test_verify_timestamp_rejects_missing_and_malformed(pki: TestPKI) -> None:
    verifier, _, _ = _make_verifier(pki)
    for request in ({}, {"timestamp": ""}, {"timestamp": "not-a-date"}):
        with pytest.raises(VerificationError) as exc_info:
            verifier._verify_timestamp({"request": request}, BASE_NOW)
        assert exc_info.value.reason == "invalid_timestamp"


async def test_fetch_and_validate_cert_rejects_oversized_payload(pki: TestPKI) -> None:
    async def big_fetcher(url: str, timeout: float, max_bytes: int) -> bytes:
        del url, timeout
        return b"x" * (max_bytes + 1)

    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=big_fetcher,
        trust_store=pki.trust_store,
        cert_max_bytes=16,
    )
    with pytest.raises(VerificationError) as exc_info:
        await verifier._fetch_and_validate_cert(DEFAULT_CERT_URL, BASE_NOW)
    assert exc_info.value.reason == "cert_too_large"


async def test_fetch_and_validate_cert_rejects_empty_chain(pki: TestPKI) -> None:
    async def empty_fetcher(url: str, timeout: float, max_bytes: int) -> bytes:
        del url, timeout, max_bytes
        return b""

    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=empty_fetcher,
        trust_store=pki.trust_store,
    )
    with pytest.raises(VerificationError) as exc_info:
        await verifier._fetch_and_validate_cert(DEFAULT_CERT_URL, BASE_NOW)
    assert exc_info.value.reason == "invalid_cert_chain"


def test_negative_cert_cache_is_bounded(pki: TestPKI) -> None:
    verifier, _, _ = _make_verifier(pki)
    for idx in range(257):
        verifier._record_neg_cert(f"https://s3.amazonaws.com/echo.api/cert-{idx}.pem", "bad")
    assert len(verifier._cert_neg_cache) == 256


async def test_cert_cache_is_bounded(pki: TestPKI) -> None:
    verifier, _, clock = _make_verifier(pki)
    for idx in range(33):
        verifier._cert_cache[f"https://s3.amazonaws.com/echo.api/seed-{idx}.pem"] = (
            [],
            clock.monotonic() + 100,
        )
    await verifier._fetch_and_validate_cert(DEFAULT_CERT_URL, BASE_NOW)
    assert len(verifier._cert_cache) == 32


async def test_cached_cert_not_known_good_is_revalidated(pki: TestPKI) -> None:
    verifier, _, clock = _make_verifier(pki)
    certs = x509.load_pem_x509_certificates(pki.leaf_pem_chain)
    verifier._cert_cache[DEFAULT_CERT_URL] = (certs, clock.monotonic() + 100)
    key = await verifier._load_and_verify_cert(DEFAULT_CERT_URL, BASE_NOW, None)
    assert key.key_size == 2048


def test_verifier_utc_now_returns_aware_utc_timestamp() -> None:
    before = datetime.now(timezone.utc)
    now = _utc_now()
    after = datetime.now(timezone.utc)
    assert now.tzinfo is timezone.utc
    assert before <= now <= after


def test_default_trust_store_falls_back_to_ssl_when_certifi_missing(
    pki: TestPKI, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    bundle = tmp_path / "system-ca.pem"
    bundle.write_bytes(pki.root_cert.public_bytes(serialization.Encoding.PEM))
    monkeypatch.setitem(sys.modules, "certifi", None)
    monkeypatch.setattr(
        "skill_voz.verifier.ssl.get_default_verify_paths",
        lambda: SimpleNamespace(cafile=str(bundle)),
    )
    store = default_trust_store()
    assert store is not None


def test_default_trust_store_requires_a_ca_bundle(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setitem(sys.modules, "certifi", None)
    monkeypatch.setattr(
        "skill_voz.verifier.ssl.get_default_verify_paths",
        lambda: SimpleNamespace(cafile=None),
    )
    with pytest.raises(RuntimeError, match="No CA certificate bundle found"):
        default_trust_store()


async def test_fetch_and_validate_cert_rejects_empty_loaded_chain(pki: TestPKI) -> None:
    async def fetcher(url: str, timeout: float, max_bytes: int) -> bytes:
        del url, timeout, max_bytes
        return b"placeholder"

    verifier = AlexaRequestVerifier(
        skill_id=TEST_SKILL_ID,
        cert_fetcher=fetcher,
        trust_store=pki.trust_store,
    )
    with patch(
        "skill_voz.verifier.x509.load_pem_x509_certificates", return_value=[]
    ):
        with pytest.raises(VerificationError) as exc_info:
            await verifier._fetch_and_validate_cert(DEFAULT_CERT_URL, BASE_NOW)
    assert exc_info.value.reason == "invalid_cert_chain"


@pytest.mark.parametrize(
    "ku_error",
    [
        x509.DuplicateExtension("dup", x509.oid.ExtensionOID.KEY_USAGE),
        ValueError("malformed key usage"),
    ],
)
def test_validate_cert_chain_rejects_key_usage_extension_errors(
    pki: TestPKI, ku_error: Exception
) -> None:
    verifier, _, _ = _make_verifier(pki)
    fake_leaf = MagicMock()
    fake_leaf.not_valid_before_utc = BASE_NOW - timedelta(days=1)
    fake_leaf.not_valid_after_utc = BASE_NOW + timedelta(days=1)
    san_ext = MagicMock()
    san_ext.value.get_values_for_type.return_value = [CERT_CHAIN_DOMAIN]
    fake_leaf.extensions.get_extension_for_oid.side_effect = [san_ext, ku_error]
    with pytest.raises(VerificationError, match="invalid_cert_chain"):
        verifier._validate_cert_chain([fake_leaf], BASE_NOW)
