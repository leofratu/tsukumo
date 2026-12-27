"""Un proveedor de juguete completa una sesión entera a través del contrato.

Es el ejemplo de `docs/proveedor-de-voz.md`: se registra solo aquí, y ni el
servidor ni la carga de la configuración saben de él.
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass
from decimal import Decimal
import json
from pathlib import Path

import pytest
from aiohttp import web

from nucleo import __version__, idiomas
from nucleo.config import ConfigError, load_config
from nucleo.devices import REVOKE_POLL_S, enroll, revoke
from nucleo.respuestas import _json
from nucleo.server import CoreServer, _Slot
from nucleo.tablas import _secret, _sin_sobrantes, _string, _table, _Tabla
from nucleo.voz.contrato import Capacidades, Proveedor
from nucleo.voz.registro import PROVEEDORES

from test_config_voz import mensaje_de_proveedor
from test_core import OFFER_AUDIO, request, write_config, write_secret
from test_gemini import wait_until

CLAVE = "clave-de-juguete"
SESION = "juguete-1"
COSTO = Decimal("0.010000")


@dataclass(frozen=True)
class Juguete:
    """Su tabla del TOML. `key` es lo único que Core le pide."""

    key: str


def _leer_config(raw: _Tabla, idioma: str) -> tuple[Juguete, int]:
    tabla = _Tabla(_table(raw, "juguete"))
    clave = _secret(_string(tabla, "key_file", "juguete"), "juguete.key_file")
    _sin_sobrantes(tabla, "juguete")
    return Juguete(clave), 60


async def _abrir(core: CoreServer, slot: _Slot, device: str, offer: str, _request: web.Request) -> web.Response:
    costo = core._proveedor.costo(offer, core.config.max_seconds)
    if await core._budget.reserve(costo) is None:
        return _json({"error": "budget"}, status=402)
    await core._budget.remember(
        session_id=SESION,
        device=device,
        cost=costo,
        max_seconds=core.config.max_seconds,
        video=False,
        status="open",
    )
    slot.session_id = SESION
    tarea = asyncio.create_task(core._proveedor.atender(core, slot))
    core._tasks.add(tarea)
    tarea.add_done_callback(core._tasks.discard)
    return _json(
        {
            "session_id": SESION,
            "answer_sdp": "v=0\r\ns=juguete\r\n",
            "max_seconds": core.config.max_seconds,
            "provider": "juguete",
            "dialect": core._proveedor.capacidades.dialecto,
        },
        status=201,
    )


async def _atender(core: CoreServer, slot: _Slot) -> None:
    try:
        # El servidor no vigila las sesiones: falso si se pidió el cierre, se
        # revocó el aparato o venció `slot.expires_at`.
        while core._tool_allowed(slot):
            try:
                await asyncio.wait_for(slot.close_requested.wait(), timeout=REVOKE_POLL_S)
            except TimeoutError:
                pass
        core._publish(slot.token_sha256, "close")
        await core._record_close(slot)
    finally:
        core._retire_now(slot)


JUGUETE = Proveedor(
    capacidades=Capacidades(dialecto="juguete-v1", herramientas="app", renovable=False, preparada=False),
    leer_config=_leer_config,
    abrir=_abrir,
    atender=_atender,
    costo=lambda offer, segundos: COSTO,
)


def _configurar(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    monkeypatch.setitem(PROVEEDORES, "juguete", JUGUETE)
    ruta = write_config(tmp_path, live_provider="juguete")
    clave = tmp_path / "secrets" / "juguete_key"
    write_secret(clave, CLAVE)
    ruta.write_text(ruta.read_text(encoding="utf-8") + f"\n[juguete]\nkey_file = {str(clave)!r}\n")
    return ruta


async def test_el_proveedor_de_juguete_completa_una_sesion(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    ruta = _configurar(tmp_path, monkeypatch)
    server = CoreServer(load_config(ruta))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        estado, cuerpo, _ = await request(server, "GET", "/v1/health", token=token)
        assert estado == 200
        assert json.loads(cuerpo) == {
            **dict.fromkeys(PROVEEDORES, "missing"),
            "ok": True,
            "version": __version__,
            "provider": "juguete",
            "dialect": "juguete-v1",
            "idioma": "es",
            "juguete": "configured",
            "gemini": "missing",
            "openai": "missing",
            "home_assistant": "configured",
        }

        pedido = {"mode": "station", "offer_sdp": OFFER_AUDIO, "provider": "openai"}
        estado, cuerpo, _ = await request(server, "POST", "/v1/live/session", token=token, json_body=pedido)
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "provider_mismatch",
            "provider": "juguete",
            "dialect": "juguete-v1",
            "idioma": "es",
        }

        pedido["provider"] = "juguete"
        estado, cuerpo, _ = await request(server, "POST", "/v1/live/session", token=token, json_body=pedido)
        assert estado == 201, cuerpo
        assert json.loads(cuerpo)["dialect"] == "juguete-v1"

        estado, cuerpo, _ = await request(
            server,
            "POST",
            f"/v1/live/session/{SESION}/tool",
            token=token,
            json_body={"call_id": "c1", "name": "no_existe", "arguments": {}},
        )
        assert estado == 200
        assert json.loads(cuerpo)["is_error"] is True
        estado, _cuerpo, _ = await request(
            server, "POST", f"/v1/live/session/{SESION}/renew", token=token, json_body={}
        )
        assert estado == 404

        estado, _cuerpo, _ = await request(server, "POST", f"/v1/live/session/{SESION}/close", token=token)
        assert estado == 202
        await wait_until(lambda: not server._slots)
        libro = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert libro["day_spent_usd"] == "0.010000"
        assert [(s["session_id"], s["status"]) for s in libro["sessions"]] == [(SESION, "closed")]
    finally:
        await server.stop()


@pytest.mark.parametrize("motivo", ["vencimiento", "revocacion"])
async def test_el_juguete_suelta_el_cupo_sin_que_la_app_cierre(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, motivo: str
) -> None:
    server = CoreServer(load_config(_configurar(tmp_path, monkeypatch)))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        pedido = {"mode": "station", "offer_sdp": OFFER_AUDIO}
        estado, cuerpo, _ = await request(server, "POST", "/v1/live/session", token=token, json_body=pedido)
        assert estado == 201, cuerpo

        if motivo == "vencimiento":
            server._slots[0].expires_at = asyncio.get_running_loop().time() - 1
        else:
            revoke(server.config.data_dir, "tablet")

        await wait_until(lambda: not server._slots)
        libro = json.loads((server.config.data_dir / "budget.json").read_text(encoding="utf-8"))
        assert [(s["session_id"], s["status"]) for s in libro["sessions"]] == [(SESION, "closed")]
    finally:
        await server.stop()


@pytest.mark.parametrize(
    ("proveedor", "antes", "error"),
    [
        ("otro", "", mensaje_de_proveedor([*PROVEEDORES, "juguete"])),
        ("openai", 'juguete = "x"\n', "juguete tiene que ser una tabla"),
    ],
)
def test_un_proveedor_registrado_entra_en_la_validacion_sin_tocar_config(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, proveedor: str, antes: str, error: str
) -> None:
    monkeypatch.setitem(PROVEEDORES, "juguete", JUGUETE)
    ruta = write_config(tmp_path, live_provider=proveedor)
    ruta.write_text(antes + ruta.read_text(encoding="utf-8"), encoding="utf-8")

    with pytest.raises(ConfigError) as caught:
        load_config(ruta)

    assert str(caught.value) == error


async def test_salud_y_409_llevan_el_idioma_configurado(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setitem(PROVEEDORES, "juguete", JUGUETE)
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", idiomas.IDIOMAS["es"])
    ruta = write_config(tmp_path, live_provider="juguete")
    clave = tmp_path / "secrets" / "juguete_key"
    write_secret(clave, CLAVE)
    texto = ruta.read_text(encoding="utf-8").replace("[live]\n", '[live]\nidioma = "zz"\n')
    ruta.write_text(texto + f"\n[juguete]\nkey_file = {str(clave)!r}\n")
    server = CoreServer(load_config(ruta))
    await server.start()
    try:
        token = enroll(server.config.data_dir, "tablet")
        _, salud, _ = await request(server, "GET", "/v1/health", token=token)
        assert json.loads(salud)["idioma"] == "zz"
        pedido = {"mode": "station", "offer_sdp": OFFER_AUDIO, "provider": "openai"}
        estado, cuerpo, _ = await request(server, "POST", "/v1/live/session", token=token, json_body=pedido)
        assert estado == 409
        assert json.loads(cuerpo)["idioma"] == "zz"
    finally:
        await server.stop()
