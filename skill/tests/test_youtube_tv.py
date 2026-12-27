"""YouTube-on-TV parsing, Data API client, action, and config tests."""

from __future__ import annotations

import re
import unicodedata
from pathlib import Path
from typing import Any

import aiohttp
from aiohttp import web
from aiohttp.test_utils import TestServer
import pytest

from skill_voz.idiomas import textos_youtube
from skill_voz.youtube import (
    ActionContext,
    ActionResult,
    ConectarRequest,
    SonidoRequest,
    SpeakerConfig,
    TvEmptyRequest,
    TvRequest,
    YouTubeAction,
    YouTubeClient,
    YouTubeHit,
    YouTubeTvConfig,
    YoutubeError,
    explicit_video_id,
    load_youtube_config,
    match_favorite,
    parse_conectar_request,
    parse_search_response,
    parse_sonido_request,
    parse_tv_request,
    sanitize_title,
    speech_for_tv,
)
from skill_voz.youtube.pedido import (
    _last_word_differs_too_much,
    _phonetic_key,
    _words_phonetically_close,
)

_VIDEO_ID = "abcdefghijk"
_API_KEY = "TEST_YOUTUBE_KEY_NOT_A_SECRET"
TEXTOS = textos_youtube("es")


class _Search:
    def __init__(
        self,
        hit: YouTubeHit | None = None,
        error: YoutubeError | None = None,
        *,
        miss: bool = False,
    ) -> None:
        self.hit = None if miss else (hit or YouTubeHit(_VIDEO_ID, "Norte Estelar"))
        self.error = error
        self.queries: list[str] = []

    async def search(self, query: str, timeout: float) -> YouTubeHit | None:
        self.queries.append(query)
        assert timeout > 0
        if self.error is not None:
            raise self.error
        return self.hit


def _tv_config(
    *,
    api_key: str = _API_KEY,
    speakers: dict[str, SpeakerConfig] | None = None,
    speaker_entity_id: str | None = None,
    speaker_bt_source: str | None = None,
    profile_wait: int | None = None,
    min_volume: float = 0.2,
) -> YouTubeTvConfig:
    return YouTubeTvConfig(
        enabled=True,
        tv_entity_id="media_player.lg_tv",
        sound_output="bt_soundbar",
        speaker_entity_id=speaker_entity_id,
        speaker_bt_source=speaker_bt_source,
        speakers=speakers or {},
        min_volume=min_volume,
        profile_wait=profile_wait,
        api_key=api_key,
    )


class _Clock:
    def __init__(self, start: float = 0.0) -> None:
        self.t = start

    def __call__(self) -> float:
        return self.t


class _HA:
    def __init__(
        self,
        *,
        error_on: str | None = None,
        boom_on: str | None = None,
    ) -> None:
        self.calls: list[str] = []
        self.payloads: list[dict[str, Any]] = []
        self.error_on = error_on
        self.boom_on = boom_on

    async def call_service(
        self,
        domain: str,
        service: str,
        data: dict[str, Any],
        *,
        timeout: float,
    ) -> None:
        del timeout
        name = f"{domain}.{service}"
        self.calls.append(name)
        self.payloads.append(data)
        if name == self.boom_on:
            raise RuntimeError("boom")
        if name == self.error_on:
            from skill_voz.ha_client import HAError

            raise HAError("http_error")


def _ctx(
    ha: _HA,
    *,
    left: float = 5.0,
    clock: _Clock | None = None,
    area: str | None = None,
) -> ActionContext:
    now = clock or _Clock()
    return ActionContext(
        ha=ha, deadline=now() + left, now=now, min_timeout=0.2, area=area
    )


def _query(text: str) -> str:
    parsed = parse_tv_request(text)
    assert isinstance(parsed, TvRequest)
    return parsed.query


def test_parse_tv_request_claims_youtube_and_video_phrases() -> None:
    assert _query("pon norte estelar en youtube") == "norte estelar"
    assert _query("Ponme norte estelar en youtube") == "norte estelar"
    assert _query("reproduce un video de vaundy en la televisión") == "vaundy"
    assert _query("pon en la tele un video de trivun") == "trivun"
    assert _query("busca norte estelar en youtube") == "norte estelar"
    assert _query("ponme un video de trivun en el televisor") == "trivun"
    assert _query("pon norte estelar en youtube music") == "norte estelar"


def test_parse_tv_request_keeps_the_article_in_the_title() -> None:
    assert _query("pon la casa de papel en youtube") == "la casa de papel"
    assert _query("abre los simpson en youtube") == "los simpson"
    assert _query("ponme la casa de papel en youtube") == "la casa de papel"
    assert _query("pon la canción de planeta azul en youtube") == "planeta azul"


def test_parse_tv_request_removes_por_favor_before_the_verb() -> None:
    assert _query("por favor pon un video de trivun en la tele") == "trivun"
    assert _query("pon un video de trivun en la tele por favor") == "trivun"
    assert parse_tv_request("por favor pon un video en la tele") == TvEmptyRequest()


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon despacito por favor en youtube", "despacito"),
        ("pon un video de trigun por favor en la tele", "trigun"),
        ("pon una canción por favor de luis miguel en youtube", "de luis miguel"),
        (
            "conecta la tele al alexa del living y pon despacito por favor en youtube",
            "despacito",
        ),
    ],
)
def test_parse_tv_request_removes_por_favor_in_the_middle(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    "phrase",
    [
        "cuando pones youtube se apaga la tele",
        "cuando pones un video en youtube se apaga la tele",
        "si pones youtube se apaga la tele",
        "si pones X en YouTube",
        "cada vez que pones youtube se apaga la tele",
        "cuando pongas youtube se apaga la tele",
        "cuando pone youtube se apaga la tele",
        "cuando me pones youtube se apaga la tele",
        "cuándo pones youtube se apaga la tele",
        "dile a jarvis cuando pones youtube se apaga la tele",
        "quiero que cuando pongas youtube se apague la tele",
        "por favor cuando pones youtube se apaga la tele",
    ],
)
def test_parse_tv_request_ignores_subordinate_comments(phrase: str) -> None:
    assert parse_tv_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon Si tú no estás en YouTube", "Si tú no estás"),
        ("cuando puedas pon X en YouTube", "cuando puedas pon X"),
        ("cuando pueda pon X en YouTube", "cuando pueda pon X"),
        ("si puedes pon X en YouTube", "si puedes pon X"),
    ],
)
def test_parse_tv_request_keeps_real_orders_with_subordinate_words_later(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


def test_parse_tv_request_ignores_phrases_control_owns() -> None:
    for phrase in (
        "pon norte estelar en la tele",
        "reproduce vaundy en la tele",
        "pon pausa en la tele",
        "abre netflix en la tele",
        "pon crunchyroll en la tele",
        "pon el último capítulo de frieren en la tele",
        "pon el volumen en 10 en la tele",
        "pon el canal 13 en la tele",
        "abre la entrada hdmi 2 en la tele",
        "apaga la luz y pon música en la tele",
        "apaga la luz y pon un video de trivun en la tele",
        "pon un video de trivun en la tele y apaga la luz",
        "prende la luz",
        "apaga la tele",
        "sube el volumen de la tele",
        "qué hay en la tele",
        "abre la tele",
        "pon la luz de la cocina",
        "pon música",
        "abre youtube en la tele",
        "qué hay en youtube",
        "qué video viste ayer",
        "hola",
        "",
    ):
        assert parse_tv_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon 1 video de trivun en la tele", "trivun"),
        ("pon 1 vídeo de trivun en la tele", "trivun"),
        ("pon un video de trivun en la tele", "trivun"),
        ("pon un vídeo de trivun en la tele", "trivun"),
        ("pon un video trivun en la tele", "trivun"),
        ("pon un video de 1 piece en la tele", "1 piece"),
        ("pon un vídeo de 1 piece en la tele", "1 piece"),
        ("pon un video de 1 piece", "1 piece"),
        ("pon el video 1 de trivun en la tele", "1 de trivun"),
    ],
)
def test_parse_tv_request_treats_1_like_un_before_video(phrase: str, expected: str) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon formula 1 video en youtube", "formula 1 video"),
        (
            "pon resident evil 1 video de gameplay en la tele",
            "resident evil 1 video de gameplay",
        ),
        ("pon partido 2-1 video en youtube", "partido 2-1 video"),
        ("busca formula 1 videos en youtube", "formula 1 videos"),
    ],
)
def test_parse_tv_request_keeps_1_that_belongs_to_the_title(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    "phrase",
    [
        "pon pausa",
        "abre netflix",
        "sube el volumen de la tele",
        "pon el capítulo 1 de trivun en crunchyroll",
    ],
)
def test_parse_tv_request_still_ignores_control_phrases_with_1(phrase: str) -> None:
    assert parse_tv_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("ponga 1 video de trivun", "trivun"),
        ("a jarvis que ponga 1 video de tribu", "tribu"),
        ("dile a jarvis pon un video de trivun en la tele", "trivun"),
        ("dile a jarvis que ponga un video de trivun en la tele", "trivun"),
        ("que ponga un video de trivun en la tele", "trivun"),
        ("reproduzcas un video de vaundy en la tele", "vaundy"),
        ("coloques un video de vaundy en la tele", "vaundy"),
        ("abras un video de vaundy en la tele", "vaundy"),
        ("busques un video de vaundy en la tele", "vaundy"),
        ("eches un video de vaundy en la tele", "vaundy"),
        ("lances un video de vaundy en la tele", "vaundy"),
        ("pases un video de vaundy en la tele", "vaundy"),
        ("muestra un video de vaundy en la tele", "vaundy"),
        ("muestres un video de vaundy en la tele", "vaundy"),
        ("muéstrame un video de vaundy en la tele", "vaundy"),
    ],
)
def test_parse_tv_request_accepts_invocations_and_subjunctive_verbs(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    "phrase",
    [
        "ponga 1 video de",
        "pon un video en la tele",
        "a jarvis que ponga un video de",
        "pon en la tele un video",
    ],
)
def test_parse_tv_request_asks_back_when_the_title_is_missing(phrase: str) -> None:
    assert parse_tv_request(phrase) == TvEmptyRequest()


@pytest.mark.parametrize(
    "phrase",
    ["abre youtube en la tele", "pon en la tele", "pon youtube"],
)
def test_parse_tv_request_still_returns_none_for_non_video_tv_phrases(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase) is None


_FAVORITES = (
    "Trivun",
    "Norte Estelar",
    "Planeta Azul",
    "Planeta Azul Z",
    "Planeta Azul Super",
)


@pytest.mark.parametrize(
    ("query", "expected"),
    [
        ("tribu", "Trivun"),
        ("trivon", "Trivun"),
        ("norte estela", "Norte Estelar"),
        ("planeta asul", "Planeta Azul"),
        ("planeta azur", "Planeta Azul"),
        ("planeta azul zeta", "Planeta Azul Z"),
        ("planeta azul ge te", None),
        ("planeta azul", None),
        ("planeta azul z", None),
        ("planeta azul super", None),
        ("planeta azul gt", None),
        ("planeta azul daima", None),
        ("trigo", None),
        ("tribus del amazonas", None),
        ("norte estelar", None),
        ("trivun", None),
        ("estelar", None),
        ("trivun opening", None),
    ],
)
def test_match_favorite_corrects_only_one_close_favourite(
    query: str, expected: str | None
) -> None:
    assert match_favorite(query, _FAVORITES) == expected


def test_match_favorite_ignores_empty_and_tied_favourites() -> None:
    assert match_favorite("", _FAVORITES) is None
    assert match_favorite("tribu", ()) is None
    assert match_favorite("trivun", ("Trivun", "Trivun")) is None
    assert match_favorite("trigu", ("Trivun", "Triguh")) is None


def test_match_favorite_does_not_join_planeta_azul_with_another_series() -> None:
    assert match_favorite("planeta azul zeta", ("Planeta Azul Z",)) == "Planeta Azul Z"
    assert match_favorite("planeta azul ge te", ("Planeta Azul Z",)) is None
    assert match_favorite("planeta azul gt", ("Planeta Azul Z",)) is None
    assert match_favorite("planeta azul daima", ("Planeta Azul Z",)) is None


def test_match_favorite_skips_blank_entries() -> None:
    assert match_favorite("tribu", ("", "  ", "!!!", "Trivun")) == "Trivun"


@pytest.mark.parametrize(
    ("query", "favorites"),
    [
        ("season 1 finale", ("Season 2 finale",)),
        ("season 1 episode 2", ("Season 2 episode 1",)),
        ("2024 resumen", ("2025 resumen",)),
        ("top 10 goles", ("Top 5 goles",)),
    ],
)
def test_match_favorite_rejects_a_different_number(
    query: str, favorites: tuple[str, ...]
) -> None:
    assert match_favorite(query, favorites) is None


def test_match_favorite_keeps_matching_with_the_same_number() -> None:
    assert match_favorite("season 2 final", ("Season 2 finale",)) == "Season 2 finale"


_SERIES_FAVORITES = ("Planeta Azul", "Planeta Azul Z", "Planeta Azul Super")


@pytest.mark.parametrize(
    ("query", "expected"),
    [
        ("planeta azul zuper", "Planeta Azul Super"),
        ("planeta azul supe", "Planeta Azul Super"),
        ("planeta azul souper", "Planeta Azul Super"),
        ("planeta azul gt", None),
        ("planeta azul daima", None),
    ],
)
def test_match_favorite_allows_a_longer_favourite_that_sounds_the_same(
    query: str, expected: str | None
) -> None:
    assert match_favorite(query, _SERIES_FAVORITES) == expected


def test_match_favorite_compares_the_last_word_by_sound() -> None:
    assert match_favorite("planeta asol", _FAVORITES) == "Planeta Azul"


def test_match_favorite_deduplicates_case_duplicate_favourites() -> None:
    assert match_favorite("trigu", ("Trivun", "trivun")) == "Trivun"
    assert match_favorite("planeta asul", ("Planeta Azul", "planeta azul")) == "Planeta Azul"


@pytest.mark.parametrize(
    ("query", "favorites"),
    [
        ("triunfo", ("Trivun",)),
        ("planeta atril", ("Planeta Azul",)),
        ("shakira", ("Akira",)),
        ("asia", ("Sia",)),
        ("rocky", ("Rock",)),
        ("que", ("Queen",)),
        ("the matador", ("The Matrix",)),
    ],
)
def test_match_favorite_rejects_lookalike_titles(
    query: str, favorites: tuple[str, ...]
) -> None:
    assert match_favorite(query, favorites) is None


def test_phonetic_key_normalizes_spanish_sounds() -> None:
    assert _phonetic_key("queso") == "kesa"
    assert _phonetic_key("kilo") == "kela"
    assert _phonetic_key("caza") == "kasa"
    assert _phonetic_key("cena") == "sena"
    assert _phonetic_key("hola") == "ala"
    assert _phonetic_key("llave") == "yabe"
    assert _phonetic_key("vaca") == "baka"
    assert _phonetic_key("perro") == "pera"
    assert _words_phonetically_close("planeta asul", "planeta azul")
    assert not _words_phonetically_close("planeta azul", "planeta azul z")
    assert not _words_phonetically_close("planeta atril", "planeta azul")
    assert not _last_word_differs_too_much("planeta azul", "planeta azul")
    assert _last_word_differs_too_much("planeta xyz", "planeta azul")


@pytest.mark.parametrize("phrase", ["jarvis", "dile a jarvis", "que"])
def test_parse_tv_request_returns_none_when_only_the_invocation_remains(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "dile a jarvis que ponga un video de trivun en la tele",
        "dile a tsukumo que ponga un video de trivun en la tele",
        "dile a sukumo que ponga un video de trivun en la tele",
        "dile a su kumo que ponga un video de trivun en la tele",
        "dile a tsucumo que ponga un video de trivun en la tele",
        "dile a zukumo que ponga un video de trivun en la tele",
        "a su kumo que ponga un video de trivun en la tele",
        "tsukumo que ponga un video de trivun en la tele",
        "sukumo pon un video de trivun en la tele",
        "su kumo pon un video de trivun en la tele",
    ],
)
def test_parse_tv_request_strips_old_and_new_invocation_spellings(
    phrase: str,
) -> None:
    assert _query(phrase) == "trivun"


@pytest.mark.parametrize(
    "phrase",
    [
        "tsukumo",
        "dile a tsukumo",
        "dile a su kumo que",
        "sukumo",
        "tsucumo",
        "zukumo",
    ],
)
def test_parse_tv_request_returns_none_when_only_the_new_invocation_remains(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("quiero que tsukumo ponga un video de trigun en la tele", "trigun"),
        ("quiero que jarvis ponga un video de trigun en la tele", "trigun"),
        ("quiero que su kumo ponga un video de trigun en la tele", "trigun"),
        ("quiero que sukumo ponga un video de trigun en la tele", "trigun"),
        ("quiero que tsucumo ponga un video de trigun en la tele", "trigun"),
        ("quiero que zukumo ponga un video de trigun en la tele", "trigun"),
        (
            "dile a tsukumo que quiero que ponga un video de trigun en la tele",
            "trigun",
        ),
    ],
)
def test_parse_tv_request_strips_quiero_que_before_the_invocation(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


def test_parse_conectar_strips_quiero_que_before_the_invocation() -> None:
    assert parse_conectar_request(
        "quiero que tsukumo conecte la tele al alexa del living"
    ) == ConectarRequest("living")
    assert parse_conectar_request(
        "quiero que jarvis conecte la tele al alexa del living"
    ) == ConectarRequest("living")


@pytest.mark.parametrize(
    "prefix",
    ["tsukumo,", "jarvis,", "su kumo,", "sukumo,", "tsucumo,", "zukumo,"],
)
def test_parse_tv_request_strips_a_comma_after_the_invocation(prefix: str) -> None:
    assert _query(f"{prefix} pon un video de trigun en la tele") == "trigun"


def test_parse_conectar_strips_a_comma_after_the_invocation() -> None:
    assert parse_conectar_request(
        "tsukumo, conecta la tele al alexa del living"
    ) == ConectarRequest("living")


def test_parse_sonido_strips_a_comma_after_the_invocation() -> None:
    assert (
        parse_sonido_request("tsukumo, devuelve el sonido a la tele") == SonidoRequest()
    )


@pytest.mark.parametrize(
    "prefix",
    ["tsukumo.", "tsukumo!", "tsukumo. ", "tsukumo! "],
)
def test_parse_tv_request_strips_period_or_exclamation_after_the_invocation(
    prefix: str,
) -> None:
    assert _query(f"{prefix}pon un video de trigun en la tele") == "trigun"


def test_parse_conectar_strips_period_or_exclamation_after_the_invocation() -> None:
    assert parse_conectar_request(
        "tsukumo. conecta la tele al alexa del living"
    ) == ConectarRequest("living")
    assert parse_conectar_request(
        "tsukumo! conecta la tele al alexa del living"
    ) == ConectarRequest("living")


def test_parse_sonido_strips_period_or_exclamation_after_the_invocation() -> None:
    assert (
        parse_sonido_request("tsukumo. devuelve el sonido a la tele") == SonidoRequest()
    )
    assert (
        parse_sonido_request("tsukumo! devuelve el sonido a la tele") == SonidoRequest()
    )


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon tsukumo en youtube", "tsukumo"),
        ("pon un video de su kumo en la tele", "su kumo"),
        ("pon jarvis en youtube", "jarvis"),
        (
            "pon un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
        (
            "quiero que tsukumo ponga un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
        (
            "dile a tsukumo que ponga un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
        (
            "tsukumo, pon un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
        ("pon un video de mr. robot en youtube", "mr. robot"),
        ("pon un video de tsukumo. algo en la tele", "tsukumo. algo"),
    ],
)
def test_parse_tv_request_keeps_invocation_and_quiero_que_in_titles(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon un video de paz y me quedo en la tele", "paz y me quedo"),
        (
            "pon un video de amor y quiero que me quieras en la tele",
            "amor y quiero que me quieras",
        ),
    ],
)
def test_parse_tv_request_keeps_y_me_or_y_quiero_que_titles_without_a_verb(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


_SUBJUNTIVOS_TV = (
    ("poner", "pongas", "ponga"),
    ("reproducir", "reproduzcas", "reproduzca"),
    ("tocar", "toques", "toque"),
    ("buscar", "busques", "busque"),
    ("colocar", "coloques", "coloque"),
    ("abrir", "abras", "abra"),
    ("echar", "eches", "eche"),
    ("tirar", "tires", "tire"),
    ("lanzar", "lances", "lance"),
    ("pasar", "pases", "pase"),
    ("mostrar", "muestres", "muestre"),
)


@pytest.mark.parametrize(
    ("tu", "usted"),
    [pytest.param(tu, usted, id=verbo) for verbo, tu, usted in _SUBJUNTIVOS_TV],
)
@pytest.mark.parametrize(
    "frase",
    [
        "quiero que {forma} un video de trigun en la tele",
        "quiero que me {forma} un video de trigun en la tele",
        "quiero que tsukumo {forma} un video de trigun en la tele",
        "quiero que jarvis me {forma} un video de trigun en la tele",
    ],
)
def test_parse_tv_request_accepts_subjunctive_after_quiero_que(
    tu: str, usted: str, frase: str
) -> None:
    assert _query(frase.format(forma=tu)) == "trigun"
    assert _query(frase.format(forma=usted)) == "trigun"


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que conectes la tele al alexa del living",
        "quiero que conecte la tele al alexa del living",
        "quiero que me conectes la tele al alexa del living",
        "quiero que tsukumo conecte la tele al alexa del living",
        "quiero que tsukumo me conecte la tele al alexa del living",
        "dile a tsukumo que quiero que me conectes la tele al alexa del living",
    ],
)
def test_parse_conectar_accepts_subjunctive_after_quiero_que(phrase: str) -> None:
    assert parse_conectar_request(phrase) == ConectarRequest("living")


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que por favor conectes la tele al alexa del living",
        "quiero que por favor me conectes la tele al alexa del living",
        "quiero que tsukumo por favor me conecte la tele al alexa del living",
    ],
)
def test_parse_conectar_accepts_quiero_que_por_favor(phrase: str) -> None:
    assert parse_conectar_request(phrase) == ConectarRequest("living")


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que por favor devuelvas el sonido a la tele",
        "quiero que por favor me devuelvas el sonido a la tele",
        "quiero que tsukumo por favor devuelva el sonido a la tele",
    ],
)
def test_parse_sonido_accepts_quiero_que_por_favor(phrase: str) -> None:
    assert parse_sonido_request(phrase) == SonidoRequest()


def test_parse_tv_request_accepts_quiero_que_por_favor() -> None:
    assert (
        _query("quiero que por favor me pongas un video de trigun en la tele")
        == "trigun"
    )
    assert (
        _query("quiero que tsukumo por favor me ponga un video de trigun en la tele")
        == "trigun"
    )


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que devuelvas el sonido a la tele",
        "quiero que devuelva el sonido a la tele",
        "quiero que me devuelvas el sonido a la tele",
        "quiero que tsukumo devuelva el audio a la tele",
        "quiero que vuelvas el sonido a la tele",
        "quiero que vuelva el sonido a la tele",
        "quiero que regreses el sonido a la tele",
        "quiero que pases el sonido a la tele",
        "quiero que pongas el sonido a la tele",
        "quiero que desconectes el parlante",
        "quiero que tsukumo desconecte el parlante",
        "quiero que me desconectes el parlante",
        "quiero que tsukumo me desconecte el parlante",
    ],
)
def test_parse_sonido_accepts_subjunctive_after_quiero_que(phrase: str) -> None:
    assert parse_sonido_request(phrase) == SonidoRequest()


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que vuelvas en youtube",
        "quiero que prendas la luz",
        "quiero que pongas el aire en 22",
        "quiero que pongas el volumen en 5",
        "devuelvas el sonido a la tele",
        "desconecte el parlante",
        "tsukumo desconecte el parlante",
    ],
)
def test_parse_leaves_subjunctives_outside_quiero_que_alone(phrase: str) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase, speakers=("living",)) is None
    assert parse_sonido_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon quiero que vuelvas en youtube", "quiero que vuelvas"),
        (
            "quiero que pongas un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
        (
            "quiero que me pongas un video de quiero que me quieras en la tele",
            "quiero que me quieras",
        ),
    ],
)
def test_parse_tv_request_keeps_titles_that_start_with_quiero_que(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        ("pon un video de jarvis en la tele", "jarvis"),
        ("pon un video de tsukumo en la tele", "tsukumo"),
        ("pon un video de sukumo en la tele", "sukumo"),
        ("pon un video de su kumo en la tele", "su kumo"),
        ("pon un video de tsucumo en la tele", "tsucumo"),
        ("pon un video de zukumo en la tele", "zukumo"),
        (
            "dile a jarvis que ponga un video de tsukumo en la tele",
            "tsukumo",
        ),
    ],
)
def test_parse_tv_request_keeps_invocation_like_words_in_real_titles(
    phrase: str, expected: str
) -> None:
    assert _query(phrase) == expected


def _texto_values(node: Any) -> list[str]:
    if isinstance(node, dict):
        if node.get("name") == "TEXTO" and isinstance(node.get("values"), list):
            return [
                item["name"]["value"]
                for item in node["values"]
                if isinstance(item, dict)
                and isinstance(item.get("name"), dict)
                and isinstance(item["name"].get("value"), str)
            ]
        for value in node.values():
            found = _texto_values(value)
            if found:
                return found
    elif isinstance(node, list):
        for value in node:
            found = _texto_values(value)
            if found:
                return found
    return []


def test_interaction_model_video_values_all_parse_as_tv_requests() -> None:
    import json

    model_path = Path(__file__).resolve().parents[1] / "interaction-model.es-US.json"
    values = _texto_values(json.loads(model_path.read_text(encoding="utf-8")))
    assert values
    video_values = [
        value
        for value in values
        if "video" in value.lower() or "youtube" in value.lower()
    ]
    assert video_values
    for value in video_values:
        assert isinstance(parse_tv_request(value), TvRequest), value
    assert "pon trivun en la tele" not in values
    assert "pon planeta azul super en la tele" not in values


@pytest.mark.parametrize(
    "verb",
    [
        "apague",
        "apagues",
        "prenda",
        "prendas",
        "encienda",
        "enciendas",
        "suba",
        "subas",
        "baje",
        "bajes",
        "silencie",
        "silencies",
        "mutee",
        "pause",
        "detenga",
        "detengas",
        "pare",
        "pares",
        "cambie",
        "cambies",
    ],
)
def test_parse_tv_request_ignores_a_second_subjunctive_control_order(
    verb: str,
) -> None:
    phrase = "dile a jarvis que ponga un video de trivun y " f"{verb} la luz"
    assert parse_tv_request(phrase) is None


def test_parse_tv_request_strips_only_the_first_verb_and_video_filler() -> None:
    assert _query("pon un video de pases de messi en la tele") == "pases de messi"
    assert (
        _query("pon un video de la muestra de arte en la tele")
        == "la muestra de arte"
    )
    assert _query("un video de pases de messi en la tele") == "pases de messi"
    assert _query("el video de la muestra de arte en la tele") == "la muestra de arte"
    assert (
        _query("pon un video de el video de michael jackson en la tele")
        == "el video de michael jackson"
    )


def test_parse_tv_request_truncates_an_overlong_query() -> None:
    parsed = parse_tv_request("pon en youtube " + "a" * 130)
    assert isinstance(parsed, TvRequest)
    assert len(parsed.query) == 120


def test_parse_search_response_prefers_a_title_with_every_query_word() -> None:
    data = {
        "items": [
            {"id": {"videoId": "aaaaaaaaaaa"}, "snippet": {"title": "Selva amazónica"}},
            {"id": {"videoId": "bbbbbbbbbbb"}, "snippet": {"title": "TRIVUN - Opening"}},
            {"id": {"videoId": "ccccccccccc"}, "snippet": {"title": "Trivun otro video"}},
        ]
    }
    assert parse_search_response(data, "trivun") == YouTubeHit(
        "bbbbbbbbbbb", "TRIVUN - Opening"
    )
    assert parse_search_response(data, "selva amazonica") == YouTubeHit(
        "aaaaaaaaaaa", "Selva amazónica"
    )
    assert parse_search_response(data, "trivun opening") == YouTubeHit(
        "bbbbbbbbbbb", "TRIVUN - Opening"
    )
    assert parse_search_response(data, "norte estelar") == YouTubeHit(
        "aaaaaaaaaaa", "Selva amazónica"
    )
    assert parse_search_response({"items": []}, "trivun") is None


def test_parse_search_response_matches_the_full_title_before_truncation() -> None:
    data = {
        "items": [
            {
                "id": {"videoId": "aaaaaaaaaaa"},
                "snippet": {"title": "x" * 70 + " Trivun Opening"},
            },
            {
                "id": {"videoId": "bbbbbbbbbbb"},
                "snippet": {"title": "Trivun Opening Cover"},
            },
        ]
    }
    hit = parse_search_response(data, "trivun opening")
    assert hit is not None
    assert hit.video_id == "aaaaaaaaaaa"
    assert len(hit.title) == 60 and hit.title.endswith("…")


def test_parse_search_response_skips_malformed_items() -> None:
    assert parse_search_response({"items": "nope"}, "x") is None
    assert parse_search_response({"items": [5]}, "x") is None
    assert parse_search_response({"items": [{"id": "nope"}]}, "x") is None
    hit = parse_search_response(
        {"items": [{"id": {"videoId": _VIDEO_ID}, "snippet": "nope"}]}, "x"
    )
    assert hit == YouTubeHit(_VIDEO_ID, "")


def test_explicit_video_id_only_from_a_youtube_url() -> None:
    assert explicit_video_id("https://www.youtube.com/watch?v=dQw4w9WgXcQ") == "dQw4w9WgXcQ"
    assert explicit_video_id("https://youtu.be/dQw4w9WgXcQ") == "dQw4w9WgXcQ"
    assert explicit_video_id("dQw4w9WgXcQ") is None
    assert explicit_video_id("planetaazulz") is None
    assert explicit_video_id("norte estelar") is None
    assert parse_search_response(
        {"items": [{"id": {"videoId": _VIDEO_ID}, "snippet": {"title": "Estelar &amp; Rock"}}]}
    ) == YouTubeHit(_VIDEO_ID, "Estelar & Rock")
    assert parse_search_response({"items": [{"id": {"videoId": "short"}}]}) is None
    assert parse_search_response({"items": []}) is None
    assert parse_search_response("nope") is None
    hit = parse_search_response(
        {"items": [{"id": {"videoId": _VIDEO_ID}, "snippet": {"title": "x" * 80}}]}
    )
    assert hit is not None and len(hit.title) == 60 and hit.title.endswith("…")
    assert speech_for_tv(title="Estelar") == TEXTOS.abriendo.format(title="Estelar")
    assert speech_for_tv(title="") == TEXTOS.abriendo_video
    assert sanitize_title("  A\u0000B  ") == "AB"


@pytest.mark.asyncio
async def test_youtube_client_reads_only_id_and_title_and_sends_key_in_a_header() -> None:
    seen: dict[str, Any] = {}

    async def search(request: web.Request) -> web.Response:
        seen["query"] = dict(request.query)
        seen["key_header"] = request.headers.get("X-Goog-Api-Key")
        return web.json_response(
            {"items": [{"id": {"videoId": _VIDEO_ID}, "snippet": {"title": "Opening"}}]}
        )

    app = web.Application()
    app.router.add_get("/search", search)
    server = TestServer(app)
    await server.start_server()
    try:
        async with aiohttp.ClientSession() as session:
            client = YouTubeClient(session, _API_KEY, search_url=str(server.make_url("/search")))
            hit = await client.search("trivun", timeout=2)
        assert hit == YouTubeHit(_VIDEO_ID, "Opening")
        assert seen["query"]["q"] == "trivun"
        assert seen["query"]["type"] == "video"
        assert seen["query"]["part"] == "snippet"
        assert seen["query"]["maxResults"] == "5"
        assert "key" not in seen["query"]
        assert seen["key_header"] == _API_KEY
        assert _API_KEY not in repr(client)
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_youtube_client_errors_hide_the_key() -> None:
    async def empty(_request: web.Request) -> web.Response:
        return web.json_response({"items": []})

    async def denied(_request: web.Request) -> web.Response:
        return web.Response(status=403, text=_API_KEY)

    async def redirect(_request: web.Request) -> web.Response:
        raise web.HTTPFound(location="https://example.invalid/watch")

    async def garbage(_request: web.Request) -> web.Response:
        return web.Response(text="nope", content_type="text/plain")

    app = web.Application()
    app.router.add_get("/empty", empty)
    app.router.add_get("/denied", denied)
    app.router.add_get("/redirect", redirect)
    app.router.add_get("/garbage", garbage)
    server = TestServer(app)
    await server.start_server()
    try:
        async with aiohttp.ClientSession() as session:
            empty_client = YouTubeClient(session, _API_KEY, search_url=str(server.make_url("/empty")))
            assert await empty_client.search("nada", timeout=2) is None

            denied_client = YouTubeClient(
                session, _API_KEY, search_url=str(server.make_url("/denied"))
            )
            with pytest.raises(YoutubeError) as denied_exc:
                await denied_client.search("nada", timeout=2)
            assert denied_exc.value.kind == "http_error"
            assert _API_KEY not in str(denied_exc.value)

            redirect_client = YouTubeClient(
                session, _API_KEY, search_url=str(server.make_url("/redirect"))
            )
            with pytest.raises(YoutubeError) as redirect_exc:
                await redirect_client.search("nada", timeout=2)
            assert redirect_exc.value.kind == "redirect"

            garbage_client = YouTubeClient(
                session, _API_KEY, search_url=str(server.make_url("/garbage"))
            )
            with pytest.raises(YoutubeError) as garbage_exc:
                await garbage_client.search("nada", timeout=2)
            assert garbage_exc.value.kind == "invalid_response"

            with pytest.raises(YoutubeError) as timeout_exc:
                await empty_client.search("nada", timeout=0)
            assert timeout_exc.value.kind == "timeout"
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_action_open_builds_a_client_and_close_drops_it() -> None:
    action = YouTubeAction.try_create(_tv_config())
    assert action is not None
    await action.open()
    try:
        assert isinstance(action._searcher, YouTubeClient)
        assert action._session is not None and not action._session.closed
    finally:
        await action.close()
    assert action._session is None
    action._searcher = None
    action._session = None
    await action.close()


@pytest.mark.asyncio
async def test_action_stops_before_home_assistant_when_the_claim_is_unusable() -> None:
    ha = _HA()
    action = YouTubeAction.try_create(_tv_config(), searcher=_Search(hit=YouTubeHit("short", "x")))
    assert action is not None
    request = parse_tv_request("pon un video de algo en youtube")
    assert request is not None
    missed = await action.run(request, _ctx(ha))
    assert missed.outcome == "youtube_tv_no_result"
    assert missed.log_fields == {"query": request.query}
    assert ha.calls == []

    invalid = await action.run(object(), _ctx(ha))
    assert invalid.outcome == "youtube_tv_invalid"

    clock = _Clock()
    tight = await action.run(request, _ctx(ha, left=1.1, clock=clock))
    assert tight.outcome == "youtube_tv_search_deadline"
    assert tight.log_fields == {"query": request.query}

    no_key = YouTubeAction.try_create(_tv_config())
    assert no_key is not None
    missing = await no_key.run(request, _ctx(_HA()))
    assert missing.outcome == "youtube_tv_no_key"
    assert missing.log_fields == {"query": request.query}

    url_request = parse_tv_request("pon https://youtu.be/dQw4w9WgXcQ en la tele")
    assert url_request is not None
    late = await action.run(url_request, _ctx(_HA(), left=0.1))
    assert late.outcome == "youtube_tv_launch_deadline"
    assert late.log_fields == {
        "query": url_request.query,
        "video": "dQw4w9WgXcQ",
        "title": "",
    }

    search_error = _Search()
    search_error.error = YoutubeError("timeout")
    failing_search = YouTubeAction.try_create(_tv_config(), searcher=search_error)
    assert failing_search is not None
    failed = await failing_search.run(request, _ctx(_HA()))
    assert failed.outcome == "youtube_tv_search_timeout"
    assert failed.log_fields == {"query": request.query}

    late_request = parse_tv_request("pon norte estelar en youtube")
    assert late_request is not None
    good = YouTubeAction.try_create(_tv_config(), searcher=_Search())
    assert good is not None

    broken = _HA(error_on="script.turn_on")
    played = await good.run(late_request, _ctx(broken))
    assert played.outcome == "youtube_tv_launch_http_error"
    assert played.speech == TEXTOS.launch_fail
    assert played.log_fields == {
        "query": late_request.query,
        "video": _VIDEO_ID,
        "title": "Norte Estelar",
    }
    assert broken.calls == ["script.turn_on"]

    with pytest.raises(RuntimeError, match="boom"):
        await good.run(late_request, _ctx(_HA(boom_on="script.turn_on")))


class _RecordingLaunchHA:
    """Records the exact variables sent to script.turn_on."""

    def __init__(self) -> None:
        self.payloads: list[dict[str, Any]] = []

    async def call_service(
        self,
        domain: str,
        service: str,
        data: dict[str, Any],
        *,
        timeout: float,
    ) -> None:
        del domain, service, timeout
        self.payloads.append(data)


@pytest.mark.asyncio
async def test_launch_sends_speaker_variables_only_when_configured() -> None:
    request = parse_tv_request("pon https://youtu.be/dQw4w9WgXcQ en la tele")
    assert request is not None

    plain = _RecordingLaunchHA()
    without = YouTubeAction.try_create(_tv_config(), searcher=_Search())
    assert without is not None
    await without.run(request, _ctx(plain))
    assert plain.payloads[-1]["variables"] == {
        "entidad": "media_player.lg_tv",
        "video": "dQw4w9WgXcQ",
        "salida_sonido": "bt_soundbar",
        "volumen_minimo": 0.2,
    }

    without_speaker = _RecordingLaunchHA()
    no_volume = YouTubeAction.try_create(
        _tv_config(min_volume=0.0), searcher=_Search()
    )
    assert no_volume is not None
    await no_volume.run(request, _ctx(without_speaker))
    assert without_speaker.payloads[-1]["variables"] == {
        "entidad": "media_player.lg_tv",
        "video": "dQw4w9WgXcQ",
        "salida_sonido": "bt_soundbar",
        "volumen_minimo": 0.0,
    }

    with_speaker = _RecordingLaunchHA()
    configured = YouTubeAction.try_create(
        _tv_config(
            speaker_entity_id="media_player.echo_sala",
            speaker_bt_source="TV Sala[Audio]",
            min_volume=0.3,
        ),
        searcher=_Search(),
    )
    assert configured is not None
    await configured.run(request, _ctx(with_speaker))
    assert with_speaker.payloads[-1]["variables"] == {
        "entidad": "media_player.lg_tv",
        "video": "dQw4w9WgXcQ",
        "salida_sonido": "bt_soundbar",
        "altavoz": "media_player.echo_sala",
        "altavoz_fuente": "TV Sala[Audio]",
        "volumen_minimo": 0.3,
    }


@pytest.mark.asyncio
async def test_launch_uses_area_speaker_fallback_and_profile_wait() -> None:
    request = TvRequest(query="https://youtu.be/dQw4w9WgXcQ")
    config = _tv_config(
        speakers={"living": SpeakerConfig("media_player.echo_living", "Echo Living")},
        speaker_entity_id="media_player.default",
        speaker_bt_source="Default BT",
        profile_wait=0,
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None

    living = _RecordingLaunchHA()
    await action.run(request, _ctx(living, area="living"))
    assert living.payloads[-1]["variables"] == {
        "entidad": "media_player.lg_tv",
        "video": "dQw4w9WgXcQ",
        "salida_sonido": "bt_soundbar",
        "volumen_minimo": 0.2,
        "altavoz": "media_player.echo_living",
        "altavoz_fuente": "Echo Living",
        "espera_perfil": 0,
    }

    dormitorio = _RecordingLaunchHA()
    await action.run(request, _ctx(dormitorio, area="dormitorio"))
    assert dormitorio.payloads[-1]["variables"]["altavoz"] == "media_player.default"
    assert dormitorio.payloads[-1]["variables"]["altavoz_fuente"] == "Default BT"
    assert dormitorio.payloads[-1]["variables"]["espera_perfil"] == 0

    no_area = _RecordingLaunchHA()
    await action.run(request, _ctx(no_area))
    assert no_area.payloads[-1]["variables"]["altavoz"] == "media_player.default"

    no_fallback = YouTubeAction.try_create(
        _tv_config(speakers={"living": SpeakerConfig("media_player.echo_living", "Echo")}),
        searcher=_Search(),
    )
    assert no_fallback is not None
    other = _RecordingLaunchHA()
    await no_fallback.run(request, _ctx(other, area="cocina"))
    assert "altavoz" not in other.payloads[-1]["variables"]
    assert "altavoz_fuente" not in other.payloads[-1]["variables"]


def test_action_match_marks_the_correction_and_leaves_exact_titles_alone() -> None:
    config = YouTubeTvConfig(
        enabled=True,
        tv_entity_id="media_player.lg_tv",
        sound_output="bt_soundbar",
        api_key=_API_KEY,
        favorites=("Trivun", "Norte Estelar"),
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None
    assert action.match("a jarvis que ponga 1 video de tribu en la tele") == TvRequest(
        query="Trivun", corrected_from="tribu"
    )
    assert action.match("pon norte estelar en youtube") == TvRequest(
        query="norte estelar"
    )
    assert action.match("ponga 1 video de") == TvEmptyRequest()


def test_help_text_mentions_the_tv_only_when_the_action_is_on() -> None:
    action = YouTubeAction.try_create(_tv_config())
    assert action is not None
    assert "YouTube en la tele" in action.help_extra
    assert textos_youtube("es").ayuda == action.help_extra
    assert YouTubeAction.try_create(YouTubeTvConfig()) is None
    assert TEXTOS.no_query and TEXTOS.no_key and TEXTOS.no_result
    assert TEXTOS.search_fail and TEXTOS.launch_fail


def test_youtube_texts_are_chosen_by_language() -> None:
    assert textos_youtube("es") is textos_youtube("es_CL")
    assert textos_youtube("ES") is textos_youtube("es")
    with pytest.raises(ValueError, match="sin textos de YouTube"):
        textos_youtube("en")


def test_youtube_config_reads_the_key_only_when_enabled(tmp_path: Path) -> None:
    reads: list[str] = []

    def read(path: Any) -> str:
        reads.append(str(path))
        raise AssertionError("must not read the key file while disabled")

    off = load_youtube_config(
        {"enabled": False, "api_key_file": "missing_key"},
        base_dir=tmp_path,
        read_secret=read,
    )
    assert off.enabled is False
    assert off.api_key == ""
    assert reads == []

    on = load_youtube_config(
        {"enabled": True, "api_key_file": "key"},
        base_dir=tmp_path,
        read_secret=lambda path: "KEY",
    )
    assert on.api_key == "KEY"
    assert "KEY" not in repr(on)


def test_load_youtube_config_rejects_malformed_tables_and_values(tmp_path: Path) -> None:
    read_secret = lambda path: "SECRET"  # noqa: E731
    with pytest.raises(ValueError, match="must be a table"):
        load_youtube_config("not-a-table", base_dir=tmp_path, read_secret=read_secret)
    with pytest.raises(ValueError, match="enabled must be a boolean"):
        load_youtube_config(
            {"enabled": "yes"}, base_dir=tmp_path, read_secret=read_secret
        )
    with pytest.raises(ValueError, match="tv_entity_id"):
        load_youtube_config(
            {"tv_entity_id": "not an id"}, base_dir=tmp_path, read_secret=read_secret
        )
    with pytest.raises(ValueError, match="sound_output"):
        load_youtube_config(
            {"sound_output": 5}, base_dir=tmp_path, read_secret=read_secret
        )
    with pytest.raises(ValueError, match="api_key_file"):
        load_youtube_config(
            {"enabled": True, "api_key_file": "  "},
            base_dir=tmp_path,
            read_secret=read_secret,
        )
    with pytest.raises(ValueError, match="must be set together"):
        load_youtube_config(
            {"speaker_entity_id": "media_player.echo"},
            base_dir=tmp_path,
            read_secret=read_secret,
        )
    with pytest.raises(ValueError, match="speaker_bt_source"):
        load_youtube_config(
            {"speaker_bt_source": "x" * 101},
            base_dir=tmp_path,
            read_secret=read_secret,
        )
    with pytest.raises(ValueError, match="look like 'media_player.object_id'"):
        load_youtube_config(
            {"speaker_entity_id": "light.echo", "speaker_bt_source": "Echo"},
            base_dir=tmp_path,
            read_secret=read_secret,
        )
    with pytest.raises(ValueError, match="min_volume"):
        load_youtube_config({"min_volume": True}, base_dir=tmp_path, read_secret=read_secret)
    with pytest.raises(ValueError, match="profile_wait"):
        load_youtube_config({"profile_wait": 21}, base_dir=tmp_path, read_secret=read_secret)
    with pytest.raises(ValueError, match="profile_wait"):
        load_youtube_config(
            {"profile_wait": True}, base_dir=tmp_path, read_secret=read_secret
        )
    with pytest.raises(ValueError, match="favorites must be a list"):
        load_youtube_config({"favorites": "Trivun"}, base_dir=tmp_path, read_secret=read_secret)
    with pytest.raises(ValueError, match="favorites entries"):
        load_youtube_config({"favorites": ["!!!"]}, base_dir=tmp_path, read_secret=read_secret)


def test_load_youtube_config_accepts_favorites_and_profile_wait(tmp_path: Path) -> None:
    cfg = load_youtube_config(
        {
            "favorites": ["Trigger", "Trigger", "Norte Estelar"],
            "profile_wait": 20,
            "sound_output": "tv_speaker",
        },
        base_dir=tmp_path,
        read_secret=lambda path: "SECRET",
    )
    assert cfg.favorites == ("Trigger", "Norte Estelar")
    assert cfg.profile_wait == 20
    assert cfg.sound_output == "tv_speaker"
    assert cfg.min_volume == 0.2
    assert cfg.tv_entity_id == "media_player.lg_tv"


def test_load_youtube_config_speakers_by_area(tmp_path: Path) -> None:
    devices = {"dev-1": "living", "dev-2": "cocina"}
    cfg = load_youtube_config(
        {
            "speakers": {
                "living": {
                    "entity_id": "media_player.echo_living",
                    "bt_source": "Echo Living",
                }
            }
        },
        base_dir=tmp_path,
        read_secret=lambda path: "SECRET",
        devices=devices,
    )
    assert cfg.speakers == {
        "living": SpeakerConfig("media_player.echo_living", "Echo Living")
    }

    with pytest.raises(ValueError, match="not an area in \\[devices\\]"):
        load_youtube_config(
            {"speakers": {"patio": {"entity_id": "media_player.echo_patio", "bt_source": "Echo"}}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="must be a table by area"):
        load_youtube_config(
            {"speakers": []},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="must be a table"):
        load_youtube_config(
            {"speakers": {"living": "nope"}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="must set entity_id and bt_source together"):
        load_youtube_config(
            {"speakers": {"living": {"entity_id": "media_player.echo_living"}}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="must look like"):
        load_youtube_config(
            {"speakers": {"living": {"entity_id": "light.echo", "bt_source": "Echo"}}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="at most 100 characters"):
        load_youtube_config(
            {"speakers": {"living": {"entity_id": "media_player.echo", "bt_source": "x" * 101}}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )
    with pytest.raises(ValueError, match="non-empty string"):
        load_youtube_config(
            {"speakers": {"living": {"entity_id": "media_player.echo", "bt_source": " "}}},
            base_dir=tmp_path,
            read_secret=lambda path: "SECRET",
            devices=devices,
        )


def test_load_youtube_config_speaker_names(tmp_path: Path) -> None:
    devices = {"dev-1": "living", "dev-2": "patio"}
    cfg = load_youtube_config(
        {
            "speakers": {
                "living": {
                    "entity_id": "media_player.echo_living",
                    "bt_source": "Echo Living",
                    "names": ["Cocina", " cocina ", "Sala de estar"],
                },
                "patio": {
                    "entity_id": "media_player.echo_patio",
                    "bt_source": "Echo Patio",
                    "names": ["Terraza"],
                },
            }
        },
        base_dir=tmp_path,
        read_secret=lambda path: "SECRET",
        devices=devices,
    )
    assert cfg.speakers["living"].names == ("Cocina", "Sala de estar")
    assert cfg.speakers["patio"].names == ("Terraza",)

    for names, mensaje in (
        ("Cocina", "must be a list of at most 20 strings"),
        (["x"] * 21, "must be a list of at most 20 strings"),
        ([1], "must be a list of strings"),
        ([" "], "must be a list of strings"),
        (["!"], "must contain letters or digits"),
        (["x" * 41], "must be at most 40 characters"),
    ):
        with pytest.raises(ValueError, match=mensaje):
            load_youtube_config(
                {
                    "speakers": {
                        "living": {
                            "entity_id": "media_player.echo_living",
                            "bt_source": "Echo Living",
                            "names": names,
                        }
                    }
                },
                base_dir=tmp_path,
                read_secret=lambda path: "SECRET",
                devices=devices,
            )

    for speakers in (
        {
            "living": {
                "entity_id": "media_player.echo_living",
                "bt_source": "Echo Living",
                "names": ["patio"],
            },
            "patio": {
                "entity_id": "media_player.echo_patio",
                "bt_source": "Echo Patio",
            },
        },
        {
            "living": {
                "entity_id": "media_player.echo_living",
                "bt_source": "Echo Living",
                "names": ["Living"],
            }
        },
    ):
        with pytest.raises(ValueError, match="repeats the speaker name"):
            load_youtube_config(
                {"speakers": speakers},
                base_dir=tmp_path,
                read_secret=lambda path: "SECRET",
                devices=devices,
            )


def test_load_youtube_config_keeps_an_absolute_key_path(tmp_path: Path) -> None:
    key_path = tmp_path / "youtube_key"
    seen: list[Path] = []

    def read_secret(path: Path) -> str:
        seen.append(path)
        return "SECRET"

    cfg = load_youtube_config(
        {"enabled": True, "api_key_file": str(key_path)},
        base_dir=tmp_path / "otro",
        read_secret=read_secret,
    )
    assert seen == [key_path]
    assert cfg.api_key == "SECRET"


@pytest.mark.asyncio
async def test_youtube_client_rejects_a_top_level_non_object() -> None:
    async def array(_request: web.Request) -> web.Response:
        return web.json_response([{"id": {"videoId": _VIDEO_ID}}])

    app = web.Application()
    app.router.add_get("/array", array)
    server = TestServer(app)
    await server.start_server()
    try:
        async with aiohttp.ClientSession() as session:
            client = YouTubeClient(
                session, _API_KEY, search_url=str(server.make_url("/array"))
            )
            with pytest.raises(YoutubeError) as exc_info:
                await client.search("trivun", timeout=2)
        assert exc_info.value.kind == "invalid_response"
    finally:
        await server.close()


@pytest.mark.asyncio
async def test_resolve_and_launch_reject_invalid_inputs() -> None:
    action = YouTubeAction.try_create(_tv_config())
    assert action is not None
    ctx = _ctx(_HA())

    _, _, early = await action._resolve(TvRequest(query=""), ctx)
    assert early == ActionResult(TEXTOS.launch_fail, "youtube_tv_invalid")

    invalid_video = await action._launch(ctx, "short", "", TvRequest(query="x"))
    assert invalid_video.outcome == "youtube_tv_invalid"

    broken = YouTubeAction.try_create(
        YouTubeTvConfig(
            enabled=True, tv_entity_id="", sound_output="bt_soundbar", api_key=_API_KEY
        )
    )
    assert broken is not None
    invalid_entity = await broken._launch(ctx, _VIDEO_ID, "", TvRequest(query="x"))
    assert invalid_entity.outcome == "youtube_tv_invalid"


@pytest.mark.parametrize(
    "phrase",
    [
        "vuelve el sonido a la tele",
        "devuelve el sonido a la televisión",
        "que suene en la tele",
        "que suene por la tele",
        "desconecta el parlante",
        "desconecta el altavoz de la tele",
        "dile a jarvis que devuelva el audio a la tele",
        "por favor vuelve el sonido a la tele",
        "vuelve el sonido a la tele por favor",
    ],
)
def test_parse_sonido_recognizes_the_clear_phrases(phrase: str) -> None:
    assert parse_sonido_request(phrase) == SonidoRequest()


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que devuelva el sonido a la tele",
        "dile a tsukumo que quiero que devuelva el sonido a la tele",
        "quiero que tsukumo devuelva el sonido a la tele",
        "quiero que jarvis vuelva el sonido a la tele",
        "tsukumo, quiero que devuelva el audio a la tele",
    ],
)
def test_parse_sonido_accepts_quiero_que_and_invocation(phrase: str) -> None:
    assert parse_sonido_request(phrase) == SonidoRequest()


@pytest.mark.parametrize(
    "phrase",
    [
        "",
        "pon norte estelar en la tele",
        "pon un video de sonido en la tele",
        "sube el volumen de la tele",
        "desconecta la luz",
        "prende la tele",
        "vuelve el sonido",
        "que suene la tele",
        "vuelve el sonido a la tele y apaga la luz",
        "apaga la luz y pon norte estelar en la tele",
    ],
)
def test_parse_sonido_leaves_anything_else_for_the_model(phrase: str) -> None:
    assert parse_sonido_request(phrase) is None


def test_action_match_returns_sonido_instead_of_a_video_search() -> None:
    action = YouTubeAction.try_create(_tv_config(), searcher=_Search())
    assert action is not None
    assert action.match("vuelve el sonido a la tele") == SonidoRequest()
    assert action.match("que suene en la tele") == SonidoRequest()
    assert action.match("desconecta el parlante") == SonidoRequest()
    assert action.match("pon norte estelar en la tele") is None


@pytest.mark.parametrize(
    ("phrase", "espera"),
    [
        ("conecta la tele al alexa del terraza", ConectarRequest("terraza")),
        ("conecta la tv al echo del living", ConectarRequest("living")),
        ("conecta el televisor al eco de la sala", ConectarRequest("sala")),
        ("conecta la television al parlante del patio", ConectarRequest("patio")),
        ("conecta la tele al alexa del terraza por favor", ConectarRequest("terraza")),
        ("a jarvis que conecta la tele al alexa del terraza", ConectarRequest("terraza")),
    ],
)
def test_parse_conectar_recognizes_connect_only_phrases(
    phrase: str, espera: ConectarRequest
) -> None:
    assert parse_conectar_request(phrase) == espera


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta la tele al alexa del terraza y reproduce norte estelar en youtube",
        "conecta la tele",
        "conecta la luz al alexa del living",
        "conecta el parlante del living y apaga la luz",
        "pon norte estelar en youtube",
        "",
    ],
)
def test_parse_conectar_leaves_other_phrases_alone(phrase: str) -> None:
    assert parse_conectar_request(phrase) is None


@pytest.mark.parametrize(
    ("phrase", "espera"),
    [
        (
            "conecta la tele al alexa del terraza y reproduce norte estelar en youtube",
            TvRequest(query="norte estelar", speaker="terraza"),
        ),
        (
            "conecta la tv al eco de la sala y pon X en youtube",
            TvRequest(query="X", speaker="sala"),
        ),
        (
            "reproduce norte estelar en youtube en el alexa del living",
            TvRequest(query="norte estelar", speaker="living"),
        ),
        (
            "pon un video de gatitos en youtube en el echo del patio",
            TvRequest(query="gatitos", speaker="patio"),
        ),
        (
            "a jarvis que reproduzca norte estelar en youtube en la alexa del living",
            TvRequest(query="norte estelar", speaker="living"),
        ),
        (
            "conecta la tele al alexa del terraza y reproduce un video en youtube",
            TvEmptyRequest(speaker="terraza"),
        ),
    ],
)
def test_parse_tv_request_separates_a_clear_speaker_mention(
    phrase: str, espera: TvRequest | TvEmptyRequest
) -> None:
    assert parse_tv_request(phrase) == espera


@pytest.mark.parametrize(
    ("phrase", "espera"),
    [
        (
            "conecta la tele al alexa del quincho y reproduce X en youtube",
            TvRequest(query="X", speaker="quincho"),
        ),
        (
            "conecta la tele al alexa del living y reproduce X en youtube",
            TvRequest(query="X", speaker="living"),
        ),
        (
            "reproduce X en youtube en el alexa del living",
            TvRequest(query="X", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y pon X en youtube",
            TvRequest(query="X", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y pon un video de gatitos",
            TvRequest(query="gatitos", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y reproduce X",
            TvRequest(query="X", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y toca X",
            TvRequest(query="X", speaker="living"),
        ),
        (
            "quiero que conectes la tele al alexa del quincho y reproduce X en youtube",
            TvRequest(query="X", speaker="quincho"),
        ),
    ],
)
def test_parse_tv_request_connect_continuations_and_quiero_que(
    phrase: str, espera: TvRequest | TvEmptyRequest
) -> None:
    assert parse_tv_request(phrase, speakers=("living", "quincho")) == espera


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta la tele al alexa del living y pon el aire en 22",
        "conecta la tele al alexa del living y pon el volumen en 5",
        "conecta la tele al alexa del living y pon el volumen al 50",
        "conecta la tele al alexa del living y pon la luz roja",
        "conecta la tele al alexa del living y pon la luz al 30",
    ],
)
def test_parse_tv_request_leaves_other_pon_orders_alone(phrase: str) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta la tele al alexa del living y pon despacito en youtube y apaga la luz",
        "conecta la tele al alexa del living y reproduce despacito en youtube y apaga la luz",
    ],
)
def test_parse_tv_request_ignores_three_chained_orders(phrase: str) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta la tele al alexa del living y quiero que apagues la luz",
        "conecta la tele al alexa del living y quiero que me apagues la luz",
        "pon despacito en youtube por el alexa del living y apaga la luz",
        "pon despacito en youtube por el alexa del living y quiero que apagues la luz",
        "pon despacito en youtube y quiero que apagues la luz",
    ],
)
def test_parse_tv_request_ignores_second_order_inside_speaker_name(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "pon despacito en youtube por el alexa del living y quiero que me apagues la luz",
        "pon despacito en youtube por el alexa del living y quiero que por favor apagues la luz",
        "pon despacito en youtube y quiero que me apagues la luz",
        "pon despacito en youtube y quiero que por favor apagues la luz",
    ],
)
def test_parse_tv_request_rejects_second_order_with_me_or_por_favor(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "pon despacito en youtube y por favor quiero que apagues la luz",
        "pon despacito en youtube y por favor quiero que me apagues la luz",
        "pon despacito en youtube por el alexa del living y por favor quiero que apagues la luz",
        "conecta la tele al alexa del living y por favor quiero que apagues la luz",
        "conecta la tele al alexa del living y por favor quiero que me apagues la luz",
    ],
)
def test_parse_rejects_second_order_with_por_favor_before_quiero_que(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "pon despacito en youtube y me apaga la luz",
        "pon despacito en youtube y por favor apaga la luz",
        "pon despacito en youtube y por favor me apaga la luz",
        "pon despacito en youtube y quiero que me apagues la luz",
        "pon despacito en youtube y quiero que por favor apagues la luz",
        "pon despacito en youtube y quiero que por favor me apagues la luz",
        "pon despacito en youtube por el alexa del living y me apaga la luz",
        "pon despacito en youtube por el alexa del living y por favor apaga la luz",
        "pon despacito en youtube por el alexa del living y quiero que me apagues la luz",
        "pon despacito en youtube por el alexa del living y quiero que por favor apagues la luz",
        "pon despacito en youtube por el alexa del living y quiero que por favor me apagues la luz",
        "conecta la tele al alexa del living y me apaga la luz",
        "conecta la tele al alexa del living y por favor apaga la luz",
        "conecta la tele al alexa del living y por favor me apaga la luz",
        "conecta la tele al alexa del living y quiero que me apagues la luz",
        "conecta la tele al alexa del living y quiero que por favor apagues la luz",
        "conecta la tele al alexa del living y quiero que por favor me apagues la luz",
    ],
)
def test_three_routes_reject_control_second_order_combinations(phrase: str) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    ("phrase", "expected"),
    [
        (
            "conecta la tele al alexa del living y me pones despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y por favor pon despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y por favor me pones despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y quiero que me pongas despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y quiero que por favor me pongas despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
    ],
)
def test_connection_chains_youtube_order_with_me_or_por_favor(
    phrase: str, expected: TvRequest
) -> None:
    assert parse_tv_request(phrase, speakers=("living",)) == expected
    assert parse_conectar_request(phrase, speakers=("living",)) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "quiero que tsukumo apague la luz",
        "quiero que jarvis ponga el aire en 22",
        "quiero que tsukumo suba el volumen",
        "tsukumo, apaga la luz",
        "tsukumo, pon el volumen en 5",
    ],
)
def test_parse_tv_request_leaves_lights_air_and_volume_to_control(
    phrase: str,
) -> None:
    assert parse_tv_request(phrase) is None


def test_parse_conectar_accepts_quiero_que_connect() -> None:
    assert parse_conectar_request(
        "quiero que conectes la tele al alexa del quincho", speakers=("quincho",)
    ) == ConectarRequest("quincho")


@pytest.mark.asyncio
async def test_action_conecta_un_parlante_nombrado_o_responde_desconocido() -> None:
    config = _tv_config(
        speakers={
            "living": SpeakerConfig("media_player.echo_living", "Echo Living")
        }
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None
    assert action.match("conecta el parlante del living") == ConectarRequest("living")
    assert action.match(
        "quiero que me conectes el parlante del living"
    ) == ConectarRequest("living")

    unknown = await action.run(
        action.match("conecta el parlante del patio"), _ctx(_RecordingLaunchHA())
    )
    assert unknown.outcome == "conectar_tv_speaker_unknown"
    assert "patio" in unknown.speech and "living" in unknown.speech


@pytest.mark.parametrize(
    ("phrase", "espera"),
    [
        ("pon el eco del bosque en youtube", "el eco del bosque"),
        ("reproduce el eco del bosque en youtube", "el eco del bosque"),
        ("pon alexa del living en youtube", "alexa del living"),
        ("reproduce norte estelar del living en youtube", "norte estelar del living"),
        ("pon la tele en el video de alexa en youtube", "la tele en el video de alexa"),
    ],
)
def test_parse_tv_request_keeps_speaker_words_inside_titles(
    phrase: str, espera: str
) -> None:
    assert _query(phrase) == espera
    assert isinstance(parse_tv_request(phrase), TvRequest)
    assert parse_tv_request(phrase).speaker is None


def test_action_match_keeps_the_named_speaker_when_correcting_favorites() -> None:
    config = _tv_config()
    config = YouTubeTvConfig(
        enabled=True,
        tv_entity_id="media_player.lg_tv",
        sound_output="bt_soundbar",
        api_key=_API_KEY,
        favorites=("Norte Estelar",),
        speakers={"living": SpeakerConfig("media_player.echo_living", "Echo Living")},
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None
    assert action.match("conecta la tele al alexa del living") == ConectarRequest(
        speaker="living"
    )
    assert action.match("reproduce norte estela en youtube en el alexa del living") == TvRequest(
        query="Norte Estelar", corrected_from="norte estela", speaker="living"
    )


def test_action_help_mentions_new_texts() -> None:
    action = YouTubeAction.try_create(
        _tv_config(speakers={"living": SpeakerConfig("media_player.echo_living", "Echo")}),
        searcher=_Search(),
    )
    assert action is not None
    assert "YouTube en la tele" in action.help_extra
    assert TEXTOS.altavoz_desconocido
    assert TEXTOS.conectar_listo and TEXTOS.conectar_fallo


@pytest.mark.asyncio
async def test_conectar_llama_el_script_sin_abrir_youtube() -> None:
    config = _tv_config(
        speakers={
            "living": SpeakerConfig(
                "media_player.echo_living",
                "Echo Living",
                names=("sala de estar", "terraza"),
            )
        },
        min_volume=0.3,
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None
    ha = _RecordingLaunchHA()

    result = await action.run(
        action.match("conecta la tele al alexa del terraza"), _ctx(ha)
    )

    assert (result.speech, result.outcome) == (
        TEXTOS.conectar_listo.format(nombre="terraza"),
        "conectar_tv_ok",
    )
    assert ha.payloads[-1] == {
        "entity_id": "script.asistente_tele_conectar",
        "variables": {
            "entidad": "media_player.lg_tv",
            "altavoz": "media_player.echo_living",
            "altavoz_fuente": "Echo Living",
            "salida_sonido": "bt_soundbar",
            "volumen_minimo": 0.3,
        },
    }

    por_area = _RecordingLaunchHA()
    result = await action.run(
        action.match("conecta la tv al eco del living"), _ctx(por_area)
    )
    assert result.speech == TEXTOS.conectar_listo.format(nombre="living")
    assert por_area.payloads[-1]["variables"]["altavoz"] == "media_player.echo_living"


@pytest.mark.asyncio
async def test_play_con_altavoz_nombrado_usa_ese_altavoz_y_no_el_del_area() -> None:
    config = _tv_config(
        speakers={
            "living": SpeakerConfig("media_player.echo_living", "Echo Living"),
            "terraza": SpeakerConfig("media_player.echo_terraza", "Echo Terraza"),
        }
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None
    ha = _RecordingLaunchHA()

    result = await action.run(
        action.match(
            "conecta la tele al alexa del terraza y reproduce norte estelar en youtube"
        ),
        _ctx(ha, area="living"),
    )

    assert result.outcome == "youtube_tv_ok"
    variables = ha.payloads[-1]["variables"]
    assert variables["altavoz"] == "media_player.echo_terraza"
    assert variables["altavoz_fuente"] == "Echo Terraza"

    otro = _RecordingLaunchHA()
    result = await action.run(
        action.match("reproduce norte estelar en youtube en el alexa del living"),
        _ctx(otro, area="terraza"),
    )
    assert result.outcome == "youtube_tv_ok"
    assert otro.payloads[-1]["variables"]["altavoz"] == "media_player.echo_living"


@pytest.mark.asyncio
async def test_un_altavoz_nombrado_no_configurado_no_reproduce_en_otro() -> None:
    config = _tv_config(
        speakers={
            "living": SpeakerConfig(
                "media_player.echo_living", "Echo Living", names=("sala",)
            ),
            "terraza": SpeakerConfig("media_player.echo_terraza", "Echo Terraza"),
        }
    )
    search = _Search()
    action = YouTubeAction.try_create(config, searcher=search)
    assert action is not None
    ha = _RecordingLaunchHA()

    conectar = await action.run(
        action.match("conecta la tele al alexa del patio"), _ctx(ha, area="living")
    )
    assert conectar.outcome == "conectar_tv_speaker_unknown"
    assert "patio" in conectar.speech
    assert "living" in conectar.speech and "terraza" in conectar.speech
    assert "sala" in conectar.speech
    assert ha.payloads == []

    reproducir = await action.run(
        action.match("reproduce norte estelar en youtube en el alexa del patio"),
        _ctx(ha, area="living"),
    )
    assert reproducir.outcome == "youtube_tv_speaker_unknown"
    assert "patio" in reproducir.speech
    assert "living" in reproducir.speech
    assert search.queries == []
    assert ha.payloads == []

    sin_parlantes = YouTubeAction.try_create(_tv_config(), searcher=search)
    assert sin_parlantes is not None
    vacio = await sin_parlantes.run(
        parse_conectar_request("conecta la tele al alexa del patio"),
        _ctx(ha),
    )
    assert vacio.outcome == "conectar_tv_speaker_unknown"
    assert "ninguno" in vacio.speech
    assert ha.payloads == []


@pytest.mark.asyncio
async def test_conectar_informa_errores_y_reeleva_los_inesperados() -> None:
    request = ConectarRequest("living")
    speakers = {"living": SpeakerConfig("media_player.echo_living", "Echo Living")}
    broken = YouTubeAction.try_create(
        YouTubeTvConfig(
            enabled=True, tv_entity_id="", sound_output="bt_soundbar", api_key=_API_KEY,
            speakers=speakers,
        )
    )
    assert broken is not None
    invalid = await broken.run(request, _ctx(_RecordingLaunchHA()))
    assert (invalid.speech, invalid.outcome) == (
        TEXTOS.conectar_fallo.format(nombre="living"),
        "conectar_tv_invalid",
    )

    action = YouTubeAction.try_create(_tv_config(speakers=speakers), searcher=_Search())
    assert action is not None
    late = await action.run(
        request,
        ActionContext(
            ha=_RecordingLaunchHA(),
            deadline=0.1,
            now=lambda: 0.0,
            min_timeout=0.2,
        ),
    )
    assert late.outcome == "conectar_tv_launch_deadline"

    failed = await action.run(request, _ctx(_HA(error_on="script.turn_on")))
    assert (failed.speech, failed.outcome) == (
        TEXTOS.conectar_fallo.format(nombre="living"),
        "conectar_tv_launch_http_error",
    )

    with pytest.raises(RuntimeError, match="boom"):
        await action.run(request, _ctx(_HA(boom_on="script.turn_on")))


@pytest.mark.asyncio
async def test_launch_rechaza_un_altavoz_desconocido_si_se_llama_directo() -> None:
    action = YouTubeAction.try_create(
        _tv_config(speakers={"living": SpeakerConfig("media_player.echo", "Echo")}),
        searcher=_Search(),
    )
    assert action is not None
    result = await action._launch(
        _ctx(_HA()), _VIDEO_ID, "", TvRequest(query="x", speaker="patio")
    )
    assert result.outcome == "youtube_tv_speaker_unknown"


@pytest.mark.asyncio
async def test_sonido_calls_the_sound_script_with_the_area_speaker() -> None:
    config = _tv_config(
        speakers={"living": SpeakerConfig("media_player.parlante_living", "Parlante Living")},
        speaker_entity_id="media_player.parlante_default",
        speaker_bt_source="Parlante Default",
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None

    living = _RecordingLaunchHA()
    result = await action.run(
        action.match("vuelve el sonido a la tele"), _ctx(living, area="living")
    )
    assert (result.speech, result.outcome) == (TEXTOS.sonido_listo, "sonido_tv_ok")
    assert living.payloads[-1] == {
        "entity_id": "script.asistente_tele_sonido",
        "variables": {
            "entidad": "media_player.lg_tv",
            "altavoz": "media_player.parlante_living",
        },
    }

    fallback = _RecordingLaunchHA()
    result = await action.run(
        action.match("desconecta el parlante"), _ctx(fallback, area="cocina")
    )
    assert result.outcome == "sonido_tv_ok"
    assert fallback.payloads[-1] == {
        "entity_id": "script.asistente_tele_sonido",
        "variables": {
            "entidad": "media_player.lg_tv",
            "altavoz": "media_player.parlante_default",
        },
    }

    no_speaker = YouTubeAction.try_create(_tv_config(), searcher=_Search())
    assert no_speaker is not None
    plain = _RecordingLaunchHA()
    result = await no_speaker.run(
        no_speaker.match("que suene en la tele"), _ctx(plain)
    )
    assert result.outcome == "sonido_tv_ok"
    assert plain.payloads[-1] == {
        "entity_id": "script.asistente_tele_sonido",
        "variables": {"entidad": "media_player.lg_tv"},
    }


@pytest.mark.asyncio
async def test_sonido_reports_invalid_entity_deadline_and_ha_errors() -> None:
    request = SonidoRequest()
    broken = YouTubeAction.try_create(
        YouTubeTvConfig(
            enabled=True, tv_entity_id="", sound_output="bt_soundbar", api_key=_API_KEY
        )
    )
    assert broken is not None
    invalid = await broken.run(request, _ctx(_RecordingLaunchHA()))
    assert (invalid.speech, invalid.outcome) == (
        TEXTOS.sonido_fallo,
        "sonido_tv_invalid",
    )

    action = YouTubeAction.try_create(_tv_config(), searcher=_Search())
    assert action is not None
    late = await action.run(
        request,
        ActionContext(
            ha=_RecordingLaunchHA(),
            deadline=0.1,
            now=lambda: 0.0,
            min_timeout=0.2,
        ),
    )
    assert late.outcome == "sonido_tv_launch_deadline"

    failed = await action.run(request, _ctx(_HA(error_on="script.turn_on")))
    assert (failed.speech, failed.outcome) == (
        TEXTOS.sonido_fallo,
        "sonido_tv_launch_http_error",
    )

    with pytest.raises(RuntimeError, match="boom"):
        await action.run(request, _ctx(_HA(boom_on="script.turn_on")))


@pytest.mark.asyncio
async def test_youtube_client_maps_timeout_and_network_errors_without_leaking_key() -> None:
    class _RaisingSession:
        def __init__(self, exc: Exception) -> None:
            self._exc = exc

        def get(self, *args: Any, **kwargs: Any) -> Any:
            del args, kwargs
            raise self._exc

    timeout_client = YouTubeClient(_RaisingSession(TimeoutError("slow")), _API_KEY)
    with pytest.raises(YoutubeError) as timeout_exc:
        await timeout_client.search("trivun", timeout=1)
    assert timeout_exc.value.kind == "timeout"
    assert _API_KEY not in str(timeout_exc.value)

    network_client = YouTubeClient(
        _RaisingSession(aiohttp.ClientError("boom")), _API_KEY
    )
    with pytest.raises(YoutubeError) as network_exc:
        await network_client.search("trivun", timeout=1)
    assert network_exc.value.kind == "network"
    assert _API_KEY not in str(network_exc.value)


@pytest.mark.parametrize(
    ("phrase", "espera"),
    [
        (
            "conecta la tele al alexa del living y pon despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al echo del quincho y pon música de queen en youtube",
            TvRequest(query="música de queen", speaker="quincho"),
        ),
        (
            "conecta la tele al alexa del living y reproduce despacito",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y pone despacito en youtube",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta la tele al alexa del living y toca despacito",
            TvRequest(query="despacito", speaker="living"),
        ),
        (
            "conecta el alexa del quincho a la tele y reproduce X en youtube",
            TvRequest(query="X", speaker="quincho"),
        ),
        (
            "conecta el alexa del quincho a la tele (y reproduce X en youtube)",
            TvRequest(query="X", speaker="quincho"),
        ),
        (
            "conecta la tele con el alexa del living",
            ConectarRequest("living"),
        ),
        (
            "conecta el alexa del quincho a la tele",
            ConectarRequest("quincho"),
        ),
    ],
)
def test_parse_tv_request_accepts_connect_variants_and_plain_continuations(
    phrase: str, espera: TvRequest | ConectarRequest
) -> None:
    if isinstance(espera, TvRequest):
        assert parse_tv_request(phrase) == espera
        assert parse_conectar_request(phrase) is None
    else:
        assert parse_conectar_request(phrase) == espera
        assert parse_tv_request(phrase) is None


def test_parse_conectar_accepts_a_bare_name_only_when_configured() -> None:
    frase = "conecta la tele al quincho"

    assert parse_conectar_request(frase) is None
    assert parse_tv_request(frase) is None
    assert parse_conectar_request(frase, speakers=("living", "quincho")) == (
        ConectarRequest("quincho")
    )
    assert parse_conectar_request(frase, speakers=("living",)) is None
    assert parse_tv_request(frase, speakers=("living", "quincho")) is None
    assert parse_conectar_request(
        "conecta la tele al alexa del quincho", speakers=("living",)
    ) == ConectarRequest("quincho")


def test_parse_conectar_keeps_a_configured_name_with_y() -> None:
    frase = "conecta la tele a sala y comedor"
    assert parse_conectar_request(frase, speakers=("sala y comedor",)) == (
        ConectarRequest("sala y comedor")
    )
    con_cola = "conecta la tele al alexa de sala y comedor y pon despacito en youtube"
    assert parse_tv_request(con_cola, speakers=("sala y comedor",)) == TvRequest(
        query="despacito", speaker="sala y comedor"
    )


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta el parlante del living",
        "quiero que me conectes el parlante del living",
    ],
)
def test_parse_conectar_recognizes_a_speaker_without_the_tv(phrase: str) -> None:
    assert parse_conectar_request(phrase, speakers=("living",)) == ConectarRequest(
        "living"
    )
    assert parse_tv_request(phrase, speakers=("living",)) is None
    assert parse_conectar_request(phrase) == ConectarRequest("living")


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta el parlante del patio",
        "quiero que me conectes el parlante del patio",
    ],
)
def test_parse_conectar_keeps_an_unconfigured_speaker_for_the_unknown_answer(
    phrase: str,
) -> None:
    assert parse_conectar_request(phrase, speakers=("living",)) == ConectarRequest(
        "patio"
    )


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta el parlante del living al celular",
        "conecta el parlante del living a mi teléfono",
        "conecta el parlante del living al computador",
        "conecta el parlante del living al wifi",
        "conecta el parlante del living a internet",
        "conecta el parlante del living a spotify",
        "conecta el parlante del living a la corriente",
        "conecta el parlante del living al enchufe",
        "conecta el parlante del living con el bluetooth",
        "conecta el parlante del living por bluetooth",
        "quiero que me conectes el parlante del living al celular",
        "conecta a spotify el parlante del living",
        "conecta el parlante del living, enciende las luces",
    ],
)
def test_parse_conectar_leaves_a_destination_after_the_speaker_to_assistant(
    phrase: str,
) -> None:
    assert parse_conectar_request(phrase, speakers=("living",)) is None
    assert parse_tv_request(phrase, speakers=("living",)) is None


def test_parse_conectar_keeps_a_configured_name_with_a_destination_word() -> None:
    frase = "conecta el parlante del living con balcón"
    assert parse_conectar_request(frase, speakers=("living con balcón",)) == (
        ConectarRequest("living con balcón")
    )
    assert parse_conectar_request(
        "conecta el parlante del living con balcón por favor",
        speakers=("living con balcón",),
    ) == ConectarRequest("living con balcón")
    assert parse_conectar_request(
        "conecta el parlante del living por favor",
        speakers=("living",),
    ) == ConectarRequest("living")


def test_parse_conectar_cleans_a_configured_name_with_y_before_comparing() -> None:
    assert parse_conectar_request(
        "conecta el parlante del living y comedor por favor",
        speakers=("living y comedor",),
    ) == ConectarRequest("living y comedor")


@pytest.mark.parametrize(
    "phrase",
    [
        "conecta el parlante de sala y comedor",
        "quiero que me conectes el parlante de sala y comedor",
    ],
)
def test_parse_conectar_keeps_a_configured_name_with_y_without_the_tv(
    phrase: str,
) -> None:
    assert parse_conectar_request(phrase, speakers=("sala y comedor",)) == (
        ConectarRequest("sala y comedor")
    )
    assert parse_conectar_request(phrase) is None


@pytest.mark.parametrize(
    "phrase",
    [
        "pon despacito",
        "reproduce despacito",
        "conecta la tele al living y apaga la luz",
        "apaga la luz y pon música en la tele",
        "pon música",
        "reproduce vaundy en la tele",
        "conecta la luz al alexa del living",
    ],
)
def test_parse_variants_do_not_steal_unrelated_phrases(phrase: str) -> None:
    assert parse_tv_request(phrase, speakers=("living", "sala y comedor")) is None
    if phrase.startswith("conecta la tele al living y apaga"):
        assert parse_conectar_request(
            phrase, speakers=("living", "sala y comedor")
        ) is None


@pytest.mark.asyncio
async def test_action_match_passes_configured_speaker_names_to_the_parser() -> None:
    config = _tv_config(
        speakers={
            "living": SpeakerConfig("media_player.echo_living", "Echo Living"),
            "quincho": SpeakerConfig("media_player.echo_quincho", "Echo Quincho"),
        }
    )
    action = YouTubeAction.try_create(config, searcher=_Search())
    assert action is not None

    assert action.match("conecta la tele al quincho") == ConectarRequest("quincho")
    assert action.match("conecta la tele al patio") is None
    assert action.match("conecta la tele al alexa del living y pon despacito") is None
    assert action.match(
        "conecta la tele al alexa del living y pon despacito en youtube"
    ) == TvRequest(query="despacito", speaker="living")
