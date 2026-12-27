"""Alexa path that runs the TV YouTube script through the fake Home Assistant."""

from __future__ import annotations

import logging
from typing import Any

import pytest

from skill_voz.idiomas import textos_youtube
from skill_voz.youtube import (
    SpeakerConfig,
    YouTubeAction,
    YouTubeTvConfig,
    YoutubeError,
)

from .conftest import FakeHAState, KNOWN_DEVICE_ID, make_envelope
from .test_server import _post_signed, _start_stack, _stop_stack
from .test_youtube_tv import _API_KEY, _Search, _VIDEO_ID, _tv_config

TEXTOS = textos_youtube("es")
_SCRIPT = "script.asistente_tele_youtube"


def _youtube_action(
    search: _Search | None = None,
    *,
    api_key: str = _API_KEY,
    **config_kwargs: Any,
) -> YouTubeAction:
    action = YouTubeAction.try_create(
        _tv_config(api_key=api_key, **config_kwargs),
        searcher=search,
    )
    assert action is not None
    return action


def _speech(data: dict[str, Any]) -> str:
    return str(data["response"]["outputSpeech"]["text"])


@pytest.mark.asyncio
async def test_voice_runs_the_tv_script_with_the_video_id(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    search = _Search()
    ha_state = FakeHAState(control_state="on")
    client, ha_server, _, _ = await _start_stack(
        pki,
        ha_state=ha_state,
        youtube_action=_youtube_action(search),
    )
    try:
        caplog.set_level(logging.INFO)
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-1",
                session_id="sess-yt",
                device_id=KNOWN_DEVICE_ID,
                query="pon norte estelar en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert "Norte Estelar" in _speech(data)
        assert "en la tele" in _speech(data)
        assert search.queries == ["norte estelar"]
        assert ha_state.process_requests == []
        calls = [item["body"] for item in ha_state.aviso_requests]
        assert calls == [
            {
                "entity_id": _SCRIPT,
                "variables": {
                    "entidad": "media_player.lg_tv",
                    "video": _VIDEO_ID,
                    "salida_sonido": "bt_soundbar",
                    "volumen_minimo": 0.2,
                },
            }
        ]
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=youtube_tv_ok" in logged
        assert "query=norte estelar" in logged
        assert f"video={_VIDEO_ID}" in logged
        assert "title=Norte Estelar" in logged
        assert _API_KEY not in logged

        status, _, url_data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-url",
                session_id="sess-url",
                device_id=KNOWN_DEVICE_ID,
                query="pon https://youtu.be/dQw4w9WgXcQ en la tele",
            ),
        )
        assert status == 200 and url_data is not None
        assert "ese video en la tele" in _speech(url_data)
        assert search.queries == ["norte estelar"]
        assert ha_state.aviso_requests[-1]["body"]["variables"]["video"] == "dQw4w9WgXcQ"

        status, _, help_data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-help",
                session_id="sess-help",
                device_id=KNOWN_DEVICE_ID,
                intent_name="AMAZON.HelpIntent",
                query=None,
            ),
        )
        assert status == 200 and help_data is not None
        assert "YouTube en la tele" in _speech(help_data)
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_voice_uses_area_speaker_and_profile_wait(pki: Any) -> None:
    search = _Search()
    ha_state = FakeHAState(control_state="on")
    action = _youtube_action(
        search,
        speakers={"living": SpeakerConfig("media_player.echo_living", "Echo Living")},
        profile_wait=5,
    )
    client, ha_server, _, _ = await _start_stack(
        pki, ha_state=ha_state, youtube_action=action
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-area",
                session_id="sess-area",
                device_id=KNOWN_DEVICE_ID,
                query="pon norte estelar en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert ha_state.aviso_requests[-1]["body"]["variables"] == {
            "entidad": "media_player.lg_tv",
            "video": _VIDEO_ID,
            "salida_sonido": "bt_soundbar",
            "volumen_minimo": 0.2,
            "altavoz": "media_player.echo_living",
            "altavoz_fuente": "Echo Living",
            "espera_perfil": 5,
        }
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_phrases_without_youtube_still_go_to_control_and_disabled_skips_tv(
    pki: Any,
) -> None:
    search = _Search()
    ha_state = FakeHAState(control_state="on")
    client, ha_server, _, _ = await _start_stack(
        pki,
        ha_state=ha_state,
        youtube_action=_youtube_action(search),
    )
    try:
        for request_id, query in (
            ("yt-light", "prende la luz"),
            ("yt-bare-tv", "pon norte estelar en la tele"),
            ("yt-compound", "apaga la luz y pon un video de trigun en la tele"),
        ):
            status, _, _ = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id=request_id,
                    session_id=f"sess-{request_id}",
                    device_id=KNOWN_DEVICE_ID,
                    query=query,
                ),
            )
            assert status == 200
            assert search.queries == []
            assert ha_state.aviso_requests == []
            assert (
                ha_state.process_requests[-1]["body"]["agent_id"]
                == "conversation.jarvis_control"
            )

        ha_state.control_state = "off"
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-off",
                session_id="sess-off",
                device_id=KNOWN_DEVICE_ID,
                query="pon norte estelar en youtube",
            ),
        )
        assert status == 200
        assert search.queries == []
        assert ha_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_chat"
    finally:
        await _stop_stack(client, ha_server)

    disabled, disabled_ha, disabled_state, _ = await _start_stack(
        pki, ha_state=FakeHAState(control_state="on")
    )
    try:
        status, _, _ = await _post_signed(
            disabled,
            pki,
            make_envelope(
                request_id="yt-disabled",
                session_id="sess-disabled",
                device_id=KNOWN_DEVICE_ID,
                query="pon norte estelar en youtube",
            ),
        )
        assert status == 200
        assert disabled_state.aviso_requests == []
        assert (
            disabled_state.process_requests[-1]["body"]["agent_id"] == "conversation.jarvis_control"
        )
    finally:
        await _stop_stack(disabled, disabled_ha)


@pytest.mark.asyncio
async def test_missing_key_no_result_search_failure_and_launch_failure(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.INFO)
    client, ha_server, ha_state, _ = await _start_stack(
        pki,
        ha_state=FakeHAState(control_state="on"),
        youtube_action=_youtube_action(api_key=""),
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-nokey",
                session_id="sess-nokey",
                device_id=KNOWN_DEVICE_ID,
                query="pon canción rara en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert _speech(data) == TEXTOS.no_key
        assert ha_state.aviso_requests == []
    finally:
        await _stop_stack(client, ha_server)

    search = _Search(miss=True)
    client, ha_server, ha_state, _ = await _start_stack(
        pki,
        ha_state=FakeHAState(control_state="on"),
        youtube_action=_youtube_action(search),
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-none",
                session_id="sess-none",
                device_id=KNOWN_DEVICE_ID,
                query="pon nada raro en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert _speech(data) == TEXTOS.no_result
        assert ha_state.aviso_requests == []
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=youtube_tv_no_result" in logged
        assert "query=nada raro" in logged

        search.error = YoutubeError("timeout")
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-slow",
                session_id="sess-slow",
                device_id=KNOWN_DEVICE_ID,
                query="pon otra cosa en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert _speech(data) == TEXTOS.search_fail
    finally:
        await _stop_stack(client, ha_server)

    failing = FakeHAState(control_state="on")
    failing.aviso_status = 500
    client, ha_server, _, _ = await _start_stack(
        pki,
        ha_state=failing,
        youtube_action=_youtube_action(_Search()),
    )
    try:
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-fail",
                session_id="sess-fail",
                device_id=KNOWN_DEVICE_ID,
                query="pon norte estelar en youtube",
            ),
        )
        assert status == 200 and data is not None
        assert _speech(data) == TEXTOS.launch_fail
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_voice_corrects_a_misheard_favourite_and_logs_the_original(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    search = _Search()
    config = YouTubeTvConfig(
        enabled=True,
        sound_output="bt_soundbar",
        api_key=_API_KEY,
        favorites=("Trivun", "Norte Estelar"),
    )
    action = YouTubeAction.try_create(config, searcher=search)
    assert action is not None
    client, ha_server, ha_state, _ = await _start_stack(
        pki,
        ha_state=FakeHAState(control_state="on"),
        youtube_action=action,
    )
    try:
        caplog.set_level(logging.INFO)
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-fav",
                session_id="sess-fav",
                device_id=KNOWN_DEVICE_ID,
                query="a jarvis que ponga 1 video de tribu en la tele",
            ),
        )
        assert status == 200 and data is not None
        assert search.queries == ["Trivun"]
        assert ha_state.aviso_requests[-1]["body"]["variables"]["video"] == _VIDEO_ID
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=youtube_tv_ok" in logged
        assert "query=Trivun" in logged
        assert "corrected_from=tribu" in logged
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_voice_asks_which_video_when_none_was_named(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    search = _Search()
    client, ha_server, ha_state, _ = await _start_stack(
        pki,
        ha_state=FakeHAState(control_state="on"),
        youtube_action=_youtube_action(search),
    )
    try:
        caplog.set_level(logging.INFO)
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="yt-empty",
                session_id="sess-empty",
                device_id=KNOWN_DEVICE_ID,
                query="ponga 1 video de",
            ),
        )
        assert status == 200 and data is not None
        assert _speech(data) == TEXTOS.no_query
        assert data["response"]["shouldEndSession"] is False
        assert search.queries == []
        assert ha_state.process_requests == []
        assert ha_state.aviso_requests == []
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=youtube_tv_no_query" in logged
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_voice_returns_sound_without_the_model_and_uses_the_area_speaker(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    search = _Search()
    ha_state = FakeHAState(control_state="on")
    action = _youtube_action(
        search,
        speakers={"living": SpeakerConfig("media_player.parlante_living", "Parlante Living")},
    )
    client, ha_server, _, _ = await _start_stack(
        pki, ha_state=ha_state, youtube_action=action
    )
    try:
        caplog.set_level(logging.INFO)
        for request_id, query in (
            ("son-1", "vuelve el sonido a la tele"),
            ("son-2", "que suene en la tele"),
            ("son-3", "desconecta el parlante"),
        ):
            status, _, data = await _post_signed(
                client,
                pki,
                make_envelope(
                    request_id=request_id,
                    session_id=f"sess-{request_id}",
                    device_id=KNOWN_DEVICE_ID,
                    query=query,
                ),
            )
            assert status == 200 and data is not None
            assert _speech(data) == TEXTOS.sonido_listo
            assert search.queries == []
            assert ha_state.process_requests == []
            assert ha_state.aviso_requests[-1]["body"] == {
                "entity_id": "script.asistente_tele_sonido",
                "variables": {
                    "entidad": "media_player.lg_tv",
                    "altavoz": "media_player.parlante_living",
                },
            }
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=sonido_tv_ok" in logged

        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="son-none",
                session_id="sess-son-none",
                device_id=KNOWN_DEVICE_ID,
                query="sube el volumen de la tele",
            ),
        )
        assert status == 200
        assert (
            ha_state.process_requests[-1]["body"]["agent_id"]
            == "conversation.jarvis_control"
        )
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_voice_connects_a_named_speaker_and_plays_on_it_without_the_model(
    pki: Any, caplog: pytest.LogCaptureFixture
) -> None:
    search = _Search()
    ha_state = FakeHAState(control_state="on")
    action = _youtube_action(
        search,
        speakers={
            "living": SpeakerConfig(
                "media_player.parlante_living", "Parlante Living", names=("terraza",)
            )
        },
    )
    client, ha_server, _, _ = await _start_stack(
        pki, ha_state=ha_state, youtube_action=action
    )
    try:
        caplog.set_level(logging.INFO)
        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="con-1",
                session_id="sess-con-1",
                device_id=KNOWN_DEVICE_ID,
                query="conecta la tele al alexa del terraza",
            ),
        )
        assert status == 200 and data is not None
        assert "terraza" in _speech(data)
        assert ha_state.process_requests == []
        assert ha_state.aviso_requests[-1]["body"] == {
            "entity_id": "script.asistente_tele_conectar",
            "variables": {
                "entidad": "media_player.lg_tv",
                "altavoz": "media_player.parlante_living",
                "altavoz_fuente": "Parlante Living",
                "salida_sonido": "bt_soundbar",
                "volumen_minimo": 0.2,
            },
        }
        logged = "\n".join(record.getMessage() for record in caplog.records)
        assert "outcome=conectar_tv_ok" in logged

        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="con-2",
                session_id="sess-con-2",
                device_id=KNOWN_DEVICE_ID,
                query=(
                    "conecta la tele al alexa del terraza y "
                    "reproduce norte estelar en youtube"
                ),
            ),
        )
        assert status == 200 and data is not None
        assert ha_state.aviso_requests[-1]["body"]["entity_id"] == _SCRIPT
        assert ha_state.aviso_requests[-1]["body"]["variables"]["altavoz"] == (
            "media_player.parlante_living"
        )
        assert search.queries == ["norte estelar"]

        status, _, data = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="con-3",
                session_id="sess-con-3",
                device_id=KNOWN_DEVICE_ID,
                query="reproduce norte estelar en youtube en el alexa del patio",
            ),
        )
        assert status == 200 and data is not None
        assert "patio" in _speech(data) and "living" in _speech(data)
        assert "terraza" in _speech(data)
        assert search.queries == ["norte estelar"]
        assert len(ha_state.aviso_requests) == 2
    finally:
        await _stop_stack(client, ha_server)


@pytest.mark.asyncio
async def test_sonido_phrases_go_to_chat_when_control_is_off_or_youtube_is_disabled(
    pki: Any,
) -> None:
    ha_state = FakeHAState(control_state="off")
    client, ha_server, _, _ = await _start_stack(
        pki,
        ha_state=ha_state,
        youtube_action=_youtube_action(_Search()),
    )
    try:
        status, _, _ = await _post_signed(
            client,
            pki,
            make_envelope(
                request_id="son-off",
                session_id="sess-son-off",
                device_id=KNOWN_DEVICE_ID,
                query="vuelve el sonido a la tele",
            ),
        )
        assert status == 200
        assert ha_state.aviso_requests == []
        assert (
            ha_state.process_requests[-1]["body"]["agent_id"]
            == "conversation.jarvis_chat"
        )
    finally:
        await _stop_stack(client, ha_server)

    disabled, disabled_ha, disabled_state, _ = await _start_stack(
        pki, ha_state=FakeHAState(control_state="on")
    )
    try:
        status, _, _ = await _post_signed(
            disabled,
            pki,
            make_envelope(
                request_id="son-disabled",
                session_id="sess-son-disabled",
                device_id=KNOWN_DEVICE_ID,
                query="vuelve el sonido a la tele",
            ),
        )
        assert status == 200
        assert disabled_state.aviso_requests == []
        assert (
            disabled_state.process_requests[-1]["body"]["agent_id"]
            == "conversation.jarvis_control"
        )
    finally:
        await _stop_stack(disabled, disabled_ha)
