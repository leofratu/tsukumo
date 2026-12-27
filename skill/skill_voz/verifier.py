"""Alexa web-service request verification (URL, X.509 chain, Signature-256, replay, rate limit)."""

from __future__ import annotations

import asyncio
import base64
import binascii
from collections import OrderedDict, deque
from collections.abc import Awaitable, Callable, Mapping
from dataclasses import dataclass
from datetime import datetime, timezone
import hmac
import json
from pathlib import Path
import posixpath
import re
import ssl
import time
from typing import Any
from urllib.parse import unquote, urlparse

import aiohttp
from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.x509.oid import ExtensionOID
from cryptography.x509.verification import (
    PolicyBuilder,
    Store,
    VerificationError as X509VerificationError,
)

CERT_CHAIN_URL_HEADER = "signaturecertchainurl"
SIGNATURE_256_HEADER = "signature-256"
CERT_CHAIN_HOST = "s3.amazonaws.com"
CERT_CHAIN_PATH_PREFIX = "/echo.api/"
CERT_CHAIN_PORT = 443
CERT_CHAIN_DOMAIN = "echo-api.amazon.com"
_CERT_CACHE_MAX_ENTRIES = 32
_CERT_NEG_CACHE_MAX_ENTRIES = 256
_KNOWN_GOOD_CERT_URLS_MAX = 8
_RATE_WINDOW_SECONDS = 60.0
_MIN_RSA_SIGNATURE_BYTES = 256
_MAX_RSA_SIGNATURE_BYTES = 1024
_CANONICAL_CERT_PATH_RE = re.compile(r"^/echo\.api/[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*$")
_PEM_CERT_BLOCK_RE = re.compile(
    rb"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----",
    re.DOTALL,
)

CertFetcher = Callable[[str, float, int], Awaitable[bytes]]


@dataclass
class _InflightCertFetch:
    task: asyncio.Task[list[x509.Certificate]]
    waiters: int = 0


class VerificationError(Exception):
    """Raised when an Alexa request fails any verification check."""

    def __init__(self, reason: str) -> None:
        super().__init__(reason)
        self.reason = reason


def validate_cert_url(url: str) -> str:
    """Validate and canonicalize SignatureCertChainUrl per Alexa requirements."""
    if not isinstance(url, str) or not url:
        raise VerificationError("invalid_cert_url")
    if not url.isascii() or any(ord(ch) <= 32 or ord(ch) == 127 for ch in url):
        raise VerificationError("invalid_cert_url")
    if "?" in url or "#" in url or ";" in url:
        raise VerificationError("invalid_cert_url")

    try:
        parsed = urlparse(url)
    except ValueError as exc:
        raise VerificationError("invalid_cert_url") from exc
    if parsed.scheme.lower() != "https":
        raise VerificationError("invalid_cert_url")
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        raise VerificationError("invalid_cert_url")
    if parsed.params or parsed.query or parsed.fragment:
        raise VerificationError("invalid_cert_url")
    if parsed.netloc.endswith(":"):
        raise VerificationError("invalid_cert_url")
    if not parsed.hostname or parsed.hostname.lower() != CERT_CHAIN_HOST:
        raise VerificationError("invalid_cert_url")

    try:
        port = parsed.port
    except ValueError as exc:
        raise VerificationError("invalid_cert_url") from exc
    if port is not None and port != CERT_CHAIN_PORT:
        raise VerificationError("invalid_cert_url")

    raw_path = parsed.path
    if (
        not raw_path.startswith("/")
        or raw_path.startswith("//")
        or raw_path.endswith("/")
        or "\\" in raw_path
    ):
        raise VerificationError("invalid_cert_url")

    decoded_path = unquote(raw_path)
    if (
        not decoded_path.isascii()
        or any(ord(ch) <= 32 or ord(ch) == 127 for ch in decoded_path)
        or decoded_path.startswith("//")
        or decoded_path.endswith("/")
        or any(ch in decoded_path for ch in ("\\", "\x00", "?", "#", ";"))
    ):
        raise VerificationError("invalid_cert_url")

    norm_raw = posixpath.normpath(raw_path)
    norm_decoded = posixpath.normpath(decoded_path)
    if not norm_raw.startswith(CERT_CHAIN_PATH_PREFIX) or not norm_decoded.startswith(
        CERT_CHAIN_PATH_PREFIX
    ):
        raise VerificationError("invalid_cert_url")
    if not _CANONICAL_CERT_PATH_RE.fullmatch(norm_decoded):
        raise VerificationError("invalid_cert_url")

    return f"https://{CERT_CHAIN_HOST}{norm_decoded}"


def default_trust_store() -> Store:
    """Build an X.509 trust store from certifi or system CA certificates."""
    cafile: str | None = None
    try:
        import certifi  # type: ignore[import-not-found]

        cafile = certifi.where()
    except ImportError:
        cafile = ssl.get_default_verify_paths().cafile

    if not cafile:
        raise RuntimeError("No CA certificate bundle found for trust store")

    pem_data = Path(cafile).read_bytes()
    certs: list[x509.Certificate] = []
    for match in _PEM_CERT_BLOCK_RE.finditer(pem_data):
        try:
            certs.append(x509.load_pem_x509_certificate(match.group(0)))
        except ValueError:
            continue
    if not certs:
        raise RuntimeError(f"No certificates loaded from CA bundle '{cafile}'")
    return Store(certs)


def make_aiohttp_cert_fetcher(session: aiohttp.ClientSession) -> CertFetcher:
    """Create a bounded, non-redirecting PEM chain fetcher backed by aiohttp."""

    async def _fetch(url: str, timeout: float, max_bytes: int) -> bytes:
        try:
            async with session.get(
                url,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout),
            ) as resp:
                if resp.status != 200:
                    raise VerificationError("cert_fetch_failed")
                if resp.content_length is not None and resp.content_length > max_bytes:
                    raise VerificationError("cert_too_large")
                buf = bytearray()
                async for chunk in resp.content.iter_chunked(8192):
                    buf.extend(chunk)
                    if len(buf) > max_bytes:
                        raise VerificationError("cert_too_large")
                return bytes(buf)
        except VerificationError:
            raise
        except (aiohttp.ClientError, TimeoutError) as exc:
            raise VerificationError("cert_fetch_failed") from exc

    return _fetch


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _extract_application_ids(envelope: dict[str, Any]) -> list[str]:
    found: list[str] = []
    session = envelope.get("session")
    if isinstance(session, dict):
        app = session.get("application")
        if isinstance(app, dict) and "applicationId" in app:
            app_id = app.get("applicationId")
            if not isinstance(app_id, str) or not app_id:
                raise VerificationError("invalid_skill_id")
            found.append(app_id)

    context = envelope.get("context")
    if isinstance(context, dict):
        system = context.get("System")
        if isinstance(system, dict):
            app = system.get("application")
            if isinstance(app, dict) and "applicationId" in app:
                app_id = app.get("applicationId")
                if not isinstance(app_id, str) or not app_id:
                    raise VerificationError("invalid_skill_id")
                found.append(app_id)
    return found


class AlexaRequestVerifier:
    """Verifies incoming Alexa custom skill HTTP requests."""

    def __init__(
        self,
        *,
        skill_id: str,
        cert_fetcher: CertFetcher,
        trust_store: Store | None = None,
        timestamp_tolerance_seconds: int = 150,
        rate_limit_per_minute: int = 30,
        cert_fetch_rate_limit_per_minute: int = 10,
        cert_negative_cache_ttl_seconds: int = 60,
        dedup_ttl_seconds: int = 600,
        dedup_max_entries: int = 2048,
        cert_fetch_timeout_seconds: float = 3.0,
        cert_max_bytes: int = 65536,
        cert_cache_ttl_seconds: int = 3600,
        now_fn: Callable[[], datetime] = _utc_now,
        mono_fn: Callable[[], float] = time.monotonic,
    ) -> None:
        self._skill_id = skill_id
        self._cert_fetcher = cert_fetcher
        self._trust_store = trust_store if trust_store is not None else default_trust_store()
        self._timestamp_tolerance = timestamp_tolerance_seconds
        self._rate_limit = rate_limit_per_minute
        self._cert_fetch_rate_limit = cert_fetch_rate_limit_per_minute
        self._cert_neg_cache_ttl = float(cert_negative_cache_ttl_seconds)
        self._dedup_ttl = float(dedup_ttl_seconds)
        self._dedup_max = dedup_max_entries
        self._cert_fetch_timeout = cert_fetch_timeout_seconds
        self._cert_max_bytes = cert_max_bytes
        self._cert_cache_ttl = float(cert_cache_ttl_seconds)
        self._now_fn = now_fn
        self._mono_fn = mono_fn

        self._cert_cache: OrderedDict[str, tuple[list[x509.Certificate], float]] = OrderedDict()
        self._cert_neg_cache: OrderedDict[str, tuple[str, float]] = OrderedDict()
        self._known_good_cert_urls: OrderedDict[str, None] = OrderedDict()
        self._inflight_fetches: dict[str, _InflightCertFetch] = {}
        self._cert_fetch_window: deque[float] = deque()
        self._seen_requests: OrderedDict[str, float] = OrderedDict()
        self._verified_window: deque[float] = deque()

    def _check_window(self, window: deque[float], limit: int, reason: str) -> None:
        now_mono = self._mono_fn()
        cutoff = now_mono - _RATE_WINDOW_SECONDS
        while window and window[0] <= cutoff:
            window.popleft()
        if len(window) >= limit:
            raise VerificationError(reason)
        window.append(now_mono)

    def check_verified_rate_limit(self) -> None:
        """Enforce the per-minute budget counted only for verified Alexa requests."""
        self._check_window(self._verified_window, self._rate_limit, "rate_limited")

    def _record_neg_cert(self, cert_url: str, reason: str) -> None:
        now_mono = self._mono_fn()
        self._cert_neg_cache[cert_url] = (reason, now_mono + self._cert_neg_cache_ttl)
        self._cert_neg_cache.move_to_end(cert_url)
        while len(self._cert_neg_cache) > _CERT_NEG_CACHE_MAX_ENTRIES:
            self._cert_neg_cache.popitem(last=False)

    def _record_known_good_cert(self, cert_url: str) -> None:
        self._known_good_cert_urls[cert_url] = None
        self._known_good_cert_urls.move_to_end(cert_url)
        while len(self._known_good_cert_urls) > _KNOWN_GOOD_CERT_URLS_MAX:
            self._known_good_cert_urls.popitem(last=False)
        self._cert_neg_cache.pop(cert_url, None)

    @staticmethod
    def _decode_signature(signature_b64: str) -> bytes:
        try:
            signature_bytes = base64.b64decode(signature_b64.strip(), validate=True)
        except (binascii.Error, ValueError) as exc:
            raise VerificationError("invalid_signature") from exc
        if not (_MIN_RSA_SIGNATURE_BYTES <= len(signature_bytes) <= _MAX_RSA_SIGNATURE_BYTES):
            raise VerificationError("invalid_signature")
        return signature_bytes

    async def verify(
        self,
        headers: Mapping[str, str],
        raw_body: bytes,
        *,
        remaining_timeout: float | None = None,
    ) -> dict[str, Any]:
        """Verify signature, certificate chain, timestamp, skill id, and replay."""
        cert_urls: list[str] = []
        signatures: list[str] = []
        for key, value in headers.items():
            lowered = key.lower()
            if lowered == CERT_CHAIN_URL_HEADER:
                cert_urls.append(value)
            elif lowered == SIGNATURE_256_HEADER:
                signatures.append(value)

        if len(cert_urls) > 1 or len(signatures) > 1:
            raise VerificationError("invalid_headers")
        if not cert_urls or not signatures or not cert_urls[0] or not signatures[0]:
            raise VerificationError("missing_headers")

        cert_url = validate_cert_url(cert_urls[0])
        signature_bytes = self._decode_signature(signatures[0])
        if not raw_body:
            raise VerificationError("empty_body")

        now = self._now_fn()
        public_key = await self._load_and_verify_cert(cert_url, now, remaining_timeout)
        self._verify_signature(public_key, signature_bytes, raw_body)

        envelope = self._parse_envelope(raw_body)
        self._verify_timestamp(envelope, now)
        self._verify_application_id(envelope)
        req_id, now_mono = self._check_request_id(envelope)
        self.check_verified_rate_limit()
        self._record_request_id(req_id, now_mono)
        return envelope

    async def _fetch_and_validate_cert(
        self, cert_url: str, now: datetime
    ) -> list[x509.Certificate]:
        try:
            pem_bytes = await self._cert_fetcher(
                cert_url, self._cert_fetch_timeout, self._cert_max_bytes
            )
            if len(pem_bytes) > self._cert_max_bytes:
                raise VerificationError("cert_too_large")
            try:
                certs = x509.load_pem_x509_certificates(pem_bytes)
            except ValueError as exc:
                raise VerificationError("invalid_cert_chain") from exc
            if not certs:
                raise VerificationError("invalid_cert_chain")

            self._validate_cert_chain(certs, now)
        except VerificationError as exc:
            if cert_url not in self._known_good_cert_urls:
                self._record_neg_cert(cert_url, exc.reason)
            raise
        finally:
            current = self._inflight_fetches.get(cert_url)
            if current is not None and current.task is asyncio.current_task():
                del self._inflight_fetches[cert_url]

        self._record_known_good_cert(cert_url)
        now_mono = self._mono_fn()
        self._cert_cache[cert_url] = (certs, now_mono + self._cert_cache_ttl)
        self._cert_cache.move_to_end(cert_url)
        while len(self._cert_cache) > _CERT_CACHE_MAX_ENTRIES:
            self._cert_cache.popitem(last=False)
        return certs

    async def _load_and_verify_cert(
        self, cert_url: str, now: datetime, remaining_timeout: float | None
    ) -> rsa.RSAPublicKey:
        now_mono = self._mono_fn()
        cached = self._cert_cache.get(cert_url)
        if cached is not None:
            certs, expires_mono = cached
            if now_mono < expires_mono:
                self._cert_cache.move_to_end(cert_url)
                if cert_url in self._known_good_cert_urls:
                    self._known_good_cert_urls.move_to_end(cert_url)
                return self._validate_cert_chain(certs, now)
            del self._cert_cache[cert_url]

        is_known_good = cert_url in self._known_good_cert_urls
        if not is_known_good:
            neg_cached = self._cert_neg_cache.get(cert_url)
            if neg_cached is not None:
                reason, neg_expires_mono = neg_cached
                if now_mono < neg_expires_mono:
                    self._cert_neg_cache.move_to_end(cert_url)
                    raise VerificationError(reason)
                del self._cert_neg_cache[cert_url]

        wait_timeout = self._cert_fetch_timeout
        if remaining_timeout is not None:
            wait_timeout = min(wait_timeout, remaining_timeout)
        if wait_timeout <= 0:
            raise VerificationError("cert_fetch_failed")

        entry = self._inflight_fetches.get(cert_url)
        if entry is None:
            if not is_known_good:
                self._check_window(
                    self._cert_fetch_window,
                    self._cert_fetch_rate_limit,
                    "cert_fetch_rate_limited",
                )
            entry = _InflightCertFetch(
                task=asyncio.create_task(self._fetch_and_validate_cert(cert_url, now))
            )
            self._inflight_fetches[cert_url] = entry

        entry.waiters += 1
        try:
            certs = await asyncio.wait_for(asyncio.shield(entry.task), timeout=wait_timeout)
        except TimeoutError as exc:
            raise VerificationError("cert_fetch_failed") from exc
        finally:
            entry.waiters -= 1
            if entry.waiters == 0 and not entry.task.done():
                entry.task.cancel()
                try:
                    await entry.task
                except (asyncio.CancelledError, VerificationError):
                    pass

        return self._validate_cert_chain(certs, now)

    def _validate_cert_chain(
        self, certs: list[x509.Certificate], now: datetime
    ) -> rsa.RSAPublicKey:
        leaf = certs[0]
        intermediates = certs[1:]

        if not (leaf.not_valid_before_utc <= now <= leaf.not_valid_after_utc):
            raise VerificationError("cert_expired")

        try:
            san_ext = leaf.extensions.get_extension_for_oid(
                ExtensionOID.SUBJECT_ALTERNATIVE_NAME
            )
            dns_names = san_ext.value.get_values_for_type(x509.DNSName)
        except x509.ExtensionNotFound as exc:
            raise VerificationError("invalid_san") from exc
        except (x509.DuplicateExtension, ValueError) as exc:
            raise VerificationError("invalid_cert_chain") from exc

        if CERT_CHAIN_DOMAIN not in dns_names:
            raise VerificationError("invalid_san")

        try:
            ku_ext = leaf.extensions.get_extension_for_oid(ExtensionOID.KEY_USAGE)
        except x509.ExtensionNotFound:
            ku_ext = None
        except (x509.DuplicateExtension, ValueError) as exc:
            raise VerificationError("invalid_cert_chain") from exc
        if ku_ext is not None and not ku_ext.value.digital_signature:
            raise VerificationError("invalid_cert_chain")

        try:
            verifier = (
                PolicyBuilder()
                .store(self._trust_store)
                .time(now)
                .build_server_verifier(x509.DNSName(CERT_CHAIN_DOMAIN))
            )
            verifier.verify(leaf, intermediates)
        except (X509VerificationError, ValueError) as exc:
            raise VerificationError("invalid_cert_chain") from exc

        public_key = leaf.public_key()
        if not isinstance(public_key, rsa.RSAPublicKey):
            raise VerificationError("invalid_cert_chain")
        return public_key

    @staticmethod
    def _verify_signature(
        public_key: rsa.RSAPublicKey, signature_bytes: bytes, raw_body: bytes
    ) -> None:
        try:
            public_key.verify(
                signature_bytes,
                raw_body,
                padding.PKCS1v15(),
                hashes.SHA256(),
            )
        except InvalidSignature as exc:
            raise VerificationError("invalid_signature") from exc

    @staticmethod
    def _parse_envelope(raw_body: bytes) -> dict[str, Any]:
        try:
            parsed = json.loads(raw_body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise VerificationError("invalid_json") from exc
        if not isinstance(parsed, dict) or not isinstance(parsed.get("request"), dict):
            raise VerificationError("invalid_json")
        return parsed

    def _verify_timestamp(self, envelope: dict[str, Any], now: datetime) -> None:
        ts_raw = envelope["request"].get("timestamp")
        if not isinstance(ts_raw, str) or not ts_raw:
            raise VerificationError("invalid_timestamp")
        try:
            ts = datetime.fromisoformat(ts_raw)
        except ValueError as exc:
            raise VerificationError("invalid_timestamp") from exc
        if ts.tzinfo is None:
            raise VerificationError("invalid_timestamp")
        delta = abs((now - ts.astimezone(timezone.utc)).total_seconds())
        if delta > self._timestamp_tolerance:
            raise VerificationError("invalid_timestamp")

    def _verify_application_id(self, envelope: dict[str, Any]) -> None:
        app_ids = _extract_application_ids(envelope)
        if not app_ids:
            raise VerificationError("invalid_skill_id")
        for app_id in app_ids:
            if not hmac.compare_digest(app_id, self._skill_id):
                raise VerificationError("invalid_skill_id")

    def _check_request_id(self, envelope: dict[str, Any]) -> tuple[str, float]:
        req_id = envelope["request"].get("requestId")
        if not isinstance(req_id, str) or not req_id.strip():
            raise VerificationError("missing_request_id")

        now_mono = self._mono_fn()
        cutoff = now_mono - self._dedup_ttl
        while self._seen_requests:
            oldest_key, oldest_ts = next(iter(self._seen_requests.items()))
            if oldest_ts <= cutoff:
                self._seen_requests.popitem(last=False)
            else:
                break

        if req_id in self._seen_requests:
            raise VerificationError("duplicate_request_id")
        return req_id, now_mono

    def _record_request_id(self, req_id: str, now_mono: float) -> None:
        self._seen_requests[req_id] = now_mono
        while len(self._seen_requests) > self._dedup_max:
            self._seen_requests.popitem(last=False)
