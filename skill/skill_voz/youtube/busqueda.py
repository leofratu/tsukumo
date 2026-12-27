"""YouTube Data API search and title cleanup."""

from __future__ import annotations

from dataclasses import dataclass
import re
from typing import Any, Protocol
import unicodedata

import aiohttp

_SEARCH_URL = "https://www.googleapis.com/youtube/v3/search"
_VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
_MAX_TITLE_CHARS = 60


class YoutubeError(Exception):
    """YouTube Data API call failed. kind is a short code, never a URL."""

    def __init__(self, kind: str) -> None:
        super().__init__(kind)
        self.kind = kind


@dataclass(frozen=True)
class YouTubeHit:
    video_id: str
    title: str


class YouTubeSearcher(Protocol):
    async def search(self, query: str, timeout: float) -> YouTubeHit | None:
        """Return the first video id and title, or None when nothing matches."""


def is_video_id(value: str) -> bool:
    return _VIDEO_ID_RE.fullmatch(value) is not None


def _plain_title(raw: str) -> str:
    text = " ".join(raw.replace("\n", " ").replace("\r", " ").split())
    text = (
        text.replace("&amp;", "&")
        .replace("&quot;", '"')
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
    )
    return "".join(ch for ch in text if ch.isprintable()).strip()


def sanitize_title(raw: str) -> str:
    text = _plain_title(raw)
    if len(text) > _MAX_TITLE_CHARS:
        return text[: _MAX_TITLE_CHARS - 1].rstrip() + "…"
    return text


def _normalized_words(text: str) -> list[str]:
    """Minusculas sin acentos ni puntuacion, en palabras de 3 o mas letras."""
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    plain = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    return [word for word in re.split(r"[^0-9a-z]+", plain) if len(word) >= 3]


def _title_matches(title: str, query_words: list[str]) -> bool:
    if not query_words:
        return True
    normalized = " ".join(_normalized_words(title))
    return all(word in normalized for word in query_words)


def parse_search_response(data: Any, query: str = "") -> YouTubeHit | None:
    """Pick the first item whose title contains every query word, else the first.

    search.list returns results by relevance, not by title match, so a short or
    ambiguous query can put an unrelated video first. Reading the first five
    items and preferring one whose normalized title contains all the words of
    the normalized query keeps the spoken title and the opened video together.
    """
    if not isinstance(data, dict):
        return None
    items = data.get("items")
    if not isinstance(items, list):
        return None
    hits: list[tuple[str, YouTubeHit]] = []
    for item in items:
        if not isinstance(item, dict):
            continue
        raw_id = item.get("id")
        if not isinstance(raw_id, dict):
            continue
        video_id = raw_id.get("videoId")
        if not isinstance(video_id, str) or not is_video_id(video_id):
            continue
        title = ""
        full_title = ""
        snippet = item.get("snippet")
        if isinstance(snippet, dict) and isinstance(snippet.get("title"), str):
            raw_title = snippet["title"]
            full_title = _plain_title(raw_title)
            title = sanitize_title(raw_title)
        hits.append((full_title, YouTubeHit(video_id=video_id, title=title)))
    if not hits:
        return None
    query_words = _normalized_words(query)
    for full_title, hit in hits:
        if _title_matches(full_title, query_words):
            return hit
    return hits[0][1]


class YouTubeClient:
    """search.list client. The API key stays out of URLs, exceptions and repr."""

    def __init__(
        self,
        session: aiohttp.ClientSession,
        api_key: str,
        *,
        search_url: str = _SEARCH_URL,
    ) -> None:
        self._session = session
        self._api_key = api_key
        self._search_url = search_url

    def __repr__(self) -> str:
        return "YouTubeClient()"

    async def search(self, query: str, timeout: float) -> YouTubeHit | None:
        if timeout <= 0:
            raise YoutubeError("timeout")
        params = {
            "part": "snippet",
            "type": "video",
            "maxResults": "5",
            "q": query,
            "regionCode": "CL",
            "relevanceLanguage": "es",
            "fields": "items(id/videoId,snippet/title)",
        }
        headers = {"X-Goog-Api-Key": self._api_key}
        try:
            async with self._session.get(
                self._search_url,
                params=params,
                headers=headers,
                allow_redirects=False,
                timeout=aiohttp.ClientTimeout(total=timeout),
            ) as resp:
                if resp.status in (301, 302, 303, 307, 308):
                    raise YoutubeError("redirect")
                if resp.status != 200:
                    raise YoutubeError("http_error")
                try:
                    data: Any = await resp.json(content_type=None)
                except (aiohttp.ContentTypeError, ValueError):
                    raise YoutubeError("invalid_response") from None
        except YoutubeError:
            raise
        except TimeoutError:
            raise YoutubeError("timeout") from None
        except aiohttp.ClientError:
            raise YoutubeError("network") from None
        if not isinstance(data, dict):
            raise YoutubeError("invalid_response")
        return parse_search_response(data, query)
