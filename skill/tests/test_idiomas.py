"""Frases por idioma: elección por ``home_assistant.language`` y ninguna fija en el servidor."""

from __future__ import annotations

import ast
import asyncio
from dataclasses import fields
import inspect
import json
from pathlib import Path
import sys
from typing import Any

from aiohttp.test_utils import TestClient, TestServer
import pytest

from skill_voz import idiomas, server
from skill_voz.config import (
    AlexaConfig,
    Config,
    ConfigError,
    HomeAssistantConfig,
    LimitsConfig,
    ServerConfig,
    load_config,
)
from skill_voz.ha_client import ConversationResult, HAError
from skill_voz.idiomas.contrato import Textos, TextosYoutube
from skill_voz.youtube import YouTubeAction, YouTubeTvConfig

from .conftest import (
    KNOWN_DEVICE_2_ID,
    KNOWN_DEVICE_ID,
    TEST_ENDPOINT_PATH,
    TEST_HA_TOKEN,
    TEST_SKILL_ID,
    UNKNOWN_DEVICE_ID,
    FakeClock,
    make_envelope,
    write_token_file,
)
from .test_config import _minimal_toml, _write_toml

# Cada frase de juguete es la marca de su campo: cualquier otra palabra es fija.
JUGUETE = Textos(**{f.name: f"⟦{f.name}⟧" for f in fields(Textos)})
JUGUETE_YT = TextosYoutube(
    **{
        **{f.name: f"⟦yt.{f.name}⟧" for f in fields(TextosYoutube)},
        "ayuda": "",
    }
)
# Lo que dice Home Assistant pasa tal cual; no es una frase de la skill.
DE_HA = "⟦ha⟧"


@pytest.mark.parametrize("language", ["es", "es-CL", "es_CL", "ES", "es-419"])
def test_variantes_de_espanol_cargan(tmp_path: Path, language: str) -> None:
    token = write_token_file(tmp_path, TEST_HA_TOKEN, mode=0o600)
    body = _minimal_toml(token.name).replace('language = "es"', f'language = "{language}"')

    cfg = load_config(_write_toml(tmp_path, body))

    assert cfg.home_assistant.language == language
    assert idiomas.textos(language) is idiomas.IDIOMAS["es"]


@pytest.mark.parametrize("language", ["en", "en-US", "esperanto"])
def test_idioma_sin_textos_no_arranca(tmp_path: Path, language: str) -> None:
    token = write_token_file(tmp_path, TEST_HA_TOKEN, mode=0o600)
    body = _minimal_toml(token.name).replace('language = "es"', f'language = "{language}"')

    with pytest.raises(ConfigError, match=f"«{language}» sin textos; hay: es$"):
        load_config(_write_toml(tmp_path, body))


class _Verifier:
    """Acepta el cuerpo sin firma y deja pasar ``tarda`` segundos de reloj."""

    def __init__(self, clock: FakeClock) -> None:
        self.clock = clock
        self.tarda = 0.0

    async def verify(self, _headers: Any, body: bytes, **_: Any) -> dict[str, Any]:
        self.clock.advance(self.tarda)
        return json.loads(body)


class _HA:
    """Cada llamada consume el siguiente guion: (segundos, resultado o error, espera)."""

    def __init__(self, clock: FakeClock) -> None:
        self.clock = clock
        self.control = False
        self.tarda_bandera = 0.0
        self.guion: list[tuple[float, Any, asyncio.Event | None]] = []

    def responde(
        self, resultado: Any = None, *, tarda: float = 0.0, espera: asyncio.Event | None = None
    ) -> None:
        resultado = resultado or ConversationResult(speech=DE_HA, conversation_id=None)
        self.guion.append((tarda, resultado, espera))

    async def is_control_enabled(self, **_: Any) -> bool:
        self.clock.advance(self.tarda_bandera)
        return self.control

    async def process_conversation(self, **_: Any) -> ConversationResult:
        tarda, resultado, espera = self.guion.pop(0)
        self.clock.advance(tarda)
        if espera is not None:
            await espera.wait()
        if isinstance(resultado, HAError):
            raise resultado
        return resultado

    async def notify_outcome(self, **_: Any) -> None:
        return None

    async def call_service(self, *_: Any, **__: Any) -> None:
        return None


class _Progresiva:
    """Sesión falsa para la respuesta progresiva; guarda lo dicho."""

    def __init__(self) -> None:
        self.dicho: list[str] = []
        self.enviada = asyncio.Event()

    def post(self, _url: str, *, json: dict[str, Any], **_: Any) -> _Progresiva:
        self.dicho.append(json["directive"]["speech"])
        self.enviada.set()
        return self

    async def __aenter__(self) -> _Progresiva:
        self.status = 204
        return self

    async def __aexit__(self, *_: Any) -> None:
        return None


def _lineas_con_respuesta() -> list[range]:
    tree = ast.parse(inspect.getsource(server))
    return [
        range(node.lineno, node.end_lineno + 1)
        for node in ast.walk(tree)
        if isinstance(node, ast.Call) and getattr(node.func, "id", "") == "alexa_response"
    ]


async def test_idioma_de_juguete_recorre_cada_respuesta(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", JUGUETE)
    desde: set[int] = set()
    construir = server.alexa_response

    def _espia(*args: Any, **kwargs: Any) -> Any:
        desde.add(sys._getframe(1).f_lineno)
        return construir(*args, **kwargs)

    monkeypatch.setattr(server, "alexa_response", _espia)

    limits = LimitsConfig(
        min_ha_timeout_seconds=0.01,
        max_background_control_tasks=1,
        progressive_after_seconds=0.0,
    )
    cfg = Config(
        server=ServerConfig(port=8765, path=TEST_ENDPOINT_PATH),
        alexa=AlexaConfig(skill_id=TEST_SKILL_ID),
        home_assistant=HomeAssistantConfig(
            url="http://127.0.0.1:8123",
            token=TEST_HA_TOKEN,
            chat_agent_id="conversation.chat",
            control_agent_id="conversation.control",
            language="zz",
        ),
        limits=limits,
        devices={KNOWN_DEVICE_ID: "living", KNOWN_DEVICE_2_ID: "cocina"},
    )
    clock = FakeClock()
    verifier = _Verifier(clock)
    ha = _HA(clock)
    progresiva = _Progresiva()
    youtube = YouTubeAction.try_create(YouTubeTvConfig(enabled=True), textos=JUGUETE_YT)
    assert youtube is not None
    app = server.create_app(
        cfg,
        verifier=verifier,  # type: ignore[arg-type]
        ha_client=ha,  # type: ignore[arg-type]
        progressive_session=progresiva,  # type: ignore[arg-type]
        now_fn=clock.now,
        mono_fn=clock.monotonic,
        youtube_action=youtube,
    )
    oido: set[str] = set()
    casi_todo = limits.deadline_seconds - 0.05
    turnos = 0

    async with TestClient(TestServer(app)) as client:

        async def turno(**kwargs: Any) -> str:
            nonlocal turnos
            turnos += 1
            kwargs.setdefault("device_id", UNKNOWN_DEVICE_ID)
            envelope = make_envelope(request_id=f"r{turnos}", **kwargs)
            response = await client.post(TEST_ENDPOINT_PATH, json=envelope)
            body = (await response.json())["response"]
            dicho = body["outputSpeech"]["text"]
            oido.add(dicho)
            if "reprompt" in body:
                oido.add(body["reprompt"]["outputSpeech"]["text"])
            return dicho

        t = JUGUETE
        echo = {"device_id": KNOWN_DEVICE_ID}

        assert await turno(request_type="LaunchRequest") == t.bienvenida
        assert await turno(intent_name="AMAZON.StopIntent") == t.despedida
        assert await turno(intent_name="AMAZON.HelpIntent") == t.ayuda
        assert await turno(intent_name="AMAZON.FallbackIntent") == t.no_entendido
        assert await turno(query="") == t.no_entendido
        sin_intent = make_envelope(request_id="sin-intent")
        del sin_intent["request"]["intent"]
        response = await client.post(TEST_ENDPOINT_PATH, json=sin_intent)
        assert (await response.json())["response"]["outputSpeech"]["text"] == t.no_entendido

        # Chat
        ha.responde()
        assert await turno() == DE_HA
        ha.responde(HAError("timeout"))
        assert await turno() == t.tiempo_agotado_chat
        ha.responde(HAError("auth"))
        assert await turno() == t.error_ha
        ha.responde(ConversationResult(speech="", conversation_id=None))
        assert await turno() == t.error_ha
        verifier.tarda = limits.deadline_seconds
        assert await turno() == t.tiempo_agotado_chat
        assert await turno(**echo) == t.tiempo_agotado_chat
        verifier.tarda = 0.0

        # Control
        ha.control = True
        ha.tarda_bandera = limits.deadline_seconds
        assert await turno(**echo) == t.tiempo_agotado_chat
        ha.tarda_bandera = 0.0
        ha.responde()
        assert await turno(**echo) == DE_HA
        ha.responde(HAError("connect"))
        assert await turno(**echo) == t.error_ha
        ha.responde(HAError("network"))
        assert await turno(**echo) == t.tiempo_agotado_control
        ha.responde(ConversationResult(speech="", conversation_id=None))
        assert await turno(**echo) == t.tiempo_agotado_control
        fallida = ConversationResult(
            speech=DE_HA, conversation_id=None, targets_failed=("light.a",)
        )
        ha.responde(fallida)
        assert await turno(**echo) == t.tiempo_agotado_control
        assert (
            await turno(
                **echo, query="pon https://youtu.be/dQw4w9WgXcQ en la tele"
            )
            == JUGUETE_YT.abriendo_video
        )

        # Pre-chequeo local
        object.__setattr__(limits, "local_precheck", True)
        ha.responde()
        assert await turno(**echo) == DE_HA
        for malo in (
            HAError("timeout"),
            ConversationResult(speech="x", conversation_id=None, response_type="error"),
            ConversationResult(speech="", conversation_id=None),
            fallida,
        ):
            ha.responde(malo)
            assert await turno(**echo) == t.tiempo_agotado_control
        sin_intencion = ConversationResult(
            speech="", conversation_id=None, response_type="error", error_code="no_intent_match"
        )
        ha.responde(sin_intencion, tarda=limits.deadline_seconds)
        assert await turno(**echo) == t.tiempo_agotado_chat
        object.__setattr__(limits, "local_precheck", False)

        # Respuesta progresiva
        object.__setattr__(limits, "progressive_response", True)
        ha.control = False
        ha.responde(espera=progresiva.enviada)
        assert (
            await turno(api_endpoint="https://api.amazonalexa.com", api_access_token="TOKEN")
            == DE_HA
        )
        oido.update(progresiva.dicho)
        object.__setattr__(limits, "progressive_response", False)

        # Segundo plano: el pedido queda corriendo y ocupa el único cupo
        ha.control = True
        ha.tarda_bandera = casi_todo
        liberar = asyncio.Event()
        ha.responde(espera=liberar)
        assert await turno(**echo) == t.en_segundo_plano
        ha.tarda_bandera = 0.0
        assert await turno(**echo) == t.ocupado_mismo_echo
        assert await turno(device_id=KNOWN_DEVICE_2_ID) == t.ocupado_otros_pedidos
        liberar.set()

    marcas = {getattr(JUGUETE, f.name) for f in fields(Textos)}
    assert oido == marcas | {DE_HA, JUGUETE_YT.abriendo_video}
    sin_recorrer = [r for r in _lineas_con_respuesta() if desde.isdisjoint(r)]
    assert sin_recorrer == []
