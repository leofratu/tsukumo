"""Cancelación, cortes y errores en cada `await` de la apertura de Gemini.

Todo va por HTTPS contra el servidor y un Gemini falso; las fallas del libro se
inyectan en los métodos públicos de `Budget` (la escritura rota de una
renovación, en `write_private`). Regla común (`_comprobar_dinero`): la reserva
vuelve solo si nunca se envió un `:webrtc`.

Hoy ningún método de `Budget` suspende: trabaja bajo el candado sin `await`. La
espera en esos puntos la fabrica el freno de la prueba, así que los casos que
cancelan, cortan o detienen mientras se reserva, se anota, se renueva o se lee
el saldo (y el cierre que espera a esa renovación) son contrato por si `Budget`
llega a suspender, no un caso alcanzable hoy. Las fallas de disco sí lo son, y
la devolución sí cede una vez, por el `shield`.

`await` cubiertos, con su función. Si aparece uno nuevo en el camino, va aquí
con sus casos.

server.py
- `_session`: `request.json` (cuerpo cortado); `self._gate` (sin contención: no
  suspende, la admisión es síncrona); `_open_session`.
- `_open_session`: `_proveedor.abrir` (`_open_gemini`).
- `_await_or_gone`: `asyncio.wait` (dos: espera y cancelación del POST).
- `_pause_or_gone`: `asyncio.sleep`.
- `_release_budget`: `asyncio.shield(_budget.release)`.
- `_budget_allows_session`: `_budget.remaining`.
- `_renew`: `request.json`, `_proveedor.renovar`.
- `_close`: `slot.done.wait`.
- `stop`: parada de la preparada, espera de las sesiones, cierre de la conexión
  saliente y del servidor mientras hay una apertura en curso.

voz/gemini.py
- `_open_gemini`: `_budget.reserve`; `_await_or_gone` (preparada); `_open_fresh`;
  `_pause_or_gone`; `_release_budget` (dos sitios: en línea y en el `finally`);
  `_budget.remember` (fallida o rechazada); `_budget.remember` (abierta);
  `_budget.remaining`.
- `_open_fresh`: `_await_or_gone` (creación); `_await_or_gone` (`:webrtc`).
- `_run_gemini_slot`: `_wait_gemini`; `_record_close` (`_budget.close`);
  `_wait_gemini`: `slot.renew_lock`, `asyncio.sleep`.
- `_renew`: `slot.renew_lock`, `_budget.renew`.

gemini_live.py
- `GeminiLiveClient.create` y `answer`: `_post`.
- `_post`: `session.post` y `read_body` (red cortada, cuerpo cortado, sin
  respuesta). `GeminiLiveClient.open` no lo usa el servidor.
- `InteractionPreparer.stop`: la tarea cancelada.
- `_loop`: `_budget_allows`, `_prepare`, `asyncio.sleep` (tres: sin cupo, falla y
  excepción), `wait_for(_wake)`.
- `_budget_allows`: `can_prepare`. `_prepare`: `notes_refresh`, `create`.

El servidor no espera ningún «listo» de Gemini al abrir: responde apenas tiene
el SDP, y la preparada se toma sin esperarla.

Los casos `test_defecto_*` fijan el comportamiento actual, que está mal.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from dataclasses import dataclass, replace
from decimal import Decimal
import json
import logging
import sys
from pathlib import Path
import time
from urllib.parse import urlsplit

import aiohttp
from aiohttp import web
import pytest

import nucleo
from nucleo.budget import Budget, gemini_renewal_cost, gemini_session_cost
from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.gemini_live import InteractionPreparer
from nucleo.memoria import Memoria
from nucleo.server import CoreServer

from test_core import OFFER_AUDIO, request, ssl_context, today
from test_gemini import GEMINI_KEY, FakeGemini, _gemini_toml, wait_until

PREVIO = Decimal("0.500000")
"""Gasto anterior en el libro: sin él, devolver dos veces no se notaría."""

COSTO = gemini_session_cost(OFFER_AUDIO, 120)
PREPARADA = "v1_1"
_CORE = str(Path(nucleo.__file__).parent)


class GeminiGuion(FakeGemini):
    """Gemini falso con un comportamiento por número de petición."""

    def __init__(self) -> None:
        super().__init__()
        self.guion: dict[tuple[str, int], str] = {}
        self.vistas = {"creacion": 0, "webrtc": 0}
        self.colgadas: list[web.Request] = []
        self.soltar = asyncio.Event()
        self.emitidos = 0

    def next_id(self) -> str:
        self.emitidos += 1
        return f"v1_{self.emitidos}"

    async def stop(self) -> None:
        self.soltar.set()
        await super().stop()

    def _paso(self, etapa: str, request_: web.Request) -> str:
        self.vistas[etapa] += 1
        paso = self.guion.get((etapa, self.vistas[etapa]), "ok")
        if paso == "colgar":
            self.colgadas.append(request_)
        return paso

    async def _create(self, request_: web.Request) -> web.Response:
        paso = self._paso("creacion", request_)
        estado = paso.removesuffix("_cortado")
        self.create_response_gate = self.soltar if paso == "colgar" else None
        self.create_status = int(estado) if estado.isdigit() else 200
        self.truncate_create = 1 if paso.endswith("_cortado") else 0
        return await super()._create(request_)

    async def _webrtc(self, request_: web.Request) -> web.Response:
        paso = self._paso("webrtc", request_)
        estado = paso.removesuffix("_cortado")
        self.webrtc_gate = self.soltar if paso == "colgar" else None
        self.webrtc_status = int(estado) if estado.isdigit() and paso != "0" else 200
        self.webrtc_drop = 1 if paso == "0" else 0
        self.truncate_webrtc = 1 if paso.endswith("_cortado") else 0
        self.answer = f"v=0\r\ns={GEMINI_KEY}\r\n" if paso == "fuga" else "v=0\r\ns=ok\r\n"
        return await super()._webrtc(request_)


PLAZO_FRENO_S = 10.0


class Compuerta:
    def __init__(self) -> None:
        self.llego = asyncio.Event()
        self.soltar = asyncio.Event()

    async def pasar(self) -> None:
        self.llego.set()
        await self._con_plazo(self.soltar, "nadie soltó el freno")

    async def esperar_llegada(self) -> None:
        await self._con_plazo(self.llego, "nadie llegó al freno")

    @staticmethod
    async def _con_plazo(evento: asyncio.Event, falla: str) -> None:
        try:
            await asyncio.wait_for(evento.wait(), timeout=PLAZO_FRENO_S)
        except TimeoutError:
            pytest.fail(f"{falla} en {PLAZO_FRENO_S} s")


class Libro:
    """Frenos y fallas sobre los métodos públicos de `Budget`."""

    def __init__(self, monkeypatch: pytest.MonkeyPatch) -> None:
        self.antes: dict[str, Compuerta] = {}
        self.despues: dict[str, Compuerta] = {}
        self.frenos: list[Compuerta] = []
        self.fallas: set[str] = set()
        self.llamadas: list[str] = []
        self.atencion: list[asyncio.Task] = []
        self.sin_cupo_para_preparar = False
        for nombre in ("reserve", "release", "remember", "remaining", "renew", "close"):
            monkeypatch.setattr(Budget, nombre, self._envolver(nombre, getattr(Budget, nombre)))

    def _envolver(self, nombre: str, real: Callable):
        async def envuelto(budget: Budget, *args, **kwargs):
            self.llamadas.append(nombre)
            if nombre in ("reserve", "renew", "close"):
                # La tarea que atiende la petición (en `close`, la de la sesión), para cancelarla desde fuera.
                self.atencion.append(asyncio.current_task())
            if nombre == "remaining" and self.sin_cupo_para_preparar:
                return Decimal(0)
            freno = self.antes.pop(nombre, None)
            if freno is not None:
                await freno.pasar()
            if nombre in self.fallas:
                self.fallas.discard(nombre)
                raise OSError("disco")
            resultado = await real(budget, *args, **kwargs)
            freno = self.despues.pop(nombre, None)
            if freno is not None:
                await freno.pasar()
            return resultado

        return envuelto

    def frenar(self, nombre: str, *, despues: bool = False) -> Compuerta:
        freno = Compuerta()
        self.frenos.append(freno)
        (self.despues if despues else self.antes)[nombre] = freno
        return freno


@dataclass
class Caso:
    server: CoreServer
    fake: GeminiGuion
    libro: Libro
    token: str
    base: set[asyncio.Task]
    parada: asyncio.Task | None = None


def _vivas() -> set[asyncio.Task]:
    """Tareas cuyo código es de Core (preparada, sesiones y POST a Google)."""
    vivas = set()
    for tarea in asyncio.all_tasks():
        codigo = getattr(tarea.get_coro(), "cr_code", None)
        if codigo is not None and codigo.co_filename.startswith(_CORE):
            vivas.add(tarea)
    return vivas


@pytest.fixture
def libro(monkeypatch: pytest.MonkeyPatch) -> Libro:
    return Libro(monkeypatch)


@pytest.fixture
async def montar(tmp_path: Path, libro: Libro, caplog: pytest.LogCaptureFixture):
    caplog.set_level(logging.INFO, logger="nucleo")
    casos: list[Caso] = []

    async def _montar(*, preparada: bool = False, **cambios) -> Caso:
        fake = await GeminiGuion().start()
        path = _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
        text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
        path.write_text(text, encoding="utf-8")
        config = load_config(path)
        (config.data_dir / "budget.json").write_text(
            json.dumps(
                {
                    "day_key": today(),
                    "day_spent_usd": str(PREVIO),
                    "total_spent_usd": str(PREVIO),
                    "sessions": [],
                }
            ),
            encoding="utf-8",
        )
        if not preparada:
            # La preparada falla una vez y se queda esperando una hora.
            fake.guion[("creacion", 1)] = "400"
        opciones = {
            "open_deadline_s": 5.0,
            "open_retry_delays": (0.0,),
            "open_attempt_min_s": 0.0,
            "prepare_retry_start": 3600.0,
            "prepare_retry_max": 3600.0,
        } | cambios
        server = CoreServer(config, **opciones)
        await server.start()
        token = enroll(config.data_dir, "tablet")
        mensaje = "interaccion preparada" if preparada else "Google rechazo la preparacion"
        await wait_until(lambda: any(r.getMessage().startswith(mensaje) for r in caplog.records))
        libro.sin_cupo_para_preparar = preparada
        libro.llamadas.clear()
        fake.requests.clear()
        fake.guion.clear()
        fake.vistas = {"creacion": 0, "webrtc": 0}
        caso = Caso(server, fake, libro, token, _vivas())
        casos.append(caso)
        return caso

    yield _montar

    for caso in casos:
        for freno in caso.libro.frenos:
            freno.soltar.set()
        caso.fake.soltar.set()
        if caso.parada is not None:
            await caso.parada
        await caso.server.stop()
        await caso.fake.stop()


async def _app(caso: Caso, ruta: str = "/v1/live/session", cuerpo: dict | None = None):
    """Lo que recibe la app: (status, error) o ("cortada", None)."""
    if cuerpo is None:
        cuerpo = {"mode": "station", "offer_sdp": OFFER_AUDIO}
    try:
        status, text, _headers = await request(
            caso.server, "POST", ruta, token=caso.token, json_body=cuerpo, timeout_s=8
        )
    except aiohttp.ClientError:
        return "cortada", None
    try:
        payload = json.loads(text) if text else {}
    except json.JSONDecodeError:
        payload = {}
    return status, payload.get("error")


async def _app_cruda(caso: Caso, ruta: str = "/v1/live/session", cuerpo: dict | None = None, *, a_medias: bool = False):
    """Una app que puede irse: devuelve el socket para cerrarlo."""
    partes = urlsplit(caso.server.url)
    _reader, writer = await asyncio.open_connection(
        partes.hostname, partes.port, ssl=ssl_context(), server_hostname=partes.hostname
    )
    if cuerpo is None:
        cuerpo = {"mode": "station", "offer_sdp": OFFER_AUDIO}
    body = json.dumps(cuerpo).encode()
    head = (
        f"POST {ruta} HTTP/1.1\r\n"
        f"Host: {partes.netloc}\r\n"
        f"Authorization: Bearer {caso.token}\r\n"
        "Content-Type: application/json\r\n"
        f"Content-Length: {len(body)}\r\n\r\n"
    ).encode()
    writer.write(head + (body[: len(body) // 2] if a_medias else body))
    await writer.drain()
    return writer


async def _cerrar_app(writer: asyncio.StreamWriter) -> None:
    writer.close()
    try:
        await asyncio.wait_for(writer.wait_closed(), timeout=2.0)
    except (TimeoutError, ConnectionError, OSError):
        pass


async def _detener(caso: Caso) -> None:
    """Empieza `stop` y vuelve cuando ya no escucha (la saliente está cerrada)."""
    partes = urlsplit(caso.server.url)
    caso.parada = asyncio.create_task(caso.server.stop())
    limite = time.monotonic() + 3.0
    while True:
        try:
            _reader, writer = await asyncio.open_connection(partes.hostname, partes.port)
        except OSError:
            return
        writer.close()
        assert time.monotonic() < limite, "el servidor sigue escuchando"
        await asyncio.sleep(0.01)


def _libro_en_disco(caso: Caso) -> dict:
    return json.loads((caso.server.config.data_dir / "budget.json").read_text(encoding="utf-8"))


def _creaciones(caso: Caso) -> int:
    return sum(item["path"] == "/v1beta/interactions" for item in caso.fake.requests)


def _enviados(caso: Caso) -> list[str]:
    """Ids de los `:webrtc` que salieron, en orden."""
    return [
        item["path"].rsplit("/", 1)[1].removesuffix(":webrtc")
        for item in caso.fake.requests
        if item["path"].endswith(":webrtc")
    ]


def _comprobar_dinero(caso: Caso, *, enviado: bool | None = None, costo: Decimal = COSTO) -> None:
    """La reserva vuelve solo si nunca se envió un `:webrtc`."""
    if enviado is None:
        enviado = bool(_enviados(caso))
    datos = _libro_en_disco(caso)
    esperado = PREVIO + (costo if enviado else 0)
    assert Decimal(datos["day_spent_usd"]) == esperado
    assert Decimal(datos["total_spent_usd"]) == esperado
    assert len(datos["sessions"]) <= (1 if enviado else 0)
    for sesion in datos["sessions"]:
        assert Decimal(sesion["charged_usd"]) == costo


def _comprobar_libro(caso: Caso, estado: str) -> None:
    sesiones = _libro_en_disco(caso)["sessions"]
    if estado in ("devuelta", "sin_registro"):
        assert sesiones == []
        return
    assert [s["status"] for s in sesiones] == [estado]
    ultimo = _enviados(caso)[-1:]
    if ultimo:
        assert sesiones[0]["session_id"] == ultimo[0]


async def _post_en_vuelo(caso: Caso, creaciones: int, webrtc: int) -> None:
    await wait_until(
        lambda: len(caso.fake.colgadas) == 1
        and (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    )


async def _nada_vivo(caso: Caso) -> None:
    await wait_until(lambda: _vivas() <= caso.base, timeout=3.0)
    await wait_until(
        lambda: all(r.transport is None or r.transport.is_closing() for r in caso.fake.colgadas),
        timeout=3.0,
    )


def _suspendidas(funcion: str, en: str) -> list[asyncio.Task]:
    """Tareas paradas en la `funcion` de Core, dentro de su llamada a `en`."""
    halladas = []
    for tarea in asyncio.all_tasks():
        marco, pila = tarea.get_coro(), []
        while (codigo := getattr(marco, "cr_code", None)) is not None:
            pila.append((codigo.co_name, codigo.co_filename.startswith(_CORE)))
            marco = marco.cr_await
        for (nombre, de_core), (llamada, _) in zip(pila, pila[1:]):
            if de_core and nombre == funcion and llamada == en:
                halladas.append(tarea)
    return halladas


async def _cupo_libre(caso: Caso) -> None:
    """Otra apertura entra, sin reutilizar una interacción ya gastada o vista."""
    gastados = set(_enviados(caso))
    caso.fake.guion.clear()
    antes = len(_enviados(caso))
    status, _error = await _app(caso)
    assert status == 201
    nuevo = _enviados(caso)[antes:]
    assert len(nuevo) == 1
    assert nuevo[0] not in gastados


# --- Los cuatro POST a Google ------------------------------------------------

_ETAPAS = {
    # etapa: (con preparada, pasos previos, petición que se interviene)
    "preparada": (True, {}, ("webrtc", 1)),
    "creacion": (False, {}, ("creacion", 1)),
    "webrtc": (False, {}, ("webrtc", 1)),
    "creacion_tras_webrtc": (False, {("webrtc", 1): "502"}, ("creacion", 2)),
}


async def _montar_etapa(montar, etapa: str, paso: str, **cambios) -> Caso:
    preparada, previos, objetivo = _ETAPAS[etapa]
    caso = await montar(preparada=preparada, **cambios)
    if preparada:
        assert caso.fake.emitidos == 1
    caso.fake.guion.update(previos)
    caso.fake.guion[objetivo] = paso
    return caso


# etapa, paso de Google: (status, error, creaciones, webrtc, libro)
_RESPUESTAS = [
    # Corte de red hacia Google, antes y a mitad del cuerpo.
    ("preparada", "0", 502, "upstream", 0, 1, "webrtc_failed"),
    ("preparada", "200_cortado", 502, "upstream", 0, 1, "webrtc_failed"),
    ("preparada", "502_cortado", 201, None, 1, 2, "open"),
    ("creacion", "0", 502, "upstream", 1, 0, "devuelta"),
    ("creacion", "200_cortado", 201, None, 2, 1, "open"),
    ("creacion", "502_cortado", 201, None, 2, 1, "open"),
    ("webrtc", "0", 502, "upstream", 1, 1, "webrtc_failed"),
    ("webrtc", "200_cortado", 502, "upstream", 1, 1, "webrtc_failed"),
    ("webrtc", "502_cortado", 201, None, 2, 2, "open"),
    ("creacion_tras_webrtc", "0", 502, "upstream", 2, 1, "webrtc_failed"),
    ("creacion_tras_webrtc", "200_cortado", 201, None, 3, 2, "open"),
    # Errores definitivos.
    ("preparada", "429", 429, "provider_quota", 0, 1, "webrtc_failed"),
    ("preparada", "504", 502, "upstream", 0, 1, "webrtc_failed"),
    ("preparada", "fuga", 502, "upstream", 0, 1, "rejected"),
    ("creacion", "400", 502, "upstream", 1, 0, "devuelta"),
    ("creacion", "429", 429, "provider_quota", 1, 0, "devuelta"),
    ("webrtc", "400", 502, "upstream", 1, 1, "webrtc_failed"),
    ("webrtc", "429", 429, "provider_quota", 1, 1, "webrtc_failed"),
    ("webrtc", "504", 502, "upstream", 1, 1, "webrtc_failed"),
    ("webrtc", "fuga", 502, "upstream", 1, 1, "rejected"),
    ("creacion_tras_webrtc", "400", 502, "upstream", 2, 1, "webrtc_failed"),
    ("creacion_tras_webrtc", "429", 429, "provider_quota", 2, 1, "webrtc_failed"),
    # Errores que se reintentan.
    ("preparada", "400", 201, None, 1, 2, "open"),
    ("preparada", "502", 201, None, 1, 2, "open"),
    ("creacion", "502", 201, None, 2, 1, "open"),
    ("webrtc", "502", 201, None, 2, 2, "open"),
    ("creacion_tras_webrtc", "502", 201, None, 3, 2, "open"),
]


@pytest.mark.parametrize(
    ("etapa", "paso", "status", "error", "creaciones", "webrtc", "estado"),
    _RESPUESTAS,
    ids=[f"{fila[0]}-{fila[1]}" for fila in _RESPUESTAS],
)
async def test_respuesta_de_google_en_cada_post(
    montar, etapa, paso, status, error, creaciones, webrtc, estado
) -> None:
    caso = await _montar_etapa(montar, etapa, paso)
    assert await _app(caso) == (status, error)
    assert _creaciones(caso) == creaciones
    assert len(_enviados(caso)) == webrtc
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    if etapa == "preparada":
        assert _enviados(caso)[0] == PREPARADA
    if status == 201:
        session_id = _libro_en_disco(caso)["sessions"][0]["session_id"]
        assert (await _app(caso, f"/v1/live/session/{session_id}/close", {}))[0] == 202
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize(
    ("etapa", "creaciones", "webrtc", "estado"),
    [
        ("creacion", 4, 0, "devuelta"),
        ("webrtc", 4, 4, "webrtc_failed"),
    ],
)
async def test_los_reintentos_se_agotan(montar, etapa, creaciones, webrtc, estado) -> None:
    caso = await montar()
    caso.fake.guion = {(etapa, numero): "502" for numero in range(1, 5)}
    assert await _app(caso) == (502, "upstream")
    assert _creaciones(caso) == creaciones
    assert len(_enviados(caso)) == webrtc
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)
    await _cupo_libre(caso)


# etapa: (creaciones, webrtc, libro) cuando Google no contesta nunca
_EN_VUELO = {
    "preparada": (0, 1, "webrtc_failed"),
    "creacion": (1, 0, "devuelta"),
    "webrtc": (1, 1, "webrtc_failed"),
    "creacion_tras_webrtc": (2, 1, "webrtc_failed"),
}


@pytest.mark.parametrize("etapa", list(_EN_VUELO))
async def test_google_no_contesta_y_vence_el_plazo(montar, etapa) -> None:
    caso = await _montar_etapa(montar, etapa, "colgar", open_deadline_s=0.6)
    creaciones, webrtc, estado = _EN_VUELO[etapa]
    assert await _app(caso) == (502, "upstream")
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("etapa", list(_EN_VUELO))
async def test_la_app_se_va_con_el_post_en_vuelo(montar, etapa) -> None:
    caso = await _montar_etapa(montar, etapa, "colgar")
    creaciones, webrtc, estado = _EN_VUELO[etapa]
    writer = await _app_cruda(caso)
    await _post_en_vuelo(caso, creaciones, webrtc)
    await _cerrar_app(writer)
    # Termina sin que Google haya contestado.
    await wait_until(lambda: caso.libro.atencion[0].done(), timeout=2.0)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)
    await _cupo_libre(caso)


_EN_VUELO_ENVIADO = [etapa for etapa, fila in _EN_VUELO.items() if fila[1]]


async def _cancelada_con_el_post_en_vuelo(montar, etapa: str) -> Caso:
    caso = await _montar_etapa(montar, etapa, "colgar")
    creaciones, webrtc, _estado = _EN_VUELO[etapa]
    app = asyncio.create_task(_app(caso))
    await _post_en_vuelo(caso, creaciones, webrtc)
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    return caso


@pytest.mark.parametrize("etapa", list(_EN_VUELO))
async def test_cancelar_la_atencion_con_el_post_en_vuelo(montar, etapa) -> None:
    caso = await _cancelada_con_el_post_en_vuelo(montar, etapa)
    _comprobar_dinero(caso)
    if etapa not in _EN_VUELO_ENVIADO:
        _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("etapa", _EN_VUELO_ENVIADO)
async def test_defecto_cancelar_con_el_post_en_vuelo_no_anota_el_cobro(montar, etapa) -> None:
    # DEFECTO: la reserva queda cobrada, como debe, pero sin anotación de sesión.
    caso = await _cancelada_con_el_post_en_vuelo(montar, etapa)
    _comprobar_libro(caso, "sin_registro")


@pytest.mark.parametrize("etapa", list(_EN_VUELO))
async def test_detener_el_servidor_con_el_post_en_vuelo(montar, etapa) -> None:
    caso = await _montar_etapa(montar, etapa, "colgar")
    creaciones, webrtc, estado = _EN_VUELO[etapa]
    app = asyncio.create_task(_app(caso))
    await _post_en_vuelo(caso, creaciones, webrtc)
    await _detener(caso)
    assert await app == (502, "upstream")
    await asyncio.wait_for(caso.parada, timeout=3.0)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)


# --- La red hacia Google caída del todo --------------------------------------


async def test_sin_red_antes_de_crear_se_devuelve(montar) -> None:
    caso = await montar()
    await caso.fake.stop()
    assert await _app(caso) == (502, "upstream")
    _comprobar_dinero(caso, enviado=False)
    _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)


async def test_sin_red_con_preparada_devuelve_la_reserva(montar) -> None:
    caso = await montar(preparada=True)
    await caso.fake.stop()
    assert await _app(caso) == (502, "upstream")
    # La conexión se rechazó: el `:webrtc` no salió y no hay nada que cobrar.
    assert _enviados(caso) == []
    _comprobar_dinero(caso, enviado=False)
    _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)


# --- La pausa entre intentos -------------------------------------------------

_PAUSAS = {
    # pausa: (guion, mensaje que la anuncia, creaciones, webrtc)
    "tras_creacion": ({("creacion", 1): "502"}, "etapa=creacion status=502", 1, 0),
    "tras_webrtc": ({("webrtc", 1): "502"}, "etapa=webrtc status=502", 1, 1),
}


async def _con_pausa_larga(montar, caplog, pausa: str) -> tuple[Caso, int, int]:
    guion, _mensaje, creaciones, webrtc = _PAUSAS[pausa]
    caso = await montar(open_retry_delays=(1.0,))
    caso.fake.guion.update(guion)
    caplog.clear()
    return caso, creaciones, webrtc


@pytest.mark.parametrize("pausa", list(_PAUSAS))
async def test_la_app_se_va_en_la_pausa(montar, caplog, pausa) -> None:
    caso, creaciones, webrtc = await _con_pausa_larga(montar, caplog, pausa)
    writer = await _app_cruda(caso)
    await wait_until(lambda: _PAUSAS[pausa][1] in caplog.text)
    await _cerrar_app(writer)
    await wait_until(lambda: caso.libro.atencion[0].done(), timeout=0.8)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "webrtc_failed" if webrtc else "devuelta")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


async def _cancelada_en_la_pausa(montar, caplog, pausa: str) -> Caso:
    caso, creaciones, webrtc = await _con_pausa_larga(montar, caplog, pausa)
    app = asyncio.create_task(_app(caso))
    await wait_until(lambda: _PAUSAS[pausa][1] in caplog.text)
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    return caso


@pytest.mark.parametrize("pausa", list(_PAUSAS))
async def test_cancelar_la_atencion_en_la_pausa(montar, caplog, pausa) -> None:
    caso = await _cancelada_en_la_pausa(montar, caplog, pausa)
    _comprobar_dinero(caso)
    if pausa == "tras_creacion":
        _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


async def test_defecto_cancelar_en_la_pausa_tras_webrtc_no_anota_el_cobro(montar, caplog) -> None:
    # DEFECTO: el `:webrtc` salió y la reserva queda cobrada sin anotación.
    caso = await _cancelada_en_la_pausa(montar, caplog, "tras_webrtc")
    _comprobar_libro(caso, "sin_registro")


@pytest.mark.parametrize("pausa", list(_PAUSAS))
async def test_detener_en_la_pausa_no_reintenta(montar, caplog, pausa) -> None:
    caso, creaciones, webrtc = await _con_pausa_larga(montar, caplog, pausa)
    app = asyncio.create_task(_app(caso))
    await wait_until(lambda: _PAUSAS[pausa][1] in caplog.text)
    await _detener(caso)
    assert await app == (502, "upstream")
    await asyncio.wait_for(caso.parada, timeout=3.0)
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "webrtc_failed" if webrtc else "devuelta")
    await _nada_vivo(caso)


# --- El plazo de la apertura -------------------------------------------------

# pausa: (con preparada, guion, creaciones, webrtc)
_CON_PLAZO = {
    "preparada": (True, {("webrtc", 1): "502"}, 0, 1),
    "tras_creacion": (False, {("creacion", 1): "502"}, 1, 0),
    "tras_webrtc": (False, {("webrtc", 1): "502"}, 1, 1),
}
# qué se acaba: (plazo, mínimo por intento, pausa pedida)
_SE_ACABA = {
    "plazo_en_la_pausa": (0.6, 0.05, 5.0),
    "minimo_tras_la_pausa": (2.0, 1.0, 1.2),
}


@pytest.mark.parametrize("acaba", list(_SE_ACABA))
@pytest.mark.parametrize("pausa", list(_CON_PLAZO))
async def test_sin_plazo_para_otro_intento_tras_la_pausa(montar, pausa, acaba) -> None:
    preparada, guion, creaciones, webrtc = _CON_PLAZO[pausa]
    plazo, minimo, demora = _SE_ACABA[acaba]
    caso = await montar(
        preparada=preparada,
        open_deadline_s=plazo,
        open_attempt_min_s=minimo,
        open_retry_delays=(demora,),
    )
    caso.fake.guion.update(guion)
    # Una pausa sin recortar al plazo no contestaría a tiempo.
    assert await asyncio.wait_for(_app(caso), timeout=3.0) == (502, "upstream")
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "webrtc_failed" if webrtc else "devuelta")
    await _nada_vivo(caso)
    # También comprueba que la preparada gastada no se vuelve a usar.
    await _cupo_libre(caso)


@pytest.mark.parametrize("etapa", ["creacion", "creacion_tras_webrtc"])
async def test_sin_el_minimo_tras_crear_no_sale_el_webrtc(montar, etapa) -> None:
    caso = await _montar_etapa(montar, etapa, "colgar", open_deadline_s=2.0, open_attempt_min_s=1.0)
    creaciones, webrtc, estado = _EN_VUELO[etapa]
    app = asyncio.create_task(_app(caso))
    await _post_en_vuelo(caso, creaciones, webrtc)
    llegada = time.monotonic()
    # La creación contesta cuando ya queda menos que el mínimo.
    await wait_until(lambda: time.monotonic() > llegada + 1.2)
    caso.fake.soltar.set()
    assert await app == (502, "upstream")
    assert (_creaciones(caso), len(_enviados(caso))) == (creaciones, webrtc)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    # La creación contestó: su conexión queda, con razón, para reutilizarse.
    caso.fake.colgadas.clear()
    await _nada_vivo(caso)
    await _cupo_libre(caso)


async def test_la_app_se_va_al_contestar_la_creacion(montar, monkeypatch) -> None:
    caso = await montar()
    # Sin sondeo de por medio: la app ya no está cuando la creación contesta.
    monkeypatch.setattr(nucleo.server, "_CLIENT_POLL_S", 4.0)
    monkeypatch.setattr(nucleo.server, "_client_gone", lambda _r: caso.fake.emitidos >= 1)
    caso.fake.emitidos = 0
    await _app(caso)
    assert (_creaciones(caso), _enviados(caso)) == (1, [])
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)


# --- Antes de reservar y la reserva ------------------------------------------


async def _la_preparada_sigue(caso: Caso) -> None:
    antes = _creaciones(caso)
    status, _error = await _app(caso)
    assert status == 201
    assert _enviados(caso) == [PREPARADA]
    assert _creaciones(caso) == antes


async def test_la_app_corta_a_mitad_del_cuerpo(montar) -> None:
    caso = await montar(preparada=True)
    writer = await _app_cruda(caso, a_medias=True)
    await _cerrar_app(writer)
    await _la_preparada_sigue(caso)
    assert caso.libro.llamadas.count("reserve") == 1


@pytest.mark.parametrize("falla", ["sin_cupo", "disco", "cancelada"])
async def test_la_reserva_que_no_se_hace_no_gasta_la_preparada(montar, falla) -> None:
    caso = await montar(preparada=True)
    limite = caso.server.config.data_dir / "budget.json"
    original = limite.read_text(encoding="utf-8")
    if falla == "sin_cupo":
        limite.write_text(original.replace(str(PREVIO), "1.999000"), encoding="utf-8")
        assert await _app(caso) == (402, "budget")
        limite.write_text(original, encoding="utf-8")
    elif falla == "disco":
        caso.libro.fallas.add("reserve")
        assert await _app(caso) == (500, None)
    else:
        freno = caso.libro.frenar("reserve")
        app = asyncio.create_task(_app(caso))
        await freno.esperar_llegada()
        caso.libro.atencion[0].cancel()
        assert await app == ("cortada", None)
    assert _creaciones(caso) == 0
    assert _enviados(caso) == []
    _comprobar_dinero(caso)
    await _nada_vivo(caso)
    await _la_preparada_sigue(caso)


async def test_la_app_se_va_mientras_se_reserva(montar) -> None:
    caso = await montar(preparada=True)
    freno = caso.libro.frenar("reserve")
    writer = await _app_cruda(caso)
    await freno.esperar_llegada()
    await _cerrar_app(writer)
    freno.soltar.set()
    await wait_until(lambda: caso.libro.atencion[0].done())
    assert (_creaciones(caso), _enviados(caso)) == (0, [])
    _comprobar_dinero(caso)
    await _nada_vivo(caso)
    # La preparada ya se había tomado: se descarta sin usarla.
    status, _error = await _app(caso)
    assert status == 201
    assert PREPARADA not in _enviados(caso)


async def test_detener_mientras_se_reserva_devuelve_la_reserva(montar) -> None:
    # Si `stop` cerró la conexión saliente mientras tanto, pedirla falla dentro
    # del `try`. Hoy no se alcanza, porque `reserve` no suspende; la espera la
    # pone el freno.
    caso = await montar()
    freno = caso.libro.frenar("reserve")
    app = asyncio.create_task(_app(caso))
    await freno.esperar_llegada()
    await _detener(caso)
    freno.soltar.set()
    assert await app == (500, None)
    await asyncio.wait_for(caso.parada, timeout=3.0)
    assert (_creaciones(caso), _enviados(caso)) == (0, [])
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "devuelta")
    await _nada_vivo(caso)


# --- La devolución -----------------------------------------------------------


@pytest.mark.parametrize("corte", ["app_se_va", "cancelada", "detenido"])
async def test_la_devolucion_termina_y_ocurre_una_sola_vez(montar, corte) -> None:
    caso = await montar()
    caso.fake.guion[("creacion", 1)] = "400"
    freno = caso.libro.frenar("release")
    if corte == "app_se_va":
        writer = await _app_cruda(caso)
        await freno.esperar_llegada()
        await _cerrar_app(writer)
    else:
        app = asyncio.create_task(_app(caso))
        await freno.esperar_llegada()
        if corte == "cancelada":
            caso.libro.atencion[0].cancel()
            assert await app == ("cortada", None)
        else:
            await _detener(caso)
    freno.soltar.set()
    if corte == "detenido":
        assert await app == (502, "upstream")
    await wait_until(lambda: caso.libro.atencion[0].done())
    await wait_until(lambda: Decimal(_libro_en_disco(caso)["day_spent_usd"]) == PREVIO)
    await _nada_vivo(caso)
    assert caso.libro.llamadas.count("release") == 1
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "devuelta")
    if corte != "detenido":
        await _cupo_libre(caso)


async def test_una_devolucion_que_no_se_puede_escribir_queda_cobrada(montar) -> None:
    caso = await montar()
    caso.fake.guion[("creacion", 1)] = "400"
    caso.libro.fallas.add("release")
    assert await _app(caso) == (500, None)
    assert caso.libro.llamadas.count("release") == 1
    _comprobar_dinero(caso, enviado=True)  # no se envió nada: es el disco
    await _nada_vivo(caso)
    assert await _app(caso) == (201, None)


# --- La anotación en el libro y la salida hacia la app ----------------------

# qué se anota: (paso del :webrtc, status, error, libro)
_ANOTACIONES = {
    "abierta": ("ok", 201, None, "open"),
    "fallida": ("504", 502, "upstream", "webrtc_failed"),
}


@pytest.mark.parametrize("anota", list(_ANOTACIONES))
async def test_la_app_se_va_mientras_se_anota(montar, anota) -> None:
    paso, _status, _error, estado = _ANOTACIONES[anota]
    caso = await montar()
    caso.fake.guion[("webrtc", 1)] = paso
    freno = caso.libro.frenar("remember")
    writer = await _app_cruda(caso)
    await freno.esperar_llegada()
    await _cerrar_app(writer)
    freno.soltar.set()
    await wait_until(lambda: caso.libro.atencion[0].done())
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)
    await _cupo_libre(caso)


async def _cancelada_mientras_se_anota(montar, anota: str) -> Caso:
    paso, *_resto = _ANOTACIONES[anota]
    caso = await montar()
    caso.fake.guion[("webrtc", 1)] = paso
    freno = caso.libro.frenar("remember")
    app = asyncio.create_task(_app(caso))
    await freno.esperar_llegada()
    caso.libro.atencion[0].cancel()
    assert await app == ("cortada", None)
    return caso


@pytest.mark.parametrize("anota", list(_ANOTACIONES))
async def test_cancelar_la_atencion_mientras_se_anota(montar, anota) -> None:
    caso = await _cancelada_mientras_se_anota(montar, anota)
    _comprobar_dinero(caso)
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("anota", list(_ANOTACIONES))
async def test_defecto_cancelar_mientras_se_anota_no_deja_registro(montar, anota) -> None:
    # DEFECTO: la reserva queda cobrada sin anotación. Hoy no se alcanza, porque
    # `remember` no suspende.
    caso = await _cancelada_mientras_se_anota(montar, anota)
    _comprobar_libro(caso, "sin_registro")


@pytest.mark.parametrize(("anota", "error"), [("abierta", "budget"), ("fallida", None)])
async def test_la_anotacion_que_falla_conserva_la_reserva(montar, anota, error) -> None:
    paso, *_resto = _ANOTACIONES[anota]
    caso = await montar()
    caso.fake.guion[("webrtc", 1)] = paso
    caso.libro.fallas.add("remember")
    assert await _app(caso) == (500, error)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "sin_registro")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("anota", list(_ANOTACIONES))
async def test_detener_mientras_se_anota(montar, anota) -> None:
    paso, status, error, estado = _ANOTACIONES[anota]
    caso = await montar()
    caso.fake.guion[("webrtc", 1)] = paso
    freno = caso.libro.frenar("remember")
    app = asyncio.create_task(_app(caso))
    await freno.esperar_llegada()
    await _detener(caso)
    freno.soltar.set()
    # La abierta responde 201 aunque Core ya la cierra.
    assert await app == (status, error)
    await asyncio.wait_for(caso.parada, timeout=3.0)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, estado)
    await _nada_vivo(caso)


async def test_la_app_se_va_antes_de_recibir_la_respuesta(montar) -> None:
    caso = await montar()
    freno = caso.libro.frenar("remaining")
    writer = await _app_cruda(caso)
    await freno.esperar_llegada()
    await _cerrar_app(writer)
    freno.soltar.set()
    await wait_until(lambda: caso.libro.atencion[0].done())
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "open")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("corte", ["disco", "cancelada"])
async def test_sin_respuesta_tras_abrir_el_cupo_queda_libre(montar, corte) -> None:
    # La app no llega a conocer el id: la sesión queda anotada y cobrada, sin
    # tarea que la sostenga. La falla de disco se alcanza hoy; la cancelación no,
    # porque `remaining` no suspende.
    caso = await montar()
    if corte == "disco":
        caso.libro.fallas.add("remaining")
        assert await _app(caso) == (500, None)
    else:
        freno = caso.libro.frenar("remaining")
        app = asyncio.create_task(_app(caso))
        await freno.esperar_llegada()
        caso.libro.atencion[0].cancel()
        assert await app == ("cortada", None)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "open")
    await _nada_vivo(caso)
    await _cupo_libre(caso)


# --- Cerrar y abrir mientras abre --------------------------------------------


@pytest.mark.parametrize("etapa", list(_EN_VUELO))
async def test_cerrar_o_abrir_otra_mientras_abre_no_toca_la_apertura(montar, etapa) -> None:
    caso = await _montar_etapa(montar, etapa, "colgar")
    creaciones, webrtc, _estado = _EN_VUELO[etapa]
    app = asyncio.create_task(_app(caso))
    await _post_en_vuelo(caso, creaciones, webrtc)
    # La app aún no tiene id; cerrar uno cualquiera se acepta y no hace nada.
    posible = (_enviados(caso) or ["v1_1"])[-1]
    assert (await _app(caso, f"/v1/live/session/{posible}/close", {}))[0] == 202
    assert await _app(caso) == (409, "busy")
    assert caso.libro.llamadas.count("reserve") == 1
    assert not app.done()
    caso.fake.soltar.set()
    assert await app == (201, None)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "open")


# --- Renovar y vencer a la vez -----------------------------------------------

_TRAMO_S = 2
_COSTO_CORTO = gemini_session_cost(OFFER_AUDIO, _TRAMO_S)
_COSTO_TRAMO = gemini_renewal_cost(_TRAMO_S)


async def _abierta_en_ventana(montar) -> tuple[Caso, str, float]:
    """Sesión corta, ya en la mitad en que se acepta renovar."""
    caso = await montar()
    caso.server.config = replace(caso.server.config, max_seconds=_TRAMO_S)
    assert await _app(caso) == (201, None)
    abierta = time.monotonic()
    await wait_until(lambda: time.monotonic() > abierta + _TRAMO_S / 2)
    return caso, _enviados(caso)[0], abierta + _TRAMO_S + 0.15


async def test_renovar_que_llega_al_libro_ya_vencida_no_cobra(montar) -> None:
    caso, session_id, vencida = await _abierta_en_ventana(montar)
    freno = caso.libro.frenar("renew")
    renovar = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/renew", {}))
    await freno.esperar_llegada()
    await wait_until(lambda: time.monotonic() > vencida)
    freno.soltar.set()
    assert await renovar == (409, "expired")
    _comprobar_dinero(caso, costo=_COSTO_CORTO)
    await _nada_vivo(caso)
    assert await _app(caso) == (201, None)


async def test_renovada_justo_al_vencer_sigue_viva_y_cobra_los_dos_tramos(montar) -> None:
    caso, session_id, vencida = await _abierta_en_ventana(montar)
    freno = caso.libro.frenar("renew", despues=True)
    renovar = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/renew", {}))
    await freno.esperar_llegada()
    await wait_until(lambda: time.monotonic() > vencida)
    freno.soltar.set()
    assert await renovar == (200, None)
    _comprobar_dinero(caso, costo=_COSTO_CORTO + _COSTO_TRAMO)
    assert await _app(caso) == (409, "busy")
    assert (await _app(caso, f"/v1/live/session/{session_id}/close", {}))[0] == 202
    await _nada_vivo(caso)


@pytest.mark.parametrize("corte", ["cerrar", "cancelada", "detenido"])
async def test_cortar_una_renovacion_antes_del_libro_no_cobra(montar, corte) -> None:
    caso, session_id, _vencida = await _abierta_en_ventana(montar)
    freno = caso.libro.frenar("renew")
    renovar = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/renew", {}))
    await freno.esperar_llegada()
    if corte == "cerrar":
        assert (await _app(caso, f"/v1/live/session/{session_id}/close", {}))[0] == 202
        freno.soltar.set()
        assert await renovar == (404, "not_found")
    elif corte == "cancelada":
        caso.libro.atencion[-1].cancel()
        assert await renovar == ("cortada", None)
    else:
        await _detener(caso)
        freno.soltar.set()
        assert await renovar == (404, "not_found")
        await asyncio.wait_for(caso.parada, timeout=3.0)
    await _nada_vivo(caso)
    _comprobar_dinero(caso, costo=_COSTO_CORTO)


async def test_la_app_se_va_renovando_y_el_tramo_se_cobra_igual(montar) -> None:
    caso, session_id, _vencida = await _abierta_en_ventana(montar)
    freno = caso.libro.frenar("renew")
    writer = await _app_cruda(caso, f"/v1/live/session/{session_id}/renew", {})
    await freno.esperar_llegada()
    await _cerrar_app(writer)
    freno.soltar.set()
    await wait_until(lambda: caso.libro.atencion[-1].done())
    _comprobar_dinero(caso, costo=_COSTO_CORTO + _COSTO_TRAMO)
    assert (await _app(caso, f"/v1/live/session/{session_id}/close", {}))[0] == 202
    await _nada_vivo(caso)


async def test_la_app_corta_a_mitad_del_cuerpo_de_la_renovacion(montar) -> None:
    caso, session_id, _vencida = await _abierta_en_ventana(montar)
    ruta = f"/v1/live/session/{session_id}/renew"
    writer = await _app_cruda(caso, ruta, {}, a_medias=True)
    await _cerrar_app(writer)
    assert await _app(caso, ruta, {}) == (200, None)
    assert caso.libro.llamadas.count("renew") == 1
    _comprobar_dinero(caso, costo=_COSTO_CORTO + _COSTO_TRAMO)


@pytest.mark.parametrize(
    ("falla", "status", "error"), [("disco", 500, None), ("sin_cupo", 402, "budget")]
)
async def test_una_renovacion_que_no_se_cobra_no_extiende(montar, monkeypatch, falla, status, error) -> None:
    caso, session_id, _vencida = await _abierta_en_ventana(montar)
    ruta = f"/v1/live/session/{session_id}/renew"
    archivo = caso.server.config.data_dir / "budget.json"
    original = archivo.read_text(encoding="utf-8")

    def disco_roto(*_args) -> None:
        raise OSError("disco")

    with monkeypatch.context() as parche:
        if falla == "disco":
            parche.setattr(nucleo.budget, "write_private", disco_roto)
        else:
            gastado = json.loads(original) | {"day_spent_usd": "1.999999"}
            archivo.write_text(json.dumps(gastado), encoding="utf-8")
        assert await _app(caso, ruta, {}) == (status, error)
    archivo.write_text(original, encoding="utf-8")
    _comprobar_dinero(caso, costo=_COSTO_CORTO)
    # Si el tramo hubiera quedado anotado en memoria, repetir no cobraría nada.
    assert await _app(caso, ruta, {}) == (200, None)
    _comprobar_dinero(caso, costo=_COSTO_CORTO + _COSTO_TRAMO)


async def test_dos_renovaciones_a_la_vez_cobran_un_solo_tramo(montar) -> None:
    caso, session_id, _vencida = await _abierta_en_ventana(montar)
    ruta = f"/v1/live/session/{session_id}/renew"
    freno = caso.libro.frenar("renew")
    primera = asyncio.create_task(_app(caso, ruta, {}))
    await freno.esperar_llegada()
    segunda = asyncio.create_task(_app(caso, ruta, {}))
    await wait_until(lambda: _suspendidas("_renew", "__aenter__"))
    freno.soltar.set()
    assert await primera == (200, None)
    assert await segunda == (200, None)
    _comprobar_dinero(caso, costo=_COSTO_CORTO + _COSTO_TRAMO)


# --- Cerrar una sesión que aún no puede terminar -----------------------------


@pytest.mark.parametrize("corte", ["cancelada", "detenido", "vencida"])
async def test_cortar_un_cierre_en_espera(montar, monkeypatch, corte) -> None:
    # La sesión vence con una renovación frenada: su tarea espera el turno y el
    # cierre la espera a ella.
    if corte == "vencida":
        monkeypatch.setattr(nucleo.server, "_CLOSE_HTTP_S", 0.2)
    caso, session_id, vencida = await _abierta_en_ventana(montar)
    freno = caso.libro.frenar("renew")
    renovar = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/renew", {}))
    await freno.esperar_llegada()
    await wait_until(lambda: time.monotonic() > vencida)
    await wait_until(lambda: _suspendidas("_wait_gemini", "__aenter__"))
    cierre = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/close", {}))
    if corte == "vencida":
        assert await cierre == (202, None)
        assert await _app(caso) == (409, "busy")
    else:
        await wait_until(lambda: _suspendidas("_close", "wait_for"))
        if corte == "cancelada":
            _suspendidas("_close", "wait_for")[0].cancel()
            assert await cierre == ("cortada", None)
        else:
            caso.parada = asyncio.create_task(caso.server.stop())
            await wait_until(lambda: _suspendidas("stop", "wait_for"))
    assert not renovar.done()
    freno.soltar.set()
    assert await renovar == (404, "not_found")
    if corte == "detenido":
        assert await cierre == (202, None)
        await asyncio.wait_for(caso.parada, timeout=3.0)
    await _nada_vivo(caso)
    _comprobar_dinero(caso, costo=_COSTO_CORTO)
    if corte != "detenido":
        assert await _app(caso) == (201, None)


# --- La tarea de la sesión ----------------------------------------------------


async def test_la_tarea_de_la_sesion_que_falla_libera_el_cupo(montar) -> None:
    caso = await montar()
    assert await _app(caso) == (201, None)

    def fallar(*_args) -> bool:
        raise RuntimeError("la mirada falla")

    # La tarea mira la sesión en cada vuelta: lanza.
    caso.server._slots[0].mirada.revocada = fallar
    await _nada_vivo(caso)
    await _cupo_libre(caso)


@pytest.mark.parametrize("corte", ["cancelada", "detenido", "disco"])
async def test_cortar_la_anotacion_del_cierre(montar, corte) -> None:
    caso = await montar()
    if corte == "disco":
        caso.libro.fallas.add("close")
    else:
        freno = caso.libro.frenar("close")
    assert await _app(caso) == (201, None)
    session_id = _enviados(caso)[0]
    cierre = asyncio.create_task(_app(caso, f"/v1/live/session/{session_id}/close", {}))
    if corte != "disco":
        await freno.esperar_llegada()
        if corte == "cancelada":
            caso.libro.atencion[-1].cancel()
        else:
            caso.parada = asyncio.create_task(caso.server.stop())
            await wait_until(lambda: _suspendidas("stop", "wait_for"))
            freno.soltar.set()
    assert await cierre == (202, None)
    if corte == "detenido":
        await asyncio.wait_for(caso.parada, timeout=3.0)
    await _nada_vivo(caso)
    _comprobar_dinero(caso)
    _comprobar_libro(caso, "closed" if corte == "detenido" else "open")
    if corte != "detenido":
        await _cupo_libre(caso)


# --- La preparada ------------------------------------------------------------


@pytest.mark.parametrize("paso", ["0", "400", "429", "502", "200_cortado"])
async def test_la_preparada_que_falla_se_reintenta_sin_reservar(montar, paso) -> None:
    caso = await montar(preparada=True, prepare_retry_start=0.02, prepare_retry_max=0.02)
    caso.libro.sin_cupo_para_preparar = False
    caso.fake.guion[("creacion", 1)] = paso
    # La apertura gasta la preparada; la siguiente preparación falla y se repite.
    assert await _app(caso) == (201, None)
    await wait_until(lambda: _creaciones(caso) >= 2 and caso.fake.emitidos >= 2)
    assert caso.libro.llamadas.count("reserve") == 1
    assert len(_enviados(caso)) == 1
    _comprobar_dinero(caso)


async def test_abrir_mientras_se_prepara_no_espera_a_la_preparada(montar) -> None:
    caso = await montar(preparada=True)
    caso.libro.sin_cupo_para_preparar = False
    caso.fake.guion[("creacion", 1)] = "colgar"
    assert await _app(caso) == (201, None)
    await wait_until(lambda: len(caso.fake.colgadas) == 1)
    session_id = _enviados(caso)[0]
    assert (await _app(caso, f"/v1/live/session/{session_id}/close", {}))[0] == 202
    assert await _app(caso) == (201, None)
    assert len(set(_enviados(caso))) == 2
    await _detener(caso)
    await asyncio.wait_for(caso.parada, timeout=3.0)
    await wait_until(lambda: not _vivas(), timeout=3.0)
    await _nada_vivo(caso)


# dónde espera el bucle: la llamada en la que queda suspendido
_ESPERAS = {
    "esperando_la_orden": "wait_for",
    "mirando_el_saldo": "_budget_allows",
    "pausa_sin_cupo": "sleep",
    "pausa_tras_falla": "sleep",
    "pausa_tras_excepcion": "sleep",
}


@pytest.mark.parametrize("donde", list(_ESPERAS))
async def test_detener_la_preparada_en_cada_espera(montar, caplog, donde) -> None:
    caso = await montar(preparada=donde != "pausa_tras_falla")
    if donde == "mirando_el_saldo":
        caso.libro.sin_cupo_para_preparar = False
        freno = caso.libro.frenar("remaining")
    elif donde == "pausa_tras_excepcion":
        caso.libro.sin_cupo_para_preparar = False
        caso.libro.fallas.add("remaining")
    if donde not in ("esperando_la_orden", "pausa_tras_falla"):
        # Al gastarse la preparada el bucle mira el saldo antes de que la
        # apertura llegue a responder: el freno o la falla los toma él.
        assert await _app(caso) == (201, None)
    if donde == "mirando_el_saldo":
        assert freno.llego.is_set()
    await wait_until(lambda: _suspendidas("_loop", _ESPERAS[donde]))
    assert ("error inesperado al preparar" in caplog.text) == (donde == "pausa_tras_excepcion")
    antes = _creaciones(caso)
    await asyncio.wait_for(caso.server.stop(), timeout=3.0)
    await wait_until(lambda: not _vivas(), timeout=3.0)
    assert _creaciones(caso) == antes


async def test_sin_memoria_la_preparada_se_crea_igual(montar, monkeypatch, caplog) -> None:
    async def sin_casa(_memoria: Memoria) -> None:
        raise OSError("casa")

    monkeypatch.setattr(Memoria, "refrescar", sin_casa)
    caso = await montar(preparada=True)
    assert "no se refresco la memoria: OSError" in caplog.text
    await _la_preparada_sigue(caso)


async def test_detener_mientras_la_preparada_lee_las_notas(tmp_path: Path, libro: Libro) -> None:
    llego = asyncio.Event()
    colgadas: list[asyncio.StreamWriter] = []

    async def colgar(_reader, writer) -> None:
        colgadas.append(writer)
        llego.set()

    casa = await asyncio.start_server(colgar, "127.0.0.1", 0)
    fake = await GeminiGuion().start()
    path = _gemini_toml(tmp_path, provider="gemini", include_openai=False, openai_key_exists=False)
    text = path.read_text(encoding="utf-8").replace("http://127.0.0.1:9", fake.url, 1)
    puerto = casa.sockets[0].getsockname()[1]
    path.write_text(text.replace("http://127.0.0.1:9", f"http://127.0.0.1:{puerto}", 1), encoding="utf-8")
    server = CoreServer(load_config(path))
    try:
        await server.start()
        await asyncio.wait_for(llego.wait(), timeout=3.0)
        await asyncio.wait_for(server.stop(), timeout=3.0)
        await wait_until(lambda: not _vivas(), timeout=3.0)
        assert fake.requests == []
        assert "reserve" not in libro.llamadas
    finally:
        for writer in colgadas:
            writer.close()
        casa.close()
        await server.stop()
        await fake.stop()


async def test_la_preparada_sin_conexion_saliente_se_devuelve_con_502(
    montar, monkeypatch: pytest.MonkeyPatch
) -> None:
    caso = await montar(preparada=True)
    tomar = InteractionPreparer.take
    real = aiohttp.ClientSession.closed
    cerrada: list[bool] = []

    def tomar_y_cerrar(preparador):
        preparada = tomar(preparador)
        assert preparada is not None
        cerrada.append(True)
        return preparada

    def closed(sesion) -> bool:
        # Solo la próxima mirada: la del envío, justo antes del `:webrtc`.
        return cerrada.pop() if cerrada else real.fget(sesion)

    monkeypatch.setattr(InteractionPreparer, "take", tomar_y_cerrar)
    monkeypatch.setattr(aiohttp.ClientSession, "closed", property(closed))
    assert await _app(caso) == (502, "upstream")
    assert cerrada == []
    assert _enviados(caso) == []
    datos = _libro_en_disco(caso)
    assert Decimal(datos["day_spent_usd"]) == PREVIO
    assert Decimal(datos["total_spent_usd"]) == PREVIO
    assert datos["sessions"] == []


async def test_un_freno_al_que_nadie_llega_falla_en_vez_de_colgar(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(sys.modules[__name__], "PLAZO_FRENO_S", 0.01)

    with pytest.raises(pytest.fail.Exception, match="nadie llegó al freno"):
        await Compuerta().esperar_llegada()
    with pytest.raises(pytest.fail.Exception, match="nadie soltó el freno"):
        await Compuerta().pasar()


@pytest.mark.parametrize("preparada", [False, True], ids=["nueva", "preparada"])
async def test_si_la_app_se_va_conectando_el_webrtc_el_registro_no_dice_que_cobra(
    montar, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture, preparada: bool
) -> None:
    caso = await montar(preparada=preparada)
    conectando = asyncio.Event()
    real = aiohttp.TCPConnector.connect

    async def connect(connector, req, *args, **kwargs):
        if str(req.url).endswith(":webrtc"):
            conectando.set()
            await asyncio.Event().wait()
        return await real(connector, req, *args, **kwargs)

    monkeypatch.setattr(aiohttp.TCPConnector, "connect", connect)
    writer = await _app_cruda(caso)
    await asyncio.wait_for(conectando.wait(), timeout=3.0)
    await _cerrar_app(writer)
    await wait_until(lambda: caso.libro.atencion[0].done(), timeout=2.0)

    _comprobar_dinero(caso, enviado=False)
    assert "se devuelve la reserva" in caplog.text
    assert "se conserva la reserva" not in caplog.text
