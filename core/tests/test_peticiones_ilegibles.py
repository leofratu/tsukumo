"""Un cuerpo que Core no puede leer como JSON responde igual que un JSON roto."""

from __future__ import annotations

from pathlib import Path

import aiohttp
import pytest

from nucleo.httpbody import leer_json

from test_contratos import Mundo
from test_core import ssl_context

_RUTAS = {
    "sesion": ("/v1/live/session", "tablet"),
    "herramienta": ("/v1/live/session/s1/tool", "tablet"),
    "renovar": ("/v1/live/session/s1/renew", "tablet"),
    "visto": ("/v1/recordatorios/o1/visto", "tablet"),
    "posponer": ("/v1/recordatorios/o1/posponer", "tablet"),
    "reportar": ("/v1/puente/encargos/aaaaaaaa", "puente"),
}
# Sin cerrar, cabe en el tope de cuerpo de Core y `json` no llega a ese fondo tampoco en 3.14.
_PROFUNDO = 90_000
_CUERPOS = {
    "charset-hex": ("hex", b"7b7d"),
    "charset-rot13": ("rot13", b"{}"),
    "charset-inexistente": ("no-existe", b"{}"),
    "bytes-de-otro-charset": ("utf-8", b'"\xff"'),
    "numero-enorme": (None, b"1" * 5000),
    "listas-anidadas": (None, b"[" * _PROFUNDO),
}


async def _mandar(mundo: Mundo, camino: str, token: str, charset: str | None, cuerpo: bytes):
    tipo = "application/json" + (f"; charset={charset}" if charset else "")
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=10)) as sesion:
        async with sesion.post(
            f"{mundo.server.url}{camino}",
            data=cuerpo,
            headers={"Authorization": f"Bearer {token}", "Content-Type": tipo},
            ssl=ssl_context(),
        ) as respuesta:
            return respuesta.status, await respuesta.text()


@pytest.mark.parametrize("ruta", _RUTAS)
async def test_cuerpo_ilegible_responde_como_json_roto(tmp_path: Path, ruta: str) -> None:
    camino, rol = _RUTAS[ruta]
    mundo = Mundo(tmp_path)
    try:
        await mundo.abrir()
        token = mundo.token(rol, rol)
        roto = await _mandar(mundo, camino, token, None, b"{")
        assert roto[0] == 400, roto

        respuestas = {
            caso: await _mandar(mundo, camino, token, *pedido)
            for caso, pedido in _CUERPOS.items()
        }
        sin_token = await _mandar(mundo, camino, "0" * 64, "hex", b"7b7d")
    finally:
        await mundo.cerrar()

    assert respuestas == dict.fromkeys(_CUERPOS, roto)
    assert sin_token[0] == 401


async def test_anidamiento_sin_fondo_es_un_valor_invalido() -> None:
    # Desde 3.14 el tope de cuerpo no alcanza para agotar la pila de `json`.
    class Peticion:
        async def json(self) -> object:
            raise RecursionError

    with pytest.raises(ValueError):
        await leer_json(Peticion())
