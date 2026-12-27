"""HTTP server and Alexa request dispatcher for skill_voz."""

from __future__ import annotations

import asyncio
from collections import OrderedDict
from collections.abc import Callable
from datetime import datetime, timezone
import logging
import time
from typing import Any

import aiohttp
from aiohttp import http_exceptions, web
from aiohttp.web_protocol import RequestPayloadError
from cryptography.x509.verification import Store

from .config import Config
from .ha_client import ConversationResult, HAError, HomeAssistantClient
from .idiomas import textos, textos_youtube
from .respuestas import (
    _extract_alexa_api_credentials,
    _extract_device_id,
    _extract_session_id,
    _extract_slot_value,
    alexa_empty_response,
    alexa_response,
)
from .sesiones import SessionStore
from .verifier import (
    AlexaRequestVerifier,
    CertFetcher,
    VerificationError,
    make_aiohttp_cert_fetcher,
)
from .youtube import ActionContext, YouTubeAction

LOGGER = logging.getLogger("skill_voz")

_CONTROL_FLAG_MAX_TIMEOUT_SECONDS = 1.5
_BODY_READ_MAX_TIMEOUT_SECONDS = 2.0
_CERT_CONNECTOR_LIMIT = 4
_PROGRESSIVE_CONNECTOR_LIMIT = 4
_PROGRESSIVE_TIMEOUT_SECONDS = 1.5
_MAX_UNKNOWN_DEVICE_IDS = 64
_LOCAL_AGENT_ID = "conversation.home_assistant"
# Compatibilidad temporal de Alexa: el modelo se publica a mano en la consola y
# el servidor se despliega aparte, asi que durante la migracion se aceptan los
# dos nombres de intent. Borrar este bloque y su uso en _handle_intent cuando
# el modelo nuevo ya este en es-MX y es-US.
_ALEXA_MIGRATION_INTENT_NAMES = frozenset({"AskIntent", "AskJarvisIntent"})
_ALLOWED_ALEXA_API_ENDPOINTS = frozenset(
    {
        "https://api.amazonalexa.com",
        "https://api.eu.amazonalexa.com",
        "https://api.fe.amazonalexa.com",
    }
)


_unknown_device_ids_seen: OrderedDict[str, None] = OrderedDict()


def _log_unknown_device(device_id: str) -> None:
    """Registra una sola vez por proceso cada deviceId fuera de ``[devices]``.

    Se guarda un conjunto acotado para que un Echo nuevo o ruidoso no llene el
    log. El deviceId es lo único que se escribe: nunca el texto ni los tokens.
    """
    if device_id in _unknown_device_ids_seen:
        return
    _unknown_device_ids_seen[device_id] = None
    while len(_unknown_device_ids_seen) > _MAX_UNKNOWN_DEVICE_IDS:
        _unknown_device_ids_seen.popitem(last=False)
    LOGGER.info("unknown_device device_id=%s", device_id)


def _utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _format_utc_iso(dt: datetime) -> str:
    return dt.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def _is_valid_bearer_token(token: str | None) -> bool:
    if not token or not token.isascii():
        return False
    return not any(ord(ch) <= 32 or ord(ch) == 127 for ch in token)


async def _send_progressive_response(
    session: aiohttp.ClientSession,
    *,
    api_endpoint: str | None,
    api_access_token: str | None,
    request_id: str,
    speech: str,
) -> None:
    if api_endpoint not in _ALLOWED_ALEXA_API_ENDPOINTS:
        LOGGER.info("request_id=%s outcome=progressive_rejected_endpoint", request_id)
        return
    if not _is_valid_bearer_token(api_access_token):
        LOGGER.info("request_id=%s outcome=progressive_rejected_token", request_id)
        return

    url = f"{api_endpoint}/v1/directives"
    payload = {
        "header": {"requestId": request_id},
        "directive": {
            "type": "VoicePlayer.Speak",
            "speech": speech,
        },
    }
    try:
        async with session.post(
            url,
            headers={"Authorization": f"Bearer {api_access_token}"},
            json=payload,
            allow_redirects=False,
            timeout=aiohttp.ClientTimeout(total=_PROGRESSIVE_TIMEOUT_SECONDS),
        ) as resp:
            if 200 <= resp.status < 300:
                LOGGER.info("request_id=%s outcome=progressive_sent status=%d", request_id, resp.status)
            else:
                LOGGER.info(
                    "request_id=%s outcome=progressive_failed reason=http_%d",
                    request_id,
                    resp.status,
                )
    except TimeoutError:
        LOGGER.info("request_id=%s outcome=progressive_failed reason=timeout", request_id)
    except aiohttp.ClientError:
        LOGGER.info("request_id=%s outcome=progressive_failed reason=client_error", request_id)
    except Exception:
        LOGGER.info("request_id=%s outcome=progressive_failed reason=error", request_id)


async def _cancel_task(task: asyncio.Task[Any] | None) -> None:
    if task is None or task.done():
        return
    task.cancel()
    try:
        await task
    except asyncio.CancelledError:
        pass


async def _send_detached_aviso(
    *,
    ha: HomeAssistantClient,
    request_id: str,
    result: ConversationResult | None,
    error: HAError | None,
    ha_ms: int,
    inicio: str,
    aviso_timeout: float,
    mono_fn: Callable[[], float],
) -> None:
    if error is not None:
        desenlace = "timeout" if error.kind == "timeout" else "error"
        objetivos: tuple[str, ...] = ()
        fallidos: tuple[str, ...] = ()
        texto = ""
    elif result is not None and result.response_type == "error":
        desenlace = "error"
        objetivos = result.targets_success
        fallidos = result.targets_failed
        texto = ""
    elif result is not None:
        desenlace = "listo"
        objetivos = result.targets_success
        fallidos = result.targets_failed
        texto = result.speech
    else:  # pragma: no cover - defensive fallback
        desenlace = "error"
        objetivos = ()
        fallidos = ()
        texto = ""

    aviso_t0 = mono_fn()
    aviso_status = "ok"
    try:
        await ha.notify_outcome(
            desenlace=desenlace,
            objetivos=objetivos,
            fallidos=fallidos,
            texto=texto,
            inicio=inicio,
            timeout=aviso_timeout,
        )
    except HAError as exc:
        aviso_status = f"failed:{exc.kind}"
    except Exception:
        aviso_status = "failed:unexpected"
    aviso_ms = int((mono_fn() - aviso_t0) * 1000)
    LOGGER.info(
        "request_id=%s outcome=bg_%s agent=control ha_ms=%d aviso=%s aviso_ms=%d",
        request_id,
        desenlace,
        ha_ms,
        aviso_status,
        aviso_ms,
    )


async def _read_bounded_body(request: web.Request, max_bytes: int) -> bytes | None:
    if request.content_length is not None and request.content_length > max_bytes:
        return None
    buf = bytearray()
    async for chunk in request.content.iter_chunked(8192):
        buf.extend(chunk)
        if len(buf) > max_bytes:
            return None
    return bytes(buf)


class Skill:
    """Request handlers of one application and the state they share."""

    def __init__(
        self,
        config: Config,
        *,
        verifier: AlexaRequestVerifier | None,
        ha_client: HomeAssistantClient | None,
        progressive_session: aiohttp.ClientSession | None,
        trust_store: Store | None,
        cert_fetcher: CertFetcher | None,
        now_fn: Callable[[], datetime],
        mono_fn: Callable[[], float],
        youtube_action: YouTubeAction | None = None,
    ) -> None:
        self.config = config
        self.textos = textos(config.home_assistant.language)
        if youtube_action is not None:
            self.youtube: YouTubeAction | None = youtube_action
        elif config.youtube_tv.enabled:
            self.youtube = YouTubeAction.try_create(
                config.youtube_tv,
                textos=textos_youtube(config.home_assistant.language),
            )
        else:
            self.youtube = None
        self.trust_store = trust_store
        self.cert_fetcher = cert_fetcher
        self.now_fn = now_fn
        self.mono_fn = mono_fn
        self.sessions = SessionStore(
            ttl_seconds=config.limits.session_ttl_seconds,
            context_ttl_seconds=config.limits.context_ttl_seconds,
            max_entries=config.limits.session_max_entries,
            mono_fn=mono_fn,
        )

        self.concurrency_sem = asyncio.Semaphore(config.limits.max_concurrent_requests)
        self.bg_tasks: set[asyncio.Task[Any]] = set()
        self.progressive_tasks: set[asyncio.Task[Any]] = set()
        self.busy_control_devices: dict[str, object] = {}

        # Sessions this instance opens and therefore closes.
        self.ha_session: aiohttp.ClientSession | None = None
        self.cert_session: aiohttp.ClientSession | None = None
        self.progressive_session: aiohttp.ClientSession | None = None

        # Injected, or built in ``on_startup``.
        self.progressive_session_client = progressive_session
        self.verifier = verifier
        self.ha_client = ha_client

    async def on_startup(self, _app: web.Application) -> None:
        if self.ha_client is None:
            ha_session = aiohttp.ClientSession()
            self.ha_session = ha_session
            self.ha_client = HomeAssistantClient(
                self.config.home_assistant,
                ha_session,
            )

        if self.youtube is not None:
            await self.youtube.open()

        if self.verifier is None:
            fetcher = self.cert_fetcher
            if fetcher is None:
                cert_connector = aiohttp.TCPConnector(
                    limit=_CERT_CONNECTOR_LIMIT,
                    limit_per_host=_CERT_CONNECTOR_LIMIT,
                )
                cert_session = aiohttp.ClientSession(
                    connector=cert_connector,
                    cookie_jar=aiohttp.DummyCookieJar(),
                )
                self.cert_session = cert_session
                fetcher = make_aiohttp_cert_fetcher(cert_session)
            self.verifier = AlexaRequestVerifier(
                skill_id=self.config.alexa.skill_id,
                cert_fetcher=fetcher,
                trust_store=self.trust_store,
                timestamp_tolerance_seconds=self.config.alexa.timestamp_tolerance_seconds,
                rate_limit_per_minute=self.config.limits.rate_limit_per_minute,
                cert_fetch_rate_limit_per_minute=self.config.limits.cert_fetch_rate_limit_per_minute,
                cert_negative_cache_ttl_seconds=self.config.limits.cert_negative_cache_ttl_seconds,
                dedup_ttl_seconds=self.config.limits.dedup_ttl_seconds,
                dedup_max_entries=self.config.limits.dedup_max_entries,
                cert_fetch_timeout_seconds=self.config.limits.cert_fetch_timeout_seconds,
                cert_max_bytes=self.config.limits.cert_max_bytes,
                cert_cache_ttl_seconds=self.config.limits.cert_cache_ttl_seconds,
                now_fn=self.now_fn,
                mono_fn=self.mono_fn,
            )

        if self.config.limits.progressive_response and self.progressive_session_client is None:
            prog_connector = aiohttp.TCPConnector(
                limit=_PROGRESSIVE_CONNECTOR_LIMIT,
                limit_per_host=_PROGRESSIVE_CONNECTOR_LIMIT,
            )
            prog_session = aiohttp.ClientSession(
                connector=prog_connector,
                cookie_jar=aiohttp.DummyCookieJar(),
            )
            self.progressive_session = prog_session
            self.progressive_session_client = prog_session

    async def on_cleanup(self, _app: web.Application) -> None:
        if self.bg_tasks:
            pending = set(self.bg_tasks)
            if self.config.limits.background_drain_seconds > 0:
                _, pending = await asyncio.wait(
                    pending, timeout=self.config.limits.background_drain_seconds
                )
            if pending:
                for task in pending:
                    task.cancel()
                await asyncio.gather(*pending, return_exceptions=True)

        if self.progressive_tasks:
            pending_prog = set(self.progressive_tasks)
            for task in pending_prog:
                task.cancel()
            await asyncio.gather(*pending_prog, return_exceptions=True)

        if self.youtube is not None:
            await self.youtube.close()

        for owned in (self.ha_session, self.cert_session, self.progressive_session):
            if owned is not None and not owned.closed:
                await owned.close()

    def _maybe_start_progressive_timer(
        self, envelope: dict[str, Any], request_id: str
    ) -> asyncio.Task[None] | None:
        if not self.config.limits.progressive_response:
            return None
        prog_sess: aiohttp.ClientSession | None = self.progressive_session_client
        if prog_sess is None:
            return None
        api_endpoint, api_access_token = _extract_alexa_api_credentials(envelope)

        async def _timer() -> None:
            await asyncio.sleep(self.config.limits.progressive_after_seconds)
            send_task = asyncio.create_task(
                _send_progressive_response(
                    prog_sess,
                    api_endpoint=api_endpoint,
                    api_access_token=api_access_token,
                    request_id=request_id,
                    speech=self.textos.progresiva,
                )
            )
            self.progressive_tasks.add(send_task)
            send_task.add_done_callback(self.progressive_tasks.discard)

        return asyncio.create_task(_timer())

    async def _handle_control(
        self,
        *,
        envelope: dict[str, Any],
        ha: HomeAssistantClient,
        query_text: str,
        agent_id: str,
        session_id: str | None,
        device_id: str,
        request_id: str,
        deadline: float,
        t0: float,
    ) -> web.Response:
        if device_id in self.busy_control_devices:
            _log(request_id, "control_busy_same_echo", "control", 200, t0, self.mono_fn)
            return alexa_response(self.textos.ocupado_mismo_echo, end_session=True)

        if len(self.busy_control_devices) >= self.config.limits.max_background_control_tasks:
            _log(request_id, "control_background_full", "control", 200, t0, self.mono_fn)
            return alexa_response(self.textos.ocupado_otros_pedidos, end_session=True)

        remaining = deadline - self.mono_fn()
        if remaining < self.config.limits.min_ha_timeout_seconds:
            _log(request_id, "deadline_before_ha", "control", 200, t0, self.mono_fn)
            return alexa_response(self.textos.tiempo_agotado_chat, end_session=False)

        owner = object()
        self.busy_control_devices[device_id] = owner

        def _release_device() -> None:
            if self.busy_control_devices.get(device_id) is owner:
                del self.busy_control_devices[device_id]

        handed_off_to_task = False
        try:
            conv_id = self.sessions.get(session_id, agent_id, device_id)
            if self.config.limits.local_precheck and conv_id is None:
                local_t0 = self.mono_fn()
                local_timeout = min(
                    deadline - self.mono_fn(), self.config.limits.local_precheck_timeout_seconds
                )
                try:
                    local_res = await ha.process_conversation(
                        text=query_text,
                        agent_id=_LOCAL_AGENT_ID,
                        conversation_id=None,
                        timeout=local_timeout,
                    )
                except HAError as exc:
                    local_ms = int((self.mono_fn() - local_t0) * 1000)
                    outcome = "local_timeout" if exc.kind == "timeout" else f"local_{exc.kind}"
                    _log(request_id, outcome, "control", 200, t0, self.mono_fn, ha_ms=local_ms)
                    return alexa_response(self.textos.tiempo_agotado_control, end_session=False)

                local_ms = int((self.mono_fn() - local_t0) * 1000)
                if local_res.response_type == "error":
                    if local_res.error_code != "no_intent_match":
                        _log(request_id, "local_error", "control", 200, t0, self.mono_fn, ha_ms=local_ms)
                        return alexa_response(self.textos.tiempo_agotado_control, end_session=False)
                else:
                    if not local_res.speech:
                        _log(
                            request_id,
                            "local_invalid_response",
                            "control",
                            200,
                            t0,
                            self.mono_fn,
                            ha_ms=local_ms,
                        )
                        return alexa_response(self.textos.tiempo_agotado_control, end_session=False)
                    if local_res.targets_failed:
                        _log(
                            request_id,
                            "local_failed_targets",
                            "control",
                            200,
                            t0,
                            self.mono_fn,
                            ha_ms=local_ms,
                        )
                        return alexa_response(self.textos.tiempo_agotado_control, end_session=False)
                    _log(request_id, "local_ok", "control", 200, t0, self.mono_fn, ha_ms=local_ms)
                    return alexa_response(local_res.speech, end_session=False)

                remaining = deadline - self.mono_fn()
                if remaining < self.config.limits.min_ha_timeout_seconds:
                    _log(request_id, "deadline_before_ha", "control", 200, t0, self.mono_fn)
                    return alexa_response(self.textos.tiempo_agotado_chat, end_session=False)

            loop = asyncio.get_running_loop()
            decision: asyncio.Future[str] = loop.create_future()
            ha_done = asyncio.Event()
            job_state: dict[str, Any] = {"result": None, "error": None, "ha_ms": 0}
            inicio = _format_utc_iso(self.now_fn())

            async def _run_control_task() -> None:
                ha_t0 = self.mono_fn()
                try:
                    try:
                        job_state["result"] = await ha.process_conversation(
                            text=query_text,
                            agent_id=agent_id,
                            conversation_id=conv_id,
                            timeout=self.config.limits.background_timeout_seconds,
                        )
                    except HAError as exc:
                        job_state["error"] = exc
                    except Exception:
                        job_state["error"] = HAError("network")
                    job_state["ha_ms"] = int((self.mono_fn() - ha_t0) * 1000)
                    ha_done.set()

                    mode = await decision
                    if mode == "detached":
                        await _send_detached_aviso(
                            ha=ha,
                            request_id=request_id,
                            result=job_state["result"],
                            error=job_state["error"],
                            ha_ms=job_state["ha_ms"],
                            inicio=inicio,
                            aviso_timeout=self.config.limits.aviso_timeout_seconds,
                            mono_fn=self.mono_fn,
                        )
                finally:
                    _release_device()

            ctrl_task = asyncio.create_task(_run_control_task())
            self.bg_tasks.add(ctrl_task)

            def _on_ctrl_done(done_task: asyncio.Task[Any]) -> None:
                self.bg_tasks.discard(done_task)
                _release_device()

            ctrl_task.add_done_callback(_on_ctrl_done)
            handed_off_to_task = True
        finally:
            if not handed_off_to_task:
                _release_device()

        prog_timer = self._maybe_start_progressive_timer(envelope, request_id)
        try:
            wait_budget = max(deadline - self.mono_fn(), 0.0)
            try:
                await asyncio.wait_for(ha_done.wait(), timeout=wait_budget)
            except TimeoutError:
                if not decision.done():
                    decision.set_result("detached")
                self.sessions.delete_context(session_id, device_id)
                _log(request_id, "background_detached", "control", 200, t0, self.mono_fn)
                return alexa_response(self.textos.en_segundo_plano, end_session=True)

            err: HAError | None = job_state["error"]
            res: ConversationResult | None = job_state["result"]
            ha_ms: int = job_state["ha_ms"]
            if err is not None:
                outcome = "ha_timeout" if err.kind == "timeout" else f"ha_{err.kind}"
                msg = self.textos.error_ha if err.kind in ("auth", "connect") else self.textos.tiempo_agotado_control
                resp = alexa_response(msg, end_session=False)
                _log(request_id, outcome, "control", 200, t0, self.mono_fn, ha_ms=ha_ms)
            else:
                assert res is not None
                if not res.speech:
                    resp = alexa_response(self.textos.tiempo_agotado_control, end_session=False)
                    _log(
                        request_id,
                        "ha_invalid_response",
                        "control",
                        200,
                        t0,
                        self.mono_fn,
                        ha_ms=ha_ms,
                    )
                elif res.targets_failed:
                    resp = alexa_response(self.textos.tiempo_agotado_control, end_session=False)
                    _log(
                        request_id,
                        "failed_targets",
                        "control",
                        200,
                        t0,
                        self.mono_fn,
                        ha_ms=ha_ms,
                    )
                else:
                    self.sessions.set(session_id, agent_id, res.conversation_id or conv_id, device_id)
                    resp = alexa_response(res.speech, end_session=False)
                    _log(request_id, "ok", "control", 200, t0, self.mono_fn, ha_ms=ha_ms)

            if not decision.done():
                decision.set_result("foreground")
            await ctrl_task
            return resp
        except BaseException:
            if not decision.done():
                decision.set_result("detached")
                self.sessions.delete_context(session_id, device_id)
            raise
        finally:
            await _cancel_task(prog_timer)

    async def _handle_intent(
        self,
        envelope: dict[str, Any],
        request_id: str,
        deadline: float,
        t0: float,
    ) -> web.Response:
        req = envelope["request"]
        intent = req.get("intent")
        if not isinstance(intent, dict):
            _log(request_id, "fallback", "none", 200, t0, self.mono_fn)
            return alexa_response(self.textos.no_entendido, end_session=False)

        intent_name = intent.get("name")
        session_id = _extract_session_id(envelope)

        if intent_name in ("AMAZON.StopIntent", "AMAZON.CancelIntent"):
            self.sessions.delete_context(session_id, _extract_device_id(envelope))
            _log(request_id, "stop", "none", 200, t0, self.mono_fn)
            return alexa_response(self.textos.despedida, end_session=True)

        if intent_name == "AMAZON.HelpIntent":
            _log(request_id, "help", "none", 200, t0, self.mono_fn)
            ayuda = self.textos.ayuda
            if self.youtube is not None and self.youtube.help_extra:
                ayuda = ayuda.rstrip(".") + ". " + self.youtube.help_extra
            return alexa_response(ayuda, end_session=False)

        if intent_name == "AMAZON.FallbackIntent" or (
            intent_name != self.config.alexa.intent_name
            and intent_name not in _ALEXA_MIGRATION_INTENT_NAMES
        ):
            _log(request_id, "fallback", "none", 200, t0, self.mono_fn)
            return alexa_response(self.textos.no_entendido, end_session=False)

        query_text = _extract_slot_value(intent, self.config.alexa.slot_name)
        if not query_text:
            _log(request_id, "empty_slot", "none", 200, t0, self.mono_fn)
            return alexa_response(self.textos.no_entendido, end_session=False)

        ha: HomeAssistantClient = self.ha_client
        device_id = _extract_device_id(envelope)
        known_device = device_id is not None and device_id in self.config.devices

        use_control = False
        if known_device:
            remaining = deadline - self.mono_fn()
            if remaining < self.config.limits.min_ha_timeout_seconds:
                _log(request_id, "deadline_before_ha", "none", 200, t0, self.mono_fn)
                return alexa_response(self.textos.tiempo_agotado_chat, end_session=False)
            flag_timeout = min(remaining, _CONTROL_FLAG_MAX_TIMEOUT_SECONDS)
            use_control = await ha.is_control_enabled(timeout=flag_timeout)

        if use_control:
            if self.youtube is not None:
                matched = self.youtube.match(query_text)
                if matched is not None:
                    result = await self.youtube.run(
                        matched,
                        ActionContext(
                            ha=ha,
                            deadline=deadline,
                            now=self.mono_fn,
                            min_timeout=self.config.limits.min_ha_timeout_seconds,
                            area=self.config.devices.get(device_id)
                            if device_id is not None
                            else None,
                        ),
                    )
                    _log(
                        request_id,
                        result.outcome,
                        "action",
                        200,
                        t0,
                        self.mono_fn,
                        fields=result.log_fields,
                    )
                    return alexa_response(result.speech, end_session=False)
            assert device_id is not None
            return await self._handle_control(
                envelope=envelope,
                ha=ha,
                query_text=query_text,
                agent_id=self.config.home_assistant.control_agent_id,
                session_id=session_id,
                device_id=device_id,
                request_id=request_id,
                deadline=deadline,
                t0=t0,
            )

        agent_id = self.config.home_assistant.chat_agent_id
        remaining = deadline - self.mono_fn()
        if remaining < self.config.limits.min_ha_timeout_seconds:
            _log(request_id, "deadline_before_ha", "chat", 200, t0, self.mono_fn)
            return alexa_response(self.textos.tiempo_agotado_chat, end_session=False)

        conv_id = self.sessions.get(session_id, agent_id, device_id)
        ha_t0 = self.mono_fn()
        prog_timer = self._maybe_start_progressive_timer(envelope, request_id)
        try:
            result = await ha.process_conversation(
                text=query_text,
                agent_id=agent_id,
                conversation_id=conv_id,
                timeout=remaining,
            )
        except HAError as exc:
            ha_ms = int((self.mono_fn() - ha_t0) * 1000)
            outcome = "ha_timeout" if exc.kind == "timeout" else f"ha_{exc.kind}"
            msg = self.textos.tiempo_agotado_chat if exc.kind == "timeout" else self.textos.error_ha
            _log(request_id, outcome, "chat", 200, t0, self.mono_fn, ha_ms=ha_ms)
            return alexa_response(msg, end_session=False)
        finally:
            await _cancel_task(prog_timer)

        ha_ms = int((self.mono_fn() - ha_t0) * 1000)
        if not result.speech:
            _log(request_id, "ha_invalid_response", "chat", 200, t0, self.mono_fn, ha_ms=ha_ms)
            return alexa_response(self.textos.error_ha, end_session=False)
        self.sessions.set(session_id, agent_id, result.conversation_id or conv_id, device_id)
        _log(request_id, "ok", "chat", 200, t0, self.mono_fn, ha_ms=ha_ms)
        return alexa_response(result.speech, end_session=False)

    async def handle_request(self, request: web.Request) -> web.Response:
        t0 = self.mono_fn()
        deadline = t0 + self.config.limits.deadline_seconds

        if request.method != "POST" or request.path != self.config.server.path:
            _log("-", "not_found", "none", 404, t0, self.mono_fn)
            return web.Response(status=404)

        if self.concurrency_sem.locked():
            _log("-", "rejected:concurrency_limit", "none", 503, t0, self.mono_fn)
            return web.Response(status=503)

        async with self.concurrency_sem:
            body_timeout = min(max(deadline - self.mono_fn(), 0.0), _BODY_READ_MAX_TIMEOUT_SECONDS)
            try:
                raw_body = await asyncio.wait_for(
                    _read_bounded_body(request, self.config.server.max_body_bytes),
                    timeout=body_timeout,
                )
            except TimeoutError:
                _log("-", "rejected:body_timeout", "none", 408, t0, self.mono_fn)
                return web.Response(status=408)
            except (
                aiohttp.ClientError,
                http_exceptions.HttpProcessingError,
                RequestPayloadError,
                ConnectionError,
            ) as exc:
                _log("-", "rejected:body_read_error", "none", 400, t0, self.mono_fn)
                response = web.Response(status=400)
                if isinstance(exc, RequestPayloadError):
                    # Otherwise aiohttp drains the broken payload after the reply and logs a traceback.
                    request.content.feed_eof()
                    response.force_close()
                return response

            if raw_body is None:
                _log("-", "rejected:body_too_large", "none", 413, t0, self.mono_fn)
                return web.Response(status=413)

            active_verifier: AlexaRequestVerifier = self.verifier
            remaining = deadline - self.mono_fn()
            try:
                envelope = await active_verifier.verify(
                    request.headers, raw_body, remaining_timeout=remaining
                )
            except VerificationError as exc:
                _log("-", f"rejected:{exc.reason}", "none", 400, t0, self.mono_fn)
                return web.Response(status=400)

            req = envelope["request"]
            request_id = str(req.get("requestId", "-"))
            request_type = req.get("type")

            device_id = _extract_device_id(envelope)
            if device_id is not None and device_id not in self.config.devices:
                _log_unknown_device(device_id)

            if request_type == "LaunchRequest":
                _log(request_id, "launch", "none", 200, t0, self.mono_fn)
                return alexa_response(
                    self.textos.bienvenida, end_session=False, reprompt=self.textos.bienvenida_repregunta
                )

            if request_type == "SessionEndedRequest":
                self.sessions.delete_session(_extract_session_id(envelope))
                _log(request_id, "session_ended", "none", 200, t0, self.mono_fn)
                return alexa_empty_response()

            if request_type == "IntentRequest":
                return await self._handle_intent(envelope, request_id, deadline, t0)

            _log(request_id, "unhandled_type", "none", 200, t0, self.mono_fn)
            return alexa_empty_response()


def create_app(
    config: Config,
    *,
    verifier: AlexaRequestVerifier | None = None,
    ha_client: HomeAssistantClient | None = None,
    progressive_session: aiohttp.ClientSession | None = None,
    trust_store: Store | None = None,
    cert_fetcher: CertFetcher | None = None,
    now_fn: Callable[[], datetime] = _utc_now,
    mono_fn: Callable[[], float] = time.monotonic,
    youtube_action: YouTubeAction | None = None,
) -> web.Application:
    """Create the aiohttp web.Application serving the Alexa skill endpoint."""
    app = web.Application(client_max_size=config.server.max_body_bytes)
    skill = Skill(
        config,
        verifier=verifier,
        ha_client=ha_client,
        progressive_session=progressive_session,
        trust_store=trust_store,
        cert_fetcher=cert_fetcher,
        now_fn=now_fn,
        mono_fn=mono_fn,
        youtube_action=youtube_action,
    )
    app.on_startup.append(skill.on_startup)
    app.on_cleanup.append(skill.on_cleanup)
    app.router.add_route("*", "/{tail:.*}", skill.handle_request)
    return app


def _log(
    request_id: str,
    outcome: str,
    agent: str,
    status: int,
    t0: float,
    mono_fn: Callable[[], float],
    *,
    ha_ms: int | None = None,
    fields: dict[str, str] | None = None,
) -> None:
    elapsed_ms = int((mono_fn() - t0) * 1000)
    extra = _log_fields(fields)
    if ha_ms is None:
        LOGGER.info(
            "request_id=%s outcome=%s agent=%s status=%d elapsed_ms=%d%s",
            request_id,
            outcome,
            agent,
            status,
            elapsed_ms,
            extra,
        )
    else:
        LOGGER.info(
            "request_id=%s outcome=%s agent=%s status=%d elapsed_ms=%d ha_ms=%d%s",
            request_id,
            outcome,
            agent,
            status,
            elapsed_ms,
            ha_ms,
            extra,
        )


def _log_fields(fields: dict[str, str] | None) -> str:
    """Campos clave=valor para el log. Siempre en una sola linea."""
    if not fields:
        return ""
    parts = []
    for key, value in fields.items():
        text = " ".join(str(value).split())
        parts.append(f"{key}={text}")
    return " " + " ".join(parts) if parts else ""
