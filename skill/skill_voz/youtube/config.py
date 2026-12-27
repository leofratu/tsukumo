"""Configuration of the YouTube-on-TV action."""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
import math
from pathlib import Path
import re
from typing import Any
import unicodedata

SOUND_OUTPUTS = frozenset(
    {
        "tv_speaker",
        "external_speaker",
        "external_optical",
        "external_arc",
        "lineout",
        "headphone",
        "tv_external_speaker",
        "tv_speaker_headphone",
        "bt_soundbar",
    }
)
_ENTITY_ID_RE = re.compile(r"[a-z0-9_]+\.[a-z0-9_]+")
_SPEAKER_ENTITY_RE = re.compile(r"media_player\.[a-z0-9_]+")
_MAX_FAVORITES = 200
_MAX_FAVORITE_CHARS = 60
_MAX_BT_SOURCE_CHARS = 100
_MAX_PROFILE_WAIT_SECONDS = 20
_MAX_SPEAKER_NAMES = 20
_MAX_SPEAKER_NAME_CHARS = 40


@dataclass(frozen=True)
class SpeakerConfig:
    """Bluetooth speaker that receives the TV sound for one area."""

    entity_id: str
    bt_source: str
    names: tuple[str, ...] = ()


@dataclass(frozen=True)
class YouTubeTvConfig:
    """Official YouTube app on the TV. Disabled until the owner fills this in."""

    enabled: bool = False
    tv_entity_id: str = "media_player.lg_tv"
    sound_output: str = "bt_soundbar"
    speaker_entity_id: str | None = None
    speaker_bt_source: str | None = None
    speakers: Mapping[str, SpeakerConfig] = field(default_factory=dict)
    min_volume: float = 0.2
    favorites: tuple[str, ...] = ()
    profile_wait: int | None = None
    api_key: str = field(default="", repr=False)


def load_youtube_config(
    raw: Any,
    *,
    base_dir: Path,
    read_secret: Callable[[Path], str],
    devices: Mapping[str, str] | None = None,
) -> YouTubeTvConfig:
    """Read `[youtube_tv]`. Raises ValueError with a stable message."""
    if raw in (None, {}):
        return YouTubeTvConfig()
    if not isinstance(raw, dict):
        raise ValueError("[youtube_tv] must be a table")

    enabled = raw.get("enabled", False)
    if not isinstance(enabled, bool):
        raise ValueError("youtube_tv.enabled must be a boolean")

    tv_entity_id = _cfg_str(raw, "tv_entity_id", "media_player.lg_tv")
    if not _ENTITY_ID_RE.fullmatch(tv_entity_id):
        raise ValueError("youtube_tv.tv_entity_id must match 'domain.object_id'")
    sound_output = _cfg_str(raw, "sound_output", "bt_soundbar")
    if sound_output not in SOUND_OUTPUTS:
        raise ValueError("youtube_tv.sound_output is not a known webOS output")

    speaker_entity_id = _cfg_optional_str(raw, "speaker_entity_id")
    speaker_bt_source = _cfg_optional_str(raw, "speaker_bt_source")
    if (speaker_entity_id is None) != (speaker_bt_source is None):
        raise ValueError(
            "youtube_tv.speaker_entity_id and youtube_tv.speaker_bt_source "
            "must be set together"
        )
    if speaker_entity_id is not None and not _SPEAKER_ENTITY_RE.fullmatch(
        speaker_entity_id
    ):
        raise ValueError(
            "youtube_tv.speaker_entity_id must look like "
            "'media_player.object_id'"
        )
    if (
        speaker_bt_source is not None
        and len(speaker_bt_source) > _MAX_BT_SOURCE_CHARS
    ):
        raise ValueError(
            "youtube_tv.speaker_bt_source must be at most "
            f"{_MAX_BT_SOURCE_CHARS} characters"
        )

    min_volume = raw.get("min_volume", 0.2)
    if (
        isinstance(min_volume, bool)
        or not isinstance(min_volume, (int, float))
        or not math.isfinite(min_volume)
        or not 0 <= min_volume <= 1
    ):
        raise ValueError("youtube_tv.min_volume must be a number between 0 and 1")

    profile_wait = raw.get("profile_wait")
    if "profile_wait" in raw:
        if (
            isinstance(profile_wait, bool)
            or not isinstance(profile_wait, int)
            or not 0 <= profile_wait <= _MAX_PROFILE_WAIT_SECONDS
        ):
            raise ValueError(
                "youtube_tv.profile_wait must be an integer between 0 and "
                f"{_MAX_PROFILE_WAIT_SECONDS}"
            )

    api_key = ""
    if enabled and "api_key_file" in raw:
        key_file = raw.get("api_key_file")
        if not isinstance(key_file, str) or not key_file.strip():
            raise ValueError("youtube_tv.api_key_file must be a non-empty string")
        key_path = Path(key_file.strip()).expanduser()
        if not key_path.is_absolute():
            key_path = (base_dir / key_path).resolve()
        api_key = read_secret(key_path)

    return YouTubeTvConfig(
        enabled=enabled,
        tv_entity_id=tv_entity_id,
        sound_output=sound_output,
        speaker_entity_id=speaker_entity_id,
        speaker_bt_source=speaker_bt_source,
        speakers=_cfg_speakers(raw, devices or {}),
        min_volume=float(min_volume),
        favorites=_cfg_favorites(raw),
        profile_wait=profile_wait,
        api_key=api_key,
    )


def _cfg_str(raw: dict[str, Any], key: str, default: str) -> str:
    if key not in raw:
        return default
    value = raw[key]
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"youtube_tv.{key} must be a non-empty string")
    return value.strip()


def _cfg_optional_str(raw: dict[str, Any], key: str) -> str | None:
    if key not in raw or raw[key] is None:
        return None
    value = raw[key]
    if not isinstance(value, str) or not value.strip():
        raise ValueError(f"youtube_tv.{key} must be a non-empty string")
    return value.strip()


def _cfg_speakers(
    raw: dict[str, Any], devices: Mapping[str, str]
) -> dict[str, SpeakerConfig]:
    if "speakers" not in raw or raw["speakers"] is None:
        return {}
    raw_speakers = raw["speakers"]
    if not isinstance(raw_speakers, dict):
        raise ValueError("youtube_tv.speakers must be a table by area")
    areas = set(devices.values())
    speakers: dict[str, SpeakerConfig] = {}
    seen: set[str] = set()
    for area, row in raw_speakers.items():
        if not isinstance(area, str) or not area.strip():
            raise ValueError("youtube_tv.speakers keys must be area names")
        area = area.strip()
        if area not in areas:
            raise ValueError(
                f"youtube_tv.speakers.{area} is not an area in [devices]"
            )
        speaker = _cfg_speaker_row(area, row)
        for name in (area, *speaker.names):
            normalized = _normalized_title(name)
            if normalized in seen:
                raise ValueError(
                    f"youtube_tv.speakers.{area} repeats the speaker name {name!r}"
                )
            seen.add(normalized)
        speakers[area] = speaker
    return speakers


def _cfg_speaker_row(area: str, row: Any) -> SpeakerConfig:
    if not isinstance(row, dict):
        raise ValueError(f"youtube_tv.speakers.{area} must be a table")
    entity_id = _cfg_speaker_str(area, row, "entity_id")
    bt_source = _cfg_speaker_str(area, row, "bt_source")
    if entity_id is None or bt_source is None:
        raise ValueError(
            f"youtube_tv.speakers.{area} must set entity_id and bt_source together"
        )
    if not _SPEAKER_ENTITY_RE.fullmatch(entity_id):
        raise ValueError(
            f"youtube_tv.speakers.{area}.entity_id must look like "
            "'media_player.object_id'"
        )
    if len(bt_source) > _MAX_BT_SOURCE_CHARS:
        raise ValueError(
            f"youtube_tv.speakers.{area}.bt_source must be at most "
            f"{_MAX_BT_SOURCE_CHARS} characters"
        )
    return SpeakerConfig(
        entity_id=entity_id,
        bt_source=bt_source,
        names=_cfg_speaker_names(area, row),
    )


def _cfg_speaker_names(area: str, row: dict[str, Any]) -> tuple[str, ...]:
    if "names" not in row or row["names"] is None:
        return ()
    value = row["names"]
    if not isinstance(value, list) or len(value) > _MAX_SPEAKER_NAMES:
        raise ValueError(
            f"youtube_tv.speakers.{area}.names must be a list of at most "
            f"{_MAX_SPEAKER_NAMES} strings"
        )
    names: list[str] = []
    seen: set[str] = set()
    for item in value:
        if not isinstance(item, str) or not item.strip():
            raise ValueError(
                f"youtube_tv.speakers.{area}.names must be a list of strings"
            )
        name = item.strip()
        if len(name) > _MAX_SPEAKER_NAME_CHARS:
            raise ValueError(
                f"youtube_tv.speakers.{area}.names entries must be at most "
                f"{_MAX_SPEAKER_NAME_CHARS} characters"
            )
        normalized = _normalized_title(name)
        if not normalized:
            raise ValueError(
                f"youtube_tv.speakers.{area}.names entries must contain "
                "letters or digits"
            )
        if normalized in seen:
            continue
        seen.add(normalized)
        names.append(name)
    return tuple(names)


def _cfg_speaker_str(area: str, row: dict[str, Any], key: str) -> str | None:
    if key not in row or row[key] is None:
        return None
    value = row[key]
    if not isinstance(value, str) or not value.strip():
        raise ValueError(
            f"youtube_tv.speakers.{area}.{key} must be a non-empty string"
        )
    return value.strip()


def _cfg_favorites(raw: dict[str, Any]) -> tuple[str, ...]:
    if "favorites" not in raw or raw["favorites"] is None:
        return ()
    value = raw["favorites"]
    if not isinstance(value, list):
        raise ValueError("youtube_tv.favorites must be a list of strings")
    if len(value) > _MAX_FAVORITES:
        raise ValueError(
            f"youtube_tv.favorites must have at most {_MAX_FAVORITES} entries"
        )
    titles: list[str] = []
    seen: set[str] = set()
    for item in value:
        if not isinstance(item, str) or not item.strip():
            raise ValueError("youtube_tv.favorites must be a list of strings")
        title = item.strip()
        if len(title) > _MAX_FAVORITE_CHARS:
            raise ValueError(
                "youtube_tv.favorites entries must be at most "
                f"{_MAX_FAVORITE_CHARS} characters"
            )
        normalized = _normalized_title(title)
        if not normalized:
            raise ValueError(
                "youtube_tv.favorites entries must contain letters or digits"
            )
        if normalized in seen:
            continue
        seen.add(normalized)
        titles.append(title)
    return tuple(titles)


def _normalized_title(text: str) -> str:
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    plain = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    plain = re.sub(r"[^0-9a-z]+", " ", plain)
    return " ".join(plain.split())
