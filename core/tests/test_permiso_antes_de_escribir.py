"""Lo que escribe vuelve a mirar el permiso después de esperar, justo antes de escribir."""

from __future__ import annotations

import asyncio
from pathlib import Path

import pytest

from nucleo.memoria_local import MemoriaLocal
from test_server_rutas_y_herramientas import (
    _Peticion,
    _agregar_slot,
    _cuerpo,
    _servidor_gemini,
)

_ENCARGOS = "[encargos]\nenabled = true\n"
_NOTAS = ["2026-01-01: comprar pan", "2026-01-02: comprar pan"]


def _quitar(server, como: str) -> None:
    lista = server.config.data_dir / "devices.json"
    lista.write_text('{"devices": []}' if como == "revocado" else "{rota")


async def _negado(llamada, como: str) -> None:
    """Revocado responde 409; con la lista ilegible la petición falla, como en las luces."""
    if como == "revocado":
        respuesta = await llamada
        assert respuesta.status == 409
        assert _cuerpo(respuesta) == {"error": "expired"}
    else:
        with pytest.raises(ValueError):
            await llamada


def _pedir(server, token: str, name: str, arguments: dict):
    return server._tool(
        _Peticion(
            token=token,
            match={"session_id": "sess-1"},
            body={"call_id": "c1", "name": name, "arguments": arguments},
        )
    )


class _Casa:
    def __init__(self, notas: list[str], al_leer=None, al_borrar=None) -> None:
        self.notas = notas
        self.al_leer = al_leer
        self.al_borrar = al_borrar
        self.enviados: list[str] = []

    async def memoria(self, **_kwargs):
        if self.al_leer is not None:
            self.al_leer()
        return list(self.notas)

    async def memoria_script(self, _script, texto, **kwargs):
        kwargs["envio"].sent = True
        self.enviados.append(texto)
        if self.al_borrar is not None:
            self.al_borrar()
        return True


@pytest.mark.parametrize("como", ["revocado", "ilegible"])
async def test_olvidar_no_borra_si_se_pierde_el_permiso_durante_la_lectura(
    tmp_path: Path, como: str
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    casa = _Casa([_NOTAS[0]], al_leer=lambda: _quitar(server, como))
    server._home_assistant = lambda: casa  # type: ignore[method-assign]

    await _negado(_pedir(server, token, "olvidar", {"texto": "comprar pan"}), como)
    assert casa.enviados == []


@pytest.mark.parametrize("como", ["revocado", "ilegible"])
async def test_olvidar_mira_el_permiso_entre_un_borrado_y_otro(
    tmp_path: Path, como: str
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    casa = _Casa(_NOTAS, al_borrar=lambda: _quitar(server, como))
    server._home_assistant = lambda: casa  # type: ignore[method-assign]
    try:
        await _negado(_pedir(server, token, "olvidar", {"texto": "comprar pan"}), como)
        assert casa.enviados == [_NOTAS[0]]
        # Algo ya salió: las notas se releen aunque la respuesta sea un rechazo.
        assert server._memoria_casa.reintentos
    finally:
        await server._memoria_casa.parar()


class _Candado(asyncio.Lock):
    """Avisa cuando alguien se pone a esperarlo."""

    def __init__(self) -> None:
        super().__init__()
        self.pedido = asyncio.Event()

    async def acquire(self) -> bool:
        if self.locked():
            self.pedido.set()
        return await super().acquire()


async def _revocar_en_la_espera(server, token, candado, name, arguments, como) -> None:
    llamada = asyncio.ensure_future(_pedir(server, token, name, arguments))
    await asyncio.wait_for(candado.pedido.wait(), 5)
    _quitar(server, como)
    candado.release()
    await _negado(llamada, como)


@pytest.mark.parametrize("como", ["revocado", "ilegible"])
@pytest.mark.parametrize(
    ("name", "arguments"),
    [("recordar", {"texto": "comprar leche"}), ("olvidar", {"texto": "comprar pan"})],
)
async def test_la_memoria_local_no_escribe_tras_esperar_el_disco(
    tmp_path: Path, name: str, arguments: dict, como: str
) -> None:
    server, token = _servidor_gemini(tmp_path)
    _agregar_slot(server, token)
    local = MemoriaLocal(tmp_path / "notas")
    local.ruta.parent.mkdir()
    local._escribir([_NOTAS[0]])
    antes = local.ruta.read_bytes()
    candado = _Candado()
    await candado.acquire()
    local._candado = candado
    server._memoria_local = local
    if name == "olvidar":
        # La lectura pasa por el mismo candado: se ocupa recién después de ella.
        candado.release()
        leer = local.memoria

        async def leer_y_ocupar(timeout_s=None):
            notas = await leer(timeout_s)
            local.memoria = leer
            await candado.acquire()
            return notas

        local.memoria = leer_y_ocupar  # type: ignore[method-assign]

    await _revocar_en_la_espera(server, token, candado, name, arguments, como)
    assert local.ruta.read_bytes() == antes
    assert not candado.locked()


@pytest.mark.parametrize("como", ["revocado", "ilegible"])
@pytest.mark.parametrize(
    ("almacen", "del_almacen", "metodo", "name", "arguments"),
    [
        ("_encargos", "_encargos_lock", "encargar", "encargar", {"texto": "algo"}),
        ("_encargos", "_encargos_lock", "cancelar", "cancelar_encargo", {"id": "a1"}),
        (
            "_recordatorios", "_recordatorios_lock", "crear",
            "crear_recordatorio", {"tipo": "alarma", "en_minutos": 5},
        ),
        (
            "_recordatorios", "_recordatorios_lock", "cancelar",
            "cancelar_recordatorio", {"id": "a1"},
        ),
    ],
)
async def test_el_almacen_no_se_toca_tras_perder_el_permiso_en_la_espera(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    almacen: str,
    del_almacen: str,
    metodo: str,
    name: str,
    arguments: dict,
    como: str,
) -> None:
    server, token = _servidor_gemini(tmp_path, _ENCARGOS)
    _agregar_slot(server, token)
    llamadas: list[str] = []
    monkeypatch.setattr(getattr(server, almacen), metodo, lambda *a, **k: llamadas.append(metodo))
    candado = _Candado()
    await candado.acquire()
    setattr(server._herramientas, del_almacen, candado)

    await _revocar_en_la_espera(server, token, candado, name, arguments, como)
    assert llamadas == []
    assert not candado.locked()
