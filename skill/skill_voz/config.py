"""Configuration loading and validation for skill_voz."""

from __future__ import annotations

from dataclasses import dataclass, field
import ipaddress
import math
import os
from pathlib import Path
import re
import stat
import tomllib
from typing import Any
from urllib.parse import urlparse

from .idiomas import textos, textos_youtube
from .youtube import YouTubeTvConfig, load_youtube_config

CONFIG_ENV_VAR = "SKILL_CONFIG"
LEGACY_CONFIG_ENV_VAR = "JARVIS_SKILL_CONFIG"
_MAX_TIMESTAMP_TOLERANCE_SECONDS = 150
_ENTITY_ID_RE = re.compile(r"[a-z0-9_]+\.[a-z0-9_]+")
_SERVER_PATH_LAST_SEGMENT_RE = re.compile(r"[A-Za-z0-9_-]{22,}")


class ConfigError(ValueError):
    """Raised when configuration or secret files are invalid or insecure."""


@dataclass(frozen=True)
class ServerConfig:
    port: int
    path: str
    max_body_bytes: int = 65536


@dataclass(frozen=True)
class AlexaConfig:
    skill_id: str
    intent_name: str = "AskIntent"
    slot_name: str = "query"
    timestamp_tolerance_seconds: int = 150


@dataclass(frozen=True)
class HomeAssistantConfig:
    url: str
    token: str = field(repr=False)
    chat_agent_id: str
    control_agent_id: str
    control_flag_entity: str = "input_boolean.asistente_control"
    language: str = "es"


@dataclass(frozen=True)
class LimitsConfig:
    deadline_seconds: float = 6.5
    min_ha_timeout_seconds: float = 1.0
    max_concurrent_requests: int = 16
    rate_limit_per_minute: int = 30
    cert_fetch_rate_limit_per_minute: int = 10
    cert_negative_cache_ttl_seconds: int = 60
    dedup_ttl_seconds: int = 600
    dedup_max_entries: int = 2048
    session_ttl_seconds: int = 600
    session_max_entries: int = 256
    context_ttl_seconds: int = 300
    cert_fetch_timeout_seconds: float = 3.0
    cert_max_bytes: int = 65536
    cert_cache_ttl_seconds: int = 3600
    background_timeout_seconds: float = 25.0
    max_background_control_tasks: int = 4
    background_drain_seconds: float = 8.0
    aviso_timeout_seconds: float = 5.0
    local_precheck: bool = False
    local_precheck_timeout_seconds: float = 1.0
    progressive_response: bool = False
    progressive_after_seconds: float = 3.0


@dataclass(frozen=True)
class Config:
    server: ServerConfig
    alexa: AlexaConfig
    home_assistant: HomeAssistantConfig
    limits: LimitsConfig = field(default_factory=LimitsConfig)
    devices: dict[str, str] = field(default_factory=dict)
    youtube_tv: YouTubeTvConfig = field(default_factory=YouTubeTvConfig)


def _require_str(mapping: dict[str, Any], key: str, section: str) -> str:
    value = mapping.get(key)
    if not isinstance(value, str) or not value.strip():
        raise ConfigError(f"{section}.{key} must be a non-empty string")
    return value.strip()


def _optional_str(mapping: dict[str, Any], key: str, default: str, section: str) -> str:
    if key not in mapping:
        return default
    return _require_str(mapping, key, section)


def _positive_int(mapping: dict[str, Any], key: str, default: int | None, section: str) -> int:
    if key not in mapping:
        if default is None:
            raise ConfigError(f"{section}.{key} is required")
        return default
    value = mapping[key]
    if isinstance(value, bool) or not isinstance(value, int) or value <= 0:
        raise ConfigError(f"{section}.{key} must be a positive integer")
    return value


def _positive_float(
    mapping: dict[str, Any], key: str, default: float, section: str
) -> float:
    if key not in mapping:
        return default
    value = mapping[key]
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
        or value <= 0
    ):
        raise ConfigError(f"{section}.{key} must be a finite positive number")
    return float(value)


def _non_negative_float(
    mapping: dict[str, Any], key: str, default: float, section: str
) -> float:
    if key not in mapping:
        return default
    value = mapping[key]
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
        or value < 0
    ):
        raise ConfigError(f"{section}.{key} must be a finite non-negative number")
    return float(value)


def _optional_bool(
    mapping: dict[str, Any], key: str, default: bool, section: str
) -> bool:
    if key not in mapping:
        return default
    value = mapping[key]
    if not isinstance(value, bool):
        raise ConfigError(f"{section}.{key} must be a boolean")
    return value


def _is_loopback_host(host: str) -> bool:
    lowered = host.lower()
    if lowered == "localhost":
        return True
    try:
        return ipaddress.ip_address(lowered).is_loopback
    except ValueError:
        return False


def _validate_server_path(route_path: str) -> str:
    if (
        not route_path.startswith("/")
        or not route_path.isascii()
        or any(ord(c) <= 32 or ord(c) == 127 for c in route_path)
        or "?" in route_path
        or "#" in route_path
        or "//" in route_path
    ):
        raise ConfigError(
            "server.path must be an absolute path with no spaces, query, or fragment"
        )
    segments = route_path.split("/")[1:]
    if any(seg in ("", ".", "..") for seg in segments):
        raise ConfigError("server.path must not contain empty or dot segments")
    if not _SERVER_PATH_LAST_SEGMENT_RE.fullmatch(segments[-1]):
        raise ConfigError(
            "server.path last segment must be at least 22 characters of [A-Za-z0-9_-]"
        )
    return route_path


def _validate_ha_url(raw_url: str) -> str:
    if not raw_url.isascii() or any(ord(c) <= 32 or ord(c) == 127 for c in raw_url):
        raise ConfigError("home_assistant.url contains invalid characters")
    if "?" in raw_url or "#" in raw_url or ";" in raw_url:
        raise ConfigError("home_assistant.url must not contain query, fragment, or params")

    parsed = urlparse(raw_url)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ConfigError("home_assistant.url must be a valid http(s) URL")
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        raise ConfigError("home_assistant.url must not contain userinfo")
    if parsed.params or parsed.query or parsed.fragment:
        raise ConfigError("home_assistant.url must not contain query, fragment, or params")
    if parsed.netloc.endswith(":"):
        raise ConfigError("home_assistant.url must not contain an empty port")
    try:
        _ = parsed.port
    except ValueError as exc:
        raise ConfigError("home_assistant.url has an invalid port") from exc

    if not parsed.hostname or not _is_loopback_host(parsed.hostname):
        raise ConfigError("home_assistant.url must target a loopback address")
    return raw_url.rstrip("/")


def _require_section(data: dict[str, Any], name: str) -> dict[str, Any]:
    section = data.get(name)
    if not isinstance(section, dict):
        raise ConfigError(f"Missing [{name}] section")
    return section


def load_token(token_path: Path) -> str:
    """Read the HA bearer token from a file, refusing group/world-accessible files."""
    flags = os.O_RDONLY
    if hasattr(os, "O_CLOEXEC"):
        flags |= os.O_CLOEXEC
    if hasattr(os, "O_NONBLOCK"):
        flags |= os.O_NONBLOCK

    try:
        fd = os.open(token_path, flags)
    except OSError as exc:
        raise ConfigError(f"Cannot access token file '{token_path}': {exc}") from exc

    try:
        try:
            st = os.fstat(fd)
        except OSError as exc:
            raise ConfigError(f"Cannot access token file '{token_path}': {exc}") from exc

        if not stat.S_ISREG(st.st_mode):
            raise ConfigError(f"Token path '{token_path}' must be a regular file")

        if (st.st_mode & 0o077) != 0:
            raise ConfigError(
                f"Token file '{token_path}' is group/world accessible "
                f"(mode {stat.S_IMODE(st.st_mode):04o}); restrict to 0600 or 0400"
            )

        try:
            with os.fdopen(fd, "rb") as fh:
                fd = -1
                raw = fh.read()
        except OSError as exc:
            raise ConfigError(f"Cannot read token file '{token_path}': {exc}") from exc
    finally:
        if fd >= 0:
            os.close(fd)

    try:
        token = raw.decode("utf-8").strip()
    except UnicodeDecodeError as exc:
        raise ConfigError(f"Token file '{token_path}' is not valid UTF-8") from exc

    if not token:
        raise ConfigError(f"Token file '{token_path}' is empty")
    if any(ord(ch) <= 32 or ord(ch) == 127 or ch.isspace() for ch in token):
        raise ConfigError(
            f"Token file '{token_path}' contains invalid whitespace or control characters"
        )
    return token


def _env_config_path() -> str | None:
    current = os.environ.get(CONFIG_ENV_VAR)
    legacy = os.environ.get(LEGACY_CONFIG_ENV_VAR)
    if current and legacy and current != legacy:
        raise ConfigError(
            f"{CONFIG_ENV_VAR} and {LEGACY_CONFIG_ENV_VAR} are both set with different values; "
            f"remove {LEGACY_CONFIG_ENV_VAR}"
        )
    return current or legacy


def load_config(path: str | Path | None = None) -> Config:
    """Load and validate TOML config from path or SKILL_CONFIG (legacy JARVIS_SKILL_CONFIG)."""
    raw_path = str(path) if path is not None else _env_config_path()
    if not raw_path:
        raise ConfigError(
            f"Configuration path not provided and {CONFIG_ENV_VAR} is unset"
        )

    config_path = Path(raw_path).expanduser()
    try:
        raw_bytes = config_path.read_bytes()
    except OSError as exc:
        raise ConfigError(f"Cannot read config file '{config_path}': {exc}") from exc

    try:
        data = tomllib.loads(raw_bytes.decode("utf-8"))
    except (UnicodeDecodeError, tomllib.TOMLDecodeError) as exc:
        raise ConfigError(f"Invalid TOML in '{config_path}': {exc}") from exc

    srv = _require_section(data, "server")
    port = _positive_int(srv, "port", None, "server")
    if port > 65535:
        raise ConfigError("server.port must be between 1 and 65535")
    route_path = _validate_server_path(_require_str(srv, "path", "server"))
    server_cfg = ServerConfig(
        port=port,
        path=route_path,
        max_body_bytes=_positive_int(srv, "max_body_bytes", 65536, "server"),
    )

    alx = _require_section(data, "alexa")
    timestamp_tolerance = _positive_int(alx, "timestamp_tolerance_seconds", 150, "alexa")
    if timestamp_tolerance > _MAX_TIMESTAMP_TOLERANCE_SECONDS:
        raise ConfigError(
            f"alexa.timestamp_tolerance_seconds must be <= {_MAX_TIMESTAMP_TOLERANCE_SECONDS}"
        )
    alexa_cfg = AlexaConfig(
        skill_id=_require_str(alx, "skill_id", "alexa"),
        intent_name=_optional_str(alx, "intent_name", "AskIntent", "alexa"),
        slot_name=_optional_str(alx, "slot_name", "query", "alexa"),
        timestamp_tolerance_seconds=timestamp_tolerance,
    )

    ha = _require_section(data, "home_assistant")
    ha_url = _validate_ha_url(_require_str(ha, "url", "home_assistant"))
    token_file_str = _require_str(ha, "token_file", "home_assistant")
    token_path = Path(token_file_str).expanduser()
    if not token_path.is_absolute():
        token_path = (config_path.parent / token_path).resolve()
    token = load_token(token_path)

    chat_agent_id = _require_str(ha, "chat_agent_id", "home_assistant")
    control_agent_id = _require_str(ha, "control_agent_id", "home_assistant")
    if chat_agent_id == control_agent_id:
        raise ConfigError("home_assistant.chat_agent_id and control_agent_id must differ")

    control_flag_entity = _optional_str(
        ha, "control_flag_entity", "input_boolean.asistente_control", "home_assistant"
    )
    if not _ENTITY_ID_RE.fullmatch(control_flag_entity):
        raise ConfigError(
            "home_assistant.control_flag_entity must match 'domain.object_id'"
        )

    language = _optional_str(ha, "language", "es", "home_assistant")
    try:
        textos(language)
        textos_youtube(language)
    except ValueError as exc:
        raise ConfigError(f"home_assistant.language: {exc}") from exc

    ha_cfg = HomeAssistantConfig(
        url=ha_url,
        token=token,
        chat_agent_id=chat_agent_id,
        control_agent_id=control_agent_id,
        control_flag_entity=control_flag_entity,
        language=language,
    )

    lim = data.get("limits", {})
    if not isinstance(lim, dict):
        raise ConfigError("[limits] must be a table")
    deadline_seconds = _positive_float(lim, "deadline_seconds", 6.5, "limits")
    min_ha_timeout_seconds = _positive_float(lim, "min_ha_timeout_seconds", 1.0, "limits")
    if min_ha_timeout_seconds > deadline_seconds:
        raise ConfigError("limits.min_ha_timeout_seconds must be <= limits.deadline_seconds")
    dedup_ttl_seconds = _positive_int(lim, "dedup_ttl_seconds", 600, "limits")
    if dedup_ttl_seconds < 2 * alexa_cfg.timestamp_tolerance_seconds:
        raise ConfigError(
            "limits.dedup_ttl_seconds must be >= 2 * alexa.timestamp_tolerance_seconds"
        )
    background_timeout_seconds = _positive_float(
        lim, "background_timeout_seconds", 25.0, "limits"
    )
    if background_timeout_seconds <= deadline_seconds or background_timeout_seconds > 60.0:
        raise ConfigError(
            "limits.background_timeout_seconds must be > limits.deadline_seconds and <= 60"
        )
    max_background_control_tasks = _positive_int(
        lim, "max_background_control_tasks", 4, "limits"
    )
    if max_background_control_tasks > 4:
        raise ConfigError("limits.max_background_control_tasks must be between 1 and 4")
    background_drain_seconds = _non_negative_float(
        lim, "background_drain_seconds", 8.0, "limits"
    )
    if background_drain_seconds > 30.0:
        raise ConfigError("limits.background_drain_seconds must be between 0 and 30")
    aviso_timeout_seconds = _positive_float(lim, "aviso_timeout_seconds", 5.0, "limits")
    if aviso_timeout_seconds > 10.0:
        raise ConfigError("limits.aviso_timeout_seconds must be > 0 and <= 10")
    local_precheck = _optional_bool(lim, "local_precheck", False, "limits")
    local_precheck_timeout_seconds = _positive_float(
        lim, "local_precheck_timeout_seconds", 1.0, "limits"
    )
    if local_precheck_timeout_seconds >= deadline_seconds:
        raise ConfigError(
            "limits.local_precheck_timeout_seconds must be < limits.deadline_seconds"
        )
    progressive_response = _optional_bool(lim, "progressive_response", False, "limits")
    progressive_after_seconds = _positive_float(
        lim, "progressive_after_seconds", 3.0, "limits"
    )
    if progressive_after_seconds >= deadline_seconds:
        raise ConfigError(
            "limits.progressive_after_seconds must be < limits.deadline_seconds"
        )
    limits_cfg = LimitsConfig(
        deadline_seconds=deadline_seconds,
        min_ha_timeout_seconds=min_ha_timeout_seconds,
        max_concurrent_requests=_positive_int(lim, "max_concurrent_requests", 16, "limits"),
        rate_limit_per_minute=_positive_int(lim, "rate_limit_per_minute", 30, "limits"),
        cert_fetch_rate_limit_per_minute=_positive_int(
            lim, "cert_fetch_rate_limit_per_minute", 10, "limits"
        ),
        cert_negative_cache_ttl_seconds=_positive_int(
            lim, "cert_negative_cache_ttl_seconds", 60, "limits"
        ),
        dedup_ttl_seconds=dedup_ttl_seconds,
        dedup_max_entries=_positive_int(lim, "dedup_max_entries", 2048, "limits"),
        session_ttl_seconds=_positive_int(lim, "session_ttl_seconds", 600, "limits"),
        session_max_entries=_positive_int(lim, "session_max_entries", 256, "limits"),
        context_ttl_seconds=_positive_int(lim, "context_ttl_seconds", 300, "limits"),
        cert_fetch_timeout_seconds=_positive_float(
            lim, "cert_fetch_timeout_seconds", 3.0, "limits"
        ),
        cert_max_bytes=_positive_int(lim, "cert_max_bytes", 65536, "limits"),
        cert_cache_ttl_seconds=_positive_int(lim, "cert_cache_ttl_seconds", 3600, "limits"),
        background_timeout_seconds=background_timeout_seconds,
        max_background_control_tasks=max_background_control_tasks,
        background_drain_seconds=background_drain_seconds,
        aviso_timeout_seconds=aviso_timeout_seconds,
        local_precheck=local_precheck,
        local_precheck_timeout_seconds=local_precheck_timeout_seconds,
        progressive_response=progressive_response,
        progressive_after_seconds=progressive_after_seconds,
    )

    raw_devices = data.get("devices", {})
    if not isinstance(raw_devices, dict):
        raise ConfigError("[devices] must be a table")
    devices: dict[str, str] = {}
    for dev_id, area in raw_devices.items():
        if not isinstance(dev_id, str) or not dev_id.strip():
            raise ConfigError("devices keys must be non-empty strings")
        if not isinstance(area, str) or not area.strip():
            raise ConfigError(f"devices.{dev_id} must be a non-empty area name")
        devices[dev_id.strip()] = area.strip()

    try:
        youtube_tv = load_youtube_config(
            data.get("youtube_tv", {}),
            base_dir=config_path.parent,
            read_secret=load_token,
            devices=devices,
        )
    except ValueError as exc:
        raise ConfigError(str(exc)) from exc

    return Config(
        server=server_cfg,
        alexa=alexa_cfg,
        home_assistant=ha_cfg,
        limits=limits_cfg,
        devices=devices,
        youtube_tv=youtube_tv,
    )
