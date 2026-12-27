"""Understand a spoken request for a video on the TV."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
import difflib
import re
import unicodedata

_TV_RE = re.compile(
    r"\b(?:en|a)\s+(?:la|el)\s+(?:televisi[oó]n|televisor|tele|tv)\b|\bal\s+(?:televisor|tele)\b",
    re.IGNORECASE,
)
_YOUTUBE_RE = re.compile(r"\byou\s*tube(?:\s+music)?\b", re.IGNORECASE)
_YOUTUBE_PLACE_RE = re.compile(r"\ben\s+you\s*tube(?:\s+music)?\b", re.IGNORECASE)
_VIDEO_WORD_RE = re.compile(r"\bv[ií]deos?\b", re.IGNORECASE)
# Formas imperativas y subjuntivas que piden reproducir algo. Se comparten entre
# el verbo que se quita del titulo y la deteccion de una segunda orden.
_VERB_FORMS = (
    r"pon(?:es|me|é|e|lo|la|los|las)?|pongas?|pongan|"
    r"reproduce|reproduzcas?|reproduzcan|reproduc[ií]|"
    r"coloca|coloques?|coloquen|abre|abras?|abran|abrir|"
    r"echa|eches?|echen|tira|lanza|lances?|lancen|"
    r"p[aá]same|pasame|pases?|"
    r"busca|busques?|busquen|b[uú]scame|buscar|"
    r"muestra|muestras?|mu[eé]strame|muestres?"
)
_VERB_RE = re.compile(rf"\b(?:{_VERB_FORMS})\b", re.IGNORECASE)
# Solo el verbo de la orden inicial: si no es la primera palabra, es del titulo.
_LEADING_VERB_RE = re.compile(
    rf"^\s*(?:me\s+)?(?:{_VERB_FORMS})\b",
    re.IGNORECASE,
)
# «por favor» del inicio o del final se quita antes de buscar el verbo inicial.
_LEADING_POR_FAVOR_RE = re.compile(r"^por\s+favor\b[\s,]*", re.IGNORECASE)
_TRAILING_POR_FAVOR_RE = re.compile(r"[\s,]*\bpor\s+favor$", re.IGNORECASE)
_COMMAND_VERBS = (
    _VERB_FORMS
    + r"|apaga|apague|apagues|apagan|apaguen|apagar|"
    r"prende|prenda|prendas|prendan|prender|"
    r"enciende|encienda|enciendas|enciendan|encender|"
    r"sube|suba|subas|suban|subir|"
    r"baja|baje|bajes|bajan|bajen|bajar|"
    r"silencia|silencie|silencies|silencien|silenciar|"
    r"mutea|mutee|mutees|muteen|mutear|"
    r"pausa|pause|pauses|pausen|pausar|"
    r"det[eé]n|detenga|detengas|detengan|detener|"
    r"para|pare|pares|paren|parar|"
    r"cambia|cambie|cambies|cambien|cambiar"
)
_ORDER_PREFIX = r"(?:quiero\s+que\s+(?:por\s+favor\s+)?|por\s+favor\s+(?:quiero\s+que\s+)?)?(?:me\s+)?"
_COMMAND_START_RE = re.compile(
    rf"^{_ORDER_PREFIX}(?:{_COMMAND_VERBS})\b", re.IGNORECASE
)
_FILLER_RE = re.compile(
    r"\b(?:por favor|una canci[oó]n de|la canci[oó]n de|"
    r"un tema de|el tema de|una canci[oó]n|la canci[oó]n|un tema|el tema)\b",
    re.IGNORECASE,
)
_LEADING_VIDEO_FILLER_RE = re.compile(
    r"^(?:un|1|el)\s+v[ií]deo(?:\s+de)?\b",
    re.IGNORECASE,
)
# Restos de la invocacion que Alexa a veces deja dentro del texto capturado.
# Acepta el nombre nuevo, el viejo de la frase de activacion y las formas que
# puede escribir un reconocedor en espanol. Solo al inicio: un titulo que
# contenga estas palabras se conserva.
_INVOCATION_NAME = r"(?:jarvis|tsukumo|sukumo|su\s+kumo|tsucumo|zukumo)"
_INVOCATION_RE = re.compile(
    rf"^(?:quiero\s+que\s+)?(?:dile\s+)?(?:a\s+)?{_INVOCATION_NAME}"
    r"(?:\s+que)?\b[\s,;:.!?]*",
    re.IGNORECASE,
)
_LEADING_QUIERO_QUE_RE = re.compile(r"^quiero\s+que\s+", re.IGNORECASE)
_LEADING_QUE_RE = re.compile(r"^que\b\s*", re.IGNORECASE)
# Un comentario o pregunta que empieza con una subordinada no pide reproducir.
# Solo al inicio: «pon Si tú no estás» y «cuando puedas pon X» son pedidos.
_SUBORDINATE_REQUEST_RE = re.compile(
    rf"^(?:por\s+favor\s+)?(?:cuando|cu[aá]ndo|si|cada\s+vez\s+que)\s+"
    rf"(?:me\s+)?(?:{_VERB_FORMS})\b",
    re.IGNORECASE,
)
# Subjuntivos de tu y de usted de los verbos que ya aceptan los tres
# analizadores. Solo se aceptan despues de «quiero que», y se normalizan al
# imperativo que ya reconocen las expresiones de cada analizador.
_SUBJUNTIVO_A_IMPERATIVO = {
    "pongas": "pon",
    "ponga": "pon",
    "reproduzcas": "reproduce",
    "reproduzca": "reproduce",
    "coloques": "coloca",
    "coloque": "coloca",
    "abras": "abre",
    "abra": "abre",
    "eches": "echa",
    "eche": "echa",
    "tires": "tira",
    "tire": "tira",
    "lances": "lanza",
    "lance": "lanza",
    "pases": "pon",
    "pase": "pon",
    "busques": "busca",
    "busque": "busca",
    "muestres": "muestra",
    "muestre": "muestra",
    "toques": "reproduce",
    "toque": "reproduce",
    "conectes": "conecta",
    "conecte": "conecta",
    "devuelvas": "devuelve",
    "devuelva": "devuelve",
    "vuelvas": "vuelve",
    "vuelva": "vuelve",
    "regreses": "regresa",
    "regrese": "regresa",
    "desconectes": "desconecta",
    "desconecte": "desconecta",
}
_SUBJUNTIVO_RE = re.compile(
    r"^(?:me\s+)?(?P<verbo>" + "|".join(_SUBJUNTIVO_A_IMPERATIVO) + r")\b",
    re.IGNORECASE,
)
_URL_ID_RE = re.compile(
    r"(?:youtu\.be/|youtube\.com/(?:watch\?(?:[^#\s]*&)?v=|shorts/|embed/))"
    r"([A-Za-z0-9_-]{11})\b",
    re.IGNORECASE,
)
_MAX_QUERY_CHARS = 120
_VOWEL_CLASS = str.maketrans("aouei", "aaaee")

_TV_WORD = r"(?:televisi[oó]n|television|televisor|tele|tv)"
_SPEAKER_WORD = r"(?:alexa|echo|eco|parlante)"
_SPEAKER_JOIN = r"(?:del|de\s+la|de\s+el|de)"
_ARTICLE = r"(?:(?:el|la)\s+)?"
_CONNECT_VERB = r"con[eé]ct(?:a|e|es|ar|ame|áme)"
_CONNECT_BASE = rf"^(?:por\s+favor\s+)?(?:{_CONNECT_VERB})\s+"
_FORWARD_CONNECT_RE = re.compile(
    rf"{_CONNECT_BASE}{_ARTICLE}{_TV_WORD}\s+"
    rf"(?:al|a\s+las?|a\s+el|a|en\s+el|en\s+la|en|con\s+el|con\s+la|con)\s+"
    rf"(?P<keyword>{_SPEAKER_WORD}\s+{_SPEAKER_JOIN}\s+)?"
    rf"(?P<resto>.+)$",
    re.IGNORECASE,
)
_REVERSE_CONNECT_RE = re.compile(
    rf"{_CONNECT_BASE}{_ARTICLE}"
    rf"(?P<keyword>{_SPEAKER_WORD}\s+{_SPEAKER_JOIN}\s+)?"
    rf"(?P<nombre>.+?)\s+(?:a|al|con)\s+{_ARTICLE}{_TV_WORD}"
    rf"(?P<cola>\s+(?:y\s+.+|\(\s*y\s+.+))?\s*$",
    re.IGNORECASE,
)
_ONLY_SPEAKER_CONNECT_RE = re.compile(
    rf"{_CONNECT_BASE}{_ARTICLE}"
    rf"(?:{_SPEAKER_WORD}\s+{_SPEAKER_JOIN}\s+)"
    rf"(?P<nombre>.+)$",
    re.IGNORECASE,
)
_SPEAKER_TAIL_RE = re.compile(
    rf"\s+(?:(?:en|por|a)\s+(?:el\s+|la\s+)?|al\s+)"
    rf"{_SPEAKER_WORD}\s+{_SPEAKER_JOIN}\s+(?P<nombre>[^,.;:!?]+?)\s*$",
    re.IGNORECASE,
)
_Y_SPLIT_RE = re.compile(r"\s+y\s+", re.IGNORECASE)
_CONNECT_DESTINATION_RE = re.compile(r"\b(?:a|al|con|por)\b", re.IGNORECASE)
_TAIL_ORDER_RE = re.compile(
    r"^(?:por\s+favor\s+)?"
    r"(?P<verbo>pon(?:me|é|e|lo|la|los|las)?|pone|pongas?|pongan|"
    r"reproduce|reproduzcas?|reproduzcan|reproduc[ií]|reproducir|"
    r"toca|toques?|toquen|tocame|tocá)\b(?P<resto>.*)$",
    re.IGNORECASE,
)


@dataclass(frozen=True)
class TvRequest:
    """A voice request to open a video on the TV. Query is never empty."""

    query: str
    # Titulo original cuando la correccion de favoritos lo reemplazo.
    corrected_from: str | None = None
    # Nombre del parlante pedido, tal como se escucho (sin resolver todavia).
    speaker: str | None = None


@dataclass(frozen=True)
class TvEmptyRequest:
    """Pidio un video en la tele pero no dijo cual, asi que hay que preguntar."""

    speaker: str | None = None


@dataclass(frozen=True)
class SonidoRequest:
    """Pidio devolver el sonido a la tele y soltar el parlante Bluetooth."""


@dataclass(frozen=True)
class ConectarRequest:
    """Pidio conectar la tele a un parlante con nombre, sin abrir YouTube."""

    speaker: str


_SONIDO_RE = re.compile(
    r"^(?:"
    r"(?:que\s+)?(?:vuelve|vuelva|devuelve|devuelva|regresa|regrese|pon|pasa)"
    r"\s+(?:el\s+)?(?:sonido|audio)\s+(?:a|en|por)\s+la\s+"
    r"(?:television|televisor|tele|tv)"
    r"|(?:que\s+)?(?:suene|se\s+oiga|salga\s+el\s+sonido)\s+(?:en|por)\s+la\s+"
    r"(?:television|televisor|tele|tv)"
    r"|desconecta(?:r|me)?\s+(?:el|la)\s+(?:parlante|altavoz|bocina)"
    r"(?:\s+de\s+la\s+(?:television|televisor|tele|tv))?"
    r")$"
)


def parse_sonido_request(text: str) -> SonidoRequest | None:
    """Return the request only when the whole phrase clearly asks for TV sound."""
    cleaned = _clean_invocation(text)
    if not cleaned:
        return None
    plain = _normalized_title(cleaned)
    plain = re.sub(r"^por favor\s+", "", plain)
    plain = re.sub(r"\s+por favor$", "", plain)
    if not plain or _SONIDO_RE.fullmatch(plain) is None:
        return None
    return SonidoRequest()


def _normalized_title(text: str) -> str:
    """Minusculas, sin acentos y con espacios simples, para comparar titulos."""
    decomposed = unicodedata.normalize("NFKD", text.casefold())
    plain = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    plain = re.sub(r"[^0-9a-z]+", " ", plain)
    return " ".join(plain.split())


def _edit_distance(left: str, right: str) -> int:
    if len(left) < len(right):
        left, right = right, left
    previous = list(range(len(right) + 1))
    for i, lch in enumerate(left, 1):
        current = [i]
        for j, rch in enumerate(right, 1):
            cost = 0 if lch == rch else 1
            current.append(
                min(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            )
        previous = current
    return previous[-1]


def _spoken_letters(text: str) -> str:
    """Normaliza como ultima palabra las letras que se dicen en voz alta."""
    words = text.split()
    if len(words) >= 2 and words[-2] == "ge" and words[-1] == "te":
        return " ".join([*words[:-2], "gt"])
    if words and words[-1] == "zeta":
        return " ".join([*words[:-1], "z"])
    return text


def _phonetic_key(word: str) -> str:
    """Clave fonética simple en español para comparar palabras parecidas."""
    decomposed = unicodedata.normalize("NFKD", word.casefold())
    plain = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    plain = re.sub(r"[^a-z]", "", plain)
    out: list[str] = []
    index = 0
    while index < len(plain):
        if plain.startswith("qu", index):
            out.append("k")
            index += 2
            continue
        if plain.startswith("ll", index):
            out.append("y")
            index += 2
            continue
        char = plain[index]
        if char in "bvw":
            out.append("b")
        elif char == "c":
            following = plain[index + 1] if index + 1 < len(plain) else ""
            out.append("s" if following in "ei" else "k")
        elif char == "z":
            out.append("s")
        elif char in "sky":
            out.append(char)
        elif char == "h":
            pass
        else:
            out.append(char)
        index += 1
    collapsed: list[str] = []
    for char in out:
        if not collapsed or collapsed[-1] != char:
            collapsed.append(char)
    return "".join(collapsed).translate(_VOWEL_CLASS)


def _words_phonetically_close(left: str, right: str) -> bool:
    """Toda palabra distinta debe tener una clave fonética a distancia <= 1."""
    left_words = left.split()
    right_words = right.split()
    if len(left_words) != len(right_words):
        return False
    for left_word, right_word in zip(left_words, right_words):
        if left_word == right_word:
            continue
        if _edit_distance(_phonetic_key(left_word), _phonetic_key(right_word)) > 1:
            return False
    return True


def _digit_tokens(normalized: str) -> tuple[str, ...]:
    """Numeros del titulo normalizado; dos titulos con numeros distintos no son el mismo."""
    return tuple(re.findall(r"\d+", normalized))


def _last_word_differs_too_much(normalized: str, fav_norm: str) -> bool:
    """Una ultima palabra sin nada en comun es otro titulo, no un error de voz."""
    left = normalized.rsplit(" ", 1)[-1]
    right = fav_norm.rsplit(" ", 1)[-1]
    if left == right:
        return False
    return (
        difflib.SequenceMatcher(None, _phonetic_key(left), _phonetic_key(right)).ratio()
        < 0.5
    )


def match_favorite(query: str, favorites: Sequence[str]) -> str | None:
    """Return the favourite to use, or None when the title should stay as heard.

    Se normaliza minisculas, acentos y espacios. La coincidencia exacta de un
    favorito gana siempre: «dragon ball» no se cambia por «Dragon Ball Z».

    Despues se normalizan las letras dichas en voz alta en la ultima palabra
    («zeta» -> «z», «ge te» -> «gt»); si asi queda un favorito exacto, se usa
    («dragon ball zeta» -> «Dragon Ball Z»). Pero si las palabras de un
    favorito son un prefijo propio de la consulta, es un pedido mas especifico
    y no se corrige («dragon ball gt» con «Dragon Ball» en favoritos).

    Para una sola palabra queda solo la regla conservadora: al menos cuatro
    letras, prefijo de tres letras, distancia de edicion <= 2 y ultima letra
    entre las tres ultimas del favorito, que corrige «tribu» y «trigon» pero no
    «trigo». En frases de varias palabras se elige el favorito de mayor
    similitud (`difflib`) solo cuando supera al segundo por al menos 0.05, las
    ultimas palabras tienen algo en comun y cada palabra distinta tiene una
    clave fonetica a distancia <= 1. Si no hay un ganador claro, no se corrige.
    """
    normalized = _normalized_title(query)
    if not normalized:
        return None
    seen: set[str] = set()
    unique_favorites: list[tuple[str, str]] = []
    for fav in favorites:
        if not fav.strip():
            continue
        fav_norm = _normalized_title(fav)
        if not fav_norm or fav_norm in seen:
            continue
        seen.add(fav_norm)
        unique_favorites.append((fav, fav_norm))
    # Un numero distinto es otro titulo: «season 1» no es «season 2».
    query_digits = _digit_tokens(normalized)
    normalized_favorites = [
        (fav, fav_norm)
        for fav, fav_norm in unique_favorites
        if _digit_tokens(fav_norm) == query_digits
    ]
    if any(fav_norm == normalized for _, fav_norm in normalized_favorites):
        return None
    spoken = _spoken_letters(normalized)
    exact = [
        favorite
        for favorite, fav_norm in normalized_favorites
        if fav_norm and fav_norm == spoken
    ]
    if exact:
        return exact[0]
    spoken_words = spoken.split()
    for _, fav_norm in normalized_favorites:
        fav_words = fav_norm.split()
        if not (
            len(fav_words) < len(spoken_words)
            and spoken_words[: len(fav_words)] == fav_words
        ):
            continue
        # Solo un favorito mas largo que comparte el prefijo y suena igual
        # deshace el pedido mas especifico: «dragon ball zuper» -> Super.
        longer_match = False
        for _, other_norm in normalized_favorites:
            other_words = other_norm.split()
            if (
                len(other_words) > len(fav_words)
                and other_words[: len(fav_words)] == fav_words
                and difflib.SequenceMatcher(None, spoken, other_norm).ratio() >= 0.75
                and not _last_word_differs_too_much(spoken, other_norm)
                and _words_phonetically_close(spoken, other_norm)
            ):
                longer_match = True
                break
        if not longer_match:
            # La consulta agrega palabras a un favorito completo: otro titulo.
            return None

    ratios: list[tuple[float, str]] = []
    loose: list[str] = []
    for favorite, fav_norm in normalized_favorites:
        if " " not in spoken and " " not in fav_norm:
            # Una sola palabra solo se corrige con la regla conservadora; el
            # ratio de difflib produce falsos positivos como «triunfo».
            if (
                len(spoken) >= 4
                and spoken[:3] == fav_norm[:3]
                and _edit_distance(spoken, fav_norm) <= 2
                and spoken[-1] in fav_norm[-3:]
            ):
                loose.append(favorite)
            continue
        ratio = difflib.SequenceMatcher(None, spoken, fav_norm).ratio()
        if (
            ratio >= 0.75
            and not _last_word_differs_too_much(spoken, fav_norm)
            and _words_phonetically_close(spoken, fav_norm)
        ):
            ratios.append((ratio, favorite))
    ratios.sort(reverse=True)
    if ratios:
        best_ratio, best = ratios[0]
        second = ratios[1][0] if len(ratios) > 1 else 0.0
        return best if best_ratio - second >= 0.05 else None
    unique = list(dict.fromkeys(loose))
    return unique[0] if len(unique) == 1 else None


def _clean_speaker_name(raw: str) -> str:
    name = " ".join(raw.strip().split())
    name = re.sub(r"\s+por\s+favor$", "", name, flags=re.IGNORECASE).strip()
    return name.strip(" .,;:¡!¿?")


def _configured_speaker(name: str, speakers: Sequence[str]) -> bool:
    wanted = _normalized_title(name)
    return bool(wanted) and any(
        _normalized_title(candidate) == wanted for candidate in speakers
    )


def _parse_continuation(text: str) -> TvRequest | TvEmptyRequest | None:
    cleaned = _clean_invocation(text)
    cleaned = re.sub(r"^\(\s*", "", cleaned)
    cleaned = re.sub(r"\)\s*$", "", cleaned).strip()
    cleaned = re.sub(r"^y\s+", "", cleaned, count=1, flags=re.IGNORECASE)
    if not cleaned:
        return None
    if _has_second_command(cleaned):
        return None
    parsed = parse_tv_request(cleaned)
    if isinstance(parsed, (TvRequest, TvEmptyRequest)):
        return parsed
    match = _TAIL_ORDER_RE.match(cleaned)
    if match is None:
        return None
    if match.group("verbo").lower().startswith("pon") and not (
        _YOUTUBE_RE.search(cleaned)
        or _VIDEO_WORD_RE.search(cleaned)
        or _URL_ID_RE.search(cleaned)
    ):
        return None
    resto = match.group("resto")
    resto = _YOUTUBE_PLACE_RE.sub(" ", resto)
    resto = _YOUTUBE_RE.sub(" ", resto)
    resto = _TV_RE.sub(" ", resto)
    resto = _LEADING_POR_FAVOR_RE.sub("", resto, count=1)
    resto = _TRAILING_POR_FAVOR_RE.sub("", resto, count=1)
    resto = _FILLER_RE.sub(" ", resto)
    query = " ".join(resto.split()).strip(" .,;:¡!¿?")
    if not query:
        return None
    if len(query) > _MAX_QUERY_CHARS:
        query = query[:_MAX_QUERY_CHARS].rstrip()
    return TvRequest(query=query)


def _split_connect_rest(
    resto: str, *, keyword: bool, speakers: Sequence[str]
) -> tuple[str, TvRequest | TvEmptyRequest | None] | None:
    resto = re.sub(r"\(\s*y\s+", " y ", resto, flags=re.IGNORECASE).strip()
    if resto.endswith(")"):
        resto = resto[:-1].strip()
    if not resto:
        return None
    if _configured_speaker(resto, speakers):
        return _clean_speaker_name(resto), None
    for sep in _Y_SPLIT_RE.finditer(resto):
        nombre = _clean_speaker_name(resto[: sep.start()])
        if not nombre:
            continue
        cola = resto[sep.end() :].strip()
        parsed = _parse_continuation(cola)
        if isinstance(parsed, (TvRequest, TvEmptyRequest)):
            if not keyword and not _configured_speaker(nombre, speakers):
                continue
            return nombre, parsed
        if _starts_with_command(cola):
            return None
    nombre = _clean_speaker_name(resto)
    if not nombre:
        return None
    if not keyword and not _configured_speaker(nombre, speakers):
        return None
    return nombre, None


def _connect_parts(
    cleaned: str, speakers: Sequence[str] = ()
) -> tuple[str, TvRequest | TvEmptyRequest | None] | None:
    forward = _FORWARD_CONNECT_RE.match(cleaned)
    if forward is not None:
        keyword = forward.group("keyword") is not None
        return _split_connect_rest(
            forward.group("resto"), keyword=keyword, speakers=speakers
        )
    reverse = _REVERSE_CONNECT_RE.match(cleaned)
    if reverse is None:
        return _connect_only_speaker(cleaned, speakers)
    keyword = reverse.group("keyword") is not None
    nombre = _clean_speaker_name(reverse.group("nombre"))
    if not nombre:
        return None
    if not keyword and not _configured_speaker(nombre, speakers):
        return None
    cola = (reverse.group("cola") or "").strip()
    if not cola:
        return nombre, None
    cola = re.sub(r"^\(\s*", "", cola)
    cola = re.sub(r"\)\s*$", "", cola)
    parsed = _parse_continuation(cola)
    if not isinstance(parsed, (TvRequest, TvEmptyRequest)):
        return None
    return nombre, parsed


def _connect_only_speaker(
    cleaned: str, speakers: Sequence[str]
) -> tuple[str, TvRequest | TvEmptyRequest | None] | None:
    match = _ONLY_SPEAKER_CONNECT_RE.match(cleaned)
    if match is None:
        return None
    nombre = _clean_speaker_name(match.group("nombre"))
    if not nombre:
        return None
    if _configured_speaker(nombre, speakers):
        return nombre, None
    if (
        "," in nombre
        or _Y_SPLIT_RE.search(nombre)
        or _CONNECT_DESTINATION_RE.search(nombre)
    ):
        return None
    return nombre, None


def _parse_speaker_tail(
    cleaned: str,
) -> tuple[bool, TvRequest | TvEmptyRequest | None]:
    match = _SPEAKER_TAIL_RE.search(cleaned)
    if match is None:
        return False, None
    base = cleaned[: match.start()].strip()
    nombre = _clean_speaker_name(match.group("nombre"))
    if not base or not nombre:
        return False, None
    if _has_second_command(nombre):
        return True, None
    parsed = parse_tv_request(base)
    if isinstance(parsed, TvRequest):
        return False, TvRequest(
            query=parsed.query,
            corrected_from=parsed.corrected_from,
            speaker=nombre,
        )
    if isinstance(parsed, TvEmptyRequest):
        return False, TvEmptyRequest(speaker=nombre)
    return False, None


def _clean_invocation(text: str) -> str:
    cleaned = " ".join(text.strip().split())
    if not cleaned:
        return ""
    quiero_que = _LEADING_QUIERO_QUE_RE.match(cleaned) is not None
    cleaned = _INVOCATION_RE.sub("", cleaned)
    if _LEADING_QUIERO_QUE_RE.match(cleaned) is not None:
        quiero_que = True
        cleaned = _LEADING_QUIERO_QUE_RE.sub("", cleaned, count=1)
    if quiero_que:
        cleaned = _LEADING_POR_FAVOR_RE.sub("", cleaned, count=1)
        cleaned = _normalizar_subjuntivo(cleaned)
    cleaned = _LEADING_QUE_RE.sub("", cleaned)
    return " ".join(cleaned.split())


def _normalizar_subjuntivo(text: str) -> str:
    match = _SUBJUNTIVO_RE.match(text)
    if match is None:
        return text
    verbo = match.group("verbo").casefold()
    return _SUBJUNTIVO_A_IMPERATIVO[verbo] + text[match.end() :]


def _starts_with_command(text: str) -> bool:
    return _COMMAND_START_RE.match(_clean_invocation(text)) is not None


def _has_second_command(text: str) -> bool:
    return any(
        _starts_with_command(text[sep.end() :])
        for sep in _Y_SPLIT_RE.finditer(text)
    )


def parse_conectar_request(
    text: str, *, speakers: Sequence[str] = ()
) -> ConectarRequest | None:
    """Return a connect-only request for a named speaker, without YouTube."""
    cleaned = _clean_invocation(text)
    if not cleaned:
        return None
    parts = _connect_parts(cleaned, speakers)
    if parts is None:
        return None
    nombre, resto = parts
    if resto is not None or not nombre:
        return None
    return ConectarRequest(speaker=nombre)


def parse_tv_request(
    text: str, *, speakers: Sequence[str] = ()
) -> TvRequest | TvEmptyRequest | None:
    """Return a TV YouTube request, an empty request, or None when Control owns it."""
    cleaned = _clean_invocation(text)
    if not cleaned:
        return None
    if _SUBORDINATE_REQUEST_RE.match(cleaned) is not None:
        return None

    parts = _connect_parts(cleaned, speakers)
    if parts is not None:
        nombre, resto = parts
        if resto is None or not nombre:
            return None
        if isinstance(resto, TvRequest):
            return TvRequest(
                query=resto.query,
                corrected_from=resto.corrected_from,
                speaker=resto.speaker or nombre,
            )
        return TvEmptyRequest(speaker=nombre)

    rechazado, con_cola = _parse_speaker_tail(cleaned)
    if rechazado:
        return None
    if con_cola is not None:
        return con_cola

    query_part = _TV_RE.sub(" ", cleaned)
    has_tv = query_part != cleaned
    has_youtube = _YOUTUBE_RE.search(cleaned) is not None
    has_video = _VIDEO_WORD_RE.search(cleaned) is not None
    has_url = _URL_ID_RE.search(cleaned) is not None
    has_verb = _VERB_RE.search(cleaned) is not None
    if not (has_youtube or has_url or has_video):
        return None
    if not has_verb and not (has_video and has_tv):
        return None
    if _has_second_command(cleaned):
        return None

    without_tv = _YOUTUBE_PLACE_RE.sub(" ", query_part)
    without_youtube = _YOUTUBE_RE.sub(" ", without_tv)
    # «por favor» se quita antes del verbo para que no lo tape al inicio ni
    # deje restos al final.
    without_youtube = _LEADING_POR_FAVOR_RE.sub("", without_youtube, count=1)
    without_youtube = _TRAILING_POR_FAVOR_RE.sub("", without_youtube, count=1)
    # Solo el verbo de la orden inicial; un verbo dentro del titulo se conserva
    # («pases de messi», «la muestra de arte»).
    without_verb = _LEADING_VERB_RE.sub(" ", without_youtube, count=1)
    query = _FILLER_RE.sub(" ", without_verb)
    query = query.strip()
    # A lo sumo un «un/el video de» del inicio; el segundo puede ser del titulo.
    query = _LEADING_VIDEO_FILLER_RE.sub("", query).strip()
    query = " ".join(query.split()).strip(" .,;:¡!¿?")
    if not query:
        # Pidio «un video» pero no dijo cual: se le pregunta, no se adivina.
        return TvEmptyRequest() if has_video else None
    if len(query) > _MAX_QUERY_CHARS:
        query = query[:_MAX_QUERY_CHARS].rstrip()
    return TvRequest(query=query)


def explicit_video_id(query: str) -> str | None:
    """Pull a video id out of a YouTube URL. A bare word is never an id."""
    match = _URL_ID_RE.search(query)
    if match:
        return match.group(1)
    return None
