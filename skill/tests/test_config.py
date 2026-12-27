"""Tests for configuration loading, token file security, and deliverables."""

from __future__ import annotations

import json
import os
from pathlib import Path
import tomllib
from unittest.mock import patch

import pytest

from skill_voz.__main__ import main
from skill_voz.config import (
    CONFIG_ENV_VAR,
    LEGACY_CONFIG_ENV_VAR,
    ConfigError,
    _require_str,
    _validate_ha_url,
    load_config,
    load_token,
)

from .conftest import TEST_HA_TOKEN, write_token_file

SKILL_DIR = Path(__file__).resolve().parent.parent


@pytest.fixture(autouse=True)
def _clean_config_env(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.delenv(CONFIG_ENV_VAR, raising=False)
    monkeypatch.delenv(LEGACY_CONFIG_ENV_VAR, raising=False)


def _write_toml(tmp_path: Path, body: str) -> Path:
    cfg = tmp_path / "config.toml"
    cfg.write_text(body, encoding="utf-8")
    return cfg


def _minimal_toml(
    token_file: str | Path,
    *,
    port: str | None = "8765",
    path: str = '"/alexa/test_endpoint_secret_path_01"',
    ha_url: str = '"http://127.0.0.1:8123"',
    extra: str = "",
    prefix: str = "",
) -> str:
    port_line = f"port = {port}\n" if port is not None else ""
    return f"""{prefix}
[server]
{port_line}path = {path}

[alexa]
skill_id = "amzn1.ask.skill.00000000-0000-0000-0000-000000000001"
intent_name = "AskIntent"

[home_assistant]
url = {ha_url}
token_file = "{token_file}"
chat_agent_id = "conversation.jarvis_chat"
control_agent_id = "conversation.jarvis_control"
language = "es"

[devices]
"amzn1.ask.device.0001" = "living"
{extra}
"""


def test_load_config_valid_and_env_override(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path, f"  {TEST_HA_TOKEN}\n", mode=0o600)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name))

    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    cfg = load_config()

    assert cfg.server.port == 8765
    assert cfg.server.path == "/alexa/test_endpoint_secret_path_01"
    assert cfg.home_assistant.url == "http://127.0.0.1:8123"
    assert cfg.home_assistant.token == TEST_HA_TOKEN
    assert cfg.home_assistant.language == "es"
    assert cfg.limits.deadline_seconds == 6.5
    assert cfg.limits.min_ha_timeout_seconds == 1.0
    assert cfg.limits.max_concurrent_requests == 16
    assert cfg.limits.cert_fetch_rate_limit_per_minute == 10
    assert cfg.limits.rate_limit_per_minute == 30
    assert cfg.limits.context_ttl_seconds == 300
    assert cfg.devices == {"amzn1.ask.device.0001": "living"}
    assert cfg.youtube_tv.enabled is False
    # Token must never appear in repr()
    assert TEST_HA_TOKEN not in repr(cfg)
    assert TEST_HA_TOKEN not in repr(cfg.home_assistant)


def test_load_config_accepts_only_skill_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name))
    monkeypatch.delenv(LEGACY_CONFIG_ENV_VAR, raising=False)
    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    assert load_config().server.port == 8765


def test_load_config_accepts_only_legacy_jarvis_skill_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name))
    monkeypatch.delenv(CONFIG_ENV_VAR, raising=False)
    monkeypatch.setenv(LEGACY_CONFIG_ENV_VAR, str(cfg_path))
    assert load_config().server.port == 8765


def test_load_config_accepts_both_env_vars_when_values_match(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name))
    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    monkeypatch.setenv(LEGACY_CONFIG_ENV_VAR, str(cfg_path))
    assert load_config().server.port == 8765


def test_load_config_rejects_conflicting_env_vars_and_names_legacy_one(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    current = _write_toml(tmp_path, _minimal_toml(token_file.name, port="8765"))
    legacy = tmp_path / "legacy.toml"
    legacy.write_text(_minimal_toml(token_file.name, port="8766"), encoding="utf-8")
    monkeypatch.setenv(CONFIG_ENV_VAR, str(current))
    monkeypatch.setenv(LEGACY_CONFIG_ENV_VAR, str(legacy))
    with pytest.raises(ConfigError, match="remove JARVIS_SKILL_CONFIG"):
        load_config()
    with patch("skill_voz.__main__.web.run_app") as run_app_mock:
        assert main([]) == 2
    run_app_mock.assert_not_called()


def test_explicit_path_ignores_conflicting_env_vars(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    explicit = tmp_path / "explicit.toml"
    explicit.write_text(
        _minimal_toml(token_file.name, port="8767"), encoding="utf-8"
    )
    other = _write_toml(tmp_path, _minimal_toml(token_file.name, port="8765"))
    legacy = tmp_path / "legacy.toml"
    legacy.write_text(_minimal_toml(token_file.name, port="8766"), encoding="utf-8")
    monkeypatch.setenv(CONFIG_ENV_VAR, str(other))
    monkeypatch.setenv(LEGACY_CONFIG_ENV_VAR, str(legacy))
    assert load_config(explicit).server.port == 8767
    with patch("skill_voz.__main__.web.run_app") as run_app_mock:
        assert main(["--config", str(explicit)]) == 0
    assert run_app_mock.call_args.kwargs["port"] == 8767


def test_youtube_tv_config_loads_key_file_and_hides_it(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    key_file = tmp_path / "youtube_key"
    key_file.write_text("YT_TEST_KEY_NOT_SECRET", encoding="utf-8")
    key_file.chmod(0o600)
    extra = """
[youtube_tv]
enabled = true
tv_entity_id = "media_player.lg_tv"
sound_output = "bt_soundbar"
api_key_file = "youtube_key"
"""
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name, extra=extra))
    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    cfg = load_config()
    assert cfg.youtube_tv.enabled is True
    assert cfg.youtube_tv.tv_entity_id == "media_player.lg_tv"
    assert cfg.youtube_tv.sound_output == "bt_soundbar"
    assert cfg.youtube_tv.api_key == "YT_TEST_KEY_NOT_SECRET"
    assert "YT_TEST_KEY_NOT_SECRET" not in repr(cfg)
    assert "YT_TEST_KEY_NOT_SECRET" not in repr(cfg.youtube_tv)

    bad = _write_toml(
        tmp_path,
        _minimal_toml(token_file.name, extra='\n[youtube_tv]\nsound_output = "hdmi"\n'),
    )
    monkeypatch.setenv(CONFIG_ENV_VAR, str(bad))
    with pytest.raises(ConfigError, match="sound_output"):
        load_config()


def test_youtube_tv_disabled_ignores_a_missing_key_file(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    extra = """
[youtube_tv]
enabled = false
app_id = "youtube.leanback.v4"
api_key_file = "missing_key"
"""
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file.name, extra=extra))
    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    cfg = load_config()
    assert cfg.youtube_tv.enabled is False
    assert cfg.youtube_tv.api_key == ""


def _load_youtube_extra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, extra: str
):
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(
        tmp_path, _minimal_toml(token_file.name, extra="\n[youtube_tv]\n" + extra)
    )
    monkeypatch.setenv(CONFIG_ENV_VAR, str(cfg_path))
    return load_config()


def test_youtube_tv_speaker_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = _load_youtube_extra(
        tmp_path,
        monkeypatch,
        'speaker_entity_id = "media_player.echo_sala"\n'
        'speaker_bt_source = "TV Sala[Audio]"\n',
    )
    assert cfg.youtube_tv.speaker_entity_id == "media_player.echo_sala"
    assert cfg.youtube_tv.speaker_bt_source == "TV Sala[Audio]"
    assert cfg.youtube_tv.min_volume == 0.2

    cfg = _load_youtube_extra(tmp_path, monkeypatch, "min_volume = 0.35\n")
    assert cfg.youtube_tv.speaker_entity_id is None
    assert cfg.youtube_tv.speaker_bt_source is None
    assert cfg.youtube_tv.min_volume == 0.35


def test_youtube_tv_speakers_by_area_and_profile_wait(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = _load_youtube_extra(
        tmp_path,
        monkeypatch,
        'profile_wait = 5\n\n'
        "[youtube_tv.speakers.living]\n"
        'entity_id = "media_player.echo_living"\n'
        'bt_source = "Echo Living"\n',
    )
    assert cfg.youtube_tv.profile_wait == 5
    assert cfg.youtube_tv.speakers["living"].entity_id == "media_player.echo_living"
    assert cfg.youtube_tv.speakers["living"].bt_source == "Echo Living"

    with pytest.raises(ConfigError, match="not an area in \\[devices\\]"):
        _load_youtube_extra(
            tmp_path,
            monkeypatch,
            "[youtube_tv.speakers.patio]\n"
            'entity_id = "media_player.echo_patio"\n'
            'bt_source = "Echo Patio"\n',
        )
    with pytest.raises(ConfigError, match="profile_wait"):
        _load_youtube_extra(tmp_path, monkeypatch, "profile_wait = 21\n")


def test_youtube_tv_favorites_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    cfg = _load_youtube_extra(tmp_path, monkeypatch, "min_volume = 0.35\n")
    assert cfg.youtube_tv.favorites == ()

    cfg = _load_youtube_extra(
        tmp_path,
        monkeypatch,
        'favorites = ["Trivun", " Norte Estelar ", "Planeta Azul Z"]\n',
    )
    assert cfg.youtube_tv.favorites == ("Trivun", "Norte Estelar", "Planeta Azul Z")

    cfg = _load_youtube_extra(tmp_path, monkeypatch, "favorites = []\n")
    assert cfg.youtube_tv.favorites == ()

    cfg = _load_youtube_extra(
        tmp_path,
        monkeypatch,
        'favorites = ["Trivun", " trivun ", "TRIVUN", "Norte Estelar"]\n',
    )
    assert cfg.youtube_tv.favorites == ("Trivun", "Norte Estelar")


def test_youtube_tv_favorites_rejects_more_than_200(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    too_many = ", ".join(f'"t{i}"' for i in range(201))
    with pytest.raises(ConfigError, match="at most 200"):
        _load_youtube_extra(tmp_path, monkeypatch, f"favorites = [{too_many}]\n")


@pytest.mark.parametrize(
    ("extra", "match"),
    [
        ('speaker_entity_id = "media_player.eco"\n', "together"),
        ('speaker_bt_source = "TV Sala[Audio]"\n', "together"),
        (
            'speaker_entity_id = "light.eco"\nspeaker_bt_source = "TV Sala[Audio]"\n',
            "speaker_entity_id",
        ),
        (
            'speaker_entity_id = "media_player.eco"\nspeaker_bt_source = ""\n',
            "speaker_bt_source",
        ),
        (
            'speaker_entity_id = "media_player.eco"\n'
            'speaker_bt_source = "' + "x" * 101 + '"\n',
            "speaker_bt_source",
        ),
        ("min_volume = 1.5\n", "min_volume"),
        ("min_volume = -0.1\n", "min_volume"),
        ("min_volume = true\n", "min_volume"),
        ('min_volume = "alto"\n', "min_volume"),
        ('favorites = "Trivun"\n', "list of strings"),
        ("favorites = [1]\n", "list of strings"),
        ('favorites = [""]\n', "list of strings"),
        ('favorites = ["  "]\n', "list of strings"),
        ('favorites = ["..."]\n', "letters or digits"),
        ('favorites = ["!!!", "Trivun"]\n', "letters or digits"),
        ('favorites = ["' + "x" * 61 + '"]\n', "60 characters"),
    ],
)
def test_youtube_tv_speaker_config_rejects_invalid(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, extra: str, match: str
) -> None:
    with pytest.raises(ConfigError, match=match):
        _load_youtube_extra(tmp_path, monkeypatch, extra)


def test_load_token_accepts_0400_and_rejects_open_modes(tmp_path: Path) -> None:
    readonly = write_token_file(tmp_path, TEST_HA_TOKEN, mode=0o400)
    assert load_token(readonly) == TEST_HA_TOKEN

    for bad_mode in (0o644, 0o640, 0o604, 0o660, 0o666):
        bad_file = tmp_path / f"token_{bad_mode:o}"
        bad_file.write_text(TEST_HA_TOKEN, encoding="utf-8")
        bad_file.chmod(bad_mode)
        with pytest.raises(ConfigError, match="group/world"):
            load_token(bad_file)


def test_load_token_missing_dir_and_empty(tmp_path: Path) -> None:
    with pytest.raises(ConfigError, match="Cannot access"):
        load_token(tmp_path / "does_not_exist")

    dir_path = tmp_path / "a_dir"
    dir_path.mkdir(mode=0o700)
    with pytest.raises(ConfigError, match="regular file"):
        load_token(dir_path)

    empty = write_token_file(tmp_path, "   \n", mode=0o600)
    with pytest.raises(ConfigError, match="empty"):
        load_token(empty)


def test_load_config_validation_errors(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv(CONFIG_ENV_VAR, raising=False)
    monkeypatch.delenv(LEGACY_CONFIG_ENV_VAR, raising=False)
    with pytest.raises(ConfigError, match="unset"):
        load_config()

    with pytest.raises(ConfigError, match="Cannot read"):
        load_config(tmp_path / "missing.toml")

    bad_toml = _write_toml(tmp_path, "[server\nport = 8765")
    with pytest.raises(ConfigError, match="Invalid TOML"):
        load_config(bad_toml)

    token_file = write_token_file(tmp_path)

    bad_cases = [
        '[server]\nport = 8765\npath = "/alexa/test_endpoint_secret_path_01"\n',  # missing [alexa]
        _minimal_toml(token_file, port=None),
        _minimal_toml(token_file, port="0"),
        _minimal_toml(token_file, port="70000"),
        _minimal_toml(token_file, port="true"),
        _minimal_toml(token_file, path='"no-leading-slash"'),
        _minimal_toml(token_file, path='"/alexa/has space"'),
        _minimal_toml(token_file, path='"/alexa/has?query"'),
        _minimal_toml(token_file, ha_url='"ftp://127.0.0.1:8123"'),
        _minimal_toml(token_file, extra="\n[limits]\ndeadline_seconds = -1\n"),
        _minimal_toml(token_file, extra="\n[limits]\ndeadline_seconds = true\n"),
        _minimal_toml(token_file, extra="\n[limits]\nmax_concurrent_requests = 0\n"),
        _minimal_toml(token_file, extra="\n[limits]\ncert_fetch_rate_limit_per_minute = 0\n"),
        _minimal_toml(token_file, extra="\n[limits]\nmin_ha_timeout_seconds = 10.0\n"),
        _minimal_toml(token_file, extra="\n[limits]\nrate_limit_per_minute = false\n"),
        _minimal_toml(token_file, extra="\n[limits]\ncontext_ttl_seconds = 0\n"),
        _minimal_toml(token_file, extra="\n[limits]\ncontext_ttl_seconds = true\n"),
        _minimal_toml(token_file, prefix='limits = "not-a-table"\n'),
        f"""devices = "not-a-table"
[server]
port = 8765
path = "/alexa/test_endpoint_secret_path_01"
[alexa]
skill_id = "s"
[home_assistant]
url = "http://127.0.0.1:8123"
token_file = "{token_file}"
chat_agent_id = "c"
control_agent_id = "k"
""",
        _minimal_toml(token_file, extra='\n"   " = "living"\n'),
        _minimal_toml(token_file, extra='\n"dev1" = ""\n'),
    ]
    for idx, content in enumerate(bad_cases):
        path = tmp_path / f"bad_{idx}.toml"
        path.write_text(content, encoding="utf-8")
        with pytest.raises(ConfigError):
            load_config(path)


def test_cli_main_error_and_startup(tmp_path: Path) -> None:
    assert main(["--config", str(tmp_path / "missing.toml")]) == 2

    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file))

    with patch("skill_voz.__main__.web.run_app") as run_app_mock:
        rc = main(["--config", str(cfg_path), "--log-level", "WARNING"])
    assert rc == 0
    run_app_mock.assert_called_once()
    _, kwargs = run_app_mock.call_args
    assert kwargs["host"] == "127.0.0.1"
    assert kwargs["port"] == 8765
    assert kwargs["access_log"] is None


def test_alexa_intent_name_defaults_to_brandless_name(tmp_path: Path) -> None:
    token_file = write_token_file(tmp_path)
    body = _minimal_toml(token_file).replace('intent_name = "AskIntent"\n', "")
    cfg = load_config(_write_toml(tmp_path, body))
    assert cfg.alexa.intent_name == "AskIntent"


def test_example_config_values_and_interaction_model_shape() -> None:
    example_toml = tomllib.loads(
        (SKILL_DIR / "config.example.toml").read_text(encoding="utf-8")
    )
    assert example_toml["server"]["port"] == 8765
    assert example_toml["server"]["path"].startswith("/alexa/")
    assert example_toml["home_assistant"]["language"] == "es"
    assert example_toml["limits"]["max_concurrent_requests"] == 16
    assert example_toml["limits"]["cert_fetch_rate_limit_per_minute"] == 10
    assert example_toml["limits"]["rate_limit_per_minute"] == 30
    assert example_toml["limits"]["context_ttl_seconds"] == 300

    model_text = (SKILL_DIR / "interaction-model.es-US.json").read_text(
        encoding="utf-8"
    )
    assert "jarvis" not in model_text.lower()
    model = json.loads(model_text)
    lm = model["interactionModel"]["languageModel"]
    assert lm["invocationName"] == "tsukumo"
    intents_by_name = {i["name"]: i for i in lm["intents"]}
    for required in (
        "AskIntent",
        "AMAZON.HelpIntent",
        "AMAZON.StopIntent",
        "AMAZON.CancelIntent",
        "AMAZON.FallbackIntent",
    ):
        assert required in intents_by_name

    ask = intents_by_name["AskIntent"]
    assert ask["slots"] == [{"name": "query", "type": "TEXTO"}]
    assert len(ask["samples"]) >= 3
    assert "{query}" in ask["samples"]
    for sample in ask["samples"]:
        assert "{query}" in sample

    types_by_name = {t["name"]: t for t in lm["types"]}
    values = [v["name"]["value"] for v in types_by_name["TEXTO"]["values"]]
    assert len(values) == 119
    for closed in ("sí", "no", "gracias", "nada más", "eso es todo"):
        assert closed not in values


def test_limits_config_replaces_pre_verify_with_new_knobs(tmp_path: Path) -> None:
    """F1 & F5: pre_verify_rate_limit_per_minute is dropped and replaced by new knobs."""
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file))
    cfg = load_config(cfg_path)

    assert not hasattr(cfg.limits, "pre_verify_rate_limit_per_minute")
    assert cfg.limits.max_concurrent_requests == 16
    assert cfg.limits.cert_fetch_rate_limit_per_minute == 10
    assert cfg.limits.cert_negative_cache_ttl_seconds == 60
    assert cfg.limits.min_ha_timeout_seconds == 1.0

    example_toml = tomllib.loads(
        (SKILL_DIR / "config.example.toml").read_text(encoding="utf-8")
    )
    assert "pre_verify_rate_limit_per_minute" not in example_toml["limits"]
    assert example_toml["limits"]["max_concurrent_requests"] == 16
    assert example_toml["limits"]["cert_fetch_rate_limit_per_minute"] == 10
    assert example_toml["limits"]["min_ha_timeout_seconds"] == 1.0


def test_cli_main_sets_short_keepalive_timeout(tmp_path: Path) -> None:
    """F2: web.run_app must configure a short keepalive_timeout."""
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file))

    with patch("skill_voz.__main__.web.run_app") as run_app_mock:
        rc = main(["--config", str(cfg_path)])
    assert rc == 0
    _, kwargs = run_app_mock.call_args
    assert "keepalive_timeout" in kwargs
    assert 0 < kwargs["keepalive_timeout"] <= 15


def test_load_config_enforces_f6_security_invariants(tmp_path: Path) -> None:
    """F6: loopback HA URL, distinct agents, tolerance<=150, dedup>=2*tol, finite floats, entity regex."""
    token_file = write_token_file(tmp_path)

    # Valid loopback forms are accepted
    for idx, good_url in enumerate(
        (
            '"http://127.0.0.1:8123"',
            '"https://127.0.0.1:8123"',
            '"http://localhost:8123"',
            '"http://[::1]:8123"',
        )
    ):
        p = tmp_path / f"good_url_{idx}.toml"
        p.write_text(_minimal_toml(token_file, ha_url=good_url), encoding="utf-8")
        cfg = load_config(p)
        assert cfg.home_assistant.url

    bad_cases = [
        # Non-loopback HA URLs
        _minimal_toml(token_file, ha_url='"http://192.0.2.10:8123"'),
        _minimal_toml(token_file, ha_url='"https://ha.example.com:8123"'),
        _minimal_toml(token_file, ha_url='"http://0.0.0.0:8123"'),
        # HA URL with userinfo, query, fragment, params, empty port
        _minimal_toml(token_file, ha_url='"http://user:pass@127.0.0.1:8123"'),
        _minimal_toml(token_file, ha_url='"http://user@127.0.0.1:8123"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:8123?foo=1"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:8123?"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:8123#frag"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:8123#"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:"'),
        _minimal_toml(token_file, ha_url='"http://127.0.0.1:8123/a;b"'),
        # Identical chat and control agent IDs
        _minimal_toml(token_file).replace(
            'control_agent_id = "conversation.jarvis_control"',
            'control_agent_id = "conversation.jarvis_chat"',
        ),
        # Timestamp tolerance > 150
        _minimal_toml(token_file).replace(
            'intent_name = "AskIntent"',
            'intent_name = "AskIntent"\ntimestamp_tolerance_seconds = 151',
        ),
        # Dedup TTL < 2 * timestamp_tolerance_seconds (default 150 -> needs >= 300)
        _minimal_toml(token_file, extra="\n[limits]\ndedup_ttl_seconds = 299\n"),
        # Non-finite floats
        _minimal_toml(token_file, extra="\n[limits]\ndeadline_seconds = inf\n"),
        _minimal_toml(token_file, extra="\n[limits]\ndeadline_seconds = nan\n"),
        _minimal_toml(token_file, extra="\n[limits]\ncert_fetch_timeout_seconds = inf\n"),
        _minimal_toml(token_file, extra="\n[limits]\nmin_ha_timeout_seconds = nan\n"),
        # Invalid control_flag_entity syntax
        _minimal_toml(token_file).replace(
            'language = "es"',
            'language = "es"\ncontrol_flag_entity = "../states"',
        ),
        _minimal_toml(token_file).replace(
            'language = "es"',
            'language = "es"\ncontrol_flag_entity = "input_boolean.JarvisControl"',
        ),
        _minimal_toml(token_file).replace(
            'language = "es"',
            'language = "es"\ncontrol_flag_entity = "no_dot_here"',
        ),
        _minimal_toml(token_file).replace(
            'language = "es"',
            'language = "es"\ncontrol_flag_entity = "input_boolean.foo/bar"',
        ),
        _minimal_toml(token_file).replace(
            'language = "es"',
            'language = "es"\ncontrol_flag_entity = "input_boolean.foo?x=1"',
        ),
    ]
    for idx, content in enumerate(bad_cases):
        p = tmp_path / f"f6_bad_{idx}.toml"
        p.write_text(content, encoding="utf-8")
        with pytest.raises(ConfigError, match=".+"):
            load_config(p)


def test_load_token_f8_single_open_utf8_and_control_chars(tmp_path: Path) -> None:
    """F8: single os.open+fstat (no os.stat TOCTOU), UnicodeDecodeError->ConfigError, reject control/space."""
    # 1. Invalid UTF-8 bytes -> ConfigError
    bad_utf8 = tmp_path / "bad_utf8_token"
    bad_utf8.write_bytes(b"\xff\xfe\xfd")
    bad_utf8.chmod(0o600)
    with pytest.raises(ConfigError):
        load_token(bad_utf8)

    # 2. Embedded whitespace or control chars -> ConfigError
    for idx, bad_content in enumerate(
        (
            "token_line1\ntoken_line2\n",
            "token_line1\rtoken_line2",
            "token with spaces",
            "token\twith\ttab",
            "token\x00null",
            "token\x7fdel",
        )
    ):
        p = tmp_path / f"bad_tok_{idx}"
        p.write_text(bad_content, encoding="utf-8")
        p.chmod(0o600)
        with pytest.raises(ConfigError):
            load_token(p)

    # 3. Single os.open + os.fstat without calling os.stat
    good = write_token_file(tmp_path, TEST_HA_TOKEN, mode=0o600)
    with patch("skill_voz.config.os.stat", side_effect=AssertionError("os.stat must not be used")):
        assert load_token(good) == TEST_HA_TOKEN


def test_server_path_requires_unguessable_last_segment_and_no_fragment(
    tmp_path: Path,
) -> None:
    """server.path must be absolute, no query/fragment, last segment >=22 [A-Za-z0-9_-]."""
    token_file = write_token_file(tmp_path)

    valid_paths = (
        '"/alexa/AbCdEfGhIjKlMnOpQrStUv"',
        '"/alexa/a1_B2-c3_D4-e5_F6-g7_H8-i9_J0"',
        '"/AbCdEfGhIjKlMnOpQrStUvWx"',
    )
    for idx, good_path in enumerate(valid_paths):
        p = tmp_path / f"good_path_{idx}.toml"
        p.write_text(_minimal_toml(token_file, path=good_path), encoding="utf-8")
        cfg = load_config(p)
        assert cfg.server.path == good_path.strip('"')

    invalid_paths = (
        '"/alexa/AbCdEfGhIjKlMnOpQrStU"',  # 21 chars (< 22)
        '"/alexa/secret-path"',  # short guessable segment
        '"/alexa/x"',
        '"/alexa/invalid.dot.12345678901234"',  # dot not allowed in last segment
        '"/alexa/invalid!bang12345678901234"',  # ! not allowed
        '"/alexa/<PEGAR_TOKEN_GENERADO>"',  # placeholder must fail validation
        '"/alexa/AbCdEfGhIjKlMnOpQrStUv#frag"',  # fragment
        '"/alexa/AbCdEfGhIjKlMnOpQrStUv#"',  # bare fragment
        '"/alexa/AbCdEfGhIjKlMnOpQrStUv?q=1"',  # query
        '"/alexa/AbCdEfGhIjKlMnOpQrStUv/"',  # trailing slash -> empty last segment
        '"alexa/AbCdEfGhIjKlMnOpQrStUv"',  # not absolute
        '"/../AbCdEfGhIjKlMnOpQrStUv"',  # dot-dot segment
        '"//alexa/AbCdEfGhIjKlMnOpQrStUv"',  # double slash
    )
    for idx, bad_path in enumerate(invalid_paths):
        p = tmp_path / f"bad_path_{idx}.toml"
        p.write_text(_minimal_toml(token_file, path=bad_path), encoding="utf-8")
        with pytest.raises(ConfigError):
            load_config(p)


def test_example_config_path_is_placeholder_and_readme_documents_generation(
    tmp_path: Path,
) -> None:
    """config.example.toml keeps an unaccepted placeholder; README documents token generation."""
    example_text = (SKILL_DIR / "config.example.toml").read_text(encoding="utf-8")
    example_toml = tomllib.loads(example_text)
    example_path = example_toml["server"]["path"]
    assert example_path.startswith("/alexa/")

    # Loading config with the untouched example path must fail validation
    token_file = write_token_file(tmp_path)
    cfg_file = tmp_path / "from_example.toml"
    cfg_file.write_text(
        _minimal_toml(token_file, path=json.dumps(example_path)), encoding="utf-8"
    )
    with pytest.raises(ConfigError):
        load_config(cfg_file)

    readme_text = (SKILL_DIR / "README.md").read_text(encoding="utf-8")
    assert "python3 -c 'import secrets; print(secrets.token_urlsafe(24))'" in readme_text
    assert "no debe compartirse" in readme_text.lower() or "no la compartas" in readme_text.lower()


def test_8s_fallback_config_defaults_and_bounds(tmp_path: Path) -> None:
    """A7: new 8 s fallback knobs have documented defaults, bounds, and appear in config.example.toml."""
    token_file = write_token_file(tmp_path)
    cfg_path = _write_toml(tmp_path, _minimal_toml(token_file))
    cfg = load_config(cfg_path)

    assert cfg.limits.background_timeout_seconds == 25.0
    assert cfg.limits.max_background_control_tasks == 4
    assert cfg.limits.background_drain_seconds == 8.0
    assert cfg.limits.aviso_timeout_seconds == 5.0
    assert cfg.limits.local_precheck is False
    assert cfg.limits.local_precheck_timeout_seconds == 1.0
    assert cfg.limits.progressive_response is False
    assert cfg.limits.progressive_after_seconds == 3.0

    # Valid boundary values
    good_limits = """
[limits]
deadline_seconds = 6.5
background_timeout_seconds = 60.0
max_background_control_tasks = 1
background_drain_seconds = 0.0
aviso_timeout_seconds = 10.0
local_precheck = true
local_precheck_timeout_seconds = 6.4
progressive_response = true
progressive_after_seconds = 6.4
"""
    good_path = _write_toml(tmp_path, _minimal_toml(token_file, extra=good_limits))
    good_cfg = load_config(good_path)
    assert good_cfg.limits.background_timeout_seconds == 60.0
    assert good_cfg.limits.max_background_control_tasks == 1
    assert good_cfg.limits.background_drain_seconds == 0.0
    assert good_cfg.limits.aviso_timeout_seconds == 10.0
    assert good_cfg.limits.local_precheck is True
    assert good_cfg.limits.local_precheck_timeout_seconds == 6.4
    assert good_cfg.limits.progressive_response is True
    assert good_cfg.limits.progressive_after_seconds == 6.4

    # Drain upper bound (30.0) and max_background_control_tasks upper bound (4)
    upper_limits = """
[limits]
max_background_control_tasks = 4
background_drain_seconds = 30.0
"""
    upper_cfg = load_config(_write_toml(tmp_path, _minimal_toml(token_file, extra=upper_limits)))
    assert upper_cfg.limits.max_background_control_tasks == 4
    assert upper_cfg.limits.background_drain_seconds == 30.0

    bad_limits_cases = [
        # background_timeout_seconds must be > deadline_seconds (6.5) and <= 60
        "background_timeout_seconds = 6.5",
        "background_timeout_seconds = 5.0",
        "background_timeout_seconds = 60.1",
        "background_timeout_seconds = inf",
        "background_timeout_seconds = nan",
        "background_timeout_seconds = true",
        # max_background_control_tasks must be int in 1..4
        "max_background_control_tasks = 0",
        "max_background_control_tasks = -1",
        "max_background_control_tasks = 5",
        "max_background_control_tasks = true",
        "max_background_control_tasks = 2.5",
        # background_drain_seconds must be finite float in 0..30
        "background_drain_seconds = -0.1",
        "background_drain_seconds = 30.1",
        "background_drain_seconds = inf",
        "background_drain_seconds = nan",
        "background_drain_seconds = false",
        # aviso_timeout_seconds must be 0 < x <= 10
        "aviso_timeout_seconds = 0",
        "aviso_timeout_seconds = -1.0",
        "aviso_timeout_seconds = 10.1",
        "aviso_timeout_seconds = inf",
        "aviso_timeout_seconds = nan",
        "aviso_timeout_seconds = true",
        # local_precheck must be bool
        'local_precheck = "true"',
        "local_precheck = 1",
        "local_precheck = 0",
        # local_precheck_timeout_seconds must be 0 < x < deadline_seconds
        "local_precheck_timeout_seconds = 0",
        "local_precheck_timeout_seconds = -0.5",
        "local_precheck_timeout_seconds = 6.5",
        "local_precheck_timeout_seconds = 7.0",
        "local_precheck_timeout_seconds = inf",
        "local_precheck_timeout_seconds = nan",
        "local_precheck_timeout_seconds = true",
        # progressive_response must be bool
        'progressive_response = "false"',
        "progressive_response = 1",
        "progressive_response = 0",
        # progressive_after_seconds must be 0 < x < deadline_seconds
        "progressive_after_seconds = 0",
        "progressive_after_seconds = -1.0",
        "progressive_after_seconds = 6.5",
        "progressive_after_seconds = 8.0",
        "progressive_after_seconds = inf",
        "progressive_after_seconds = nan",
        "progressive_after_seconds = true",
    ]
    for idx, line in enumerate(bad_limits_cases):
        p = tmp_path / f"bad_8s_{idx}.toml"
        p.write_text(_minimal_toml(token_file, extra=f"\n[limits]\n{line}\n"), encoding="utf-8")
        with pytest.raises(ConfigError, match=".+"):
            load_config(p)

    # config.example.toml documents all new knobs with their defaults
    example_toml = tomllib.loads(
        (SKILL_DIR / "config.example.toml").read_text(encoding="utf-8")
    )
    lim = example_toml["limits"]
    assert lim["background_timeout_seconds"] == 25.0
    assert lim["max_background_control_tasks"] == 4
    assert lim["background_drain_seconds"] == 8.0
    assert lim["aviso_timeout_seconds"] == 5.0
    assert lim["local_precheck"] is False
    assert lim["local_precheck_timeout_seconds"] == 1.0
    assert lim["progressive_response"] is False
    assert lim["progressive_after_seconds"] == 3.0


def test_require_str_rejects_empty_and_non_string_values() -> None:
    with pytest.raises(ConfigError, match="must be a non-empty string"):
        _require_str({}, "key", "section")
    with pytest.raises(ConfigError, match="must be a non-empty string"):
        _require_str({"key": "   "}, "key", "section")


def test_ha_url_rejects_non_ascii_and_control_characters() -> None:
    with pytest.raises(ConfigError, match="invalid characters"):
        _validate_ha_url("http://127.0.0.1:8123/á")
    with pytest.raises(ConfigError, match="invalid characters"):
        _validate_ha_url("http://127.0.0.1:8123/\x07")


def test_ha_url_rejects_invalid_port() -> None:
    with pytest.raises(ConfigError, match="invalid port"):
        _validate_ha_url("http://127.0.0.1:notaport")


class _OsProxy:
    def __init__(self, *, failing: str) -> None:
        self._failing = failing

    def __getattr__(self, name: str):
        if name == self._failing:
            def _boom(*args: object, **kwargs: object) -> None:
                raise OSError(f"{name} failed")

            return _boom
        return getattr(os, name)


def test_load_token_reports_fstat_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    monkeypatch.setattr(
        "skill_voz.config.os", _OsProxy(failing="fstat")
    )
    with pytest.raises(ConfigError, match="Cannot access token file"):
        load_token(token_file)


def test_load_token_reports_read_failure(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    monkeypatch.setattr(
        "skill_voz.config.os", _OsProxy(failing="fdopen")
    )
    with pytest.raises(ConfigError, match="Cannot read token file"):
        load_token(token_file)


class _OsWithoutOptionalFlags:
    def __init__(self, hidden: set[str], seen_flags: list[int]) -> None:
        self._hidden = hidden
        self._seen_flags = seen_flags

    def __getattr__(self, name: str):
        if name in self._hidden:
            raise AttributeError(name)
        if name == "open":
            def _open(path: object, flags: int) -> int:
                self._seen_flags.append(flags)
                return os.open(path, flags)

            return _open
        return getattr(os, name)


def test_load_token_skips_optional_open_flags_when_os_lacks_them(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    token_file = write_token_file(tmp_path)
    seen_flags: list[int] = []
    proxy = _OsWithoutOptionalFlags({"O_CLOEXEC", "O_NONBLOCK"}, seen_flags)
    monkeypatch.setattr("skill_voz.config.os", proxy)
    assert load_token(token_file) == TEST_HA_TOKEN
    assert seen_flags == [os.O_RDONLY]
