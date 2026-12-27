"""Match YouTube-on-TV requests and run them through Home Assistant."""

from __future__ import annotations

from dataclasses import dataclass
import re
from typing import Any
import unicodedata

import aiohttp

from ..idiomas import textos_youtube
from ..idiomas.contrato import TextosYoutube
from .busqueda import YouTubeClient, YouTubeHit, YouTubeSearcher, YoutubeError, is_video_id
from .config import SpeakerConfig, YouTubeTvConfig
from .pedido import (
    ConectarRequest,
    SonidoRequest,
    TvEmptyRequest,
    TvRequest,
    explicit_video_id,
    match_favorite,
    parse_conectar_request,
    parse_sonido_request,
    parse_tv_request,
)

_SCRIPT_ENTITY = "script.asistente_tele_youtube"
_SONIDO_SCRIPT_ENTITY = "script.asistente_tele_sonido"
_CONECTAR_SCRIPT_ENTITY = "script.asistente_tele_conectar"
_SCRIPT_SERVICE = ("script", "turn_on")
_LAUNCH_RESERVE_SECONDS = 1.0
_SEARCH_CAP_SECONDS = 2.5
_CONNECT_CALL_CAP_SECONDS = 2.0
_ENTITY_ID_RE = re.compile(r"[a-z0-9_]+\.[a-z0-9_]+")


def _normalize_speaker(name: str) -> str:
    decomposed = unicodedata.normalize("NFKD", name.casefold())
    plain = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    plain = re.sub(r"[^0-9a-z]+", " ", plain)
    return " ".join(plain.split())


@dataclass(frozen=True)
class ActionContext:
    """What an action may use. `now` is a monotonic clock, `deadline` is absolute."""

    ha: Any
    deadline: float
    now: Any
    min_timeout: float
    area: str | None = None


@dataclass(frozen=True)
class ActionResult:
    speech: str
    outcome: str
    # Campos extra para el log de la peticion, como query/video/title. Nunca
    # deben llevar secretos.
    log_fields: dict[str, str] | None = None


def speech_for_tv(*, title: str, textos: TextosYoutube | None = None) -> str:
    texto = textos or textos_youtube("es")
    if title:
        return texto.abriendo.format(title=title)
    return texto.abriendo_video


def _failed(exc: Exception) -> bool:
    return isinstance(getattr(exc, "kind", None), str)


def _request_fields(request: TvRequest) -> dict[str, str]:
    fields = {"query": request.query}
    if request.corrected_from is not None:
        fields["corrected_from"] = request.corrected_from
    return fields


class YouTubeAction:
    """Claim video phrases and ask HA to run the TV YouTube script."""

    def __init__(
        self,
        config: YouTubeTvConfig,
        *,
        searcher: YouTubeSearcher | None,
        textos: TextosYoutube | None = None,
    ) -> None:
        self._config = config
        self._searcher = searcher
        self._textos = textos or textos_youtube("es")
        self._session: aiohttp.ClientSession | None = None

    @property
    def help_extra(self) -> str:
        return self._textos.ayuda

    @classmethod
    def try_create(
        cls,
        config: YouTubeTvConfig,
        *,
        searcher: YouTubeSearcher | None = None,
        textos: TextosYoutube | None = None,
    ) -> YouTubeAction | None:
        if not config.enabled:
            return None
        return cls(config, searcher=searcher, textos=textos)

    async def open(self) -> None:
        if self._searcher is None and self._config.api_key:
            self._session = aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar())
            self._searcher = YouTubeClient(self._session, self._config.api_key)

    async def close(self) -> None:
        session = self._session
        self._session = None
        if session is not None and not session.closed:
            await session.close()

    def match(
        self, text: str
    ) -> TvRequest | TvEmptyRequest | SonidoRequest | ConectarRequest | None:
        if parse_sonido_request(text) is not None:
            return SonidoRequest()
        speakers = tuple(self._speaker_names())
        conectar = parse_conectar_request(text, speakers=speakers)
        if conectar is not None:
            return conectar
        parsed = parse_tv_request(text, speakers=speakers)
        if not isinstance(parsed, TvRequest) or not self._config.favorites:
            return parsed
        favorite = match_favorite(parsed.query, self._config.favorites)
        if favorite is None:
            return parsed
        return TvRequest(
            query=favorite,
            corrected_from=parsed.query,
            speaker=parsed.speaker,
        )

    async def run(self, matched: object, ctx: ActionContext) -> ActionResult:
        if isinstance(matched, SonidoRequest):
            return await self._return_sound(ctx)
        if isinstance(matched, ConectarRequest):
            return await self._connect(matched, ctx)
        if isinstance(matched, TvEmptyRequest):
            return ActionResult(self._textos.no_query, "youtube_tv_no_query")
        if not isinstance(matched, TvRequest):
            return ActionResult(self._textos.launch_fail, "youtube_tv_invalid")
        if matched.speaker is not None and self._find_speaker(matched.speaker) is None:
            return ActionResult(
                self._unknown_speaker_speech(matched.speaker),
                "youtube_tv_speaker_unknown",
            )
        video_id, title, early = await self._resolve(matched, ctx)
        if early is not None:
            return early
        return await self._launch(ctx, video_id, title, matched)

    async def _resolve(
        self, request: TvRequest, ctx: ActionContext
    ) -> tuple[str, str, ActionResult | None]:
        if not request.query:
            return "", "", ActionResult(
                self._textos.launch_fail, "youtube_tv_invalid"
            )
        video_id = explicit_video_id(request.query)
        if video_id is not None:
            return video_id, "", None
        search_fields = _request_fields(request)
        if self._searcher is None:
            return "", "", ActionResult(
                self._textos.no_key, "youtube_tv_no_key", search_fields
            )
        remaining = ctx.deadline - ctx.now()
        search_timeout = min(_SEARCH_CAP_SECONDS, remaining - _LAUNCH_RESERVE_SECONDS)
        if search_timeout < ctx.min_timeout:
            return "", "", ActionResult(
                self._textos.search_fail,
                "youtube_tv_search_deadline",
                search_fields,
            )
        try:
            hit = await self._searcher.search(request.query, search_timeout)
        except YoutubeError as exc:
            return "", "", ActionResult(
                self._textos.search_fail,
                f"youtube_tv_search_{exc.kind}",
                search_fields,
            )
        if hit is None or not is_video_id(hit.video_id):
            return "", "", ActionResult(
                self._textos.no_result,
                "youtube_tv_no_result",
                search_fields,
            )
        return hit.video_id, hit.title, None

    async def _return_sound(self, ctx: ActionContext) -> ActionResult:
        if self._config.tv_entity_id == "" or not _ENTITY_ID_RE.fullmatch(
            self._config.tv_entity_id
        ):
            return ActionResult(self._textos.sonido_fallo, "sonido_tv_invalid")
        launch_timeout = ctx.deadline - ctx.now()
        if launch_timeout < 0.2:
            return ActionResult(
                self._textos.sonido_fallo, "sonido_tv_launch_deadline"
            )
        variables: dict[str, Any] = {"entidad": self._config.tv_entity_id}
        speaker = self._speaker_for(ctx.area)
        if speaker is not None:
            variables["altavoz"] = speaker.entity_id
        try:
            await ctx.ha.call_service(
                _SCRIPT_SERVICE[0],
                _SCRIPT_SERVICE[1],
                {"entity_id": _SONIDO_SCRIPT_ENTITY, "variables": variables},
                timeout=launch_timeout,
            )
        except Exception as exc:
            if not _failed(exc):
                raise
            return ActionResult(
                self._textos.sonido_fallo, f"sonido_tv_launch_{exc.kind}"
            )
        return ActionResult(self._textos.sonido_listo, "sonido_tv_ok")

    async def _connect(self, request: ConectarRequest, ctx: ActionContext) -> ActionResult:
        found = self._find_speaker(request.speaker)
        if found is None:
            return ActionResult(
                self._unknown_speaker_speech(request.speaker),
                "conectar_tv_speaker_unknown",
            )
        display, speaker = found
        if self._config.tv_entity_id == "" or not _ENTITY_ID_RE.fullmatch(
            self._config.tv_entity_id
        ):
            return ActionResult(
                self._textos.conectar_fallo.format(nombre=display),
                "conectar_tv_invalid",
            )
        launch_timeout = ctx.deadline - ctx.now()
        if launch_timeout < 0.2:
            return ActionResult(
                self._textos.conectar_fallo.format(nombre=display),
                "conectar_tv_launch_deadline",
            )
        variables: dict[str, Any] = {
            "entidad": self._config.tv_entity_id,
            "altavoz": speaker.entity_id,
            "altavoz_fuente": speaker.bt_source,
            "salida_sonido": self._config.sound_output,
            "volumen_minimo": self._config.min_volume,
        }
        try:
            await ctx.ha.call_service(
                _SCRIPT_SERVICE[0],
                _SCRIPT_SERVICE[1],
                {"entity_id": _CONECTAR_SCRIPT_ENTITY, "variables": variables},
                timeout=min(launch_timeout, _CONNECT_CALL_CAP_SECONDS),
            )
        except Exception as exc:
            if not _failed(exc):
                raise
            return ActionResult(
                self._textos.conectar_fallo.format(nombre=display),
                f"conectar_tv_launch_{exc.kind}",
            )
        return ActionResult(
            self._textos.conectar_listo.format(nombre=display),
            "conectar_tv_ok",
        )

    async def _launch(
        self, ctx: ActionContext, video_id: str, title: str, request: TvRequest
    ) -> ActionResult:
        launch_fields = _request_fields(request)
        launch_fields.update({"video": video_id, "title": title})
        if not is_video_id(video_id):
            return ActionResult(
                self._textos.launch_fail,
                "youtube_tv_invalid",
                launch_fields,
            )
        if self._config.tv_entity_id == "" or not _ENTITY_ID_RE.fullmatch(
            self._config.tv_entity_id
        ):
            return ActionResult(
                self._textos.launch_fail,
                "youtube_tv_invalid",
                launch_fields,
            )
        launch_timeout = ctx.deadline - ctx.now()
        if launch_timeout < 0.2:
            return ActionResult(
                self._textos.launch_fail,
                "youtube_tv_launch_deadline",
                launch_fields,
            )
        variables: dict[str, Any] = {
            "entidad": self._config.tv_entity_id,
            "video": video_id,
            "salida_sonido": self._config.sound_output,
            "volumen_minimo": self._config.min_volume,
        }
        speaker: SpeakerConfig | None
        if request.speaker is not None:
            found = self._find_speaker(request.speaker)
            if found is None:
                return ActionResult(
                    self._unknown_speaker_speech(request.speaker),
                    "youtube_tv_speaker_unknown",
                    launch_fields,
                )
            speaker = found[1]
        else:
            speaker = self._speaker_for(ctx.area)
        if speaker is not None:
            variables["altavoz"] = speaker.entity_id
            variables["altavoz_fuente"] = speaker.bt_source
        if self._config.profile_wait is not None:
            variables["espera_perfil"] = self._config.profile_wait
        try:
            await ctx.ha.call_service(
                _SCRIPT_SERVICE[0],
                _SCRIPT_SERVICE[1],
                {"entity_id": _SCRIPT_ENTITY, "variables": variables},
                timeout=launch_timeout,
            )
        except Exception as exc:
            if not _failed(exc):
                raise
            return ActionResult(
                self._textos.launch_fail,
                f"youtube_tv_launch_{exc.kind}",
                launch_fields,
            )
        return ActionResult(
            speech_for_tv(title=title, textos=self._textos),
            "youtube_tv_ok",
            launch_fields,
        )

    def _speaker_for(self, area: str | None) -> SpeakerConfig | None:
        if area is not None:
            speaker = self._config.speakers.get(area)
            if speaker is not None:
                return speaker
        if (
            self._config.speaker_entity_id is not None
            and self._config.speaker_bt_source is not None
        ):
            return SpeakerConfig(
                entity_id=self._config.speaker_entity_id,
                bt_source=self._config.speaker_bt_source,
            )
        return None

    def _find_speaker(self, name: str) -> tuple[str, SpeakerConfig] | None:
        wanted = _normalize_speaker(name)
        if not wanted:
            return None
        for area, speaker in self._config.speakers.items():
            for candidate in (area, *speaker.names):
                if _normalize_speaker(candidate) == wanted:
                    return candidate, speaker
        return None

    def _speaker_names(self) -> list[str]:
        names: list[str] = []
        for area, speaker in self._config.speakers.items():
            names.append(area)
            names.extend(speaker.names)
        return names

    def _unknown_speaker_speech(self, name: str) -> str:
        disponibles = ", ".join(self._speaker_names()) or "ninguno"
        return self._textos.altavoz_desconocido.format(
            nombre=name, disponibles=disponibles
        )
