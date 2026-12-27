"""El mismo contrato para la memoria en Home Assistant y en `data_dir`."""

from __future__ import annotations

from collections.abc import AsyncIterator
from dataclasses import dataclass
from datetime import datetime
from zoneinfo import ZoneInfo

import aiohttp
import pytest

from nucleo.ha import HomeAssistant
from nucleo.memoria import Memoria
from nucleo.memoria_casa import MemoriaCasa
from nucleo.memoria_local import MemoriaLocal

from test_core import HA_TOKEN, FakeHA, today

AHORA = datetime(2026, 12, 22, 12, 0, tzinfo=ZoneInfo("America/Santiago")).timestamp()


@dataclass
class _Montaje:
    almacen: HomeAssistant | MemoriaLocal
    casa: MemoriaCasa
    ram: Memoria


@pytest.fixture(params=["home_assistant", "local"])
async def montaje(request, tmp_path) -> AsyncIterator[_Montaje]:
    ha = await FakeHA().start()
    async with aiohttp.ClientSession() as session:
        if request.param == "local":
            almacen = MemoriaLocal(tmp_path, timezone="America/Santiago", clock=lambda: AHORA)
        else:
            almacen = HomeAssistant(
                session, ha.url, HA_TOKEN, "input_boolean.asistente_control", 2.0, ()
            )
        ram = Memoria(lambda: almacen)
        casa = MemoriaCasa(
            home_assistant=lambda: almacen,
            memoria=lambda: ram,
            preparador=lambda: None,
            detenido=lambda: False,
        )
        try:
            yield _Montaje(almacen, casa, ram)
        finally:
            await casa.parar()
            await ha.stop()


def _ok(resultado: str) -> dict:
    return {"result": resultado, "is_error": False}


def _error(resultado: str) -> dict:
    return {"result": resultado, "is_error": True}


async def test_sin_notas_la_lectura_es_una_lista_vacia(montaje: _Montaje) -> None:
    assert await montaje.almacen.memoria(timeout_s=2.0) == []


async def test_recordar_guarda_con_fecha_y_no_duplica(montaje: _Montaje) -> None:
    for _ in range(2):
        assert await montaje.casa.recordar({"texto": "El té va sin azúcar"}) == _ok("Lo anoto.")
    esperadas = [f"{today()}: El té va sin azúcar"]
    assert await montaje.almacen.memoria(timeout_s=2.0) == esperadas
    assert montaje.ram.notas == esperadas


async def test_olvidar_borra_solo_la_nota_elegida(montaje: _Montaje) -> None:
    await montaje.casa.recordar({"texto": "El té va sin azúcar"})
    await montaje.casa.recordar({"texto": "El café va sin azúcar y largo"})

    assert await montaje.casa.olvidar({"texto": "té va"}) == _ok(
        "Listo, borré: El té va sin azúcar"
    )
    assert await montaje.almacen.memoria(timeout_s=2.0) == [
        f"{today()}: El café va sin azúcar y largo"
    ]


async def test_olvidar_con_varias_coincidencias_pregunta_y_no_borra(montaje: _Montaje) -> None:
    await montaje.casa.recordar({"texto": "El té va sin azúcar"})
    await montaje.casa.recordar({"texto": "El café va sin azúcar"})

    assert await montaje.casa.olvidar({"texto": "azúcar"}) == _ok(
        "Hay varias notas que coinciden: El té va sin azúcar; El café va sin azúcar. "
        "¿Cuál borro?"
    )
    assert len(await montaje.almacen.memoria(timeout_s=2.0)) == 2


async def test_frases_de_rechazo(montaje: _Montaje) -> None:
    casa = montaje.casa
    assert await casa.olvidar({"texto": "azúcar"}) == _ok("No encontré notas con eso.")
    assert await casa.olvidar({"texto": "té"}) == _error("Dime un poco más para no borrar de más.")
    assert await casa.recordar({"texto": "x" * 201}) == _error("No puedo guardar eso.")
    assert await casa.recordar({"texto": "la clave es 1234"}) == _error("Eso no lo guardo.")
    assert await montaje.almacen.memoria(timeout_s=2.0) == []


async def test_un_script_desconocido_o_sin_texto_no_hace_nada(montaje: _Montaje) -> None:
    assert await montaje.almacen.memoria_script("otra_cosa", "texto") is False
    assert await montaje.almacen.memoria_script("asistente_recordar", "   ") is False
    assert await montaje.almacen.memoria(timeout_s=2.0) == []
