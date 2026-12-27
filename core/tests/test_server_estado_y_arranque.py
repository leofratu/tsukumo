"""Cobertura residual de server.py: ramas defensivas y de estado."""

from __future__ import annotations

import asyncio
from decimal import Decimal
from types import SimpleNamespace
import time
from pathlib import Path

import pytest

from nucleo import respuestas
from nucleo import server as server_module
from nucleo.config import load_config
from nucleo.devices import revoke
from nucleo.gemini_live import GeminiHandshake
from nucleo.respuestas import _ejecutar_con_candado
from nucleo.server import CoreServer, _Slot, _tool_request
from nucleo.voz import openai as openai_module
from nucleo.voz import gemini as gemini_module

from test_core import OFFER_AUDIO, write_config
from test_server_rutas_y_herramientas import _Peticion, _digest, _servidor, _servidor_gemini


class _Reloj:
    def __init__(self, valores: list[float]) -> None:
        self._valores = list(valores)

    def time(self) -> float:
        return self._valores.pop(0)


class _CandadoFalso:
    def __init__(self) -> None:
        self.adquirido = False
        self.liberado = False

    async def acquire(self) -> bool:
        self.adquirido = True
        return True

    def release(self) -> None:
        self.liberado = True


class _Transporte:
    def __init__(self, closing: bool) -> None:
        self._closing = closing

    def is_closing(self) -> bool:
        return self._closing


def test_el_candado_que_llega_tarde_se_suelta_sin_correr_el_trabajo() -> None:
    candado = _CandadoFalso()
    llamada: list[int] = []

    def trabajo() -> int:
        llamada.append(1)
        return 1

    async def sin_espera(esperable, timeout):  # noqa: ANN001
        return await esperable

    reloj = _Reloj([0.0, 100.0])
    falso = SimpleNamespace(get_running_loop=lambda: reloj, wait_for=sin_espera)

    async def escenario() -> None:
        original = respuestas.asyncio
        respuestas.asyncio = falso
        try:
            estado, resultado = await _ejecutar_con_candado(candado, 10.0, trabajo)
        finally:
            respuestas.asyncio = original
        assert (estado, resultado) == ("no_empezo", None)

    asyncio.run(escenario())
    assert candado.adquirido is True
    assert candado.liberado is True
    assert llamada == []


def test_el_servidor_sin_recordatorios_no_crea_su_bucle(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[recordatorios]\nenabled = false\n")

    async def escenario() -> None:
        await server.start()
        try:
            assert server._recordatorios is None
            assert server._avisos.tarea is None
        finally:
            await server.stop()

    asyncio.run(escenario())


def test_el_arranque_limpia_aunque_no_haya_runner_ni_sesion(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _token = _servidor(tmp_path)
    monkeypatch.setattr(server_module.web, "AppRunner", lambda *a, **k: None)
    monkeypatch.setattr(server_module.aiohttp, "ClientSession", lambda *a, **k: None)

    async def escenario() -> None:
        with pytest.raises(AttributeError):
            await server.start()
        assert server._runner is None
        assert server._outbound is None
        await server.stop()

    asyncio.run(escenario())


def _preparar_gemini(tmp_path: Path, **overrides: object) -> tuple[CoreServer, str]:
    server, token = _servidor_gemini(tmp_path)
    if overrides:
        server = CoreServer(server.config, **overrides)
    server._outbound = object()
    return server, token


def _peticion(token: str) -> _Peticion:
    return _Peticion(token=token)


def _slot(server: CoreServer, token: str) -> _Slot:
    ahora = time.monotonic()
    return _Slot(
        device="tablet",
        token_sha256=_digest(token),
        started=ahora,
        expires_at=ahora + 60,
        session_id="live-1",
    )


def test_sin_intentos_posibles_devuelve_502_y_libera_la_reserva(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _preparar_gemini(tmp_path)
    monkeypatch.setattr(gemini_module, "OPEN_MAX_ATTEMPTS", 0)
    monkeypatch.setattr(gemini_module, "GeminiLiveClient", lambda *a, **k: object())

    async def escenario() -> None:
        antes = await server._budget.remaining()
        respuesta = await gemini_module._open_gemini(
            server, _slot(server, token), "tablet", OFFER_AUDIO, _peticion(token)
        )
        assert respuesta.status == 502
        assert await server._budget.remaining() == antes

    asyncio.run(escenario())


def test_el_cliente_que_se_va_tras_la_pausa_corta_el_reintento(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _preparar_gemini(
        tmp_path, open_retry_delays=(0.1,), open_attempt_min_s=0.0
    )
    monkeypatch.setattr(gemini_module, "GeminiLiveClient", lambda *a, **k: object())
    peticion = _peticion(token)
    llamadas: list[int] = []

    async def abrir(core, client, offer, deadline, attempts, request, opening):  # noqa: ANN001
        llamadas.append(1)
        return GeminiHandshake(None, None), True

    async def pausa(delay, request):  # noqa: ANN001
        request.transport = _Transporte(True)
        return False

    monkeypatch.setattr(gemini_module, "_open_fresh", abrir)
    server._pause_or_gone = pausa  # type: ignore[method-assign]

    async def escenario() -> None:
        respuesta = await gemini_module._open_gemini(
            server, _slot(server, token), "tablet", OFFER_AUDIO, peticion
        )
        assert respuesta.status == 502
        assert llamadas == [1]

    asyncio.run(escenario())


def test_un_webrtc_sin_id_registra_la_sesion_como_redacted(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _preparar_gemini(tmp_path)
    monkeypatch.setattr(gemini_module, "GeminiLiveClient", lambda *a, **k: object())
    registrados: list[dict] = []
    original = server._budget.remember

    async def recordar(**kwargs):  # noqa: ANN003
        registrados.append(kwargs)
        return await original(**kwargs)

    monkeypatch.setattr(server._budget, "remember", recordar)

    async def abrir(core, client, offer, deadline, attempts, request, opening):  # noqa: ANN001
        opening.sent_webrtc = True
        opening.webrtc_session_id = None
        return GeminiHandshake(None, None), False

    monkeypatch.setattr(gemini_module, "_open_fresh", abrir)

    async def escenario() -> None:
        respuesta = await gemini_module._open_gemini(
            server, _slot(server, token), "tablet", OFFER_AUDIO, _peticion(token)
        )
        assert respuesta.status == 502

    asyncio.run(escenario())
    assert registrados[0]["session_id"] == "redacted"


def test_si_no_se_puede_registrar_la_sesion_responde_500(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _preparar_gemini(tmp_path)
    monkeypatch.setattr(gemini_module, "GeminiLiveClient", lambda *a, **k: object())

    async def abrir(core, client, offer, deadline, attempts, request, opening):  # noqa: ANN001
        opening.sent_webrtc = True
        opening.webrtc_session_id = "abc123"
        return GeminiHandshake("abc123", "v=0\r\n"), False

    async def romper(**kwargs):  # noqa: ANN003
        raise RuntimeError("disco")

    monkeypatch.setattr(gemini_module, "_open_fresh", abrir)
    monkeypatch.setattr(server._budget, "remember", romper)

    async def escenario() -> None:
        respuesta = await gemini_module._open_gemini(
            server, _slot(server, token), "tablet", OFFER_AUDIO, _peticion(token)
        )
        assert respuesta.status == 500

    asyncio.run(escenario())


def test_la_espera_reutiliza_el_candado_de_recordatorios(tmp_path: Path) -> None:
    server, token = _servidor_gemini(tmp_path)
    candado = asyncio.Lock()
    server._herramientas._recordatorios_lock = candado
    slot = _slot(server, token)

    async def escenario() -> None:
        salida = await server._herramientas._run_recordatorio_tool_async(
            "consultar_recordatorios", {}
        )
        assert salida["is_error"] is False
        assert server._herramientas._recordatorios_lock is candado

    asyncio.run(escenario())


def test_consultar_sin_exceso_no_agrega_la_nota(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    store = server._recordatorios
    assert store is not None
    store.crear("recordatorio", texto="uno", hora="19:00")

    salida = server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
    assert salida["is_error"] is False
    assert "Tienes:" in salida["result"]
    assert "sin listar" not in salida["result"]


def test_cancelar_un_encargo_que_no_empezo_no_avisa_del_mac(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path, "[encargos]\nenabled = true\n")
    store = server._encargos
    assert store is not None
    store.cancelar = lambda encargo_id: {"id": encargo_id, "intento": 0}
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)

    salida = server._herramientas._run_encargo_tool(slot, "cancelar_encargo", {"id": "a1"}, None)
    assert salida["is_error"] is False
    assert salida["result"] == "Cancelé el encargo a1."


def test_la_identidad_rechaza_un_token_ya_revocado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor(tmp_path)
    monkeypatch.setattr(server_module, "token_enrolled", lambda *args: False)
    peticion = _peticion(token)

    assert server._identity(peticion) is None
    assert server._identity_role(peticion, "tablet") is None


def test_validar_dias_validos_y_formas_no_textuales(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    assert server._herramientas._tool_call_valid(
        "crear_recordatorio",
        {"tipo": "recordatorio", "texto": "x", "hora": "19:00", "dias": [1, 2]},
    ) is True
    assert _tool_request({"call_id": 7, "name": "luz", "arguments": {}}).status == 400
    assert _tool_request({"call_id": "c1", "name": 7, "arguments": {}}).status == 400


def test_renovar_una_sesion_ya_cerrada_responde_404(tmp_path: Path) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _slot(server, token)
    slot.expires_at = time.monotonic() + 30.0
    slot.close_requested.set()
    server._slots.append(slot)

    async def escenario() -> None:
        await server._budget.remember(
            session_id="live-1",
            device="tablet",
            cost=Decimal("0"),
            max_seconds=60,
            video=False,
        )
        antes = await server._budget.remaining()
        expires_at = slot.expires_at
        max_seconds_total = slot.max_seconds_total
        respuesta = await server._renew(
            _Peticion(token=token, match={"session_id": "live-1"}, body={})
        )
        assert respuesta.status == 404
        assert await server._budget.remaining() == antes
        assert slot.expires_at == expires_at
        assert slot.max_seconds_total == max_seconds_total

    asyncio.run(escenario())


def test_la_espera_respeta_el_plazo_si_el_reloj_ya_paso(tmp_path: Path) -> None:
    config = load_config(write_config(tmp_path, max_seconds=50))
    server = CoreServer(config)
    slot = _Slot(device="tablet", token_sha256="0" * 64, started=0.0)
    reloj = _Reloj([0.0, 100.0])
    falso = SimpleNamespace(get_running_loop=lambda: reloj)

    async def escenario() -> None:
        original = openai_module.asyncio
        openai_module.asyncio = falso
        try:
            await openai_module._hold(server, slot)
        finally:
            openai_module.asyncio = original
        assert slot.close_requested.is_set() is False

    asyncio.run(escenario())


def test_confirmar_memoria_sin_limite_tolera_una_lectura_nula(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    lecturas = [[], None, ["hola"]]

    class _HA:
        async def memoria(self, timeout_s: float = 0.0) -> list[str] | None:
            return lecturas.pop(0)

    async def escenario() -> None:
        ok, notas = await server._memoria_casa.confirmar(
            _HA(), lambda actuales: "hola" in actuales
        )
        assert (ok, notas) == (True, ["hola"])

    asyncio.run(escenario())


def test_la_vigilancia_suelta_el_candado_cuando_la_sesion_ya_se_cerro(
    tmp_path: Path,
) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _slot(server, token)
    slot.expires_at = time.monotonic() - 1.0
    expires_at = slot.expires_at

    class _Candado:
        entrado = False
        salido = False

        async def __aenter__(self) -> None:
            self.entrado = True
            slot.close_requested.set()

        async def __aexit__(self, *exc: object) -> None:
            self.salido = True
            return None

    candado = _Candado()
    slot.renew_lock = candado  # type: ignore[assignment]

    async def escenario() -> None:
        await gemini_module._wait_gemini(server, slot)
        assert candado.entrado is True
        assert candado.salido is True
        assert slot.expires_at == expires_at
        assert slot.close_requested.is_set() is True

    asyncio.run(escenario())


def test_la_vigilancia_sigue_si_la_renovacion_extendio_el_tramo(
    tmp_path: Path,
) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _slot(server, token)
    slot.expires_at = time.monotonic() - 1.0

    class _Candado:
        renovaciones = 0

        async def __aenter__(self) -> None:
            self.renovaciones += 1
            slot.expires_at = asyncio.get_running_loop().time() + 60.0

        async def __aexit__(self, *exc: object) -> None:
            return None

    candado = _Candado()
    slot.renew_lock = candado  # type: ignore[assignment]

    async def escenario() -> None:
        tarea = asyncio.create_task(gemini_module._wait_gemini(server, slot))
        try:
            await asyncio.sleep(0.1)
            assert tarea.done() is False
            assert candado.renovaciones == 1
        finally:
            slot.close_requested.set()
            await asyncio.wait_for(tarea, timeout=1.0)

    asyncio.run(escenario())


def test_los_eventos_no_tocan_una_cola_que_ya_no_es_suya(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor(tmp_path)
    digest = _digest(token)
    arrancado = asyncio.Event()

    class _Respuesta:
        status = 200

        async def prepare(self, request) -> None:  # noqa: ANN001
            return None

        async def write(self, data: bytes) -> None:
            return None

    async def nunca(queue, timeout):  # noqa: ANN001
        arrancado.set()
        await asyncio.sleep(3600)

    monkeypatch.setattr(server_module.web, "StreamResponse", lambda *a, **k: _Respuesta())
    monkeypatch.setattr(server_module, "_queue_get", nunca)
    server._identity = lambda request: ("tablet", digest)  # type: ignore[method-assign]
    ajeno: asyncio.Queue[bytes] = asyncio.Queue()

    async def escenario() -> None:
        tarea = asyncio.create_task(server._events(_peticion(token)))
        await asyncio.wait_for(arrancado.wait(), timeout=1.0)
        server._subscribers[digest] = [ajeno]
        tarea.cancel()
        respuesta = await tarea
        assert respuesta.status == 200
        assert server._subscribers[digest] == [ajeno]

    asyncio.run(escenario())



def test_stop_cierra_en_orden(tmp_path: Path) -> None:
    server, _token = _servidor(tmp_path)
    orden: list[str] = []

    async def hasta_cancelar(nombre: str, listo: asyncio.Event) -> None:
        listo.set()
        try:
            await asyncio.Event().wait()
        except asyncio.CancelledError:
            orden.append(nombre)
            raise

    class _Cierre:
        def __init__(self, nombre: str) -> None:
            self.nombre = nombre

        async def stop(self) -> None:
            orden.append(self.nombre)

        async def close(self) -> None:
            orden.append(self.nombre)

        async def cleanup(self) -> None:
            orden.append(self.nombre)

    async def escenario() -> None:
        avisos_listo, reintento_listo = asyncio.Event(), asyncio.Event()
        server._avisos.tarea = asyncio.create_task(
            hasta_cancelar("avisos", avisos_listo)
        )
        server._memoria_casa.reintentos = {
            asyncio.create_task(hasta_cancelar("memoria", reintento_listo))
        }
        slot = SimpleNamespace(close_requested=asyncio.Event())

        async def sesion() -> None:
            await slot.close_requested.wait()
            orden.append("sesiones")

        server._slots = [slot]
        server._tasks = {asyncio.create_task(sesion())}
        server._preparer = _Cierre("preparador")
        server._outbound = _Cierre("saliente")
        server._runner = _Cierre("servidor")
        await avisos_listo.wait()
        await reintento_listo.wait()
        await server.stop()

    asyncio.run(escenario())
    assert orden == [
        "avisos",
        "memoria",
        "preparador",
        "sesiones",
        "saliente",
        "servidor",
    ]


def test_la_vigilancia_lee_el_token_una_vez_por_segundo_y_corta_al_revocar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _slot(server, token)
    slot.expires_at = 60.0
    revocado_en = 3.02
    ahora = 0.0
    lecturas: list[float] = []
    original = gemini_module.token_enrolled

    def contar(data_dir: Path, digest: str) -> bool:
        lecturas.append(ahora)
        return original(data_dir, digest)

    async def avanzar(segundos: float) -> None:
        nonlocal ahora
        antes = ahora
        ahora += segundos
        if antes < revocado_en <= ahora:
            revoke(server.config.data_dir, "tablet")
        assert ahora < 10.0, "la revocación no cortó la sesión"

    reloj = SimpleNamespace(time=lambda: ahora)
    falso = SimpleNamespace(get_running_loop=lambda: reloj, sleep=avanzar)
    monkeypatch.setattr(gemini_module, "token_enrolled", contar)

    async def escenario() -> None:
        monkeypatch.setattr(gemini_module, "asyncio", falso)
        try:
            await gemini_module._wait_gemini(server, slot)
        finally:
            monkeypatch.undo()

    asyncio.run(escenario())

    assert slot.close_requested.is_set() is True
    # Un segundo entre lecturas, más a lo sumo una vuelta de 50 ms.
    assert ahora <= revocado_en + 1.0 + 0.05 + 1e-6
    assert all(b - a >= 1.0 - 1e-6 for a, b in zip(lecturas, lecturas[1:]))
    assert all(b - a <= 1.05 + 1e-6 for a, b in zip(lecturas, lecturas[1:]))
