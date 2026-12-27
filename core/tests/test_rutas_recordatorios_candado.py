"""Con el disco colgado, las rutas de recordatorios no acumulan hilos ni órdenes."""

from __future__ import annotations

import asyncio
import json
import threading

import pytest

from nucleo import rutas_recordatorios
from nucleo.devices import enroll
from test_core import request, start_core

_RUTAS = [
    ("visto", "/v1/recordatorios/o1/visto", None),
    ("posponer", "/v1/recordatorios/o1/posponer", {"minutos": 5}),
]


@pytest.mark.parametrize(("metodo", "ruta", "cuerpo"), _RUTAS)
async def test_una_orden_colgada_no_deja_empezar_otra(
    tmp_path, monkeypatch: pytest.MonkeyPatch, metodo: str, ruta: str, cuerpo
) -> None:
    monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 0.2)
    server, _path = await start_core(tmp_path)
    soltar = threading.Event()
    llamadas: list[str] = []

    def colgada(ocurrencia, *_args, **_kwargs):
        llamadas.append(ocurrencia)
        soltar.wait(10)
        return {"ocurrencia": ocurrencia, "estado": "visto", "vencimiento": 1}

    try:
        store = server._recordatorios
        assert store is not None
        monkeypatch.setattr(store, metodo, colgada)
        tablet = enroll(server.config.data_dir, "tablet")

        for _ in range(2):
            estado, texto, _ = await request(
                server, "POST", ruta, token=tablet, json_body=cuerpo
            )
            assert (estado, json.loads(texto)) == (
                503,
                {"error": "recordatorios_lentos"},
            )
        assert llamadas == ["o1"]

        # La herramienta de voz usa el mismo candado que la ruta.
        salida = await server._herramientas._run_recordatorio_tool_async(
            "consultar_recordatorios",
            {},
            deadline=asyncio.get_running_loop().time() + 0.05,
        )
        assert salida == {
            "result": "No alcancé a leer los recordatorios; pídemelo de nuevo.",
            "is_error": True,
        }

        # Cuando el hilo termina, el candado queda libre.
        soltar.set()
        monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 10.0)
        estado, _texto, _ = await request(
            server, "POST", ruta, token=tablet, json_body=cuerpo
        )
        assert estado == 200
        assert llamadas == ["o1", "o1"]
    finally:
        soltar.set()
        await server.stop()


async def test_una_consulta_colgada_no_deja_empezar_otra(
    tmp_path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 0.2)
    server, _path = await start_core(tmp_path)
    soltar = threading.Event()
    llamadas: list[str] = []

    def colgada():
        llamadas.append("proximas")
        soltar.wait(10)
        return {"recordatorios": []}

    try:
        store = server._recordatorios
        assert store is not None
        monkeypatch.setattr(store, "proximas", colgada)
        tablet = enroll(server.config.data_dir, "tablet")

        for _ in range(2):
            estado, texto, _ = await request(
                server, "GET", "/v1/recordatorios", token=tablet
            )
            assert (estado, json.loads(texto)) == (
                503,
                {"error": "recordatorios_ilegibles"},
            )
        assert llamadas == ["proximas"]

        # Cuando el hilo termina, el candado queda libre.
        soltar.set()
        monkeypatch.setattr(rutas_recordatorios, "_RECORDATORIOS_STORE_BUDGET_S", 10.0)
        estado, texto, _ = await request(
            server, "GET", "/v1/recordatorios", token=tablet
        )
        assert (estado, json.loads(texto)) == (200, {"recordatorios": []})
        assert llamadas == ["proximas", "proximas"]
    finally:
        soltar.set()
        await server.stop()


async def test_una_consulta_en_curso_no_agota_el_plazo_de_la_voz(
    tmp_path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _path = await start_core(tmp_path)
    entro = threading.Event()
    soltar = threading.Event()

    try:
        store = server._recordatorios
        assert store is not None
        proximas = store.proximas

        def lenta():
            entro.set()
            soltar.wait(10)
            return proximas()

        monkeypatch.setattr(store, "proximas", lenta)
        tablet = enroll(server.config.data_dir, "tablet")

        consulta = asyncio.create_task(
            request(server, "GET", "/v1/recordatorios", token=tablet)
        )
        assert await asyncio.to_thread(entro.wait, 5)
        voz = asyncio.create_task(
            server._herramientas._run_recordatorio_tool_async(
                "consultar_recordatorios", {}
            )
        )
        await asyncio.sleep(0)
        soltar.set()

        assert not (await voz).get("is_error")
        estado, _texto, _ = await consulta
        assert estado == 200
    finally:
        soltar.set()
        await server.stop()


async def test_una_consulta_lenta_que_termina_responde_igual_a_la_app_y_a_la_voz(
    tmp_path, monkeypatch: pytest.MonkeyPatch
) -> None:
    server, _path = await start_core(tmp_path)
    loop = asyncio.get_running_loop()
    reloj = loop.time
    adelanto = [0.0]
    monkeypatch.setattr(loop, "time", lambda: reloj() + adelanto[0])
    entro = threading.Event()
    soltar = threading.Event()
    voz_en_cola = asyncio.Event()

    try:
        store = server._recordatorios
        assert store is not None
        proximas = store.proximas

        def lenta():
            entro.set()
            soltar.wait(10)
            return proximas()

        monkeypatch.setattr(store, "proximas", lenta)
        tablet = enroll(server.config.data_dir, "tablet")

        consulta = asyncio.create_task(
            request(server, "GET", "/v1/recordatorios", token=tablet, timeout_s=60)
        )
        assert await asyncio.to_thread(entro.wait, 5)

        candado = server._herramientas.candado_recordatorios()
        tomar = candado.acquire

        async def tomar_avisando():
            voz_en_cola.set()
            return await tomar()

        monkeypatch.setattr(candado, "acquire", tomar_avisando)
        voz = asyncio.create_task(
            server._herramientas._run_recordatorio_tool_async(
                "consultar_recordatorios", {}
            )
        )
        await voz_en_cola.wait()

        # Pasan 8 s del reloj del bucle, dentro del plazo de ambas.
        adelanto[0] = 8.0
        for _ in range(3):
            await asyncio.sleep(0)
        assert not consulta.done()
        assert not voz.done()
        soltar.set()

        assert await voz == {"result": "No hay recordatorios activos.", "is_error": False}
        estado, texto, _ = await consulta
        cuerpo = json.loads(texto)
        assert isinstance(cuerpo.pop("servidor"), int)
        assert (estado, cuerpo) == (200, {"contrato": 2, "recordatorios": [], "cerrados": []})
    finally:
        soltar.set()
        await server.stop()
