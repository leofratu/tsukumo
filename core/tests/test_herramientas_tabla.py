"""Por herramienta: candado, registro y frase al vencer el plazo, antes y durante."""

from __future__ import annotations

import asyncio
from dataclasses import replace
import logging
from pathlib import Path
import threading
from types import SimpleNamespace

import pytest

from nucleo import herramientas as herramientas_module
from nucleo.memoria import MAX_TEXTO
from nucleo.tipos.contrato import sin_tiempo
from test_server_rutas_y_herramientas import (
    _Peticion,
    _agregar_slot,
    _cuerpo,
    _servidor_gemini,
)

_EXTRA = (
    "[encargos]\nenabled = true\n"
    '[dispositivos.sala]\ntipo = "interruptor"\nentidad = "switch.sala"\n'
)
_LUZ = {"area": "living", "estado": "on"}
_SALA = {"nombre": "sala", "accion": "encender"}

# (herramienta, argumentos, clave del candado de sesión, pieza y estado del log)
# La memoria no tiene clave: usa el candado de la casa.
_CANDADOS = [
    ("luz", _LUZ, "luz", "living", "on"),
    ("dispositivo", _SALA, "dispositivo:sala", "sala", "encender"),
    ("recordar", {"texto": "nota de prueba"}, None, "?", "?"),
    ("olvidar", {"texto": "nota de prueba"}, None, "?", "?"),
    ("encargar", {"texto": "algo"}, "herramienta:invalida", "?", "?"),
    ("consultar_encargos", {}, "herramienta:invalida", "?", "?"),
    ("cancelar_encargo", {"id": "a1"}, "herramienta:invalida", "?", "?"),
    ("crear_recordatorio", {"tipo": "alarma"}, "recordatorios", "?", "?"),
    ("consultar_recordatorios", {}, "recordatorios", "?", "?"),
    ("cancelar_recordatorio", {"id": "a1"}, "recordatorios", "?", "?"),
]

# (herramienta, argumentos, método del almacén, frase sin empezar, frase sin terminar)
_ENCARGOS = [
    (
        "encargar",
        {"texto": "algo"},
        "encargar",
        "No alcancé a anotarlo; pídemelo de nuevo.",
        "No sé si quedó anotado el encargo; no puedo confirmarlo todavía.",
    ),
    (
        "consultar_encargos",
        {},
        "consultar",
        "No alcancé a leer los encargos; pídemelo de nuevo.",
        "No sé si alcancé a leer los encargos; no puedo confirmarlo todavía.",
    ),
    (
        "cancelar_encargo",
        {"id": "a1"},
        "cancelar",
        "No alcancé a cancelarlo; pídemelo de nuevo.",
        "No sé si quedó cancelado; no puedo confirmarlo todavía.",
    ),
]
_RECORDATORIOS = [
    (
        "crear_recordatorio",
        {"tipo": "alarma"},
        "crear",
        "No alcancé a guardarlo; pídemelo de nuevo.",
        "No sé si quedó guardado; no puedo confirmarlo todavía.",
    ),
    (
        "consultar_recordatorios",
        {},
        "consultar",
        "No alcancé a leer los recordatorios; pídemelo de nuevo.",
        "No sé si alcancé a leer los recordatorios; no puedo confirmarlo todavía.",
    ),
    (
        "cancelar_recordatorio",
        {"id": "a1"},
        "cancelar",
        "No alcancé a cancelarlo; pídemelo de nuevo.",
        "No sé si quedó cancelado; no puedo confirmarlo todavía.",
    ),
]
_CON_ALMACEN = [("_ENCARGOS_BUDGET_S", "_encargos", "_encargos_lock", *caso) for caso in _ENCARGOS] + [
    ("_RECORDATORIOS_BUDGET_S", "_recordatorios", "_recordatorios_lock", *caso)
    for caso in _RECORDATORIOS
]
_IDS = [caso[3] for caso in _CON_ALMACEN]


class _Candado(asyncio.Lock):
    def __init__(self) -> None:
        super().__init__()
        self.tomas = 0

    async def acquire(self) -> bool:
        self.tomas += 1
        return await super().acquire()


async def _llamar(server, token: str, name: str, arguments: dict, call_id: str = "c1") -> dict:
    respuesta = await server._tool(
        _Peticion(
            token=token,
            match={"session_id": "sess-1"},
            body={"call_id": call_id, "name": name, "arguments": arguments},
        )
    )
    assert respuesta.status == 200
    return _cuerpo(respuesta)


def _error(frase: str) -> dict:
    return {"result": frase, "is_error": True}


@pytest.mark.parametrize(("name", "arguments", "clave", "pieza", "estado"), _CANDADOS)
async def test_candado_registro_y_reintento(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
    name: str,
    arguments: dict,
    clave: str | None,
    pieza: str,
    estado: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    slot = _agregar_slot(server, token)
    candado = _Candado()
    if clave is None:
        server._memoria_casa.candado = candado
    else:
        slot.tool_locks[clave] = candado
    llamadas: list[str] = []

    async def trabajo(*args, **kwargs):
        llamadas.append(args[1])
        return {"result": "hecho", "is_error": False}

    monkeypatch.setattr(server._herramientas, "_run_tool_inner", trabajo)
    with caplog.at_level(logging.INFO, logger="nucleo"):
        primera = await _llamar(server, token, name, arguments)
        segunda = await _llamar(server, token, name, arguments)

    assert primera == segunda == {"result": "hecho", "is_error": False}
    assert llamadas == [name]
    assert candado.tomas == 2
    assert not candado.locked()
    assert set(slot.tool_locks) == ({clave} if clave else set())
    assert f"tool {name} pieza={pieza} estado={estado} resultado=ok" in caplog.text


@pytest.mark.parametrize(
    ("presupuesto", "almacen", "del_almacen", "name", "arguments", "metodo", "antes", "durante"),
    _CON_ALMACEN,
    ids=_IDS,
)
@pytest.mark.parametrize("ocupado", ["sesion", "almacen"])
async def test_vence_antes_de_empezar_con_el_candado_ocupado(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    ocupado: str,
    presupuesto: str,
    almacen: str,
    del_almacen: str,
    name: str,
    arguments: dict,
    metodo: str,
    antes: str,
    durante: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    slot = _agregar_slot(server, token)
    monkeypatch.setattr(herramientas_module, presupuesto, 0.05)
    candado = asyncio.Lock()
    await candado.acquire()
    if ocupado == "almacen":
        setattr(server._herramientas, del_almacen, candado)
    else:
        clave = "recordatorios" if almacen == "_recordatorios" else "herramienta:invalida"
        slot.tool_locks[clave] = candado
    llamadas: list[str] = []
    monkeypatch.setattr(getattr(server, almacen), metodo, lambda *a, **k: llamadas.append(metodo))

    assert await _llamar(server, token, name, arguments) == _error(antes)
    assert llamadas == []


@pytest.mark.parametrize(
    ("presupuesto", "almacen", "del_almacen", "name", "arguments", "metodo", "antes", "durante"),
    _CON_ALMACEN,
    ids=_IDS,
)
async def test_vence_durante_el_trabajo_y_el_candado_espera_al_hilo(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    presupuesto: str,
    almacen: str,
    del_almacen: str,
    name: str,
    arguments: dict,
    metodo: str,
    antes: str,
    durante: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    _agregar_slot(server, token)
    monkeypatch.setattr(herramientas_module, presupuesto, 0.3)
    soltar = threading.Event()

    def colgado(*args, **kwargs):
        soltar.wait(5)
        raise OSError

    monkeypatch.setattr(getattr(server, almacen), metodo, colgado)
    candado = asyncio.Lock()
    setattr(server._herramientas, del_almacen, candado)
    try:
        assert await _llamar(server, token, name, arguments) == _error(durante)
        assert candado.locked()
    finally:
        soltar.set()
    await asyncio.wait_for(candado.acquire(), timeout=2)


class _CasaMuda:
    """No lee nada y deja cada envío de memoria sin confirmar."""

    def __init__(self, notas: list[str] | None, enviado: bool) -> None:
        self.notas = notas
        self.enviado = enviado

    async def memoria(self, **kwargs):
        return self.notas

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        envio.sent = self.enviado
        return False


@pytest.mark.parametrize(
    ("name", "plazo", "casa", "frase"),
    [
        ("recordar", 0.0, _CasaMuda([], False), "No pude guardarlo."),
        ("olvidar", 0.0, _CasaMuda(None, False), "No pude leer la memoria."),
        ("recordar", 11.0, _CasaMuda([], True), "No pude confirmar que quedó guardado."),
        ("olvidar", 11.0, _CasaMuda(["nota de prueba"], True), "No pude confirmar que se borró."),
    ],
    ids=["recordar-antes", "olvidar-antes", "recordar-durante", "olvidar-durante"],
)
async def test_frases_de_la_memoria(
    tmp_path: Path, name: str, plazo: float, casa: _CasaMuda, frase: str
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    server._memoria_casa.plazo_s = plazo
    server._home_assistant = lambda: casa  # type: ignore[method-assign]
    try:
        assert await _llamar(server, token, name, {"texto": "nota de prueba"}) == _error(frase)
    finally:
        await server._memoria_casa.parar()


async def test_el_plazo_del_aparato_cubre_la_espera_del_candado(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    _agregar_slot(server, token)
    monkeypatch.setattr(herramientas_module, "presupuesto_dispositivo", lambda _tipo: 0.0)

    async def no_debia(*args, **kwargs):
        raise AssertionError("no debía ejecutar")

    monkeypatch.setattr(herramientas_module, "ejecutar_dispositivo", no_debia)

    assert await _llamar(server, token, "dispositivo", _SALA) == _error(
        "El aparato sigue ocupado. No mandé la orden."
    )


async def test_el_plazo_de_la_luz_se_cuenta_con_el_presupuesto_de_herramientas(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    server._home_assistant = lambda: _LuzSinLeer()  # type: ignore[method-assign]
    monkeypatch.setattr(herramientas_module, "_TOOL_BUDGET_S", 0.0)

    assert await _llamar(server, token, "luz", _LUZ) == _error(
        "El control de la casa está desactivado."
    )


class _LuzSinLeer:
    async def get_state(self, *args, **kwargs):
        raise AssertionError("sin plazo no se lee")

    async def turn(self, *args, **kwargs):
        raise AssertionError("sin plazo no se manda")


@pytest.mark.parametrize(
    ("name", "arguments", "ejecutor"),
    [("luz", _LUZ, "aplicar_luz"), ("dispositivo", _SALA, "ejecutar_dispositivo")],
)
async def test_si_la_casa_se_queda_sin_tiempo_lo_dice(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    name: str,
    arguments: dict,
    ejecutor: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    _agregar_slot(server, token)
    server._home_assistant = lambda: object()  # type: ignore[method-assign]

    async def sin_resultado(*args, **kwargs):
        return None

    monkeypatch.setattr(herramientas_module, ejecutor, sin_resultado)

    assert await _llamar(server, token, name, arguments) == _error(sin_tiempo())


@pytest.mark.parametrize(
    ("name", "arguments", "ejecutor"),
    [("luz", _LUZ, "aplicar_luz"), ("dispositivo", _SALA, "ejecutar_dispositivo")],
)
async def test_las_herramientas_leen_la_configuracion_vigente(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    name: str,
    arguments: dict,
    ejecutor: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    _agregar_slot(server, token)
    server._home_assistant = lambda: object()  # type: ignore[method-assign]
    server.config = replace(server.config, confirm_seconds=30.0)
    recibidos: list[float] = []

    async def anotar(*args, **kwargs):
        recibidos.append(kwargs["confirm_seconds"])
        return None

    monkeypatch.setattr(herramientas_module, ejecutor, anotar)

    await _llamar(server, token, name, arguments)

    assert recibidos == [30.0]


async def test_una_herramienta_desconocida_no_hace_nada(tmp_path: Path) -> None:
    server, token = _servidor_gemini(tmp_path)
    slot = _agregar_slot(server, token)

    assert await _llamar(server, token, "inventada", {}) == _error("No tengo esa herramienta.")
    assert set(slot.tool_locks) == {"herramienta:invalida"}
    assert slot.tool_results == {}


@pytest.mark.parametrize(
    ("name", "arguments", "valida"),
    [
        ("luz", _LUZ, True),
        ("luz", {"area": "living", "estado": "parpadear"}, False),
        ("luz", {"area": "desvan", "estado": "on"}, False),
        ("dispositivo", _SALA, True),
        ("dispositivo", {"nombre": "sala", "accion": "volar"}, False),
        ("encargar", {"texto": "algo"}, True),
        ("encargar", {"texto": 7}, False),
        ("recordar", {"texto": "a" * MAX_TEXTO}, True),
        ("recordar", {"texto": "a" * (MAX_TEXTO + 1)}, False),
        ("recordar", {"texto": "  "}, False),
        ("olvidar", {"texto": "a" * MAX_TEXTO}, True),
        ("olvidar", {"texto": "a" * (MAX_TEXTO + 1)}, False),
        ("olvidar", {"texto": "  "}, False),
    ],
    ids=[
        "luz",
        "luz-estado",
        "luz-sala",
        "dispositivo",
        "dispositivo-accion",
        "encargar",
        "encargar-tipo",
        "recordar-justo",
        "recordar-largo",
        "recordar-vacio",
        "olvidar-justo",
        "olvidar-largo",
        "olvidar-vacio",
    ],
)
def test_validacion_de_argumentos(
    tmp_path: Path, name: str, arguments: dict, valida: bool
) -> None:
    server, _token = _servidor_gemini(tmp_path, _EXTRA)

    assert server._herramientas._tool_call_valid(name, arguments) is valida


async def test_una_luz_con_argumentos_de_mas_no_manda_la_orden(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    server._home_assistant = lambda: _LuzSinLeer()  # type: ignore[method-assign]
    ordenes: list[tuple] = []

    async def registrar(*args, **kwargs):
        ordenes.append(args)
        return SimpleNamespace(spoken="Listo.", ok=True)

    monkeypatch.setattr(herramientas_module, "aplicar_luz", registrar)

    assert await _llamar(server, token, "luz", {**_LUZ, "brillo": 50}) == _error(
        "No tengo esa herramienta."
    )
    assert ordenes == []


async def test_el_recordatorio_hereda_el_plazo_del_pedido(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, token = _servidor_gemini(tmp_path, _EXTRA)
    slot = _agregar_slot(server, token)
    monkeypatch.setattr(herramientas_module, "_RECORDATORIOS_BUDGET_S", 60.0)

    class _CandadoQueCambiaElPresupuesto(asyncio.Lock):
        async def acquire(self) -> bool:
            # El plazo del pedido ya está fijado: quien calcule otro después lo verá vencido.
            monkeypatch.setattr(herramientas_module, "_RECORDATORIOS_BUDGET_S", -1.0)
            return await super().acquire()

    slot.tool_locks["recordatorios"] = _CandadoQueCambiaElPresupuesto()
    monkeypatch.setattr(
        server._herramientas, "_run_recordatorio_tool", lambda *_: {"result": "hecho", "is_error": False}
    )

    assert await _llamar(server, token, "consultar_recordatorios", {}) == {"result": "hecho", "is_error": False}
