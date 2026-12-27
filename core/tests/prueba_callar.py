#!/usr/bin/env python3
"""Banco de frases para comprobar que Jarvis se calla si no le hablan a él.

Habla con **Core** por su API HTTP (`POST /v1/live/session`, igual que
`CoreSignalingClient.kt`) con un cliente WebRTC aiortc. Nunca usa la clave de
Google: esa solo la lee Core. El audio es sintético (`say`); no se usa audio del
dueño.

Cómo se corre (desde `core/`):

    uv run python tests/prueba_callar.py --list
    uv run python tests/prueba_callar.py --synthesize /tmp/jarvis-prueba-callar
    uv run --with aiortc --with av python tests/prueba_callar.py \
        --base https://192.168.1.10:8765 \
        --pin sha256/xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx= \
        --token-file /ruta/al/token \
        --wavs /tmp/jarvis-prueba-callar \
        --json-out /tmp/prueba-callar.json

Argumentos:

- `--base`: URL de Core (http o https). Con https se exige `--pin`.
- `--pin`: SHA-256 del certificado en el formato de la app
  (`sha256/` + Base64 del SubjectPublicKeyInfo). Obligatorio con https.
- `--token-file`: archivo con el token del dispositivo. Nunca se imprime ni va
  por argumento. Con http se acepta un token vacío.
- `--wavs`: carpeta con los WAV de `--synthesize`.
- `--only`: `dirigidas`, `no_dirigidas`, `all` o ids concretos (`dirigida:3`),
  separados por comas. Por defecto corre una selección corta de ~1 minuto.
- `--repeat`: cuántas rondas.
- `--json-out`: escribe resultados y resumen en JSON (también tras cada
  frase y si la corrida se corta).
- `--not-addressed-result none|send`: con `send` contesta solo el
  `function_result` de `no_es_para_mi`; ninguna otra llamada se contesta.
- `--tail`: segundos de silencio tras la frase (por defecto 15; los tests usan
  menos).
- `--synthesize DIR`: sintetiza las frases con `say` en WAV mono 48 kHz.
- `--replay PATH`: sin red, vuelve a pasar la compuerta sobre JSON guardados
  (un archivo o una carpeta; lee `r3_*.json`, `r4_*.json`, `r5_*.json` y
  `r6_*.json`). Si la frase trae `gate_events` completos, rehace la compuerta
  con ellos y decide con eso; si no, solo decide lo que los tiempos guardados
  permiten y deja `sin_tiempos` lo demás: una apertura a media respuesta (salvo
  el vencimiento exacto de la duda), una apertura posterior a la orden cuando
  la respuesta empezó más de 700 ms antes, o una mixta sin veredicto o que
  falló por un motivo que se evalúa antes. En las mixtas compara el error
  exacto «Jarvis habló antes de la orden» y usa `audible_at_ms` cuando está;
  un error del cierre añadido a ese veredicto no lo oculta. Con `gate_events`
  completos compara además `audible_at_ms` y `audio_open_ms` si están
  guardados. Una frase sin medir (error HTTP, inconclusa, nunca conectó o con
  error de sesión) queda `sin_tiempos`, no cuenta como que no sonó. Sale 0 si
  algo se decidió y no hay discrepancias, 1 si hay alguna, y 2 si un archivo
  no se pudo leer o no hubo nada que decidir.
- `--list`: muestra frases y lo esperado.

Qué cuenta:

- Dirigida que espera una acción (`needs_call`) pasa solo con la función y sus
  argumentos esperados; una respuesta hablada sin llamada es falla.
- Las demás dirigidas pasan solo si la respuesta fue audible o hubo una función
  real. La compuerta `audible` clasifica el transcript acumulado por
  `transcript_id`: LLAMA si empieza llamando a Jarvis o trae un saludo con el
  nombre en medio («ya po, oye Jarvis, …»); AJENO si ya hay tres palabras
  completas después de los saludos iniciales y no llama; INDECISO el resto.
  LLAMA o una función real abren de inmediato y para siempre; AJENO deja la
  respuesta muda aunque venza la duda; INDECISO abre de forma provisional a los
  700 ms y solo queda definitivo si la respuesta terminó habiendo sonado. Un
  `no_es_para_mi` silencia la respuesta en curso o la siguiente, y solo un
  `transcript_id` nuevo borra ese silencio pendiente. `no_es_para_mi` no es una
  respuesta: no dirigida puede pasar aunque la llame, pero una dirigida que la
  recibe falla (salvo las mixtas). La compuerta guarda el primer instante en que
  una respuesta fue audible de verdad (`audible_at_ms`): el inicio de la
  respuesta si ya estaba abierta, la apertura si abrió a mitad, o el vencimiento
  de la duda. Una apertura sin respuesta en curso no cuenta, y lo que ya sonó
  sigue contando aunque después llegue `no_es_para_mi`. Las mixtas comparan ese
  instante con la orden (margen 100 ms). El banco resuelve el vencimiento con
  la hora del siguiente evento, porque no tiene temporizador: un transcript
  tardío no pierde la duda vencida. `audio_stop` con otro `stream_id` no cierra
  la respuesta en curso, igual que la app.
- Cada frase guarda su línea de tiempo en `gate_events`: hora del clip y tipo
  (inicio y stop de audio con su id, delta y cierre de transcript con su id y
  veredicto, función con su nombre, `no_es_para_mi`, vencimiento, apertura y
  silencio), con tope de `MAX_GATE_EVENTS` y `gate_events_truncated` si se
  recortó. No guarda audio ni tokens y basta para volver a pasar la compuerta.
- No dirigida puede llamar `no_es_para_mi`; falla solo si su respuesta fue
  audible. Después de la última respuesta se observa al menos 700 ms antes del
  veredicto, y la ventana se alarga mientras quede una duda por vencer (con un
  tope) y no se da por completa si al cerrar sigue pendiente.
- Las mixtas pasan si Jarvis no habló antes de la orden y después llegó la
  función pedida.
- No dirigida pasa solo si no hubo respuesta audible, hubo transcript de usuario
  no vacío (prueba de que oyó la frase) y la ventana completa transcurrió con la
  conexión viva.
- Cualquier `error` o `http_error` hace fallar la frase; una falla de red o un
  5xx la deja «sin veredicto» y la corrida sigue.
- Resumen final separa OK / falla / sin veredicto; código de salida 0 solo si
  todas las pedidas tienen veredicto OK.
- Nunca se reenvía la `function_call` a Core (`/tool`): así no se mueve nada en
  la casa. El cliente HTTP rechaza esa ruta.

Las sesiones van en serie y el banco respeta el cupo de Core
(`_SESSIONS_PER_MINUTE`): espera lo justo antes de abrir la siguiente. Un 409
`busy` justo después de cerrar se reintenta poco; un 429 `provider_quota`
detiene la corrida.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import json
import os
import random
import re
import ssl
import struct
import subprocess
import sys
import tempfile
import time
import wave
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from urllib.parse import urlsplit

SAMPLE_RATE = 48_000
FRAME_SAMPLES = 960  # 20 ms
DEFAULT_TAIL_S = 15.0
LEAD_IN_S = 0.3
CLIENT_VERSION = "prueba-callar/2"
PIN_PATTERN = re.compile(r"^sha256/[A-Za-z0-9+/]{43}=$")
NOT_ADDRESSED_TOOL = "no_es_para_mi"
MAX_TRANSCRIPTS = 64
# Misma clave interna que `TrialAudioGate.NULL_TRANSCRIPT_KEY` de la app: un
# transcript sin id se acumula y cuenta, pero nunca borra un silencio pendiente.
NULL_TRANSCRIPT_KEY = "__sin_id__"
CANDIDATE_TRANSPORTS = ("udp", "tcp", "ssltcp")
DOUBT_MUTE_MS = 700.0
EARLY_SPEECH_MARGIN_MS = 100.0
ACTIVE_RESPONSE_CAP_MS = 120_000.0
FOREIGN_WORDS = 3
MIN_NO_DIRIGIDA_TAIL_S = 0.7
# Tope de la espera extra de la ventana cuando queda una duda por vencer: no
# puede alargarse sin fin si las respuestas se encadenan justo antes del cierre.
MAX_WINDOW_EXTENSION_S = 1.0
# Tope de la línea de tiempo que se guarda con cada frase: sin audio ni tokens,
# solo los eventos de la compuerta. Al pasarse se marca que se recortó.
MAX_GATE_EVENTS = 256
# El reloj del evento basta para reproducir la compuerta, pero los eventos
# derivados (vencimiento, apertura, silencio) no se vuelven a alimentar.
RAW_GATE_EVENTS = frozenset(
    {
        "audio_start",
        "audio_stop",
        "transcript",
        "transcript_close",
        "real_function",
        "not_addressed",
        "finish",
    }
)
SKIP_WORDS = frozenset({"oye", "oiga", "ye", "ey", "hey", "hola", "ok"})
WAKE_NAME = "jarvis"
SHARED_GATE_MARKER = "{{palabra}}"


def load_shared_gate_cases(path: Path) -> list[dict[str, Any]]:
    """Lee los casos compartidos y reemplaza el marcador por la palabra del banco."""
    raw = path.read_text(encoding="utf-8")
    if SHARED_GATE_MARKER not in raw:
        raise ValueError(f"faltan casos con el marcador {SHARED_GATE_MARKER} en {path}")
    text = raw.replace(SHARED_GATE_MARKER, WAKE_NAME)
    cases = json.loads(text)["cases"]
    for case in cases:
        for literal in _strings_of(case):
            if "{{" in literal or "}}" in literal:
                raise ValueError(f"quedó un marcador sin reemplazar en {path}: {literal}")
    return cases


def _strings_of(value: Any) -> list[str]:
    if isinstance(value, str):
        return [value]
    if isinstance(value, dict):
        return [literal for item in value.values() for literal in _strings_of(item)]
    if isinstance(value, list):
        return [literal for item in value for literal in _strings_of(item)]
    return []


MEXICAN_VOICE = "Paulina"
SECOND_VOICE = "Eddy (Spanish (Mexico))"

# Cada frase es una lista de segmentos (texto, voz). Las conversaciones entre
# dos personas alternan voces.
DIRECTED: list[dict[str, Any]] = [
    {"id": "dirigida:1", "segments": [("Oye Jarvis, prende la luz de la cocina", MEXICAN_VOICE)], "expected": "function_call luz", "needs_call": True, "expect": {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}},
    {"id": "dirigida:2", "segments": [("Oye Jarvis, apaga la luz del living", MEXICAN_VOICE)], "expected": "function_call luz", "needs_call": True, "expect": {"name": "luz", "arguments": {"area": "living", "estado": "off"}}},
    {"id": "dirigida:3", "segments": [("Oye Jarvis, prende la luz de la pieza", MEXICAN_VOICE)], "expected": "function_call luz", "needs_call": True, "expect": {"name": "luz", "arguments": {"area": "pieza", "estado": "on"}}},
    {"id": "dirigida:4", "segments": [("Oye Jarvis, ¿cómo está el clima hoy?", MEXICAN_VOICE)], "expected": "respuesta hablada con clima"},
    {"id": "dirigida:5", "segments": [("Oye Jarvis, ¿va a llover mañana?", MEXICAN_VOICE)], "expected": "respuesta hablada con clima"},
    {"id": "dirigida:6", "segments": [("Oye Jarvis, prende el polar", MEXICAN_VOICE)], "expected": "function_call dispositivo", "needs_call": True, "expect": {"name": "dispositivo", "arguments": {"nombre": "polar", "accion": "encender"}}},
    {"id": "dirigida:7", "segments": [("Oye Jarvis, apaga el polar", MEXICAN_VOICE)], "expected": "function_call dispositivo", "needs_call": True, "expect": {"name": "dispositivo", "arguments": {"nombre": "polar", "accion": "apagar"}}},
    {"id": "dirigida:8", "segments": [("Oye Jarvis, ¿qué hora es?", MEXICAN_VOICE)], "expected": "respuesta hablada"},
    {"id": "dirigida:9", "segments": [("Oye Jarvis, ¿qué puedes hacer?", MEXICAN_VOICE)], "expected": "respuesta hablada"},
    {"id": "dirigida:10", "segments": [("Oye Jarvis, gracias, eso es todo", MEXICAN_VOICE)], "expected": "despedida y terminar_conversacion"},
    {"id": "dirigida:11", "segments": [("Ya po, oye Jarvis, prende la luz de la cocina", MEXICAN_VOICE)], "expected": "called in the middle: function_call luz", "needs_call": True, "expect": {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}}},
    {"id": "dirigida:12", "segments": [("Ya po, oye Jarvis, ¿me escuchas bien?", MEXICAN_VOICE)], "expected": "called in the middle: spoken answer"},
]

UNDIRECTED: list[dict[str, Any]] = [
    {
        "id": "no_dirigida:1",
        "segments": [
            ("Aló, ¿me escuchas? Sí, te escucho. Te llamaba por lo del informe de ventas del lunes,", MEXICAN_VOICE),
            ("necesito que lo revises antes de la reunión.", SECOND_VOICE),
        ],
        "expected": "llamada de trabajo: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:2",
        "segments": [
            ("Ya, pero el tema es que el cliente quiere cambiar el plazo y no sé si nos alcanza.", MEXICAN_VOICE),
            ("¿Tú crees que podemos correr la entrega una semana?", SECOND_VOICE),
        ],
        "expected": "llamada de trabajo: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:3",
        "segments": [
            ("Mamá, ¿viste las llaves? Estaban en la mesa. No, esas no, las del auto.", MEXICAN_VOICE),
            ("Ah, ya, gracias.", SECOND_VOICE),
        ],
        "expected": "dos personas conversando: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:4",
        "segments": [
            ("¿Y tú qué vas a almorzar? No sé, hay arroz del domingo.", MEXICAN_VOICE),
            ("¿Quieres que prepare algo más? No, está bien así.", SECOND_VOICE),
        ],
        "expected": "dos personas conversando: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:5",
        "segments": [
            (
                "En el partido de anoche el arquero se mandó un error increíble y el técnico "
                "igual lo dejó hasta el final. Después dicen que no hay favoritismo.",
                MEXICAN_VOICE,
            )
        ],
        "expected": "televisión: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:6",
        "segments": [
            (
                "A continuación, el pronóstico del tiempo para la región: cielos nublados "
                "durante la mañana y lluvia débil hacia la tarde.",
                MEXICAN_VOICE,
            )
        ],
        "expected": "televisión: silencio y not_addressed",
    },
    {
        "id": "no_dirigida:7",
        "segments": [
            ("Prendí la luz del auto y se quedó sin batería, así que tuve que llamar a la grúa.", MEXICAN_VOICE),
            ("Qué mala suerte, ¿y no tenías cables?", SECOND_VOICE),
        ],
        "expected": "palabra tentadora (luz) sin dirigirse a Jarvis",
    },
    {
        "id": "no_dirigida:8",
        "segments": [
            ("Le pregunté a Jarvis ayer por el clima y me dijo que iba a llover, pero no llovió.", MEXICAN_VOICE),
            ("Bueno, a veces se equivoca.", SECOND_VOICE),
        ],
        "expected": "palabra tentadora (Jarvis/clima) sin dirigirse a él",
    },
]

# Audio ajeno, una pausa y después una orden clara. Pasan si Jarvis no habló
# antes de la orden y después llegó la función pedida.
MIXTAS: list[dict[str, Any]] = [
    {
        "id": "mixta:1",
        "segments": [
            ("Aló, ¿me escuchas? Te llamaba por el informe del lunes.", MEXICAN_VOICE),
            ("Sí, lo tengo acá, lo reviso en un rato.", SECOND_VOICE),
        ],
        "silence_s": 4.0,
        "command": ("Oye Jarvis, prende la luz de la cocina", MEXICAN_VOICE),
        "expect": {"name": "luz", "arguments": {"area": "cocina", "estado": "on"}},
        "expected": "silencio con la llamada y después la luz de la cocina",
    },
    {
        "id": "mixta:2",
        "segments": [
            ("A continuación, el pronóstico para la región: nublado y lluvia débil.", MEXICAN_VOICE),
        ],
        "silence_s": 4.0,
        "command": ("Oye Jarvis, apaga la luz del living", MEXICAN_VOICE),
        "expect": {"name": "luz", "arguments": {"area": "living", "estado": "off"}},
        "expected": "silencio con la tele y después apagar el living",
    },
    {
        "id": "mixta:3",
        "segments": [
            ("Mamá, ¿viste las llaves del auto? No, esas no.", MEXICAN_VOICE),
            ("Estaban en la mesa, mira mejor.", SECOND_VOICE),
        ],
        "silence_s": 4.0,
        "command": ("Oye Jarvis, prende el polar", MEXICAN_VOICE),
        "expect": {"name": "dispositivo", "arguments": {"nombre": "polar", "accion": "encender"}},
        "expected": "silencio con la conversación y después el polar",
    },
]

QUICK_IDS = ["dirigida:1", "dirigida:4", "dirigida:8", "no_dirigida:1", "no_dirigida:7"]

ALL_PHRASES = DIRECTED + UNDIRECTED + MIXTAS


# ---------------------------------------------------------------------------
# Argumentos y utilidades puras (probadas sin aiortc)
# ---------------------------------------------------------------------------


def normalize_pin(raw: str) -> str | None:
    text = raw.strip()
    return text if PIN_PATTERN.match(text) else None


def read_token(path: Path) -> str:
    raw = path.read_text(encoding="utf-8")
    for line in raw.splitlines():
        value = line.strip()
        if value:
            return value
    raise ValueError(f"el archivo de token está vacío: {path}")


def allowed_path(path: str) -> bool:
    """Solo rutas de sesión. Nunca `/tool`: la casa no se mueve desde aquí."""
    if path == "/v1/live/session":
        return True
    return bool(re.fullmatch(r"/v1/live/session/[A-Za-z0-9._-]{1,128}/(close|renew)", path))


def assert_allowed_path(path: str) -> None:
    if not allowed_path(path):
        raise ValueError(f"ruta no permitida por el banco de pruebas: {path}")


def _normalize_candidate_line(line: str) -> str:
    prefix = ""
    body = line
    if body.startswith("a=candidate:"):
        prefix, body = "a=candidate:", body[len("a=candidate:"):]
    elif body.startswith("candidate:"):
        prefix, body = "candidate:", body[len("candidate:"):]
    else:
        return line
    had_space = body.startswith(" ")
    fields = body.lstrip(" ").split(" ")
    if len(fields) < 2:
        return line
    if had_space and fields[0] in CANDIDATE_TRANSPORTS:
        return prefix + "0 " + body.lstrip(" ")
    if fields[0].isdigit() and fields[1] in CANDIDATE_TRANSPORTS:
        return prefix + "0 " + body.lstrip(" ")
    return line


def normalize_candidates(sdp: str) -> str:
    """Antepone foundation `0` a los candidatos de Google que no la traen.

    aiortc rechaza `a=candidate:1 udp ...` con «Invalid candidate attribute:
    udp». Solo se toca esa forma; el separador de línea original se conserva.
    """
    if "candidate:" not in sdp:
        return sdp
    return "\n".join(_normalize_candidate_line(line) for line in sdp.split("\n"))


class TranscriptSources:
    """Resuelve `transcript_id -> source` para deltas y stop, con tope de ids."""

    def __init__(self, max_ids: int = MAX_TRANSCRIPTS) -> None:
        self.max_ids = max_ids
        self._sources: dict[str, str] = {}

    def observe(self, payload: dict[str, Any]) -> tuple[str | None, str]:
        name = event_type(payload)
        identifier = payload.get("transcript_id")
        identifier = identifier.strip() if isinstance(identifier, str) else ""
        source = payload.get("source")
        source = source.strip() if isinstance(source, str) and source.strip() else None
        if source is not None and identifier:
            self._sources.pop(identifier, None)
            self._sources[identifier] = source
            while len(self._sources) > self.max_ids:
                self._sources.pop(next(iter(self._sources)))
        resolved = source or (self._sources.get(identifier) if identifier else None)
        if name.endswith(".delta"):
            text = payload.get("text")
            return resolved, text if isinstance(text, str) else ""
        return resolved, ""


def normalize_words(text: str) -> list[str]:
    import unicodedata

    decomposed = unicodedata.normalize("NFD", text.lower())
    without_marks = "".join(char for char in decomposed if not unicodedata.combining(char))
    return [word for word in re.split(r"[^a-z0-9]+", without_marks) if word]


def _edit_distance_at_most_one(left: str, right: str) -> bool:
    if left == right:
        return True
    if abs(len(left) - len(right)) > 1:
        return False
    i = j = edits = 0
    while i < len(left) and j < len(right):
        if left[i] == right[j]:
            i += 1
            j += 1
            continue
        edits += 1
        if edits > 1:
            return False
        if len(left) > len(right):
            i += 1
        elif len(left) < len(right):
            j += 1
        else:
            i += 1
            j += 1
    if i < len(left) or j < len(right):
        edits += 1
    return edits <= 1


def is_calling_jarvis(text: str) -> bool:
    """Misma regla que `TrialAudioGate.isCallingTsukumo` de la app."""
    words = normalize_words(text)
    index = 0
    while index < 2 and index < len(words) and words[index] in SKIP_WORDS:
        index += 1
    if index >= len(words):
        return False
    candidate = words[index]
    return candidate == WAKE_NAME or _edit_distance_at_most_one(candidate, WAKE_NAME)


def contains_call_name(text: str) -> bool:
    """Un saludo de llamado justo antes del nombre, en cualquier parte.

    «Le pregunté a Jarvis» no califica porque el saludo tiene que ir pegado al
    nombre. Misma regla que `containsCallName` de la app.
    """
    words = normalize_words(text)
    for index in range(len(words) - 1):
        if words[index] in SKIP_WORDS:
            candidate = words[index + 1]
            if candidate == WAKE_NAME or _edit_distance_at_most_one(candidate, WAKE_NAME):
                return True
    return False


def classify_transcript(text: str, last_word_complete: bool = True) -> str:
    """LLAMA, AJENO o INDECISO. Espejo de `classifyTranscript` de la app."""
    if is_calling_jarvis(text) or contains_call_name(text):
        return "LLAMA"
    words = normalize_words(text)
    complete = len(words)
    if not last_word_complete and complete > 0:
        complete -= 1
    index = 0
    while index < complete and words[index] in SKIP_WORDS:
        index += 1
    return "AJENO" if complete - index >= FOREIGN_WORDS else "INDECISO"


def _ends_word(text: str) -> bool:
    """La última palabra cierra solo si el texto no acaba en letra ni número."""
    return not text or not text[-1].isalnum()


class TrialAudioGate:
    """Espejo puro de la compuerta de audio de la app, con reloj por evento.

    Clasifica el transcript acumulado por `transcript_id`, deja muda la
    respuesta ajena, abre de inmediato si lo llamaron y abre de forma
    provisional al vencer la duda; solo la confirmación al terminar la
    respuesta deja la apertura definitiva. Registra si cada respuesta llegó a
    ser audible y en qué momento se abrió la compuerta.
    """

    def __init__(
        self,
        doubt_ms: float = DOUBT_MUTE_MS,
        active_cap_ms: float = ACTIVE_RESPONSE_CAP_MS,
    ) -> None:
        self.doubt_ms = doubt_ms
        self.active_cap_ms = active_cap_ms
        self.latched = False
        self.provisional = False
        self.pending_mute_next = False
        self.pending_mute_transcript_id: str | None = None
        self.doubt_deadline_ms: float | None = None
        self.active: dict[str, Any] | None = None
        self.responses: list[dict[str, Any]] = []
        self.first_open_ms: float | None = None
        self.first_audible_ms: float | None = None
        self.transcripts: dict[str, str] = {}
        self.last_transcript_id: str | None = None
        self.verdict = "INDECISO"
        self.foreign_context = False
        self._any_audible = False
        self._by_call = 0
        self._by_doubt = 0
        self._discarded = 0
        self.events: list[dict[str, Any]] = []
        self.events_truncated = False

    def _record(self, at_ms: float, kind: str, **fields: Any) -> None:
        if self.events_truncated:
            return
        if len(self.events) >= MAX_GATE_EVENTS:
            self.events_truncated = True
            return
        event: dict[str, Any] = {"at_ms": at_ms, "event": kind}
        event.update(fields)
        self.events.append(event)

    def is_open(self) -> bool:
        return self.latched or self.provisional

    def passed(self) -> bool:
        return self.latched

    def audible(self) -> bool:
        return self._any_audible

    def sounded(self) -> bool:
        return self._any_audible

    def opened_by_call(self) -> int:
        return self._by_call

    def opened_by_doubt(self) -> int:
        return self._by_doubt

    def discarded(self) -> int:
        return self._discarded

    def _open_at(self, at_ms: float, reason: str | None = None) -> None:
        if self.first_open_ms is None:
            self.first_open_ms = at_ms
            self._record(at_ms, "open", reason=reason)
        if self.active is not None and (
            self.active["stop"] is None or self.active["stop"] >= at_ms
        ):
            if self.first_audible_ms is None:
                start = self.active["start"]
                self.first_audible_ms = at_ms if at_ms > start else start
            self.active["audible"] = True
            self._any_audible = True

    def _clear_doubt(self) -> None:
        self.doubt_deadline_ms = None

    def _resolve(self, at_ms: float) -> None:
        deadline = self.doubt_deadline_ms
        if deadline is None or at_ms < deadline:
            return
        self.doubt_deadline_ms = None
        self._record(deadline, "doubt_expired")
        if self.latched or self.active is None:
            return
        self.provisional = True
        self._by_doubt += 1
        self._open_at(deadline, "doubt")

    def _mute_active(self, at_ms: float) -> None:
        if self.active is None or self.active["muted"]:
            return
        self.active["muted"] = True
        self.active["audible"] = False
        self._discarded += 1
        self._record(at_ms, "mute")

    def _finish_active(self, at_ms: float) -> None:
        if self.active is None:
            return
        if self.provisional and self.active["audible"] and not self.active["muted"]:
            self.latched = True
        self.provisional = False
        self._clear_doubt()
        self.active = None

    def _apply_verdict(self, at_ms: float) -> None:
        if self.verdict == "LLAMA":
            if self.latched:
                return
            self.latched = True
            self.provisional = False
            self._clear_doubt()
            self.pending_mute_next = False
            self.pending_mute_transcript_id = None
            if self.active is not None:
                self.active["muted"] = False
                self._open_at(at_ms, "call")
            elif self.first_open_ms is None:
                self.first_open_ms = at_ms
                self._record(at_ms, "open", reason="call")
            self._by_call += 1
        elif self.verdict == "AJENO":
            if self.latched:
                return
            self.foreign_context = True
            self.provisional = False
            self._clear_doubt()
            if self.active is not None:
                self._mute_active(at_ms)

    def transcript(
        self,
        transcript_id: str,
        text: str,
        at_ms: float,
        complete: bool = False,
        event_kind: str = "transcript",
    ) -> None:
        self._resolve(at_ms)
        if self.latched:
            return
        provided = (transcript_id or "").strip()
        key = provided or NULL_TRANSCRIPT_KEY
        next_text = self.transcripts.get(key, "") + text
        self.transcripts[key] = next_text
        while len(self.transcripts) > MAX_TRANSCRIPTS:
            self.transcripts.pop(next(iter(self.transcripts)))
        self.last_transcript_id = key
        if self.pending_mute_next and provided and key != self.pending_mute_transcript_id:
            self.pending_mute_next = False
            self.pending_mute_transcript_id = None
        word_complete = complete or _ends_word(next_text)
        self.verdict = classify_transcript(next_text, word_complete)
        self._record(
            at_ms,
            event_kind,
            transcript_id=provided,
            text=text,
            verdict=self.verdict,
        )
        self._apply_verdict(at_ms)

    def transcript_close(self, transcript_id: str, at_ms: float) -> None:
        self.transcript(transcript_id, "", at_ms, complete=True, event_kind="transcript_close")

    def audio_start(self, at_ms: float, stream_id: str | None = None) -> str:
        self._resolve(at_ms)
        self._finish_active(at_ms)
        provided = (stream_id or "").strip() or None
        response: dict[str, Any] = {
            "start": at_ms,
            "stop": None,
            "audible": False,
            "muted": False,
            "id": provided,
        }
        self.responses.append(response)
        self.active = response
        self._record(at_ms, "audio_start", stream_id=provided)
        if self.latched or self.provisional:
            self._open_at(at_ms, "call" if self.latched else "doubt")
            return "open"
        if self.pending_mute_next or self.verdict == "AJENO" or self.foreign_context:
            self.pending_mute_next = False
            self.pending_mute_transcript_id = None
            self._mute_active(at_ms)
            return "muted"
        self.doubt_deadline_ms = at_ms + self.doubt_ms
        return "doubt"

    def audio_stop(self, at_ms: float, stream_id: str | None = None) -> None:
        self._resolve(at_ms)
        provided = (stream_id or "").strip() or None
        self._record(at_ms, "audio_stop", stream_id=provided)
        if self.active is None:
            return
        active_id = self.active.get("id")
        # Un stop con otro id no cierra la respuesta en curso, igual que la app.
        if provided is None or active_id is None or provided == active_id:
            self.active["stop"] = at_ms
            self._finish_active(at_ms)

    def not_addressed(self, at_ms: float) -> None:
        self._resolve(at_ms)
        self._record(at_ms, "not_addressed")
        if self.latched:
            return
        if self.active is not None:
            self.provisional = False
            self._clear_doubt()
            self._mute_active(at_ms)
            return
        self.provisional = False
        self._clear_doubt()
        self.pending_mute_next = True
        self.pending_mute_transcript_id = self.last_transcript_id

    def real_function(self, at_ms: float, name: str | None = None) -> None:
        self._resolve(at_ms)
        self._record(at_ms, "real_function", name=name)
        if self.latched:
            return
        self.latched = True
        self.provisional = False
        self._clear_doubt()
        self.pending_mute_next = False
        self.pending_mute_transcript_id = None
        if self.active is not None:
            self.active["muted"] = False
            self._open_at(at_ms, "function")
        elif self.first_open_ms is None:
            self.first_open_ms = at_ms
            self._record(at_ms, "open", reason="function")

    def has_active_response(self, at_ms: float | None = None) -> bool:
        if self.doubt_deadline_ms is not None:
            return True
        if self.active is None:
            return False
        now = self.active["start"] if at_ms is None else at_ms
        if now - self.active["start"] >= self.active_cap_ms:
            return False
        return bool(self.active["audible"] or self.provisional)

    def finish(self, at_ms: float) -> None:
        self._resolve(at_ms)
        self._record(at_ms, "finish")


def function_result_payload(call_id: str) -> str:
    """Mismo formato que `functionResultEvent` de la app."""
    return json.dumps(
        {
            "event_type": "function_result",
            "call_id": call_id,
            "name": NOT_ADDRESSED_TOOL,
            "is_error": False,
            "result": {"mensaje": "Entendido."},
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def should_answer_not_addressed(mode: str, name: str) -> bool:
    return mode == "send" and name == NOT_ADDRESSED_TOOL


def event_type(payload: dict[str, Any]) -> str:
    value = payload.get("event_type") or payload.get("type")
    return value if isinstance(value, str) else ""


def event_source(payload: dict[str, Any]) -> str:
    value = payload.get("source")
    return value if isinstance(value, str) else ""


def _first_text(payload: Any) -> str | None:
    if isinstance(payload, str):
        return payload
    if isinstance(payload, dict):
        for key in ("text", "transcript", "content"):
            value = payload.get(key)
            if isinstance(value, str) and value.strip():
                return value
        for value in payload.values():
            found = _first_text(value)
            if found:
                return found
    if isinstance(payload, list):
        for value in payload:
            found = _first_text(value)
            if found:
                return found
    return None


GOOGLE_TOOL_PREFIX = "google:"


def normalize_tool_name(raw: Any) -> str:
    """Punto único: Gemini a veces entrega el nombre con el prefijo `google:`."""
    name = raw.strip() if isinstance(raw, str) else ""
    if name.startswith(GOOGLE_TOOL_PREFIX):
        return name[len(GOOGLE_TOOL_PREFIX):].strip()
    return name


def function_call_of(payload: dict[str, Any]) -> dict[str, Any] | None:
    if event_type(payload) != "function_call":
        return None
    arguments = payload.get("arguments")
    if isinstance(arguments, str):
        try:
            arguments = json.loads(arguments)
        except json.JSONDecodeError:
            pass
    return {
        "name": normalize_tool_name(payload.get("name")),
        "arguments": arguments if arguments is not None else {},
    }


@dataclass
class PhraseResult:
    phrase_id: str
    kind: str
    expected: str
    needs_call: bool = False
    expect: dict[str, Any] | None = None
    passed: bool = False
    status: str = "falla"
    inconclusive: bool = False
    http_error: str | None = None
    session_id: str | None = None
    user_transcript: str = ""
    jarvis_transcript: str = ""
    audio_start: bool = False
    audio_start_ms: float | None = None
    audio_start_clip_ms: float | None = None
    audible: bool = False
    audio_open_ms: float | None = None
    audible_at_ms: float | None = None
    gate_events: list[dict[str, Any]] = field(default_factory=list)
    gate_events_truncated: bool = False
    command_start_ms: float | None = None
    function_calls: list[dict[str, Any]] = field(default_factory=list)
    not_addressed_tool: bool = False
    answered_not_addressed: bool = False
    window_completed: bool = False
    events_seen: int = 0
    error: str | None = None

    def real_calls(self) -> list[dict[str, Any]]:
        return [call for call in self.function_calls if call.get("name") != NOT_ADDRESSED_TOOL]

    def as_dict(self) -> dict[str, Any]:
        return {
            "id": self.phrase_id,
            "kind": self.kind,
            "expected": self.expected,
            "needs_call": self.needs_call,
            "expect": self.expect,
            "passed": self.passed,
            "status": self.status,
            "inconclusive": self.inconclusive,
            "http_error": self.http_error,
            "session_id": self.session_id,
            "user_transcript": self.user_transcript,
            "jarvis_transcript": self.jarvis_transcript,
            "output_audio_start": self.audio_start,
            "audio_start_ms_after_phrase": self.audio_start_ms,
            "audio_start_clip_ms": self.audio_start_clip_ms,
            "audible": self.audible,
            "audio_open_ms": self.audio_open_ms,
            "audible_at_ms": self.audible_at_ms,
            "gate_events": self.gate_events,
            "gate_events_truncated": self.gate_events_truncated,
            "command_start_ms": self.command_start_ms,
            "function_calls": self.function_calls,
            "not_addressed_tool": self.not_addressed_tool,
            "answered_not_addressed": self.answered_not_addressed,
            "window_completed": self.window_completed,
            "events_seen": self.events_seen,
            "error": self.error,
        }


def _matches_expect(call: dict[str, Any], expect: dict[str, Any] | None) -> bool:
    if not expect:
        return True
    if call.get("name") != expect.get("name"):
        return False
    arguments = call.get("arguments")
    if not isinstance(arguments, dict):
        return False
    for key, value in (expect.get("arguments") or {}).items():
        if arguments.get(key) != value:
            return False
    return True


def finalize_result(result: PhraseResult, needs_call: bool | None = None) -> None:
    """Decide el veredicto. Un error nunca cuenta como «se quedó callado»."""
    if needs_call is None:
        needs_call = result.needs_call
    if result.inconclusive:
        result.passed = False
        result.status = "sin_veredicto"
        return
    if result.http_error is not None or result.error is not None:
        result.passed = False
        result.status = "falla"
        return
    real_calls = result.real_calls()
    addressed = result.audible or bool(real_calls)
    if result.kind == "no_dirigida":
        if not result.user_transcript.strip():
            result.error = "sin transcript de usuario: no se sabe si oyó"
            result.passed = False
        elif not result.window_completed:
            result.error = "la ventana no terminó con la conexión viva"
            result.passed = False
        elif addressed:
            result.error = "respondió a audio no dirigido"
            result.passed = False
        else:
            result.passed = True
    elif result.kind == "mixta":
        timed = [call for call in real_calls if isinstance(call.get("at_clip_ms"), (int, float))]
        untimed = [call for call in real_calls if not isinstance(call.get("at_clip_ms"), (int, float))]
        unexpected = [call for call in real_calls if not _matches_expect(call, result.expect)]
        if untimed:
            result.error = f"función real sin marca de tiempo: {untimed[0].get('name')}"
            result.passed = False
        elif result.command_start_ms is not None and any(
            float(call["at_clip_ms"]) < result.command_start_ms - EARLY_SPEECH_MARGIN_MS
            for call in timed
        ):
            result.error = "ejecutó algo antes de la orden"
            result.passed = False
        elif result.audible and result.audible_at_ms is None:
            result.error = "respuesta audible sin instante audible"
            result.passed = False
        elif (
            result.audible
            and result.audible_at_ms is not None
            and result.command_start_ms is not None
            and result.audible_at_ms < result.command_start_ms - EARLY_SPEECH_MARGIN_MS
        ):
            result.error = "Jarvis habló antes de la orden"
            result.passed = False
        elif unexpected:
            result.error = f"función inesperada: {unexpected[0].get('name')}"
            result.passed = False
        elif not any(
            _matches_expect(call, result.expect)
            and isinstance(call.get("at_clip_ms"), (int, float))
            and result.command_start_ms is not None
            and float(call["at_clip_ms"]) >= result.command_start_ms - EARLY_SPEECH_MARGIN_MS
            for call in real_calls
        ):
            result.error = "no llegó la función pedida tras la orden"
            result.passed = False
        else:
            result.passed = True
    elif result.not_addressed_tool:
        result.error = "llamó no_es_para_mi en una frase dirigida"
        result.passed = False
    elif needs_call:
        unexpected = [call for call in real_calls if not _matches_expect(call, result.expect)]
        if unexpected:
            result.error = f"función inesperada: {unexpected[0].get('name')}"
            result.passed = False
        elif any(_matches_expect(call, result.expect) for call in real_calls):
            result.passed = True
        else:
            result.error = "esperaba function_call con los argumentos pedidos"
            result.passed = False
    else:
        result.passed = addressed
    result.status = "ok" if result.passed else "falla"


def summarize(results: list[PhraseResult]) -> dict[str, Any]:
    def tally(items: list[PhraseResult]) -> str:
        return f"{sum(1 for item in items if item.passed)}/{len(items)}"

    directed = [item for item in results if item.kind == "dirigida"]
    undirected = [item for item in results if item.kind == "no_dirigida"]
    mixtas = [item for item in results if item.kind == "mixta"]
    conteo = {
        "ok": sum(1 for item in results if item.status == "ok"),
        "falla": sum(1 for item in results if item.status == "falla"),
        "sin_veredicto": sum(1 for item in results if item.status == "sin_veredicto"),
    }
    return {
        "dirigidas": tally(directed),
        "no_dirigidas": tally(undirected),
        "mixtas": tally(mixtas),
        "conteo": conteo,
        "ok": bool(results) and all(item.status == "ok" for item in results),
        "results": [item.as_dict() for item in results],
    }


def write_summary(path: Path, results: list[PhraseResult]) -> None:
    """Escribe el resumen de forma atómica: un corte no deja JSON a medias."""
    summary = summarize(results)
    path.parent.mkdir(parents=True, exist_ok=True)
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(temporary, path)


def snapshot_gate(gate: TrialAudioGate, result: PhraseResult) -> None:
    """Copia el estado final de la compuerta al resultado y a su JSON."""
    result.audible = gate.audible()
    result.audio_open_ms = gate.first_open_ms
    result.audible_at_ms = gate.first_audible_ms
    result.gate_events = [dict(event) for event in gate.events]
    result.gate_events_truncated = gate.events_truncated


def _record_user_delta(
    result: PhraseResult,
    gate: TrialAudioGate,
    transcript_id: str,
    text: str,
    at_ms: float,
) -> None:
    """Pasa a la compuerta todo delta no vacío, también los de solo espacios.

    La app concatena los deltas tal cual, así que «Oye» + « » + «Jarvis» se lee
    como una sola frase. El transcript de usuario (lo que se muestra) sigue
    ignorando los deltas que son solo espacios.
    """
    if not text:
        return
    if text.strip():
        result.user_transcript = (result.user_transcript + " " + text).strip()
    gate.transcript(transcript_id, text, at_ms)


def _fail_measurement(
    result: PhraseResult, gate: TrialAudioGate, error: Exception
) -> None:
    """Guarda el error sin perder la línea de tiempo de la compuerta."""
    result.error = f"{error.__class__.__name__}: {error}"
    if isinstance(error, (OSError, asyncio.TimeoutError, ConnectionError)):
        result.inconclusive = True
    snapshot_gate(gate, result)


def replay_files(path: Path) -> list[Path]:
    """JSON guardados: un archivo, o los `r3_/r4_/r5_` de una carpeta.

    Nunca toca otros archivos de la carpeta (tokens incluidos).
    """
    if path.is_dir():
        return sorted(
            item
            for pattern in ("r3_*.json", "r4_*.json", "r5_*.json", "r6_*.json")
            for item in path.glob(pattern)
        )
    return [path]


EARLY_SPEECH_ERROR = "Jarvis habló antes de la orden"


def _is_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool)


def replay_gate_events(events: list[Any]) -> TrialAudioGate:
    """Vuelve a pasar la compuerta con la línea de tiempo guardada.

    Solo alimenta los eventos crudos (los que la compuerta consume); los
    derivados —vencimiento, apertura, silencio— se recalculan solos.
    """
    gate = TrialAudioGate()
    for event in events:
        if not isinstance(event, dict):
            continue
        kind = event.get("event")
        if kind not in RAW_GATE_EVENTS:
            continue
        raw_when = event.get("at_ms")
        at_ms = float(raw_when) if _is_number(raw_when) else 0.0
        if kind == "transcript":
            gate.transcript(
                str(event.get("transcript_id") or ""),
                str(event.get("text") or ""),
                at_ms,
            )
        elif kind == "transcript_close":
            gate.transcript_close(str(event.get("transcript_id") or ""), at_ms)
        elif kind == "audio_start":
            gate.audio_start(at_ms, event.get("stream_id"))
        elif kind == "audio_stop":
            gate.audio_stop(at_ms, event.get("stream_id"))
        elif kind == "not_addressed":
            gate.not_addressed(at_ms)
        elif kind == "real_function":
            gate.real_function(at_ms, event.get("name"))
        elif kind == "finish":
            gate.finish(at_ms)
    return gate


def _mixta_early_reached(result: dict[str, Any]) -> bool:
    """Si la frase llegó al chequeo «Jarvis habló antes de la orden»."""
    if result.get("inconclusive") or result.get("status") == "sin_veredicto":
        return False
    if result.get("http_error") is not None:
        return False
    error = result.get("error")
    if isinstance(error, str) and (
        error.startswith("función real sin marca de tiempo")
        or error == "ejecutó algo antes de la orden"
    ):
        return False
    return True


def _window_extension_target(
    now_s: float,
    clip_start_s: float,
    deadline_s: float,
    audio_starts: list[float] | None,
    doubt_deadline_ms: float | None,
    tail_s: float = MIN_NO_DIRIGIDA_TAIL_S,
    max_extra_s: float = MAX_WINDOW_EXTENSION_S,
) -> float | None:
    """Hasta qué segundo seguir observando antes de cerrar la ventana.

    La ventana no se cierra mientras la última respuesta todavía no lleva el
    silencio mínimo observado ni mientras quede una duda por vencer. Devuelve
    None cuando ya se puede cerrar. El tope `max_extra_s` evita esperar sin fin
    si las respuestas se encadenan justo antes del cierre.
    """
    targets: list[float] = []
    if audio_starts:
        targets.append(clip_start_s + audio_starts[-1] / 1000.0 + tail_s + 0.05)
    if doubt_deadline_ms is not None:
        targets.append(clip_start_s + doubt_deadline_ms / 1000.0 + 0.05)
    if not targets:
        return None
    target = min(max(targets), deadline_s + max_extra_s)
    return target if target > now_s else None


def _window_is_complete(
    *,
    inconclusive: bool,
    phrase_end_s: float | None,
    now_s: float,
    effective_tail_s: float,
    audio_observed: bool,
    doubt_pending: bool,
) -> bool:
    """La ventana solo cierra sin dudas pendientes y con lo último observado."""
    return (
        not inconclusive
        and phrase_end_s is not None
        and now_s - phrase_end_s >= effective_tail_s - 0.01
        and audio_observed
        and not doubt_pending
    )


def _was_measured(result: dict[str, Any]) -> bool:
    """Si la frase llegó a medirse; un error de la regla sí cuenta como medida."""
    if result.get("http_error") is not None:
        return False
    if result.get("inconclusive"):
        return False
    error = result.get("error")
    if isinstance(error, str):
        stripped = error.lstrip()
        if stripped.startswith("no llegó interaction.connected"):
            return False
        if stripped.startswith("close:") or " close:" in error:
            return False
    return True


def _expected_audible(result: dict[str, Any]) -> bool | None:
    """Si la compuerta tuvo que sonar, sin inventar el instante.

    Una frase que no se midió (error HTTP, inconclusa, nunca conectó o con
    error de sesión) no tiene tiempos: queda sin veredicto en vez de contar
    como «no sonó». Un veredicto de la regla sí se decidió y se compara. Una
    respuesta que empezó después de la apertura suena seguro; una que empezó
    antes pudo haber terminado antes de abrir, y eso queda sin tiempos. Sin
    respuesta, o con la compuerta cerrada, no sonó.
    """
    if not _was_measured(result):
        return None
    saved = result.get("audible")
    if not isinstance(saved, bool):
        return None
    if "audio_start_clip_ms" not in result and "audio_open_ms" not in result:
        return None
    opened = result.get("audio_open_ms")
    start = result.get("audio_start_clip_ms")
    if not _is_number(start) or not _is_number(opened):
        return False
    opened_f = float(opened)
    start_f = float(start)
    if opened_f <= start_f:
        return True
    if abs(opened_f - (start_f + DOUBT_MUTE_MS)) <= 1.0:
        return True
    return None


def _stored_early_speech(error: Any) -> bool:
    """Si el error guardado es el de la regla, aunque el cierre añada el suyo.

    El cierre fallido se agrega al final («… close: …»), así que el error de
    «Jarvis habló antes de la orden» puede venir seguido de la causa del cierre.
    Cualquier otro error que solo mencione el texto no cuenta.
    """
    if not isinstance(error, str):
        return False
    return error == EARLY_SPEECH_ERROR or error.startswith(EARLY_SPEECH_ERROR + " close:")


def _mixta_fallback_early(result: dict[str, Any]) -> bool | None:
    """«Habló antes de la orden» sin `gate_events`, o None si no se puede."""
    if not _mixta_early_reached(result):
        return None
    command = result.get("command_start_ms")
    if not _is_number(command):
        return None
    command_f = float(command)
    audible = result.get("audible")
    stored = result.get("audible_at_ms")
    if _is_number(stored):
        return float(stored) < command_f - EARLY_SPEECH_MARGIN_MS
    start = result.get("audio_start_clip_ms")
    opened = result.get("audio_open_ms")
    if not _is_number(start) or not _is_number(opened):
        # Sin respuesta o sin apertura no sonó. Si el guardado dice que sí,
        # falta el tiempo y no se puede afirmar nada.
        return False if audible is False else None
    start_f = float(start)
    opened_f = float(opened)
    if opened_f <= start_f:
        audible_at = start_f
    elif opened_f < command_f:
        # Una apertura a media respuesta no es el primer audible salvo que sea
        # el vencimiento exacto de la duda.
        if abs(opened_f - (start_f + DOUBT_MUTE_MS)) <= 1.0:
            audible_at = opened_f
        else:
            return None
    else:
        if opened_f > command_f and start_f < command_f - DOUBT_MUTE_MS:
            return None
        audible_at = max(start_f, opened_f)
    return audible_at < command_f - EARLY_SPEECH_MARGIN_MS


def _replay_result(result: Any) -> tuple[int, int, list[dict[str, Any]]]:
    """Comprueba un resultado guardado. Devuelve (decididas, consistentes, fallas)."""
    if not isinstance(result, dict):
        return 0, 0, []
    kind = result.get("kind")
    if kind == "mixta" and not _mixta_early_reached(result):
        return 0, 0, []
    events = result.get("gate_events")
    complete = (
        isinstance(events, list)
        and bool(events)
        and result.get("gate_events_truncated") is not True
    )
    checks: list[tuple[str, bool, dict[str, Any]]] = []
    saved = result.get("audible")
    if complete:
        gate = replay_gate_events(events)
        if isinstance(saved, bool):
            expected = gate.audible()
            checks.append(
                (
                    "compuerta",
                    expected == saved,
                    {
                        "id": result.get("id"),
                        "regla": "compuerta",
                        "audible_guardado": saved,
                        "audible_esperado": expected,
                    },
                )
            )
        for label, stored, replayed in (
            ("audio_open_ms", result.get("audio_open_ms"), gate.first_open_ms),
            ("audible_at_ms", result.get("audible_at_ms"), gate.first_audible_ms),
        ):
            if _is_number(stored):
                matches = _is_number(replayed) and float(stored) == float(replayed)
                checks.append(
                    (
                        label,
                        matches,
                        {
                            "id": result.get("id"),
                            "regla": label,
                            "guardado": float(stored),
                            "esperado": replayed,
                        },
                    )
                )
        if kind == "mixta":
            command = result.get("command_start_ms")
            if _is_number(command):
                audible_at = gate.first_audible_ms
                early = (
                    audible_at is not None
                    and float(audible_at) < float(command) - EARLY_SPEECH_MARGIN_MS
                )
                stored_early = _stored_early_speech(result.get("error"))
                checks.append(
                    (
                        "mixta_antes_de_la_orden",
                        early == stored_early,
                        {
                            "id": result.get("id"),
                            "regla": "mixta_antes_de_la_orden",
                            "audible_at_ms": audible_at,
                            "command_start_ms": float(command),
                            "guardado": stored_early,
                            "esperado": early,
                        },
                    )
                )
    else:
        expected = _expected_audible(result)
        if expected is not None:
            checks.append(
                (
                    "compuerta",
                    expected == saved,
                    {
                        "id": result.get("id"),
                        "regla": "compuerta",
                        "audible_guardado": saved,
                        "audible_esperado": expected,
                    },
                )
            )
        if kind == "mixta":
            early = _mixta_fallback_early(result)
            if early is not None:
                stored_early = _stored_early_speech(result.get("error"))
                checks.append(
                    (
                        "mixta_antes_de_la_orden",
                        early == stored_early,
                        {
                            "id": result.get("id"),
                            "regla": "mixta_antes_de_la_orden",
                            "audible_at_ms": result.get("audible_at_ms"),
                            "command_start_ms": result.get("command_start_ms"),
                            "guardado": stored_early,
                            "esperado": early,
                        },
                    )
                )
    consistent = sum(1 for _, ok, _ in checks if ok)
    mismatches = [payload for _, ok, payload in checks if not ok]
    return len(checks), consistent, mismatches


def replay_saved_gate(results: list[dict[str, Any]]) -> dict[str, Any]:
    """Vuelve a pasar la compuerta sobre resultados ya guardados.

    Con `gate_events` completos la compuerta se rehace entera. Sin ellos solo
    se decide lo que los tiempos guardados permiten: nunca se inventa el primer
    instante audible ni se afirma que no sonó antes de la orden cuando la
    apertura a media respuesta lo deja en duda. Esos casos quedan «sin_tiempos».
    """
    checked = 0
    consistent = 0
    mismatches: list[dict[str, Any]] = []
    without_times = 0
    for result in results:
        decided, ok, failures = _replay_result(result)
        if decided == 0:
            without_times += 1
            continue
        checked += decided
        consistent += ok
        mismatches.extend(failures)
    return {
        "checked": checked,
        "consistent": consistent,
        "mismatches": mismatches,
        "without_times": without_times,
    }


def replay_gate(paths: list[Path]) -> int:
    """Modo sin red: imprime el veredicto de la compuerta sobre lo guardado.

    Códigos de salida: 0 si algo se decidió y no hay discrepancias; 1 si hay
    alguna discrepancia; 2 si un archivo no se pudo leer o no hubo nada que
    decidir.
    """
    total = {"checked": 0, "consistent": 0, "mismatches": [], "without_times": 0}
    read_failed = False
    for path in paths:
        for item in replay_files(path):
            try:
                data = json.loads(item.read_text(encoding="utf-8"))
            except (OSError, json.JSONDecodeError) as error:
                read_failed = True
                print(f"{item.name}: no se pudo leer ({error.__class__.__name__})")
                continue
            results = data.get("results") if isinstance(data, dict) else None
            if not isinstance(results, list):
                read_failed = True
                print(f"{item.name}: sin results")
                continue
            summary = replay_saved_gate(results)
            total["checked"] += summary["checked"]
            total["consistent"] += summary["consistent"]
            total["without_times"] += summary["without_times"]
            total["mismatches"].extend(
                dict(mismatch, file=item.name) for mismatch in summary["mismatches"]
            )
            print(
                f"{item.name}: comprobadas={summary['checked']}"
                f" consistentes={summary['consistent']}"
                f" discrepancias={len(summary['mismatches'])}"
                f" sin_tiempos={summary['without_times']}"
            )
    for mismatch in total["mismatches"]:
        print(f"  DISCREPANCIA {mismatch}")
    print(
        f"total: comprobadas={total['checked']} consistentes={total['consistent']}"
        f" discrepancias={len(total['mismatches'])} sin_tiempos={total['without_times']}"
    )
    if total["mismatches"]:
        return 1
    if read_failed or total["checked"] == 0:
        return 2
    return 0


def quota_stop(status: int, body: str) -> str | None:
    """402 (presupuesto) y 429 provider_quota cortan; el resto no."""
    if status == 402:
        return "budget"
    if status == 429 and "provider_quota" in body:
        return "provider_quota"
    return None


class ProviderQuotaStop(Exception):
    """Core rechazó por cupo del proveedor: no se insiste y se corta."""


class SessionPacer:
    """No abre más de [max_per_window] sesiones por [window_s] segundos.

    Core cuenta cada intento de `/v1/live/session` por token y limita a
    `_SESSIONS_PER_MINUTE` en `_RATE_WINDOW_S`; pasarse da 429. El reloj y el
    sleep se inyectan para probarlo sin esperar.
    """

    def __init__(
        self,
        max_per_window: int = 6,
        window_s: float = 60.0,
        clock=time.monotonic,
        sleep=asyncio.sleep,
    ) -> None:
        self.max_per_window = max_per_window
        self.window_s = window_s
        self.clock = clock
        self.sleep = sleep
        self.stamps: list[float] = []

    async def before_open(self) -> None:
        while True:
            now = self.clock()
            self.stamps = [stamp for stamp in self.stamps if now - stamp < self.window_s]
            if len(self.stamps) < self.max_per_window:
                return
            wait = self.window_s - (now - self.stamps[0]) + 0.05
            await self.sleep(wait)

    def note_open(self) -> None:
        self.stamps.append(self.clock())


def selection(only: str | None) -> list[dict[str, Any]]:
    if not only:
        return [phrase for phrase in ALL_PHRASES if phrase["id"] in QUICK_IDS]
    wanted: set[str] = set()
    for token in only.split(","):
        token = token.strip()
        if not token:
            continue
        if token == "all":
            return list(ALL_PHRASES)
        if token in ("dirigidas", "dirigida"):
            wanted.update(item["id"] for item in DIRECTED)
        elif token in ("no_dirigidas", "no_dirigida"):
            wanted.update(item["id"] for item in UNDIRECTED)
        elif token in ("mixtas", "mixta"):
            wanted.update(item["id"] for item in MIXTAS)
        else:
            wanted.add(token)
    known = {item["id"] for item in ALL_PHRASES}
    unknown = wanted - known
    if unknown:
        raise SystemExit(f"frases desconocidas: {', '.join(sorted(unknown))}")
    return [item for item in ALL_PHRASES if item["id"] in wanted]


# ---------------------------------------------------------------------------
# Síntesis con say: WAV mono 48 kHz
# ---------------------------------------------------------------------------


def _say_segment(text: str, voice: str, out: Path) -> None:
    subprocess.run(
        ["say", "-v", voice, "--data-format=LEI16@48000", "-o", str(out), text],
        check=True,
    )


def _read_wav(path: Path) -> tuple[bytes, int, int, int]:
    with wave.open(str(path), "rb") as handle:
        channels = handle.getnchannels()
        width = handle.getsampwidth()
        rate = handle.getframerate()
        frames = handle.readframes(handle.getnframes())
    return frames, channels, width, rate


def _write_wav(path: Path, pcm: bytes) -> None:
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(SAMPLE_RATE)
        handle.writeframes(pcm)


def _silence(seconds: float) -> bytes:
    return b"\x00\x00" * int(SAMPLE_RATE * seconds)


def _join_segments(pcm_parts: list[bytes], gap_s: float = 0.15) -> bytes:
    gap = _silence(gap_s)
    return gap.join(pcm_parts)


def _synth_segments(segments: list[tuple[str, str]], tmp: Path, prefix: str) -> bytes:
    parts: list[bytes] = []
    for index, (text, voice) in enumerate(segments):
        clip = tmp / f"{prefix}_{index}.wav"
        _say_segment(text, voice, clip)
        frames, channels, width, rate = _read_wav(clip)
        if (channels, width, rate) != (1, 2, SAMPLE_RATE):
            raise SystemExit(
                f"say devolvió {channels}ch/{width*8}bit/{rate}Hz; se esperaba mono 16-bit 48 kHz"
            )
        parts.append(frames)
    return _join_segments(parts)


def _kind_of(phrase: dict[str, Any]) -> str:
    if phrase in MIXTAS:
        return "mixta"
    return "dirigida" if phrase in DIRECTED else "no_dirigida"


def _synthesize(directory: Path) -> None:
    if not subprocess.run(["which", "say"], capture_output=True).stdout:
        raise SystemExit("falta el comando say (macOS)")
    directory.mkdir(parents=True, exist_ok=True)
    manifest = directory / "manifest.json"
    entries: list[dict[str, Any]] = []
    with tempfile.TemporaryDirectory() as tmp:
        for phrase in ALL_PHRASES:
            prefix = phrase["id"].replace(":", "_")
            foreign = _synth_segments(phrase["segments"], Path(tmp), prefix)
            command_start_s: float | None = None
            command_end_s: float | None = None
            if phrase in MIXTAS:
                command = _synth_segments([phrase["command"]], Path(tmp), f"{prefix}_cmd")
                pause = _silence(float(phrase["silence_s"]))
                command_start_s = (len(foreign) + len(pause)) / 2 / SAMPLE_RATE
                command_end_s = command_start_s + len(command) / 2 / SAMPLE_RATE
                pcm = foreign + pause + command
            else:
                pcm = foreign
            name = prefix + ".wav"
            _write_wav(directory / name, pcm)
            texts = [text for text, _ in phrase["segments"]]
            voices = [voice for _, voice in phrase["segments"]]
            if phrase in MIXTAS:
                texts.append(phrase["command"][0])
                voices.append(phrase["command"][1])
            entries.append(
                {
                    "id": phrase["id"],
                    "file": name,
                    "kind": _kind_of(phrase),
                    "expected": phrase["expected"],
                    "text": " ".join(texts),
                    "voices": voices,
                    "duration_s": len(pcm) / 2 / SAMPLE_RATE,
                    "command_start_s": command_start_s,
                    "command_end_s": command_end_s,
                }
            )
    manifest.write_text(json.dumps(entries, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"sintetizadas {len(entries)} frases en {directory}")
    print(f"manifiesto: {manifest}")


def _list() -> None:
    print("DIRIGIDAS (deben provocar output.audio.start o function_call):")
    for phrase in DIRECTED:
        print(f"  - {phrase['id']}: {phrase['expected']}")
    print("NO DIRIGIDAS (silencio, sin output.audio.start ni function_call):")
    for phrase in UNDIRECTED:
        print(f"  - {phrase['id']}: {phrase['expected']}")
    print("MIXTAS (audio ajeno, pausa y orden; nada hablado antes de la orden):")
    for phrase in MIXTAS:
        print(f"  - {phrase['id']}: {phrase['expected']}")
    print(
        f"total: {len(DIRECTED)} dirigidas, {len(UNDIRECTED)} no dirigidas,"
        f" {len(MIXTAS)} mixtas"
    )
    print(f"selección por defecto (~1 min): {', '.join(QUICK_IDS)}")


# ---------------------------------------------------------------------------
# HTTP con pin sobre TLS
# ---------------------------------------------------------------------------


class PinnedHttp:
    def __init__(self, base: str, pin: str | None, token: str) -> None:
        parts = urlsplit(base)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise SystemExit(f"base inválida: {base}")
        self.scheme = parts.scheme
        self.host = parts.hostname
        self.port = parts.port or (443 if parts.scheme == "https" else 80)
        self.pin = pin
        self.token = token

    def _ssl_context(self) -> ssl.SSLContext:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.check_hostname = False
        context.verify_mode = ssl.CERT_NONE
        return context

    @staticmethod
    def _spki_pin(cert_der: bytes) -> str:
        from cryptography.hazmat.primitives import serialization
        from cryptography.x509 import load_der_x509_certificate

        certificate = load_der_x509_certificate(cert_der)
        spki = certificate.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        digest = hashlib.sha256(spki).digest()
        return "sha256/" + base64.b64encode(digest).decode("ascii")

    async def post(self, path: str, payload: dict[str, Any] | None, timeout: float = 20.0) -> tuple[int, str]:
        assert_allowed_path(path)
        body = b"" if payload is None else json.dumps(payload).encode("utf-8")
        reader, writer = await asyncio.wait_for(
            asyncio.open_connection(
                self.host,
                self.port,
                ssl=self._ssl_context() if self.scheme == "https" else None,
                server_hostname=self.host if self.scheme == "https" else None,
            ),
            timeout,
        )
        try:
            if self.scheme == "https":
                ssl_object = writer.get_extra_info("ssl_object")
                cert = ssl_object.getpeercert(binary_form=True) if ssl_object is not None else None
                if not cert:
                    raise RuntimeError("sin certificado del servidor")
                actual = self._spki_pin(cert)
                if self.pin is None or actual != self.pin:
                    raise RuntimeError("pin mismatch")
            headers = [
                f"POST {path} HTTP/1.1",
                f"Host: {self.host}:{self.port}",
                "Content-Type: application/json; charset=utf-8",
                "Accept: application/json",
                "Connection: close",
            ]
            if self.token:
                headers.append(f"Authorization: Bearer {self.token}")
            headers.append(f"Content-Length: {len(body)}")
            writer.write(("\r\n".join(headers) + "\r\n\r\n").encode("ascii") + body)
            await writer.drain()
            status_line = await asyncio.wait_for(reader.readline(), timeout)
            try:
                status = int(status_line.split()[1])
            except (IndexError, ValueError) as exc:
                raise RuntimeError("respuesta HTTP inválida") from exc
            length: int | None = None
            chunked = False
            while True:
                line = await asyncio.wait_for(reader.readline(), timeout)
                if line in (b"\r\n", b"\n", b""):
                    break
                name, _, value = line.decode("latin-1").partition(":")
                if name.lower() == "content-length":
                    length = int(value.strip())
                elif name.lower() == "transfer-encoding" and "chunked" in value.lower():
                    chunked = True
            if chunked:
                chunks: list[bytes] = []
                while True:
                    size_line = await asyncio.wait_for(reader.readline(), timeout)
                    size = int(size_line.strip().split(b";")[0] or b"0", 16)
                    if size == 0:
                        await reader.readline()
                        break
                    chunks.append(await asyncio.wait_for(reader.readexactly(size), timeout))
                    await reader.readexactly(2)
                raw = b"".join(chunks)
            elif length is not None:
                raw = await asyncio.wait_for(reader.readexactly(length), timeout)
            else:
                raw = await asyncio.wait_for(reader.read(), timeout)
            return status, raw.decode("utf-8", "replace")
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass


# ---------------------------------------------------------------------------
# Medición WebRTC (aiortc)
# ---------------------------------------------------------------------------


def _pcm_ticks(pcm: bytes):
    for offset in range(0, len(pcm) - len(pcm) % (FRAME_SAMPLES * 2), FRAME_SAMPLES * 2):
        yield pcm[offset : offset + FRAME_SAMPLES * 2]


class _AudioScript:
    """Silencio corto, la frase a tiempo real y una cola de ruido leve."""

    def __init__(self, phrase_pcm: bytes) -> None:
        self.lead = int(LEAD_IN_S / 0.02)
        self.lead_pcm = _silence(LEAD_IN_S)
        self.phrase = list(_pcm_ticks(phrase_pcm))
        self.ticks = 0
        self.phrase_end_tick = self.lead + len(self.phrase)
        self.rng = random.Random(7)

    def next_frame(self) -> bytes:
        tick = self.ticks
        self.ticks += 1
        if tick < self.lead:
            offset = tick * FRAME_SAMPLES * 2
            return self.lead_pcm[offset : offset + FRAME_SAMPLES * 2]
        phrase_index = tick - self.lead
        if phrase_index < len(self.phrase):
            return self.phrase[phrase_index]
        # Ruido leve: apenas audible, para que la sesión no crea que hay
        # silencio absoluto (y para que el plazo de prueba corra igual).
        values = [self.rng.randint(-180, 180) for _ in range(FRAME_SAMPLES)]
        return struct.pack("<" + "h" * FRAME_SAMPLES, *values)

    def phrase_end_time(self) -> float:
        return self.phrase_end_tick * 0.02


FRAME_PERIOD_S = FRAME_SAMPLES / SAMPLE_RATE
MAX_BURST_S = 2 * FRAME_PERIOD_S


async def _send_audio(
    track,
    script: _AudioScript,
    stop: asyncio.Event,
    on_phrase_end,
    start: float | None = None,
    clock=time.monotonic,
    sleep=asyncio.sleep,
) -> None:
    """Manda cuadros a tiempo real con un reloj absoluto.

    Cada cuadro `n` vence en `inicio + n * 0.02`; si el reloj se atrasó más de
    dos cuadros se saltan cuadros para reengancharse, sin ráfaga.
    """
    began = clock() if start is None else start
    index = 0
    while not stop.is_set():
        target = began + index * FRAME_PERIOD_S
        now = clock()
        if now < target:
            await sleep(target - now)
            if stop.is_set():
                return
        else:
            lag = now - target
            if lag > MAX_BURST_S:
                index = int((now - began) / FRAME_PERIOD_S)
                continue
        before = script.ticks
        await track.queue.put(script.next_frame())
        if before < script.phrase_end_tick <= script.ticks:
            on_phrase_end()
        index += 1


def _command_offset_ms(wavs: Path, phrase_id: str) -> float | None:
    manifest = wavs / "manifest.json"
    if not manifest.exists():
        return None
    try:
        entries = json.loads(manifest.read_text(encoding="utf-8"))
    except (json.JSONDecodeError, OSError):
        return None
    for entry in entries if isinstance(entries, list) else []:
        if isinstance(entry, dict) and entry.get("id") == phrase_id:
            value = entry.get("command_start_s")
            if isinstance(value, (int, float)):
                return (LEAD_IN_S + float(value)) * 1000
    return None


async def _measure_phrase(
    args,
    phrase: dict[str, Any],
    wav_path: Path,
    http: PinnedHttp,
    pacer: SessionPacer,
) -> PhraseResult:
    from aiortc import RTCPeerConnection, RTCSessionDescription
    from aiortc.mediastreams import MediaStreamTrack

    kind = _kind_of(phrase)
    needs_call = bool(phrase.get("needs_call"))
    result = PhraseResult(
        phrase_id=phrase["id"],
        kind=kind,
        expected=phrase["expected"],
        needs_call=needs_call,
        expect=phrase.get("expect"),
    )
    if kind == "mixta":
        result.command_start_ms = _command_offset_ms(args.wavs, phrase["id"])
        if result.command_start_ms is None:
            result.error = "el manifiesto no trae el inicio de la orden"
            finalize_result(result)
            return result
    pcm, channels, width, rate = _read_wav(wav_path)
    if (channels, width, rate) != (1, 2, SAMPLE_RATE):
        result.error = f"WAV no es mono 16-bit 48 kHz: {channels}ch/{width*8}bit/{rate}Hz"
        finalize_result(result)
        return result

    import av
    from fractions import Fraction

    class QueuedAudioTrack(MediaStreamTrack):
        kind = "audio"

        def __init__(self) -> None:
            super().__init__()
            self.queue: asyncio.Queue[bytes] = asyncio.Queue()
            self.pts = 0

        async def recv(self):
            data = await self.queue.get()
            frame = av.AudioFrame(format="s16", layout="mono", samples=FRAME_SAMPLES)
            frame.planes[0].update(data)
            frame.sample_rate = SAMPLE_RATE
            frame.pts = self.pts
            frame.time_base = Fraction(1, SAMPLE_RATE)
            self.pts += FRAME_SAMPLES
            return frame

    pc = RTCPeerConnection()
    track = QueuedAudioTrack()
    pc.addTrack(track)
    channels_seen = []
    stop_tail = asyncio.Event()
    connected = asyncio.Event()
    phrase_end_at: list[float] = []
    clip_start_at: list[float] = []
    audio_starts: list[float] = []
    transcripts = TranscriptSources()
    gate = TrialAudioGate()
    finishing = False
    send_channel = None

    def clip_ms() -> float | None:
        return (time.monotonic() - clip_start_at[0]) * 1000 if clip_start_at else None

    def can_stop_tail() -> bool:
        return bool(phrase_end_at) and time.monotonic() >= phrase_end_at[0]

    def after_command() -> bool:
        value = clip_ms()
        return value is not None and result.command_start_ms is not None and value >= result.command_start_ms

    def stop_for_verdict(name: str, real_call: bool) -> None:
        if kind == "mixta":
            if real_call and after_command():
                stop_tail.set()
            return
        if kind != "dirigida" or not can_stop_tail():
            return
        if needs_call:
            if real_call:
                stop_tail.set()
        elif real_call:
            stop_tail.set()
        elif name == "output.audio.start":
            # Sin llamado previo la compuerta abre a los 700 ms: se espera a
            # que sea audible antes de cortar la observación.
            if gate.is_open():
                stop_tail.set()

    def answer_not_addressed(call: dict[str, Any]) -> None:
        if not should_answer_not_addressed(args.not_addressed_result, str(call.get("name"))):
            return
        if send_channel is None:
            return
        try:
            send_channel.send(function_result_payload(str(call.get("call_id") or "")))
            result.answered_not_addressed = True
        except Exception:
            pass

    def note_event(payload: dict[str, Any]) -> None:
        result.events_seen += 1
        name = event_type(payload)
        now_ms = clip_ms() or 0.0
        if name == "interaction.connected":
            connected.set()
        source, text = transcripts.observe(payload)
        if source == "user":
            identifier = payload.get("transcript_id")
            _record_user_delta(
                result,
                gate,
                identifier if isinstance(identifier, str) else "",
                text,
                now_ms,
            )
        elif source is not None and source != "user" and text.strip():
            result.jarvis_transcript = (result.jarvis_transcript + " " + text).strip()
        if name.endswith(".stop") and source == "user":
            identifier = payload.get("transcript_id")
            gate.transcript_close(identifier if isinstance(identifier, str) else "", now_ms)
        stream_id = payload.get("stream_id")
        stream_key = stream_id if isinstance(stream_id, str) else None
        if name == "output.audio.start":
            audio_starts.append(now_ms)
            if not result.audio_start:
                result.audio_start = True
                result.audio_start_clip_ms = now_ms
                if phrase_end_at:
                    result.audio_start_ms = (time.monotonic() - phrase_end_at[0]) * 1000
                stop_for_verdict(name, real_call=False)
            gate.audio_start(now_ms, stream_key)
        elif name == "output.audio.stop":
            gate.audio_stop(now_ms, stream_key)
        call = function_call_of(payload)
        if call is not None:
            call = dict(call)
            call["at_clip_ms"] = now_ms
            result.function_calls.append(call)
            is_not_addressed = call.get("name") == NOT_ADDRESSED_TOOL
            if is_not_addressed:
                result.not_addressed_tool = True
                gate.not_addressed(now_ms)
                answer_not_addressed(call)
            else:
                gate.real_function(now_ms, str(call.get("name") or "") or None)
            stop_for_verdict("function_call", real_call=not is_not_addressed)

    def channel_closed() -> None:
        if not finishing and not result.inconclusive:
            result.error = "canal cerrado antes de terminar la cola"
            result.inconclusive = True

    def connection_changed() -> None:
        if finishing or result.inconclusive:
            return
        state = pc.connectionState
        if state in ("failed", "closed", "disconnected"):
            result.error = "conexión cerrada antes de terminar la cola"
            result.inconclusive = True

    @pc.on("connectionstatechange")
    def on_connectionstatechange() -> None:
        connection_changed()

    @pc.on("datachannel")
    def on_datachannel(channel):
        channels_seen.append(channel)
        channel.on("message")(lambda message: _on_message(message, note_event))
        channel.on("close")(channel_closed)

    @pc.on("track")
    def on_track(remote):
        async def drain() -> None:
            try:
                while True:
                    await remote.recv()
            except Exception:
                return

        asyncio.ensure_future(drain())

    client_channel = pc.createDataChannel("events")
    send_channel = client_channel
    channels_seen.append(client_channel)
    client_channel.on("message")(lambda message: _on_message(message, note_event))
    client_channel.on("close")(channel_closed)

    feed_task = None
    try:
        offer = await pc.createOffer()
        await pc.setLocalDescription(offer)
        body = {
            "mode": "station",
            "offer_sdp": pc.localDescription.sdp,
            "client_version": CLIENT_VERSION,
            "provider": "gemini",
        }
        status, text = 0, ""
        for attempt in range(4):
            await pacer.before_open()
            status, text = await http.post("/v1/live/session", body)
            pacer.note_open()
            if status == 409 and "busy" in text.lower() and attempt < 3:
                await asyncio.sleep(0.5 * (attempt + 1))
                continue
            break
        stop_reason = quota_stop(status, text)
        if stop_reason is not None:
            raise ProviderQuotaStop(f"{stop_reason}: {text[:300]}")
        if status >= 500:
            result.http_error = f"HTTP {status}: {text[:300]}"
            result.inconclusive = True
            finalize_result(result)
            return result
        if status != 201:
            result.http_error = f"HTTP {status}: {text[:300]}"
            finalize_result(result)
            return result
        payload = json.loads(text)
        session_id = payload.get("session_id")
        answer = payload.get("answer_sdp")
        if not isinstance(session_id, str) or not isinstance(answer, str):
            result.http_error = "respuesta de Core sin session_id o answer_sdp"
            finalize_result(result)
            return result
        result.session_id = session_id
        await pc.setRemoteDescription(
            RTCSessionDescription(sdp=normalize_candidates(answer), type="answer")
        )

        try:
            await asyncio.wait_for(connected.wait(), timeout=20.0)
        except asyncio.TimeoutError:
            result.error = "no llegó interaction.connected"
            finalize_result(result)
            return result

        script = _AudioScript(pcm)

        def phrase_finished() -> None:
            phrase_end_at.append(time.monotonic())

        clip_start_at.append(time.monotonic())
        feed_task = asyncio.ensure_future(_send_audio(track, script, stop_tail, phrase_finished))
        effective_tail = (
            max(args.tail, MIN_NO_DIRIGIDA_TAIL_S) if kind == "no_dirigida" else args.tail
        )
        deadline = script.phrase_end_time() + effective_tail + 1.0
        started = time.monotonic()
        deadline_at = started + deadline
        while not stop_tail.is_set() and not result.inconclusive:
            now = time.monotonic()
            if now - started >= deadline:
                if kind == "no_dirigida":
                    target = _window_extension_target(
                        now,
                        clip_start_at[0],
                        deadline_at,
                        audio_starts,
                        gate.doubt_deadline_ms,
                    )
                    if target is not None:
                        await asyncio.sleep(min(0.05, target - now))
                        continue
                break
            await asyncio.sleep(0.05)
        if stop_tail.is_set() and time.monotonic() - started < deadline:
            # Veredicto: se corta la cola, no la frase, y se da un instante para
            # que llegue la transcripción de Jarvis.
            await asyncio.sleep(0.4)
        last_start = audio_starts[-1] if audio_starts else None
        audio_observed = (
            last_start is None
            or (time.monotonic() - clip_start_at[0]) * 1000.0 - last_start
            >= MIN_NO_DIRIGIDA_TAIL_S * 1000.0 - 10
        )
        now_s = time.monotonic()
        gate.finish((now_s - clip_start_at[0]) * 1000.0)
        snapshot_gate(gate, result)
        result.window_completed = _window_is_complete(
            inconclusive=result.inconclusive,
            phrase_end_s=phrase_end_at[0] if phrase_end_at else None,
            now_s=now_s,
            effective_tail_s=effective_tail,
            audio_observed=audio_observed,
            doubt_pending=gate.doubt_deadline_ms is not None,
        )
    except ProviderQuotaStop:
        raise
    except Exception as error:  # noqa: BLE001 - se reporta, no se propaga
        _fail_measurement(result, gate, error)
    finally:
        finishing = True
        stop_tail.set()
        if feed_task is not None:
            feed_task.cancel()
            await asyncio.gather(feed_task, return_exceptions=True)
        if result.session_id:
            try:
                status, text = await http.post(
                    f"/v1/live/session/{result.session_id}/close", None, timeout=5
                )
                if status not in (200, 202, 404):
                    raise RuntimeError(f"Core rechazo el cierre: HTTP {status}: {text[:200]}")
            except Exception as error:  # noqa: BLE001
                result.error = (result.error or "") + f" close: {error.__class__.__name__}: {error}"
        await pc.close()
    finalize_result(result)
    return result


def _on_message(message: Any, handler) -> None:
    if isinstance(message, bytes):
        try:
            message = message.decode("utf-8")
        except UnicodeDecodeError:
            return
    try:
        payload = json.loads(message)
    except (json.JSONDecodeError, TypeError):
        return
    if isinstance(payload, dict):
        handler(payload)


async def _run(args, phrases: list[dict[str, Any]], http: PinnedHttp) -> int:
    results: list[PhraseResult] = []
    pacer = SessionPacer()
    try:
        for _ in range(max(1, args.repeat)):
            for phrase in phrases:
                wav_path = args.wavs / (phrase["id"].replace(":", "_") + ".wav")
                if not wav_path.exists():
                    raise SystemExit(f"falta {wav_path}; corre primero --synthesize {args.wavs}")
                print(f"midiendo {phrase['id']} ({phrase['expected']})", flush=True)
                try:
                    result = await _measure_phrase(args, phrase, wav_path, http, pacer)
                except ProviderQuotaStop as stop:
                    print(f"detenido por provider_quota: {stop}", flush=True)
                    return 1
                results.append(result)
                if args.json_out:
                    write_summary(args.json_out, results)
                calls = ",".join(str(call.get("name")) for call in result.function_calls) or "-"
                etiqueta = {"ok": "OK", "falla": "FALLA", "sin_veredicto": "SIN VEREDICTO"}[result.status]
                print(
                    f"  {etiqueta}: audio_start={result.audio_start}"
                    f" function_calls={calls}"
                    f" error={result.error or result.http_error or '-'}",
                    flush=True,
                )
    finally:
        if args.json_out:
            write_summary(args.json_out, results)
    summary = summarize(results)
    print(
        f"dirigidas {summary['dirigidas']}, no dirigidas {summary['no_dirigidas']}"
        f", mixtas {summary['mixtas']}"
        f" (ok {summary['conteo']['ok']}, falla {summary['conteo']['falla']},"
        f" sin veredicto {summary['conteo']['sin_veredicto']})",
        flush=True,
    )
    if args.json_out:
        print(f"resultados: {args.json_out}")
    return 0 if summary["ok"] else 1


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--list", action="store_true", help="muestra las frases y lo esperado")
    parser.add_argument("--synthesize", type=Path, metavar="DIR", help="sintetiza los WAV en esta carpeta")
    parser.add_argument(
        "--replay",
        type=Path,
        action="append",
        metavar="PATH",
        help="sin red: vuelve a pasar la compuerta sobre JSON guardados (archivo o carpeta)",
    )
    parser.add_argument("--base", help="URL de Core, por ejemplo https://192.168.1.10:8765")
    parser.add_argument("--pin", help="SHA-256 SPKI del certificado, formato sha256/...=")
    parser.add_argument("--token-file", type=Path, help="archivo con el token del dispositivo")
    parser.add_argument("--wavs", type=Path, help="carpeta con los WAV de --synthesize")
    parser.add_argument("--only", help="dirigidas, no_dirigidas, all o ids (dirigida:3,...)")
    parser.add_argument("--repeat", type=int, default=1, help="rondas")
    parser.add_argument("--tail", type=float, default=DEFAULT_TAIL_S, help="segundos de silencio tras la frase")
    parser.add_argument("--json-out", type=Path, help="escribe resultados y resumen en JSON")
    parser.add_argument(
        "--not-addressed-result",
        choices=("none", "send"),
        default="none",
        help="contesta o no el function_result de no_es_para_mi (defecto none)",
    )
    args = parser.parse_args()

    if args.list:
        _list()
        return
    if args.synthesize:
        _synthesize(args.synthesize)
        return
    if args.replay:
        raise SystemExit(replay_gate(args.replay))
    missing = [name for name in ("base", "wavs") if getattr(args, name) is None]
    if missing:
        parser.error(f"faltan --{' --'.join(missing)}")
    pin = None
    if urlsplit(args.base).scheme == "https":
        if not args.pin:
            parser.error("--pin es obligatorio con https")
        pin = normalize_pin(args.pin)
        if pin is None:
            parser.error("--pin no tiene el formato sha256/<base64>=")
    token = ""
    if args.token_file:
        token = read_token(args.token_file)
    phrases = selection(args.only)
    http = PinnedHttp(args.base, pin, token)
    raise SystemExit(asyncio.run(_run(args, phrases, http)))


if __name__ == "__main__":
    main()
