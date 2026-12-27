"""El Core real produce los mensajes de `contratos/` y acepta sus peticiones.

La app y el puente leen los mismos archivos en sus propias pruebas. Cada caso
tiene que tener aquí su preparación: un ejemplo nuevo sin ella falla.
"""

from __future__ import annotations

import asyncio
import json
import time
from dataclasses import replace
from pathlib import Path
from urllib.parse import quote

import aiohttp
import pytest
from nucleo import server as server_module
from nucleo.config import load_config
from nucleo.devices import enroll, revoke
from nucleo.encargos import Encargos
from nucleo.recordatorios import Recordatorios
from nucleo.server import CoreServer
from nucleo.voz.registro import PROVEEDORES

from test_core import FakeHA, ssl_context
from test_gemini import FakeGemini, _gemini_toml

CONTRATOS = Path(__file__).resolve().parents[2] / "contratos"

# Valores que cambian en cada corrida: se exige el mismo tipo, no el mismo valor.
VARIABLES = {
    "app/health": {"version"},
    "app/sesion": {"budget_remaining_usd"},
    "app/recordatorios_lista": {"servidor", "ocurrencia", "vencimiento"},
    "app/recordatorio_visto": {"ocurrencia"},
    "app/recordatorio_posponer": {"ocurrencia", "vencimiento"},
    "puente/tomar": {"creado"},
    "puente/encargo_reportar": {"creado", "actualizado"},
    "puente/encargo_estado": {"estado_desde"},
}


def _cargar(nombre: str) -> dict:
    return json.loads((CONTRATOS / f"{nombre}.json").read_text(encoding="utf-8"))


def _nombres() -> list[str]:
    return sorted(
        f"{carpeta}/{ruta.stem}"
        for carpeta in ("app", "puente")
        for ruta in (CONTRATOS / carpeta).glob("*.json")
    )


def _casos(sin: tuple[str, ...] = ()) -> list:
    return [
        pytest.param(archivo, caso["nombre"], id=f"{archivo}:{caso['nombre']}")
        for archivo in _nombres()
        if archivo not in sin
        for caso in _cargar(archivo)["casos"]
    ]


def _igual(real: object, ejemplo: object, variables: set[str], donde: str) -> None:
    assert type(real) is type(ejemplo), f"{donde}: {real!r} no es del tipo de {ejemplo!r}"
    if isinstance(ejemplo, dict):
        assert sorted(real) == sorted(ejemplo), f"{donde}: claves distintas"
        for clave, valor in ejemplo.items():
            if clave in variables:
                assert type(real[clave]) is type(valor), f"{donde}.{clave}: cambió el tipo"
            else:
                _igual(real[clave], valor, variables, f"{donde}.{clave}")
    elif isinstance(ejemplo, list):
        assert len(real) == len(ejemplo), f"{donde}: largo distinto"
        for indice, (uno, otro) in enumerate(zip(real, ejemplo)):
            _igual(uno, otro, variables, f"{donde}[{indice}]")
    else:
        assert real == ejemplo, donde


class Mundo:
    """Core real en loopback, con Gemini y Home Assistant falsos."""

    def __init__(self, tmp: Path) -> None:
        self.tmp = tmp
        self.server: CoreServer | None = None
        self.gemini = FakeGemini()
        self.ha = FakeHA()
        self.data = tmp / "data"

    async def abrir(self, *, encargos: bool = True, recordatorios: bool = True, limite: str = "2") -> None:
        await self.gemini.start()
        await self.ha.start()
        ruta = _gemini_toml(self.tmp, provider="gemini", include_openai=False, openai_key_exists=False)
        texto = ruta.read_text(encoding="utf-8")
        texto = texto.replace("http://127.0.0.1:9", self.gemini.url, 1).replace("http://127.0.0.1:9", self.ha.url, 1)
        texto = texto.replace('day_limit_usd = "2"', f'day_limit_usd = "{limite}"')
        texto += f"\n[encargos]\nenabled = {str(encargos).lower()}\n"
        texto += f"\n[recordatorios]\nenabled = {str(recordatorios).lower()}\n"
        texto += '\n[dispositivos.bomba]\ntipo = "interruptor"\nentidad = "switch.ejemplo_cocina"\nconfirmar = ["encender"]\n'
        ruta.write_text(texto)
        self.server = CoreServer(load_config(ruta))
        await self.server.start()

    async def cerrar(self) -> None:
        if self.server is not None:
            await self.server.stop()
        await self.gemini.stop()
        await self.ha.stop()

    def token(self, nombre: str = "tablet", rol: str = "tablet") -> str:
        return enroll(self.server.config.data_dir, nombre, role=rol)

    async def pedir(self, metodo: str, ruta: str, token: str, cuerpo: object = None):
        async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=10)) as sesion:
            async with sesion.request(
                metodo,
                f"{self.server.url}{ruta}",
                headers={"Authorization": f"Bearer {token}"},
                json=cuerpo,
                ssl=ssl_context(),
            ) as respuesta:
                return respuesta.status, await respuesta.text()


@pytest.fixture
async def mundo(tmp_path: Path):
    creado = Mundo(tmp_path)
    yield creado
    await creado.cerrar()


class Pedido:
    """Lo que un caso manda, partiendo del ejemplo."""

    def __init__(self, contrato: dict, caso: dict) -> None:
        self.metodo = contrato["metodo"]
        self.plantilla = contrato["ruta"]
        self.parametros = dict(caso.get("parametros", contrato.get("parametros", {})))
        self.cuerpo = caso.get("peticion", contrato.get("peticion"))
        self.token = "0" * 64

    def ruta(self) -> str:
        return self.plantilla.format(**{k: quote(v, safe="") for k, v in self.parametros.items()})


async def _health(m: Mundo, nombre: str, pedido: Pedido) -> None:
    assert nombre in ("sano", "registrado")
    await m.abrir()
    if nombre == "registrado":
        pedido.token = m.token()


async def _sesion(m: Mundo, nombre: str, pedido: Pedido, monkeypatch: pytest.MonkeyPatch) -> None:
    ejemplo = _cargar("app/sesion")
    abre = ejemplo["casos"][0]["respuesta"]
    m.gemini.interaction_id = abre["session_id"]
    m.gemini.answer = abre["answer_sdp"]
    await m.abrir(limite="0.01" if nombre == "sin_presupuesto" else "2")
    if nombre == "sin_registro":
        return
    pedido.token = m.token()
    if nombre == "ocupado":
        estado, texto = await m.pedir("POST", "/v1/live/session", pedido.token, ejemplo["peticion"])
        assert estado == 201, texto
    elif nombre == "demasiadas_aperturas":
        monkeypatch.setattr(server_module, "_SESSIONS_PER_MINUTE", 0)
    elif nombre == "sin_cuota_del_proveedor":
        m.gemini.create_status = m.gemini.webrtc_status = 429
    elif nombre == "proveedor_caido":
        m.gemini.create_status = m.gemini.webrtc_status = 400
    else:
        assert nombre in ("abre", "otro_proveedor", "sin_presupuesto")


async def _en_sesion(m: Mundo, nombre: str, pedido: Pedido) -> None:
    """Herramienta, renovación y cierre: todas parten de una sesión abierta."""
    sesion = _cargar("app/sesion")
    m.gemini.interaction_id = _cargar("app/sesion_herramienta")["parametros"]["sesion"]
    await m.abrir(limite="0.15" if nombre == "sin_presupuesto" else "2")
    token = m.token()
    estado, texto = await m.pedir("POST", "/v1/live/session", token, sesion["peticion"])
    assert estado == 201, texto
    if nombre != "sin_registro":
        pedido.token = token
    slot = m.server._slots[0]
    ahora = asyncio.get_running_loop().time()
    if nombre == "sesion_vencida":
        # Vence con el pedido ya adentro. Vencida de antemano, la vigilancia la
        # retira en 50 ms y la respuesta pasa a ser 404.
        buscar = m.server._owned_slot

        def buscar_y_vencer(*args):
            encontrado = buscar(*args)
            encontrado.expires_at = ahora - 1
            return encontrado

        m.server._owned_slot = buscar_y_vencer
    elif nombre == "sesion_vencida_retirada":
        slot.expires_at = ahora - 1
        await asyncio.wait_for(slot.done.wait(), timeout=5.0)
    elif nombre in ("extiende", "sin_presupuesto"):
        slot.expires_at = ahora + 30
    elif nombre in ("confirma_con_voz", "repregunta_sin_voz", "confirma_app_anterior"):
        # Core ya preguntó hace rato y sigue dentro del plazo para confirmar.
        slot.device_state.pending["bomba"] = ("encender", "", ahora - 10)
    else:
        assert nombre in ("responde", "cierra", "sin_registro", "sesion_desconocida")


def _sembrar_recordatorio(m: Mundo) -> dict:
    """Un recordatorio a diez minutos; devuelve su ocurrencia tal como la lista Core."""
    almacen = Recordatorios(m.data, timezone="America/Santiago", id_factory=lambda: "0a1b2c3d")
    almacen.crear("recordatorio", texto="regar las plantas", en_minutos=10)
    return almacen.proximas()["recordatorios"][0]


async def _recordatorios(m: Mundo, archivo: str, nombre: str, pedido: Pedido) -> None:
    await m.abrir(recordatorios=nombre != "apagado")
    if nombre != "sin_registro":
        rol = "puente" if nombre == "credencial_de_otro_rol" else "tablet"
        pedido.token = m.token(rol, rol)
    vigente = _sembrar_recordatorio(m)
    almacen = Recordatorios(m.data, timezone="America/Santiago", id_factory=lambda: "4e5f6a7b")
    if nombre == "archivo_ilegible":
        # Un archivo roto se respalda y sigue; lo que da 503 es no poder leerlo.
        almacen.ruta.chmod(0)
        return
    if archivo == "app/recordatorios_lista":
        if nombre == "con_datos":
            visto, _ = almacen.crear("recordatorio", texto="sacar la ropa", en_minutos=5)
            otra = next(o for o in almacen.proximas()["recordatorios"] if o["texto"] == "sacar la ropa")
            almacen.visto(otra["ocurrencia"])
        return
    if nombre != "no_existe":
        pedido.parametros["ocurrencia"] = vigente["ocurrencia"]
    if nombre in ("con_orden", "desactualizado"):
        # Las distancias entre `vencimiento` y `hasta` salen del ejemplo.
        base = _cargar(archivo)["casos"][1]["peticion"]["vencimiento"]
        pedido.cuerpo = {
            clave: valor if clave == "minutos" else vigente["vencimiento"] + valor - base
            for clave, valor in pedido.cuerpo.items()
        }
    if nombre == "cancelado":
        almacen.cancelar(id=vigente["ocurrencia"].split(":")[0])


def _sembrar_encargo(m: Mundo) -> Encargos:
    """Un encargo anotado hace un minuto, así que ya se puede tomar."""
    almacen = Encargos(m.data, clock=lambda: time.time() - 60, id_factory=lambda: "0a1b2c3d")
    almacen.encargar("resume el informe de ejemplo")
    return almacen


async def _puente(m: Mundo, archivo: str, nombre: str, pedido: Pedido) -> None:
    await m.abrir(encargos=nombre != "apagado")
    if nombre != "sin_registro":
        pedido.token = m.token("puente", "puente")
    if nombre == "archivo_ilegible":
        (m.data / "encargos.json").write_text("{ roto", encoding="utf-8")
        return
    if nombre == "nada_pendiente":
        return
    almacen = _sembrar_encargo(m)
    if archivo == "puente/tomar":
        return
    almacen.tomar(time.time())
    if nombre == "terminado":
        almacen.reportar("0a1b2c3d", "listo", intento=1)
    if nombre == "chat_quita_la_duda":
        almacen.reportar("0a1b2c3d", "fallido", resumen="sin confirmacion", intento=1, dudoso=True)
    if nombre == "conflicto":
        almacen.reportar("0a1b2c3d", "fallido", intento=1)


@pytest.mark.parametrize(("archivo", "nombre"), _casos(sin=("app/eventos",)))
async def test_core_produce_el_ejemplo(
    mundo: Mundo, archivo: str, nombre: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    contrato = _cargar(archivo)
    caso = next(c for c in contrato["casos"] if c["nombre"] == nombre)
    pedido = Pedido(contrato, caso)
    if archivo == "app/health":
        await _health(mundo, nombre, pedido)
    elif archivo == "app/sesion":
        await _sesion(mundo, nombre, pedido, monkeypatch)
    elif archivo.startswith("app/sesion_"):
        await _en_sesion(mundo, nombre, pedido)
    elif archivo.startswith("app/recordatorio"):
        await _recordatorios(mundo, archivo, nombre, pedido)
    elif archivo.startswith("puente/"):
        await _puente(mundo, archivo, nombre, pedido)
    else:
        pytest.fail(f"{archivo} no tiene preparación en esta prueba")

    estado, texto = await mundo.pedir(pedido.metodo, pedido.ruta(), pedido.token, pedido.cuerpo)

    assert estado == caso["estado"], texto
    if "respuesta" in caso:
        real = json.loads(texto)
        if archivo == "app/health" and nombre == "registrado":
            # El ejemplo es el de hoy; un proveedor más se informa sin clave, porque no es el activo.
            for otro in PROVEEDORES.keys() - {"gemini", "openai"}:
                assert real.pop(otro) == "missing", otro
        _igual(real, caso["respuesta"], VARIABLES.get(archivo, set()), archivo)
    else:
        assert texto == caso.get("texto", "")


@pytest.mark.parametrize("nombre", [c["nombre"] for c in _cargar("app/eventos")["casos"]])
async def test_core_produce_los_eventos(mundo: Mundo, nombre: str) -> None:
    contrato = _cargar("app/eventos")
    caso = next(c for c in contrato["casos"] if c["nombre"] == nombre)
    await mundo.abrir()
    token = "0" * 64 if nombre == "sin_registro" else mundo.token()
    async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=10)) as sesion:
        async with sesion.get(
            f"{mundo.server.url}{contrato['ruta']}",
            headers={"Authorization": f"Bearer {token}"},
            ssl=ssl_context(),
        ) as respuesta:
            assert respuesta.status == caso["estado"]
            if "sse" not in caso:
                assert await respuesta.text() == caso["texto"]
                return
            voz = next(c for c in contrato["casos"] if c["nombre"] == "voz")
            assert await respuesta.content.readuntil(b"\n\n") == voz["sse"].encode()
            if nombre == "voz":
                return
            latido = await respuesta.content.readuntil(b"\n\n")
            if nombre == "latido":
                assert latido == caso["sse"].encode()
                return
            if nombre in ("cierre", "vencido", "detenido"):
                pedido = _cargar("app/sesion")["peticion"]
                estado, texto = await mundo.pedir("POST", "/v1/live/session", token, pedido)
                assert estado == 201, texto
                identificador = json.loads(texto)["session_id"]
                if nombre == "cierre":
                    estado, _texto = await mundo.pedir("POST", f"/v1/live/session/{identificador}/close", token)
                    assert estado == 202
                elif nombre == "vencido":
                    mundo.server._slots[0].expires_at = asyncio.get_running_loop().time() - 1
                else:
                    # `stop` espera a que termine el stream: se lee mientras tanto.
                    parada = asyncio.create_task(mundo.server.stop())
            else:
                assert nombre == "revocado"
                revoke(mundo.server.config.data_dir, "tablet")
            bloque = latido
            while bloque == b": heartbeat\n\n":
                bloque = await respuesta.content.readuntil(b"\n\n")
            assert bloque == caso["sse"].encode()
    if nombre == "detenido":
        await parada
