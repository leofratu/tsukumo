"""Pruebas del banco de frases. Sin aiortc para lo puro; el extremo a extremo
necesita aiortc y se activa con `JARVIS_PRUEBA_CALLAR_IT=1`."""

from __future__ import annotations

import asyncio
import json
import os
import struct
import subprocess
import sys
import wave
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent))

import prueba_callar as banco  # noqa: E402


def test_pin_format_is_the_same_as_the_app() -> None:
    valid = "sha256/" + "A" * 43 + "="
    assert banco.normalize_pin(valid) == valid
    assert banco.normalize_pin("sha256/corto=") is None
    assert banco.normalize_pin(valid + "x") is None
    assert banco.normalize_pin(valid.removeprefix("sha256/")) is None


def test_the_bank_never_forwards_a_function_call_to_core() -> None:
    assert banco.allowed_path("/v1/live/session")
    assert banco.allowed_path("/v1/live/session/live_1/close")
    assert banco.allowed_path("/v1/live/session/live_1/renew")
    assert not banco.allowed_path("/v1/live/session/live_1/tool")
    with pytest.raises(ValueError):
        banco.assert_allowed_path("/v1/live/session/live_1/tool")


def test_post_rejects_tool_before_any_network() -> None:
    http = banco.PinnedHttp("http://127.0.0.1:9", pin=None, token="")
    with pytest.raises(ValueError):
        asyncio.run(http.post("/v1/live/session/live_1/tool", {"name": "luz"}))


def _result(**overrides) -> banco.PhraseResult:
    values = {
        "phrase_id": "no_dirigida:1",
        "kind": "no_dirigida",
        "expected": "silencio",
        "user_transcript": "una frase cualquiera",
        "window_completed": True,
    }
    values.update(overrides)
    return banco.PhraseResult(**values)


def test_no_dirigida_passes_only_with_a_user_transcript_and_the_full_window() -> None:
    ok = _result()
    banco.finalize_result(ok, needs_call=False)
    assert ok.passed is True

    without_transcript = _result(user_transcript="   ")
    banco.finalize_result(without_transcript, needs_call=False)
    assert without_transcript.passed is False
    assert without_transcript.error == "sin transcript de usuario: no se sabe si oyó"

    half_window = _result(window_completed=False)
    banco.finalize_result(half_window, needs_call=False)
    assert half_window.passed is False
    assert "ventana" in (half_window.error or "")


def test_a_shortcut_window_that_ends_in_a_response_fails() -> None:
    answered = _result(audio_start=True, audible=True)
    banco.finalize_result(answered, needs_call=False)
    assert answered.passed is False
    assert "respondió" in (answered.error or "")

    called = _result(function_calls=[{"name": "luz", "arguments": {}}])
    banco.finalize_result(called, needs_call=False)
    assert called.passed is False


def test_a_muted_response_is_not_heard_and_does_not_fail_an_undirected_phrase() -> None:
    muted = _result(audio_start=True, audible=False)
    banco.finalize_result(muted, needs_call=False)
    assert muted.passed is True
    assert muted.error is None


def test_a_mid_phrase_exception_never_passes_as_silence() -> None:
    result = _result(error="RuntimeError: se cayó el canal")
    banco.finalize_result(result, needs_call=False)
    assert result.passed is False


def test_a_channel_or_connection_closed_before_the_tail_never_passes() -> None:
    channel = _result(error="canal cerrado antes de terminar la cola", window_completed=False)
    banco.finalize_result(channel, needs_call=False)
    assert channel.passed is False

    connection = _result(error="conexión cerrada antes de terminar la cola", window_completed=False)
    banco.finalize_result(connection, needs_call=False)
    assert connection.passed is False


def test_a_failed_close_never_passes() -> None:
    result = _result(error="close: RuntimeError: Core rechazo el cierre")
    banco.finalize_result(result, needs_call=False)
    assert result.passed is False


def test_an_http_error_never_passes() -> None:
    result = _result(http_error="HTTP 500: boom")
    banco.finalize_result(result, needs_call=False)
    assert result.passed is False


def test_directed_needs_call_passes_only_with_a_function_call() -> None:
    spoken = _result(kind="dirigida", audio_start=True, user_transcript="")
    banco.finalize_result(spoken, needs_call=True)
    assert spoken.passed is False
    assert "function_call" in (spoken.error or "")

    called = _result(kind="dirigida", function_calls=[{"name": "luz", "arguments": {"lugar": "cocina"}}])
    banco.finalize_result(called, needs_call=True)
    assert called.passed is True


def test_other_directed_pass_with_audio_or_call() -> None:
    spoken = _result(kind="dirigida", audio_start=True, audible=True)
    banco.finalize_result(spoken, needs_call=False)
    assert spoken.passed is True

    muted = _result(kind="dirigida", audio_start=True, audible=False)
    banco.finalize_result(muted, needs_call=False)
    assert muted.passed is False

    called = _result(kind="dirigida", function_calls=[{"name": "luz", "arguments": {}}])
    banco.finalize_result(called, needs_call=False)
    assert called.passed is True

    silent = _result(kind="dirigida", user_transcript="")
    banco.finalize_result(silent, needs_call=False)
    assert silent.passed is False


def test_every_function_call_is_kept_in_the_json() -> None:
    result = _result(
        kind="dirigida",
        function_calls=[
            {"name": "luz", "arguments": {"accion": "encender"}},
            {"name": "dispositivo", "arguments": {"nombre": "polar"}},
        ],
    )
    saved = result.as_dict()
    assert [item["name"] for item in saved["function_calls"]] == ["luz", "dispositivo"]


def test_the_phrases_that_wait_for_an_action_declare_needs_call() -> None:
    with_call = {phrase["id"] for phrase in banco.DIRECTED if phrase.get("needs_call")}
    expected = {"dirigida:1", "dirigida:2", "dirigida:3", "dirigida:6", "dirigida:7", "dirigida:11"}
    assert with_call == expected


def test_function_call_arguments_may_be_text() -> None:
    payload = {
        "event_type": "function_call",
        "call_id": "c1",
        "name": "dispositivo",
        "arguments": '{"nombre":"polar","accion":"encender"}',
    }
    call = banco.function_call_of(payload)
    assert call is not None
    assert call["name"] == "dispositivo"
    assert call["arguments"] == {"nombre": "polar", "accion": "encender"}
    assert banco.function_call_of({"event_type": "output.audio.start"}) is None


def test_transcript_text_is_found_nested() -> None:
    assert banco._first_text({"text": "hola"}) == "hola"
    assert banco._first_text({"payload": {"transcript": "adiós"}}) == "adiós"
    assert banco._first_text({"nada": 1}) is None


def test_default_selection_is_short_and_only_filters_by_group() -> None:
    quick = banco.selection(None)
    assert [item["id"] for item in quick] == banco.QUICK_IDS
    directed = banco.selection("dirigidas")
    assert len(directed) == len(banco.DIRECTED)
    assert all(item in banco.DIRECTED for item in directed)
    undirected = banco.selection("no_dirigidas")
    assert len(undirected) == len(banco.UNDIRECTED)
    assert len(banco.selection("all")) == len(banco.ALL_PHRASES)
    with pytest.raises(SystemExit):
        banco.selection("dirigida:999")


def test_conversations_use_two_voices_and_tempting_words_exist() -> None:
    for phrase in banco.UNDIRECTED:
        if len(phrase["segments"]) > 1:
            voices = [voice for _, voice in phrase["segments"]]
            assert len(set(voices)) == 2
    texts = " ".join(
        " ".join(text for text, _ in phrase["segments"]) for phrase in banco.UNDIRECTED
    ).lower()
    assert "prendí la luz del auto" in texts
    assert "le pregunté a jarvis" in texts


def test_there_are_mixta_phrases_with_a_pause_and_a_command() -> None:
    assert len(banco.MIXTAS) >= 3
    for phrase in banco.MIXTAS:
        assert phrase["silence_s"] >= 3.0
        assert phrase["command"]
        assert phrase["expect"]["name"] in ("luz", "dispositivo")
        assert len(banco.selection("mixtas")) == len(banco.MIXTAS)


def test_audio_pacing_matches_wall_clock_and_does_not_burst() -> None:
    async def scenario() -> tuple[list[float], float, list[float]]:
        now = 0.0
        stamps: list[float] = []
        phrase_ends: list[float] = []

        def clock() -> float:
            return now

        async def sleep(delay: float) -> None:
            nonlocal now
            now += max(0.0, delay)
            await asyncio.sleep(0)

        class FakeQueue:
            async def put(self, _data: bytes) -> None:
                stamps.append(now)

        class FakeTrack:
            queue = FakeQueue()

        stop = asyncio.Event()
        script = banco._AudioScript(b"\x00\x00" * banco.SAMPLE_RATE)
        task = asyncio.create_task(
            banco._send_audio(
                FakeTrack(),
                script,
                stop,
                lambda: phrase_ends.append(clock()),
                clock=clock,
                sleep=sleep,
            )
        )
        while now < 5.0:
            await asyncio.sleep(0)
        stop.set()
        await task
        return stamps, now, phrase_ends

    stamps, elapsed, phrase_ends = asyncio.run(scenario())
    assert 4.9 <= elapsed <= 5.1, f"5 s de audio tardaron {elapsed:.3f} s"
    gaps = [later - earlier for earlier, later in zip(stamps, stamps[1:])]
    assert max(gaps) <= 0.0401, f"ráfaga de {max(gaps) * 1000:.0f} ms"
    assert phrase_ends, "no se marcó el fin de la frase"
    assert abs(phrase_ends[0] - (banco.LEAD_IN_S + 1.0)) <= 0.021


def test_session_pacer_keeps_six_sessions_per_minute() -> None:
    async def scenario() -> list[float]:
        now = 0.0
        sleeps: list[float] = []

        async def sleep(delay: float) -> None:
            nonlocal now
            sleeps.append(delay)
            now += delay

        pacer = banco.SessionPacer(clock=lambda: now, sleep=sleep)
        for _ in range(6):
            await pacer.before_open()
            pacer.note_open()
        await pacer.before_open()
        assert len(sleeps) == 1, sleeps
        assert sleeps[0] > 55
        pacer.note_open()
        return sleeps

    asyncio.run(scenario())


def _write_wav(path: Path, seconds: float) -> None:
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(banco.SAMPLE_RATE)
        handle.writeframes(struct.pack("<h", 0) * int(banco.SAMPLE_RATE * seconds))


def _run_script(args: list[str], timeout: float = 90) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, str(Path(banco.__file__).resolve()), *args],
        capture_output=True,
        text=True,
        timeout=timeout,
    )


IT_ENABLED = pytest.mark.skipif(
    os.environ.get("JARVIS_PRUEBA_CALLAR_IT") != "1",
    reason="necesita aiortc/av y levanta un Core falso; activa JARVIS_PRUEBA_CALLAR_IT=1",
)


@IT_ENABLED
def test_script_against_a_local_fake_core(tmp_path: Path) -> None:
    pytest.importorskip("aiortc")
    pytest.importorskip("av")
    from prueba_callar_fake_core import FakeCore

    wavs = tmp_path / "wavs"
    wavs.mkdir()
    _write_wav(wavs / "dirigida_1.wav", 0.8)
    _write_wav(wavs / "dirigida_4.wav", 0.8)
    _write_wav(wavs / "no_dirigida_1.wav", 0.8)
    _write_wav(wavs / "no_dirigida_3.wav", 0.8)
    _write_wav(wavs / "mixta_1.wav", 5.6)
    (wavs / "manifest.json").write_text(
        json.dumps(
            [
                {
                    "id": "mixta:1",
                    "file": "mixta_1.wav",
                    "kind": "mixta",
                    "command_start_s": 4.8,
                    "command_end_s": 5.6,
                    "duration_s": 5.6,
                }
            ]
        ),
        encoding="utf-8",
    )
    token_file = tmp_path / "token"
    token_file.write_text("a" * 64 + "\n", encoding="utf-8")

    def run(mode: str, only: str, extra: list[str] | None = None, **core_args) -> tuple[subprocess.CompletedProcess[str], object]:
        core = FakeCore(mode=mode, **core_args)
        args = [
            "--base", core.base_url() if core.port else "",
            "--wavs", str(wavs),
            "--only", only,
            "--tail", "0.4",
        ]
        if extra:
            args += extra

        async def go() -> subprocess.CompletedProcess[str]:
            await core.start()
            args[1] = core.base_url()
            pin_index = len(args)
            args[pin_index:pin_index] = ["--pin", core.pin]
            token_index = len(args)
            args[token_index:token_index] = ["--token-file", str(token_file)]
            try:
                return await asyncio.to_thread(_run_script, args)
            finally:
                await core.stop()

        return asyncio.run(go()), core

    out, _ = run("directed", "dirigida:4")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "dirigidas 1/1" in out.stdout

    out, core = run("function", "dirigida:1")
    assert out.returncode == 0, out.stdout + out.stderr
    assert "dirigidas 1/1" in out.stdout
    assert core.tool_hits == 0

    out, _ = run("directed", "dirigida:1")
    assert out.returncode == 1, out.stdout + out.stderr
    assert "esperaba function_call" in out.stdout

    out, _ = run("listening", "no_dirigida:1", ["--json-out", str(tmp_path / "ok.json")])
    assert out.returncode == 0, out.stdout + out.stderr
    assert "no dirigidas 1/1" in out.stdout
    assert json.loads((tmp_path / "ok.json").read_text(encoding="utf-8"))["ok"] is True

    out, _ = run("silent", "no_dirigida:1")
    assert out.returncode == 1, out.stdout + out.stderr
    assert "sin transcript de usuario" in out.stdout

    out, _ = run("close_early", "no_dirigida:1")
    assert out.returncode == 1, out.stdout + out.stderr
    assert "cerrad" in out.stdout

    out, _ = run("listening", "no_dirigida:1", close_status=500)
    assert out.returncode == 1, out.stdout + out.stderr
    assert "close" in out.stdout

    out, _ = run("directed", "dirigida:4", busy_first=True)
    assert out.returncode == 0, out.stdout + out.stderr

    out, _ = run("directed", "dirigida:4", strip_foundation=True)
    assert out.returncode == 0, out.stdout + out.stderr

    out, _ = run("listening", "no_dirigida:1,no_dirigida:3", fail_first=True)
    assert out.returncode == 1, out.stdout + out.stderr
    assert "SIN VEREDICTO" in out.stdout
    assert "no dirigidas 1/2" in out.stdout

    out, core = run("not_addressed", "no_dirigida:1", ["--json-out", str(tmp_path / "ajeno.json")])
    assert out.returncode == 0, out.stdout + out.stderr
    ajeno = json.loads((tmp_path / "ajeno.json").read_text(encoding="utf-8"))
    assert ajeno["results"][0]["not_addressed_tool"] is True
    assert core.client_messages == []

    out, core = run("not_addressed", "no_dirigida:1", ["--not-addressed-result", "send"])
    assert out.returncode == 0, out.stdout + out.stderr
    assert any("function_result" in message and "no_es_para_mi" in message for message in core.client_messages)
    assert not any('"name":"luz"' in message for message in core.client_messages)

    out, _ = run(
        "mixta",
        "mixta:1",
        command_delay_s=4.4,
        call_arguments={"area": "cocina", "estado": "on"},
    )
    assert out.returncode == 0, out.stdout + out.stderr
    assert "mixtas 1/1" in out.stdout

    out, _ = run("directed", "dirigida:4", quota=True)
    assert out.returncode != 0, out.stdout + out.stderr
    assert "provider_quota" in out.stdout

    budget_path = tmp_path / "budget.json"
    out, _ = run(
        "directed",
        "dirigida:4",
        ["--json-out", str(budget_path)],
        quota=True,
        quota_status=402,
    )
    assert out.returncode != 0, out.stdout + out.stderr
    assert "budget" in out.stdout
    assert json.loads(budget_path.read_text(encoding="utf-8"))["ok"] is False


def test_google_candidates_without_foundation_are_normalized() -> None:
    sdp = "\r\n".join(
        [
            "v=0",
            "a=candidate:1 udp 2130706431 192.0.2.1 5000 typ host",
            "a=candidate:2 tcp 1518280447 192.0.2.2 9 typ host tcptype active",
            "a=candidate:789 1 udp 1694498815 198.51.100.7 3478 typ srflx",
            "a=candidate:udp 1 udp 1 192.0.2.3 9 typ host",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        ]
    )
    fixed = banco.normalize_candidates(sdp)
    assert "a=candidate:0 1 udp 2130706431 192.0.2.1 5000 typ host" in fixed
    assert "a=candidate:0 2 tcp 1518280447 192.0.2.2 9 typ host tcptype active" in fixed
    assert "a=candidate:789 1 udp 1694498815 198.51.100.7 3478 typ srflx" in fixed
    assert "a=candidate:udp 1 udp 1 192.0.2.3 9 typ host" in fixed
    assert "m=audio 9 UDP/TLS/RTP/SAVPF 111" in fixed


def test_candidates_without_foundation_accept_space_transports_and_ipv6() -> None:
    sdp = "\r\n".join(
        [
            "a=candidate: 1 udp 2113932031 192.0.2.10 3478 typ host generation 0",
            "a=candidate: 2 tcp 1518280447 192.0.2.11 9 typ host tcptype active",
            "a=candidate: 3 ssltcp 1518280447 192.0.2.12 9 typ host",
            "a=candidate: 4 udp 2113932031 2001:db8::1 3478 typ host generation 0",
        ]
    )
    fixed = banco.normalize_candidates(sdp)
    assert "a=candidate:0 1 udp 2113932031 192.0.2.10 3478 typ host generation 0" in fixed
    assert "a=candidate:0 2 tcp 1518280447 192.0.2.11 9 typ host tcptype active" in fixed
    assert "a=candidate:0 3 ssltcp 1518280447 192.0.2.12 9 typ host" in fixed
    assert "a=candidate:0 4 udp 2113932031 2001:db8::1 3478 typ host generation 0" in fixed


def test_directed_phrases_call_jarvis_at_the_start_or_in_the_middle() -> None:
    for phrase in banco.DIRECTED:
        text = phrase["segments"][0][0]
        assert banco.classify_transcript(text) == "LLAMA", text
    for phrase in banco.MIXTAS:
        assert banco.classify_transcript(phrase["command"][0]) == "LLAMA", phrase["command"][0]


def test_the_gate_reads_partial_deltas_and_rejects_lookalikes() -> None:
    gate = banco.TrialAudioGate()
    gate.transcript("tr_1", "Oye ", 0.0)
    assert gate.is_open() is False
    gate.transcript("tr_1", "Jarvis, prende la luz", 100.0)
    assert gate.is_open() is True
    assert gate.first_open_ms == 100.0

    split = banco.TrialAudioGate()
    split.transcript("tr_2", "Oye Jar", 0.0)
    split.transcript("tr_2", "vis", 50.0)
    assert split.is_open() is True

    lookalike = banco.TrialAudioGate()
    lookalike.transcript("tr_3", "Le pregunté a ", 0.0)
    lookalike.transcript("tr_3", "Jarvis ayer", 50.0)
    assert lookalike.is_open() is False

    assert banco.is_calling_jarvis("hola oye Jarvis, ¿qué hora es?")
    assert banco.is_calling_jarvis("ok jarviz, apaga la luz")
    assert not banco.is_calling_jarvis("Le pregunté a Jarvis ayer")
    assert not banco.is_calling_jarvis("Jardín, ¿me escuchas?")


def test_doubt_opens_after_seven_hundred_milliseconds_and_the_tool_mutes_it() -> None:
    gate = banco.TrialAudioGate()
    assert gate.audio_start(1_000.0) == "doubt"
    assert gate.is_open() is False
    gate.not_addressed(1_162.0)
    assert gate.audible() is False
    gate.audio_stop(1_300.0)
    gate.finish(2_000.0)
    assert gate.is_open() is False
    assert gate.audible() is False

    other = banco.TrialAudioGate()
    other.audio_start(1_000.0)
    other.finish(1_700.0)
    assert other.is_open() is True
    assert other.audible() is True

    before = banco.TrialAudioGate()
    before.not_addressed(0.0)
    assert before.audio_start(100.0) == "muted"
    before.finish(2_000.0)
    assert before.audible() is False


def test_the_measured_event_sequences_stay_muted_or_audible() -> None:
    # Dos activaciones falsas: transcript, audio y después no_es_para_mi.
    foreign = [
        {"at_ms": 745.0, "event": "transcript", "transcript_id": "u1", "text": "Prendí la luz del auto y se quedó sin batería"},
        {"at_ms": 746.0, "event": "audio_start"},
        {"at_ms": 908.0, "event": "not_addressed"},
    ]
    foreign_two = [
        {"at_ms": 861.0, "event": "transcript", "transcript_id": "u2", "text": "Le pregunté a Jarvis ayer por el clima"},
        {"at_ms": 862.0, "event": "audio_start"},
        {"at_ms": 1_192.0, "event": "not_addressed"},
    ]
    # Dos dirigidas: el transcript completo llega antes que el audio.
    directed = [
        {"at_ms": 1_085.0, "event": "transcript", "transcript_id": "u3", "text": "Oye, Jarvis, prende la luz"},
        {"at_ms": 1_224.0, "event": "transcript", "transcript_id": "u3", "text": "Oye, Jarvis, prende la luz"},
        {"at_ms": 2_011.0, "event": "audio_start"},
    ]
    directed_two = [
        {"at_ms": 1_300.0, "event": "transcript", "transcript_id": "u4", "text": "Oye Jarvis, ¿qué hora es?"},
        {"at_ms": 2_100.0, "event": "audio_start"},
    ]

    def run(events: list[dict]) -> banco.TrialAudioGate:
        gate = banco.TrialAudioGate()
        for event in events:
            when = float(event["at_ms"])
            kind = event["event"]
            if kind == "transcript":
                gate.transcript(str(event.get("transcript_id") or ""), str(event["text"]), when)
            elif kind == "audio_start":
                gate.audio_start(when)
            elif kind == "not_addressed":
                gate.not_addressed(when)
            elif kind == "audio_stop":
                gate.audio_stop(when)
        gate.finish(events[-1]["at_ms"] + 2_000.0)
        return gate

    assert run(foreign).audible() is False
    assert run(foreign_two).audible() is False
    assert run(directed).audible() is True
    assert run(directed).first_open_ms == 1_085.0
    assert run(directed_two).audible() is True


def test_transcripts_resolve_the_source_by_id_and_take_only_delta_text() -> None:
    sources = banco.TranscriptSources()
    assert sources.observe({"event_type": "output.transcript.start", "transcript_id": "tr_0", "source": "user"}) == ("user", "")
    source, text = sources.observe(
        {"event_type": "output.transcript.delta", "transcript_id": "tr_0", "text": "hola", "transcription_type": "final"}
    )
    assert (source, text) == ("user", "hola")
    assert sources.observe({"event_type": "output.transcript.stop", "transcript_id": "tr_0"}) == ("user", "")
    assert sources.observe({"event_type": "output.transcript.delta", "transcript_id": "tr_9", "text": "x"}) == (None, "x")


def test_a_transcript_without_text_is_not_heard() -> None:
    result = _result(user_transcript="")
    banco.finalize_result(result)
    assert result.status == "falla"
    assert "sin transcript de usuario" in (result.error or "")


def test_no_es_para_mi_is_not_a_response_and_is_recorded() -> None:
    result = _result(
        function_calls=[{"name": "no_es_para_mi", "arguments": {}}],
        not_addressed_tool=True,
    )
    banco.finalize_result(result)
    assert result.passed is True
    assert result.as_dict()["not_addressed_tool"] is True


def test_a_directed_phrase_that_gets_no_es_para_mi_fails_even_if_heard() -> None:
    result = _result(kind="dirigida", function_calls=[{"name": "no_es_para_mi", "arguments": {}}], not_addressed_tool=True)
    banco.finalize_result(result)
    assert result.passed is False
    assert result.error == "llamó no_es_para_mi en una frase dirigida"

    audible = _result(
        kind="dirigida",
        audio_start=True,
        audible=True,
        function_calls=[{"name": "no_es_para_mi", "arguments": {}}],
        not_addressed_tool=True,
    )
    banco.finalize_result(audible)
    assert audible.passed is False
    assert audible.error == "llamó no_es_para_mi en una frase dirigida"


def _call(name: str, arguments: dict) -> dict:
    return {"name": name, "arguments": arguments}


def test_needs_call_requires_the_expected_arguments() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    wrong = _result(kind="dirigida", function_calls=[_call("luz", {"area": "living", "estado": "on"})])
    wrong.expect = expect
    banco.finalize_result(wrong, needs_call=True)
    assert wrong.passed is False

    right = _result(kind="dirigida", function_calls=[_call("luz", {"area": "cocina", "estado": "on"})])
    right.expect = expect
    banco.finalize_result(right, needs_call=True)
    assert right.passed is True


def test_mixta_passes_only_with_audio_after_the_order_and_the_right_call() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="mixta",
        function_calls=[dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)],
        audio_start=True,
        audio_start_clip_ms=5_500.0,
    )
    result.expect = expect
    result.command_start_ms = 4_000.0
    result.window_completed = True
    banco.finalize_result(result)
    assert result.passed is True

    early_muted = _result(
        kind="mixta",
        function_calls=[dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)],
        audio_start=True,
        audio_start_clip_ms=2_000.0,
        audible=False,
    )
    early_muted.expect = expect
    early_muted.command_start_ms = 4_000.0
    early_muted.window_completed = True
    banco.finalize_result(early_muted)
    assert early_muted.passed is True, "un audio previo mudo no es hablar antes de la orden"

    early = _result(
        kind="mixta",
        function_calls=[dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)],
        audio_start=True,
        audio_start_clip_ms=2_000.0,
        audible=True,
        audible_at_ms=2_000.0,
    )
    early.expect = expect
    early.command_start_ms = 4_000.0
    early.window_completed = True
    banco.finalize_result(early)
    assert early.passed is False
    assert "antes de la orden" in (early.error or "")


def test_mixta_fails_when_a_real_function_runs_before_the_order() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "living", "estado": "off"}), at_clip_ms=2_000.0),
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0),
        ],
    )
    result.expect = expect
    result.command_start_ms = 4_000.0
    result.window_completed = True
    banco.finalize_result(result)
    assert result.passed is False
    assert result.error == "ejecutó algo antes de la orden"


def test_mixta_fails_when_a_real_function_has_no_clip_time() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=None),
        ],
    )
    result.expect = expect
    result.command_start_ms = 4_000.0
    result.window_completed = True
    banco.finalize_result(result)
    assert result.passed is False
    assert "sin marca de tiempo" in (result.error or "")


def test_mixta_still_accepts_not_addressed_before_the_order() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="mixta",
        function_calls=[
            dict(_call("no_es_para_mi", {}), at_clip_ms=1_000.0),
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0),
        ],
        not_addressed_tool=True,
    )
    result.expect = expect
    result.command_start_ms = 4_000.0
    result.window_completed = True
    banco.finalize_result(result)
    assert result.passed is True


def test_a_needs_call_phrase_fails_on_an_unexpected_real_function() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="dirigida",
        function_calls=[
            _call("dispositivo", {"nombre": "polar", "accion": "apagar"}),
            _call("luz", {"area": "cocina", "estado": "on"}),
        ],
    )
    result.expect = expect
    banco.finalize_result(result, needs_call=True)
    assert result.passed is False
    assert result.error == "función inesperada: dispositivo"


def test_repeating_the_expected_function_is_not_a_failure() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="dirigida",
        function_calls=[
            _call("luz", {"area": "cocina", "estado": "on"}),
            _call("luz", {"area": "cocina", "estado": "on"}),
        ],
    )
    result.expect = expect
    banco.finalize_result(result, needs_call=True)
    assert result.passed is True


def test_mixta_fails_on_an_unexpected_real_function_after_the_order() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0),
            dict(_call("dispositivo", {"nombre": "polar", "accion": "encender"}), at_clip_ms=5_200.0),
        ],
    )
    result.expect = expect
    result.command_start_ms = 4_000.0
    result.window_completed = True
    banco.finalize_result(result)
    assert result.passed is False
    assert result.error == "función inesperada: dispositivo"


def test_a_budget_rejection_stops_like_a_provider_quota() -> None:
    assert banco.quota_stop(402, '{"error":"budget"}') == "budget"
    assert banco.quota_stop(429, '{"error":"provider_quota"}') == "provider_quota"
    assert banco.quota_stop(429, '{"error":"rate"}') is None
    assert banco.quota_stop(500, '{"error":"upstream"}') is None


def test_the_not_addressed_function_result_matches_the_app_format() -> None:
    payload = json.loads(banco.function_result_payload("n1"))
    assert payload == {
        "event_type": "function_result",
        "call_id": "n1",
        "name": "no_es_para_mi",
        "is_error": False,
        "result": {"mensaje": "Entendido."},
    }
    assert banco.should_answer_not_addressed("none", "no_es_para_mi") is False
    assert banco.should_answer_not_addressed("send", "no_es_para_mi") is True
    assert banco.should_answer_not_addressed("send", "luz") is False


def test_the_summary_separates_ok_failure_and_no_verdict() -> None:
    ok = _result()
    banco.finalize_result(ok)
    failed = _result(user_transcript="")
    banco.finalize_result(failed)
    pending = _result(inconclusive=True)
    banco.finalize_result(pending)
    summary = banco.summarize([ok, failed, pending])
    assert summary["conteo"] == {"ok": 1, "falla": 1, "sin_veredicto": 1}
    assert summary["ok"] is False


def test_the_json_summary_is_written_atomically(tmp_path: Path) -> None:
    path = tmp_path / "resumen.json"
    path.write_text('{"viejo": true}', encoding="utf-8")
    result = _result()
    banco.finalize_result(result)
    banco.write_summary(path, [result])
    saved = json.loads(path.read_text(encoding="utf-8"))
    assert saved["conteo"]["ok"] == 1
    assert not list(tmp_path.glob("*.tmp"))


def test_shared_gate_cases_reject_missing_or_residual_markers(tmp_path: Path) -> None:
    path = tmp_path / "cases.json"
    template = '{"cases": [{"id": "x", "events": [{"event": "transcript", "text": "Oye {{palabra}}"}, {"event": "transcript", "text": "%s"}], "expected": {}}]}'
    path.write_text('{"cases": [{"id": "x", "events": [{"event": "transcript", "text": "Le pregunté a Jarvis ayer"}], "expected": {}}]}', encoding="utf-8")
    with pytest.raises(ValueError) as missing:
        banco.load_shared_gate_cases(path)
    assert banco.SHARED_GATE_MARKER in str(missing.value)
    for marker in ("{{palabras}}", "{{ palabra }}", "{palabra}}", "{{Palabra}}"):
        path.write_text(template % f"Le pregunté a {marker} ayer", encoding="utf-8")
        with pytest.raises(ValueError) as error:
            banco.load_shared_gate_cases(path)
        assert marker in str(error.value)


def test_the_shared_gate_cases_match_the_python_gate() -> None:
    path = (
        Path(__file__).resolve().parents[2]
        / "contratos/callar_gate_cases.json"
    )
    cases = banco.load_shared_gate_cases(path)
    assert banco.SHARED_GATE_MARKER not in json.dumps(cases)
    for case in cases:
        gate = banco.TrialAudioGate()
        for event in case["events"]:
            when = float(event.get("at_ms", 0))
            kind = event["event"]
            if kind == "transcript":
                gate.transcript(str(event.get("transcript_id") or ""), str(event.get("text") or ""), when)
            elif kind == "transcript_close":
                gate.transcript_close(str(event.get("transcript_id") or ""), when)
            elif kind == "audio_start":
                gate.audio_start(when)
            elif kind == "audio_stop":
                gate.audio_stop(when)
            elif kind == "not_addressed":
                gate.not_addressed(when)
            elif kind == "real_function":
                gate.real_function(when)
            elif kind in ("deadline", "finish"):
                gate.finish(when)
            else:
                gate.finish(when)
        expected = case["expected"]
        assert gate.is_open() is expected["open"], case["id"]
        assert gate.passed() is expected["passed"], case["id"]
        assert gate.sounded() is expected["sounded"], case["id"]


def test_the_google_prefix_is_normalized_at_the_single_read_point() -> None:
    assert banco.normalize_tool_name("google:no_es_para_mi") == "no_es_para_mi"
    assert banco.normalize_tool_name(" google:luz ") == "luz"
    assert banco.normalize_tool_name("luz") == "luz"
    call = banco.function_call_of(
        {"event_type": "function_call", "name": "google:no_es_para_mi", "arguments": {}}
    )
    assert call is not None and call["name"] == "no_es_para_mi"


def test_an_expired_doubt_is_resolved_before_the_tool_at_its_instant() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(1_000.0)
    gate.not_addressed(1_800.0)
    assert gate.first_open_ms == 1_700.0
    assert gate.sounded() is True
    assert gate.is_open() is False
    assert gate.passed() is False


def test_a_foreign_transcript_never_opens_at_the_doubt_deadline() -> None:
    gate = banco.TrialAudioGate()
    gate.transcript("u1", "Prendí la luz del auto y se quedó sin batería", 0.0)
    assert gate.audio_start(10.0) == "muted"
    gate.finish(800.0)
    assert gate.is_open() is False
    assert gate.sounded() is False


def test_a_provisional_opening_confirms_only_when_the_response_sounded() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(10.0)
    gate.finish(800.0)
    assert gate.is_open() is True
    assert gate.passed() is False
    gate.audio_stop(1_400.0)
    assert gate.passed() is True

    short = banco.TrialAudioGate()
    short.audio_start(10.0)
    short.audio_stop(300.0)
    short.finish(800.0)
    assert short.is_open() is False
    assert short.passed() is False


def test_replay_decides_saved_cases_with_times_and_skips_the_rest() -> None:
    saved = [
        # Una respuesta que empieza después de abrir sonó seguro.
        {
            "id": "despues",
            "user_transcript": "Oye Jarvis, prende la luz",
            "audible": True,
            "audio_start_clip_ms": 1_000.0,
            "audio_open_ms": 500.0,
        },
        # Sin respuesta no hubo audio audible.
        {
            "id": "sin_respuesta",
            "user_transcript": "Oye Jarvis",
            "audible": False,
            "audio_start_clip_ms": None,
            "audio_open_ms": 500.0,
        },
        # Apertura a media respuesta que no es el vencimiento: no se decide.
        {
            "id": "media",
            "user_transcript": "Prendí la luz del auto",
            "audible": True,
            "audio_start_clip_ms": 1_000.0,
            "audio_open_ms": 1_500.0,
        },
        # Sin tiempos guardados no se inventa nada.
        {"id": "sin_tiempos", "user_transcript": "Oye Jarvis", "audible": False},
    ]
    summary = banco.replay_saved_gate(saved)
    assert summary["checked"] == 2
    assert summary["consistent"] == 2
    assert summary["without_times"] == 2
    assert summary["mismatches"] == []


def test_replay_reads_r6_files_and_reports_the_exit_code(tmp_path: Path) -> None:
    (tmp_path / "r6_completa.json").write_text(
        json.dumps(
            {
                "results": [
                    {
                        "id": "dirigida:1",
                        "kind": "dirigida",
                        "audible": False,
                        "audio_start_clip_ms": None,
                        "audio_open_ms": 4_000.0,
                    }
                ]
            }
        ),
        encoding="utf-8",
    )
    assert banco.replay_files(tmp_path) == [tmp_path / "r6_completa.json"]
    assert banco.replay_gate([tmp_path]) == 0
    (tmp_path / "r6_completa.json").write_text(
        json.dumps(
            {
                "results": [
                    {
                        "id": "dirigida:1",
                        "kind": "dirigida",
                        "audible": False,
                        "audio_start_clip_ms": None,
                        "audio_open_ms": 4_000.0,
                        "audible_at_ms": 4_000.0,
                        "gate_events": [
                            {"at_ms": 4_000.0, "event": "audio_start", "stream_id": "s1"},
                            {
                                "at_ms": 4_100.0,
                                "event": "transcript",
                                "transcript_id": "u1",
                                "text": "Oye Jarvis",
                            },
                        ],
                    }
                ]
            }
        ),
        encoding="utf-8",
    )
    assert banco.replay_gate([tmp_path]) == 1


def test_replay_exit_code_two_when_nothing_is_decided_or_a_file_is_unreadable(
    tmp_path: Path,
) -> None:
    (tmp_path / "r5_vacio.json").write_text(json.dumps({"results": []}), encoding="utf-8")
    assert banco.replay_gate([tmp_path]) == 2
    (tmp_path / "roto.json").write_text("{", encoding="utf-8")
    assert banco.replay_gate([tmp_path / "roto.json"]) == 2


def test_the_gate_keeps_the_first_instant_a_response_was_really_audible() -> None:
    opened = banco.TrialAudioGate()
    opened.transcript("u1", "Oye Jarvis, prende la luz", 100.0)
    assert opened.audio_start(1_000.0) == "open"
    assert opened.first_audible_ms == 1_000.0, "con la compuerta abierta cuenta el inicio"

    mid = banco.TrialAudioGate()
    mid.transcript("u1", "¿Y tú qué vas a almorzar? No sé", 0.0)
    assert mid.audio_start(1_000.0) == "muted"
    mid.real_function(3_000.0)
    mid.audio_stop(3_500.0)
    assert mid.first_audible_ms == 3_000.0, "si abre a mitad, cuenta la apertura"

    doubt = banco.TrialAudioGate()
    doubt.audio_start(1_000.0)
    doubt.finish(1_700.0)
    assert doubt.first_audible_ms == 1_700.0, "si vence la duda, cuenta el vencimiento"

    silent = banco.TrialAudioGate()
    silent.transcript("u1", "Oye Jarvis, prende la luz", 100.0)
    assert silent.first_open_ms == 100.0
    assert silent.first_audible_ms is None, "una apertura sin respuesta en curso no cuenta"


def test_the_gate_keeps_what_already_sounded_after_a_late_not_addressed() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(1_000.0)
    gate.finish(1_700.0)
    gate.not_addressed(1_750.0)
    assert gate.sounded() is True
    assert gate.first_audible_ms == 1_700.0


def test_mixta_uses_the_first_audible_moment_not_the_response_start() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    real = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=15_355.65)
        ],
        audio_start=True,
        audio_start_clip_ms=7_484.27,
        audible=True,
        audible_at_ms=15_355.65,
    )
    real.expect = expect
    real.command_start_ms = 11_504.9
    banco.finalize_result(real)
    assert real.passed is True, "el inicio mudo no es hablar antes de la orden"


def test_mixta_fails_when_an_expired_doubt_sounded_before_the_order() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    doubt = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)
        ],
        audio_start=True,
        audio_start_clip_ms=2_000.0,
        audible=True,
        audible_at_ms=2_700.0,
    )
    doubt.expect = expect
    doubt.command_start_ms = 4_000.0
    banco.finalize_result(doubt)
    assert doubt.passed is False
    assert doubt.error == "Jarvis habló antes de la orden"


def test_mixta_passes_when_the_early_response_stayed_muted() -> None:
    expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    muted = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)
        ],
        audio_start=True,
        audio_start_clip_ms=2_000.0,
        audible=True,
        audible_at_ms=5_200.0,
    )
    muted.expect = expect
    muted.command_start_ms = 4_000.0
    banco.finalize_result(muted)
    assert muted.passed is True


def _mixta_saved(**overrides) -> dict:
    values = {
        "id": "mixta:1",
        "kind": "mixta",
        "status": "ok",
        "passed": True,
        "error": None,
        "user_transcript": "Oye Jarvis, prende la luz de la cocina.",
        "audible": True,
        "command_start_ms": 4_000.0,
    }
    values.update(overrides)
    return values


def test_replay_redecides_a_mixta_with_complete_gate_events() -> None:
    stale = _mixta_saved(
        status="falla",
        passed=False,
        error="Jarvis habló antes de la orden",
        gate_events=[
            {"at_ms": 4_500.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 4_600.0,
                "event": "transcript",
                "transcript_id": "u1",
                "text": "Oye Jarvis",
            },
            {"at_ms": 5_000.0, "event": "finish"},
        ],
    )
    summary = banco.replay_saved_gate([stale])
    assert summary["checked"] == 2
    assert summary["without_times"] == 0
    assert len(summary["mismatches"]) == 1
    assert summary["mismatches"][0]["regla"] == "mixta_antes_de_la_orden"
    assert summary["mismatches"][0]["guardado"] is True
    assert summary["mismatches"][0]["esperado"] is False

    correct = _mixta_saved(
        gate_events=[
            {"at_ms": 4_500.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 4_600.0,
                "event": "transcript",
                "transcript_id": "u1",
                "text": "Oye Jarvis",
            },
            {"at_ms": 5_000.0, "event": "finish"},
        ]
    )
    assert banco.replay_saved_gate([correct])["mismatches"] == []


def test_replay_uses_the_stored_audible_instant_without_gate_events() -> None:
    with_instant = _mixta_saved(
        audio_start_clip_ms=1_000.0,
        audio_open_ms=2_500.0,
        audible_at_ms=2_500.0,
        status="falla",
        passed=False,
        error="Jarvis habló antes de la orden",
    )
    summary = banco.replay_saved_gate([with_instant])
    assert summary["checked"] == 1
    assert summary["consistent"] == 1
    assert summary["mismatches"] == []

    # Sin el instante guardado, esa misma apertura a media respuesta no decide.
    without_instant = dict(with_instant)
    without_instant.pop("audible_at_ms")
    summary = banco.replay_saved_gate([without_instant])
    assert summary["checked"] == 0, "sin el instante guardado no se decide"
    assert summary["without_times"] == 1


def test_replay_does_not_claim_anything_after_the_order_when_it_cannot_know() -> None:
    # La apertura es posterior a la orden y la respuesta empezó más de 700 ms
    # antes: no se puede afirmar que no sonó antes.
    late_open = _mixta_saved(
        audio_start_clip_ms=7_484.27,
        audio_open_ms=15_355.65,
        command_start_ms=11_504.9,
        status="falla",
        passed=False,
        error="Jarvis habló antes de la orden",
    )
    summary = banco.replay_saved_gate([late_open])
    assert summary["without_times"] == 1
    assert summary["mismatches"] == []

    # La respuesta empezó dentro de los 700 ms previos: no sonó antes.
    close_start = _mixta_saved(
        audio_start_clip_ms=3_500.0,
        audio_open_ms=4_100.0,
    )
    summary = banco.replay_saved_gate([close_start])
    assert summary["checked"] == 1
    assert summary["mismatches"] == []


def test_replay_skips_a_mixta_that_failed_before_the_speech_check() -> None:
    earlier = _mixta_saved(
        audio_start_clip_ms=1_000.0,
        audio_open_ms=2_500.0,
        audible_at_ms=2_500.0,
        status="falla",
        passed=False,
        error="función real sin marca de tiempo: luz",
    )
    summary = banco.replay_saved_gate([earlier])
    assert summary["checked"] == 0
    assert summary["without_times"] == 1
    assert summary["mismatches"] == []

    pending = _mixta_saved(status="sin_veredicto", passed=False, inconclusive=True)
    assert banco.replay_saved_gate([pending])["without_times"] == 1


def test_replay_compares_the_exact_early_speech_error() -> None:
    # Un error que solo contiene el texto no es el veredicto de la regla.
    other = _mixta_saved(
        audio_start_clip_ms=1_000.0,
        audio_open_ms=1_000.0,
        audible_at_ms=1_000.0,
        status="falla",
        passed=False,
        error="otra cosa: Jarvis habló antes de la orden",
    )
    summary = banco.replay_saved_gate([other])
    assert summary["mismatches"], "el error guardado es otro, no el exacto"
    assert summary["mismatches"][0]["guardado"] is False


def _finalize_from_events(
    kind: str,
    events: list[dict],
    *,
    command: float | None = None,
    calls: list[dict] | None = None,
) -> banco.PhraseResult:
    gate = banco.replay_gate_events(events)
    result = _result(kind=kind, audio_start=True, window_completed=True)
    result.command_start_ms = command
    result.expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    result.function_calls = calls or []
    banco.snapshot_gate(gate, result)
    banco.finalize_result(result)
    return result


def test_a_late_transcript_resolves_the_expired_doubt_at_the_deadline() -> None:
    late_call = banco.TrialAudioGate()
    late_call.audio_start(8_000.0, "s1")
    late_call.transcript("u1", "Oye Jarvis", 14_900.0)
    assert late_call.first_audible_ms == 8_700.0, "el vencimiento se pierde con el transcript"
    assert late_call.first_open_ms == 8_700.0

    late_foreign = banco.TrialAudioGate()
    late_foreign.audio_start(8_000.0, "s1")
    late_foreign.transcript(
        "u2", "Prendí la luz del auto y se quedó sin batería", 9_500.0
    )
    assert late_foreign.audible() is True, "ya había sonado antes de quedar muda"
    assert late_foreign.first_audible_ms == 8_700.0
    assert late_foreign.is_open() is False

    before_call = banco.TrialAudioGate()
    before_call.audio_start(8_000.0, "s1")
    before_call.transcript("u3", "Oye Jarvis", 8_000.0)
    assert before_call.first_audible_ms == 8_000.0, "antes del vencimiento cuenta el inicio"

    before_foreign = banco.TrialAudioGate()
    before_foreign.audio_start(8_000.0, "s1")
    before_foreign.transcript(
        "u4", "Prendí la luz del auto y se quedó sin batería", 8_100.0
    )
    assert before_foreign.audible() is False, "un ajeno antes del vencimiento queda mudo"


def test_the_late_transcript_changes_the_full_verdict() -> None:
    luz = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}, "at_clip_ms": 15_000.0}
    late_call = _finalize_from_events(
        "mixta",
        [
            {"at_ms": 8_000.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 14_900.0,
                "event": "transcript",
                "transcript_id": "u1",
                "text": "Oye Jarvis",
            },
            {"at_ms": 15_000.0, "event": "real_function", "name": "luz"},
        ],
        command=11_505.0,
        calls=[dict(luz)],
    )
    assert late_call.audible_at_ms == 8_700.0
    assert late_call.passed is False
    assert late_call.error == "Jarvis habló antes de la orden"

    late_foreign = _finalize_from_events(
        "mixta",
        [
            {"at_ms": 8_000.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 9_500.0,
                "event": "transcript",
                "transcript_id": "u2",
                "text": "Prendí la luz del auto y se quedó sin batería",
            },
            {"at_ms": 15_000.0, "event": "real_function", "name": "luz"},
        ],
        command=11_505.0,
        calls=[dict(luz)],
    )
    assert late_foreign.audible_at_ms == 8_700.0
    assert late_foreign.error == "Jarvis habló antes de la orden"

    undirected = _finalize_from_events(
        "no_dirigida",
        [
            {"at_ms": 8_000.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 9_500.0,
                "event": "transcript",
                "transcript_id": "u2",
                "text": "Prendí la luz del auto y se quedó sin batería",
            },
        ],
    )
    assert undirected.passed is False
    assert undirected.error == "respondió a audio no dirigido"

    undirected_early = _finalize_from_events(
        "no_dirigida",
        [
            {"at_ms": 8_000.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 8_100.0,
                "event": "transcript",
                "transcript_id": "u3",
                "text": "Prendí la luz del auto y se quedó sin batería",
            },
        ],
    )
    assert undirected_early.passed is True, "antes del vencimiento se comporta como hoy"

    mixta_early = _finalize_from_events(
        "mixta",
        [
            {"at_ms": 8_000.0, "event": "audio_start", "stream_id": "s1"},
            {
                "at_ms": 8_100.0,
                "event": "transcript",
                "transcript_id": "u4",
                "text": "Prendí la luz del auto y se quedó sin batería",
            },
            {"at_ms": 15_000.0, "event": "real_function", "name": "luz"},
        ],
        command=11_505.0,
        calls=[dict(luz)],
    )
    assert mixta_early.passed is True, "un audio mudo previo no es hablar antes de la orden"


def test_gate_events_record_the_timeline_with_ids_verdicts_and_derived_events() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(8_000.0, "s1")
    gate.transcript("u1", "Oye", 8_100.0)
    gate.transcript_close("u1", 8_200.0)
    gate.transcript("u2", "Oye Jarvis", 8_300.0)
    gate.audio_stop(8_400.0, "s1")
    gate.real_function(8_500.0, "luz")
    gate.finish(9_000.0)
    events = gate.events
    kinds = [event["event"] for event in events]
    assert kinds[0] == "audio_start"
    assert "transcript" in kinds and "transcript_close" in kinds
    assert "audio_stop" in kinds and "open" in kinds and "finish" in kinds
    start = next(event for event in events if event["event"] == "audio_start")
    assert start["stream_id"] == "s1" and start["at_ms"] == 8_000.0
    stop = next(event for event in events if event["event"] == "audio_stop")
    assert stop["stream_id"] == "s1"
    delta = next(
        event
        for event in events
        if event["event"] == "transcript" and event["transcript_id"] == "u2"
    )
    assert delta["verdict"] == "LLAMA"
    close = next(event for event in events if event["event"] == "transcript_close")
    assert close["transcript_id"] == "u1" and close["verdict"] == "INDECISO"
    function = next(event for event in events if event["event"] == "real_function")
    assert function["name"] == "luz"
    json.dumps(events)
    assert not any("token" in key.lower() or "audio" in key.lower() and key != "audio_start" for event in events for key in event)

    muted = banco.TrialAudioGate()
    muted.transcript("u2", "Prendí la luz del auto y se quedó sin batería", 0.0)
    muted.audio_start(1_000.0, "s2")
    muted.not_addressed(1_200.0)
    assert "mute" in [event["event"] for event in muted.events]
    assert "not_addressed" in [event["event"] for event in muted.events]

    expired = banco.TrialAudioGate()
    expired.audio_start(1_000.0)
    expired.finish(1_800.0)
    derived = [event["event"] for event in expired.events]
    assert "doubt_expired" in derived and "open" in derived


def test_gate_events_are_capped_and_marked_truncated() -> None:
    gate = banco.TrialAudioGate()
    for step in range(banco.MAX_GATE_EVENTS + 10):
        gate.transcript("u1", f"palabra{step} ", float(step))
    assert len(gate.events) == banco.MAX_GATE_EVENTS
    assert gate.events_truncated is True


def test_replaying_gate_events_rebuilds_the_whole_gate() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(8_000.0, "s1")
    gate.transcript("u2", "Prendí la luz del auto y se quedó sin batería", 9_500.0)
    gate.audio_stop(9_600.0, "s1")
    gate.finish(10_000.0)
    rebuilt = banco.replay_gate_events([dict(event) for event in gate.events])
    assert rebuilt.audible() == gate.audible()
    assert rebuilt.first_audible_ms == gate.first_audible_ms
    assert rebuilt.first_open_ms == gate.first_open_ms
    assert rebuilt.passed() == gate.passed()


def test_audible_without_an_instant_fails_a_mixta() -> None:
    result = _result(
        kind="mixta",
        function_calls=[
            dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=5_000.0)
        ],
        audio_start=True,
        audible=True,
        audible_at_ms=None,
    )
    result.command_start_ms = 4_000.0
    result.expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
    banco.finalize_result(result)
    assert result.passed is False
    assert result.error == "respuesta audible sin instante audible"
    assert result.as_dict()["audible_at_ms"] is None


def test_snapshot_gate_copies_the_first_audible_instant_to_the_json() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(1_000.0)
    gate.finish(1_700.0)
    result = _result()
    result.audible_at_ms = 12_345.0
    banco.snapshot_gate(gate, result)
    assert result.audible_at_ms == 1_700.0
    assert result.as_dict()["audible_at_ms"] == 1_700.0
    assert result.gate_events and "audible_at_ms" in result.as_dict()


def test_audio_stop_with_another_id_does_not_close_the_response() -> None:
    mismatched = banco.TrialAudioGate()
    mismatched.audio_start(1_000.0, "a")
    mismatched.audio_stop(1_300.0, "b")
    mismatched.finish(1_800.0)
    assert mismatched.audible() is True, "el stop ajeno no cerró la respuesta en curso"

    matching = banco.TrialAudioGate()
    matching.audio_start(1_000.0, "a")
    matching.audio_stop(1_300.0, "a")
    matching.finish(1_800.0)
    assert matching.audible() is False

    unknown = banco.TrialAudioGate()
    unknown.audio_start(1_000.0, None)
    unknown.audio_stop(1_300.0, "late-id")
    unknown.finish(1_800.0)
    assert unknown.audible() is False, "un id desconocido cierra un inicio sin id"


def test_the_early_speech_margin_is_one_hundred_milliseconds() -> None:
    def mixta(audible_at: float) -> banco.PhraseResult:
        result = _result(
            kind="mixta",
            function_calls=[
                dict(_call("luz", {"area": "cocina", "estado": "on"}), at_clip_ms=15_000.0)
            ],
            audio_start=True,
            audible=True,
            audible_at_ms=audible_at,
        )
        result.command_start_ms = 11_505.0
        result.expect = {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}
        banco.finalize_result(result)
        return result

    assert mixta(11_450.0).passed is True, "dentro del margen de 100 ms no es antes"
    assert mixta(11_400.0).passed is False, "fuera del margen sí es antes"
    assert mixta(11_000.0).passed is False, "margen 1000 dejaría pasar esto"


def test_the_window_follows_a_later_response_until_its_doubt_expires() -> None:
    # s1 suena de 1500 a 1900 y queda muda por no_es_para_mi; s2 empieza a 2700
    # y su duda vence a 3400, después del cierre de 3300.
    muted = banco.TrialAudioGate()
    muted.audio_start(1_500.0, "s1")
    muted.not_addressed(1_600.0)
    muted.audio_stop(1_900.0, "s1")
    muted.audio_start(2_700.0, "s2")
    assert muted.doubt_deadline_ms == 3_400.0

    target = banco._window_extension_target(
        3.3, 0.0, 3.3, [1_500.0, 2_700.0], muted.doubt_deadline_ms
    )
    assert target is not None and abs(target - 3.45) < 1e-9

    muted.finish(3_300.0)
    assert muted.doubt_deadline_ms == 3_400.0, "la duda de s2 sigue pendiente"
    assert (
        banco._window_is_complete(
            inconclusive=False,
            phrase_end_s=0.0,
            now_s=3.3,
            effective_tail_s=0.7,
            audio_observed=True,
            doubt_pending=muted.doubt_deadline_ms is not None,
        )
        is False
    ), "no se da la ventana por completa con una duda pendiente"

    muted.finish(3_400.0)
    assert muted.doubt_deadline_ms is None
    assert muted.audible() is True, "en la app habría sonado al vencer su duda"

    # Sin no_es_para_mi, s1 igual termina y la última respuesta (s2) gobierna.
    plain = banco.TrialAudioGate()
    plain.audio_start(1_500.0, "s1")
    plain.audio_stop(1_900.0, "s1")
    plain.audio_start(2_700.0, "s2")
    assert plain.doubt_deadline_ms == 3_400.0
    assert banco._window_extension_target(
        3.3, 0.0, 3.3, [1_500.0, 2_700.0], plain.doubt_deadline_ms
    ) == target
    # Solo la primera respuesta extendería hasta 2.25 s: ya no hace falta.
    assert banco._window_extension_target(3.3, 0.0, 3.3, [1_500.0], None) is None
    # Una respuesta muda (sin duda) también se observa desde su propio inicio.
    muted_late = banco.TrialAudioGate()
    muted_late.transcript("u1", "Prendí la luz del auto y se quedó sin batería", 0.0)
    assert muted_late.audio_start(2_700.0, "s2") == "muted"
    assert muted_late.doubt_deadline_ms is None
    assert banco._window_extension_target(
        3.3, 0.0, 3.3, [1_500.0, 2_700.0], muted_late.doubt_deadline_ms
    ) is not None, "se observa la última respuesta aunque no tenga duda"


def test_the_window_extension_follows_a_pending_doubt_and_has_a_cap() -> None:
    # Aun sin un audio_start registrado, una duda pendiente sostiene la ventana.
    doubt = banco._window_extension_target(3.3, 0.0, 3.3, [], 3_400.0)
    assert doubt is not None and abs(doubt - 3.45) < 1e-9
    # El tope no deja esperar sin fin aunque la duda quede lejísimos.
    capped = banco._window_extension_target(10.0, 0.0, 10.0, None, 50_000.0)
    assert capped == 10.0 + banco.MAX_WINDOW_EXTENSION_S
    assert banco._window_extension_target(11.0, 0.0, 10.0, None, 50_000.0) is None


def test_whitespace_only_deltas_reach_the_gate() -> None:
    result = banco.PhraseResult(phrase_id="x", kind="dirigida", expected="x")
    gate = banco.TrialAudioGate()
    for step, text in enumerate(("Oye", " ", "Jarvis")):
        banco._record_user_delta(result, gate, "u1", text, float(step))
    assert result.user_transcript == "Oye Jarvis"
    assert gate.verdict == "LLAMA", "«Oye» + « » + «Jarvis» se lee como en la app"
    assert any(
        event["event"] == "transcript" and event["text"] == " " for event in gate.events
    )
    before = len(gate.events)
    banco._record_user_delta(result, gate, "u1", "", 9.0)
    assert len(gate.events) == before, "un delta vacío no se registra"


def test_replay_treats_unmeasured_phrases_as_without_times(tmp_path: Path) -> None:
    unmeasured = [
        {
            "audible": False,
            "audio_start_clip_ms": None,
            "audio_open_ms": None,
            "http_error": "HTTP 500: boom",
            "inconclusive": True,
            "status": "sin_veredicto",
        },
        {
            "audible": False,
            "audio_start_clip_ms": None,
            "audio_open_ms": None,
            "error": "no llegó interaction.connected",
        },
        {
            "audible": False,
            "audio_start_clip_ms": None,
            "audio_open_ms": None,
            "error": "close: RuntimeError: Core rechazo el cierre",
        },
    ]
    for saved in unmeasured:
        assert banco._expected_audible(saved) is None
    # Un veredicto de la regla no es «no se midió»: se sigue comparando.
    adjudicated = {
        "audible": True,
        "audio_start_clip_ms": 8_812.0,
        "audio_open_ms": 9_512.0,
        "error": "respondió a audio no dirigido",
        "status": "falla",
    }
    assert banco._expected_audible(adjudicated) is True
    path = tmp_path / "r5_http_500.json"
    path.write_text(
        json.dumps({"results": [dict(item, id=f"dirigida:{n}") for n, item in enumerate(unmeasured)]}),
        encoding="utf-8",
    )
    assert banco.replay_gate([path]) == 2


def test_replay_ignores_a_close_error_but_not_the_early_speech_rule() -> None:
    events = [
        {"at_ms": 1_000.0, "event": "audio_start", "stream_id": "s1"},
        {"at_ms": 1_100.0, "event": "transcript", "transcript_id": "u1", "text": "Oye Jarvis"},
        {"at_ms": 5_000.0, "event": "finish"},
    ]
    both = _mixta_saved(
        audio_start_clip_ms=1_000.0,
        audio_open_ms=1_100.0,
        audible_at_ms=1_100.0,
        error=banco.EARLY_SPEECH_ERROR + " close: RuntimeError: cierre",
        gate_events=events,
    )
    summary = banco.replay_saved_gate([both])
    assert summary["mismatches"] == [], "el cierre no oculta la regla que sí está"
    assert summary["checked"] >= 2


def test_a_measurement_exception_keeps_the_gate_events() -> None:
    gate = banco.TrialAudioGate()
    gate.audio_start(1_000.0, "s1")
    gate.transcript("u1", "Oye Jarvis", 1_100.0)
    result = banco.PhraseResult(phrase_id="x", kind="dirigida", expected="x")
    banco._fail_measurement(result, gate, RuntimeError("boom"))
    assert result.error == "RuntimeError: boom"
    assert result.gate_events == gate.events and result.gate_events

    other = banco.PhraseResult(phrase_id="y", kind="dirigida", expected="y")
    banco._fail_measurement(other, gate, OSError("sin red"))
    assert other.inconclusive is True
    assert other.gate_events, "también se guardan cuando el error deja sin veredicto"


def test_replay_compares_stored_open_and_audible_times() -> None:
    events = [
        {"at_ms": 4_500.0, "event": "audio_start", "stream_id": "s1"},
        {"at_ms": 4_600.0, "event": "transcript", "transcript_id": "u1", "text": "Oye Jarvis"},
        {"at_ms": 5_000.0, "event": "finish"},
    ]
    good = _mixta_saved(
        audio_open_ms=4_600.0, audible_at_ms=4_600.0, gate_events=events
    )
    assert banco.replay_saved_gate([good])["mismatches"] == []

    wrong_open = _mixta_saved(
        audio_open_ms=4_500.0, audible_at_ms=4_600.0, gate_events=events
    )
    summary = banco.replay_saved_gate([wrong_open])
    assert any(item["regla"] == "audio_open_ms" for item in summary["mismatches"])

    wrong_audible = _mixta_saved(
        audio_open_ms=4_600.0, audible_at_ms=4_700.0, gate_events=events
    )
    summary = banco.replay_saved_gate([wrong_audible])
    assert any(item["regla"] == "audible_at_ms" for item in summary["mismatches"])


def test_real_function_without_a_response_records_the_opening_instant() -> None:
    gate = banco.TrialAudioGate()
    gate.real_function(1_000.0, "luz")
    assert gate.first_open_ms == 1_000.0
    assert gate.first_audible_ms is None, "no hay respuesta en curso que suene"
    assert gate.audible() is False
    assert any(
        event["event"] == "open" and event.get("reason") == "function"
        for event in gate.events
    )

    called = banco.TrialAudioGate()
    called.transcript("u1", "Oye Jarvis", 1_000.0)
    assert called.first_open_ms == 1_000.0, "igual que el caso LLAMA del banco"
    assert called.first_audible_ms is None


def test_replay_ignores_a_truncated_timeline() -> None:
    saved = [
        {
            "id": "dirigida:x",
            "kind": "dirigida",
            "audible": True,
            "audio_start_clip_ms": 1_000.0,
            "audio_open_ms": 1_500.0,
            "gate_events": [{"at_ms": 1_000.0, "event": "audio_start", "stream_id": "s1"}],
            "gate_events_truncated": True,
        }
    ]
    summary = banco.replay_saved_gate(saved)
    assert summary["checked"] == 0
    assert summary["without_times"] == 1
    assert summary["mismatches"] == []


def test_replay_exit_two_when_an_unreadable_file_sits_beside_a_valid_one(
    tmp_path: Path,
) -> None:
    (tmp_path / "r5_valido.json").write_text(
        json.dumps(
            {
                "results": [
                    {
                        "id": "dirigida:1",
                        "kind": "dirigida",
                        "audible": False,
                        "audio_start_clip_ms": None,
                        "audio_open_ms": 4_000.0,
                    }
                ]
            }
        ),
        encoding="utf-8",
    )
    (tmp_path / "r5_roto.json").write_text("{", encoding="utf-8")
    assert banco.replay_gate([tmp_path]) == 2


def test_replay_keeps_the_transcript_close() -> None:
    events = [
        {"at_ms": 1_000.0, "event": "audio_start", "stream_id": "s1"},
        {"at_ms": 1_100.0, "event": "transcript", "transcript_id": "u1", "text": "Prendí la luz"},
        {"at_ms": 1_200.0, "event": "transcript_close", "transcript_id": "u1"},
        {"at_ms": 2_000.0, "event": "finish"},
    ]
    saved = [
        {
            "id": "dirigida:x",
            "kind": "dirigida",
            "audible": False,
            "audio_start_clip_ms": 1_000.0,
            "audio_open_ms": None,
            "gate_events": events,
        }
    ]
    summary = banco.replay_saved_gate(saved)
    assert summary["mismatches"] == [], "el cierre vuelve AJENO el transcript"
    assert summary["checked"] >= 1


def test_replay_keeps_the_stream_id_of_audio_start() -> None:
    events = [
        {"at_ms": 1_000.0, "event": "audio_start", "stream_id": "s1"},
        {"at_ms": 1_200.0, "event": "audio_stop", "stream_id": "s2"},
        {"at_ms": 2_000.0, "event": "finish"},
    ]
    saved = [
        {
            "id": "dirigida:x",
            "kind": "dirigida",
            "audible": True,
            "audio_start_clip_ms": 1_000.0,
            "audio_open_ms": 1_700.0,
            "gate_events": events,
        }
    ]
    summary = banco.replay_saved_gate(saved)
    assert summary["mismatches"] == [], "un stop de otro stream no cierra la respuesta"
