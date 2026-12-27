"""Dorada del idioma: lo que Core le dice hoy a los proveedores y al modelo.

Fija el cuerpo completo (prompt y herramientas), el resultado de cada
herramienta, los avisos y las fechas dichas. Los datos están en
`tests/idioma_dorado/`; la prueba solo los compara. Para regenerarlos a
propósito, desde `core/`, y revisar el diff:

    uv run python tests/test_idioma_dorado.py --escribir

En los cuerpos, un texto largo se muestra como `{"§texto": [frases]}`: unidas
sin separador dan el texto exacto.

Las frases de plazo vencido y candado ocupado ya las fija
`test_herramientas_tabla.py` y no se repiten aquí.
"""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from datetime import datetime
import itertools
import json
from pathlib import Path
import re
import sys
import tempfile
from zoneinfo import ZoneInfo

import pytest

from nucleo.avisos import Avisos
from nucleo.config import Config, load_config
from nucleo.dispositivos import Dispositivo, SessionState, ejecutar
from nucleo.encargos import (
    Corrupto,
    Encargos,
    EstadoInvalido,
    NoExiste,
)
from nucleo.gemini_live import interaction_body
from nucleo.herramientas import Herramientas
from nucleo.live import _handle, session_body
from nucleo.luz import aplicar_luz
from nucleo.memoria_casa import MemoriaCasa
from nucleo.memoria_local import MemoriaLocal
from nucleo.recordatorios import Recordatorios, describir
from nucleo.server import _Slot

DATOS = Path(__file__).parent / "idioma_dorado"
ZONA = "America/Santiago"
TZ = ZoneInfo(ZONA)
# Miércoles 13 de marzo de 2030, 10:00.
AHORA = datetime(2030, 3, 13, 10, 0, tzinfo=TZ).timestamp()
CONTROL = "input_boolean.asistente_control"
LUCES = {
    "living": "switch.ejemplo_living",
    "cocina": "switch.ejemplo_cocina",
    "dormitorio": "switch.ejemplo_dormitorio",
    "patio": "switch.ejemplo_patio",
}


# --- Configuración ficticia ---------------------------------------------------

_APARATOS = """
[dispositivos.enchufe_sala]
tipo = "interruptor"
entidad = "switch.ejemplo_enchufe"
descripcion = "enchufe de prueba"

[dispositivos.clima_sala]
tipo = "clima"
entidad = "climate.ejemplo"
confirmar = ["apagar"]

[dispositivos.clima_ir]
tipo = "clima"
entidad = "climate.ejemplo_ir"
solo_envio = true

[dispositivos.riego_patio]
tipo = "riego"
entidad = "valve.ejemplo"

[dispositivos.perfil]
tipo = "opcion"
entidad = "select.ejemplo"

[dispositivos.timbre]
tipo = "boton"
entidad = "button.ejemplo"

[dispositivos.temperatura_sala]
tipo = "sensor"
entidad = "sensor.ejemplo"

[dispositivos.parlante_sala]
tipo = "parlante"
entidad = "media_player.ejemplo_parlante"

[dispositivos.rutina_noche]
tipo = "automatizacion"
entidad = "automation.ejemplo"

[dispositivos.rutina_fija]
tipo = "automatizacion"
entidad = "automation.ejemplo_fija"
solo_estado = true

[dispositivos.tele]
tipo = "tele"
entidad = "media_player.ejemplo_tele"
"""

_APARATOS_SIN_AUTOMATIZACION = """
[dispositivos.enchufe_sala]
tipo = "interruptor"
entidad = "switch.ejemplo_enchufe"
"""


def _config(
    tmp: Path,
    *,
    proveedor: str = "gemini",
    casa: bool = True,
    luces: bool = False,
    aparatos: str = "",
    busqueda: bool = False,
    encargos: bool = False,
    recordatorios: bool = False,
    lugar: str = "",
) -> Config:
    tmp.mkdir(parents=True, exist_ok=True)
    clave = tmp / "clave"
    clave.write_text("clave-de-prueba-ficticia\n", encoding="utf-8")
    clave.chmod(0o600)
    texto = f"""
[server]
host = "127.0.0.1"
port = 0
data_dir = {str(tmp / "data")!r}
heartbeat_ms = 1000

[budget]
day_limit_usd = "2"
total_limit_usd = "20"
timezone = "{ZONA}"

[live]
provider = "{proveedor}"
"""
    if proveedor == "gemini":
        texto += f"""
[gemini]
key_file = {str(clave)!r}
base_url = "http://127.0.0.1:9"
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
google_search = {str(busqueda).lower()}
{f'place = "{lugar}"' if lugar else ""}
"""
    else:
        texto += f"""
[openai]
key_file = {str(clave)!r}
base_url = "http://127.0.0.1:9"
voice = "luciernaga"
max_seconds = 120
attach_backoff_ms = [0]

[sideband]
settle_ms = 0
max_wait_ms = 0
"""
    if casa:
        texto += f"""
[home_assistant]
url = "http://127.0.0.1:9"
token_file = {str(clave)!r}
control_flag_entity = "{CONTROL}"
timeout_seconds = 5
"""
    if luces:
        texto += "[luces]\n" + "".join(f'{k} = "{v}"\n' for k, v in LUCES.items())
    texto += f"""
[encargos]
enabled = {str(encargos).lower()}

[recordatorios]
enabled = {str(recordatorios).lower()}
{aparatos}
"""
    ruta = tmp / "config.toml"
    ruta.write_text(texto, encoding="utf-8")
    return load_config(ruta)


# --- Cuerpos hacia cada proveedor ---------------------------------------------

_NOTAS = ("2030-01-02: Al dueño le gusta el té.", "La casa tiene dos pisos.")
_LUGAR = "Ciudad, País"

# nombre -> (opciones de la configuración, notas de memoria)
_GEMINI: dict[str, tuple[dict, tuple[str, ...]]] = {
    "todo": (
        dict(luces=True, aparatos=_APARATOS, busqueda=True, encargos=True,
             recordatorios=True, lugar=_LUGAR),
        _NOTAS,
    ),
    "solo_luces": (dict(luces=True), ()),
    "solo_aparatos": (
        dict(aparatos=_APARATOS_SIN_AUTOMATIZACION, encargos=True, recordatorios=True),
        _NOTAS,
    ),
    "casa_sin_luces_ni_aparatos": (dict(encargos=True, lugar=_LUGAR), ()),
    "sin_casa_todo": (
        dict(casa=False, busqueda=True, encargos=True, recordatorios=True, lugar=_LUGAR),
        (),
    ),
    "sin_casa_minimo": (dict(casa=False), ()),
}
_OPENAI: dict[str, dict] = {
    "con_luces": dict(luces=True),
    "sin_luces": {},
    "sin_casa": dict(casa=False),
}

_CORTE = re.compile(r"(?<=[.;:] )|(?<=\n)")


def _partido(valor: object) -> object:
    if isinstance(valor, dict):
        return {clave: _partido(item) for clave, item in valor.items()}
    if isinstance(valor, list):
        return [_partido(item) for item in valor]
    if isinstance(valor, str) and len(valor) > 90:
        partes = [parte for parte in _CORTE.split(valor) if parte]
        assert "".join(partes) == valor
        return {"§texto": partes}
    return valor


def _json(valor: object) -> str:
    return json.dumps(valor, ensure_ascii=False, indent=2) + "\n"


def _cuerpo_gemini(nombre: str) -> Callable[[Path], Awaitable[str]]:
    async def construir(tmp: Path) -> str:
        opciones, notas = _GEMINI[nombre]
        return _json(_partido(interaction_body(_config(tmp, **opciones), list(notas))))

    return construir


def _cuerpo_openai(nombre: str) -> Callable[[Path], Awaitable[str]]:
    async def construir(tmp: Path) -> str:
        config = _config(tmp, proveedor="openai", **_OPENAI[nombre])
        return _json(_partido(session_body(config, "v=0")))

    return construir


# --- Resultados ----------------------------------------------------------------


class _Tabla(dict):
    """Caso -> lo dicho. Un nombre repetido taparía un caso."""

    def __setitem__(self, caso: str, dicho: object) -> None:
        assert caso not in self, caso
        super().__setitem__(caso, dicho)

    def anotar(self, caso: str, ok: bool, frase: str) -> None:
        self[caso] = f"{'bien' if ok else 'error'} | {frase}"


class _Casa:
    """Home Assistant de mentira. `modo` decide qué pasa con cada orden."""

    def __init__(self, estados: dict[str, dict], modo: str = "aplica", queda: dict | None = None) -> None:
        self.estados = {CONTROL: {"state": "on", "attributes": {}}, **estados}
        self.modo = modo
        self.queda = queda
        self.avisos: list[str] = []

    async def read(self, entidad: str, timeout_s: float | None = None) -> dict | None:
        return self.estados.get(entidad)

    def _orden(self, entidad: str, envio) -> bool:
        if envio is not None and self.modo != "falla":
            envio.sent = True
            envio.sin_respuesta = self.modo == "sin_respuesta"
        if self.modo == "aplica" and self.queda is not None:
            self.estados[entidad] = self.queda
        if self.modo == "se_cae":
            self.estados[entidad] = {"state": "unavailable", "attributes": {}}
        return self.modo not in ("falla", "sin_respuesta")

    async def service(self, dominio, servicio, datos, timeout_s=None, envio=None) -> bool:
        return self._orden(datos["entity_id"], envio)

    async def script(self, nombre, datos, timeout_s=None, envio=None) -> dict | None:
        return {"resultado": "listo"} if self._orden(datos["entidad"], envio) else None


def _estado(valor: str, **atributos: object) -> dict:
    return {"state": valor, "attributes": atributos}


_CLIMA = dict(
    hvac_modes=["off", "cool", "heat", "dry", "fan_only", "auto", "heat_cool"],
    fan_modes=["auto", "alto"],
    min_temp=16,
    max_temp=30,
    temperature=22,
)

# (nombre, acción, valor, estado inicial, estado al aplicar la orden)
_Fila = tuple[str, str, "str | None", dict, "dict | None"]


def _filas_de_ordenes() -> list[_Fila]:
    on, off = _estado("on"), _estado("off")
    frio = _estado("cool", **_CLIMA)
    apagado = _estado("off", **_CLIMA)
    abierto, cerrado = _estado("open"), _estado("closed")
    perfil = _estado("normal", options=["normal", "cine"])
    sonando, pausado = _estado("playing", volume_level=0.2), _estado("paused", volume_level=0.2)
    filas: list[_Fila] = [
        ("enchufe_sala", "encender", None, off, on),
        ("enchufe_sala", "apagar", None, on, off),
        ("clima_sala", "encender", None, apagado, frio),
        ("clima_sala", "apagar", None, frio, apagado),
        ("clima_sala", "modo", "heat", frio, _estado("heat", **_CLIMA)),
        ("clima_sala", "temperatura", "24", frio, _estado("cool", **{**_CLIMA, "temperature": 24})),
        ("clima_sala", "ventilador", "alto", frio, _estado("cool", **_CLIMA, fan_mode="alto")),
        ("riego_patio", "abrir", None, cerrado, abierto),
        ("riego_patio", "cerrar", None, abierto, cerrado),
        ("perfil", "elegir", "cine", perfil, _estado("cine", options=["normal", "cine"])),
        ("timbre", "pulsar", None, _estado("unknown"), None),
        ("parlante_sala", "volumen", "40", sonando, _estado("playing", volume_level=0.4)),
        ("parlante_sala", "pausa", None, sonando, pausado),
        ("parlante_sala", "play", None, pausado, sonando),
        ("rutina_noche", "activar", None, off, on),
        ("rutina_noche", "desactivar", None, on, off),
    ]
    for accion in (
        "encender", "apagar", "play", "pausa", "detener", "siguiente", "anterior",
        "silenciar", "activar_sonido", "canal_arriba", "canal_abajo",
        "subir_volumen", "bajar_volumen",
    ):
        filas.append(("tele", accion, None, on, None))
    for accion, valor in (
        ("abrir", "una aplicación"),
        ("youtube", "música tranquila"),
        ("boton", "inicio"),
        ("pantalla", "apagar"),
        ("pantalla", "encender"),
        ("volumen", "30"),
    ):
        filas.append(("tele", accion, valor, on, None))
    for accion, valor in (
        ("encender", None),
        ("apagar", None),
        ("encender", "frío"),
        ("encender", "frío 21"),
        ("encender", "21"),
        ("modo", "calor"),
        ("modo", "seco 24"),
        ("temperatura", "21"),
        ("temperatura", "frío 21"),
        ("ventilador", "alto"),
    ):
        filas.append(("clima_ir", accion, valor, frio, None))
    return filas


def _filas_sin_orden() -> list[_Fila]:
    on, off = _estado("on"), _estado("off")
    frio = _estado("cool", **_CLIMA)
    apagado = _estado("off", **_CLIMA)
    filas: list[_Fila] = []

    def poner(nombre: str, accion: str, valor: str | None, *estados: dict) -> None:
        filas.extend((nombre, accion, valor, estado, None) for estado in estados)

    poner("enchufe_sala", "encender", None, on)
    poner("enchufe_sala", "apagar", None, off)
    poner("enchufe_sala", "estado", None, on, off)
    poner("clima_sala", "encender", None, frio)
    poner("clima_sala", "estado", None, frio, apagado, _estado("heat"))
    poner("clima_sala", "modo", "turbo", frio)
    poner("clima_sala", "ventilador", "turbo", frio)
    poner("clima_sala", "temperatura", None, frio)
    poner("clima_sala", "temperatura", "50", frio)
    poner("clima_ir", "estado", None, frio, apagado, _estado("fan_only"))
    poner("clima_ir", "encender", "turbo", frio)
    poner("clima_ir", "encender", "21", apagado)
    poner("clima_ir", "encender", "frío 50", frio)
    poner("clima_ir", "encender", "frío", _estado("off", hvac_modes=["off", "heat"]))
    poner("clima_ir", "modo", "turbo", frio)
    poner("clima_ir", "modo", "modo", frio)
    poner("clima_ir", "temperatura", "frío", frio)
    poner("clima_ir", "temperatura", "21", apagado)
    poner("clima_ir", "temperatura", "frío 21", _estado("off", hvac_modes=["off", "heat"]))
    poner("clima_ir", "ventilador", "turbo", frio)
    for estado in ("open", "closed", "opening", "closing", "raro"):
        poner("riego_patio", "estado", None, _estado(estado))
    poner("riego_patio", "abrir", None, _estado("open"))
    poner("riego_patio", "cerrar", None, _estado("closed"))
    poner("perfil", "estado", None, _estado("cine"))
    poner("perfil", "elegir", "turbo", _estado("normal", options=["normal"]))
    poner("temperatura_sala", "estado", None, _estado("21.5", unit_of_measurement="°C"), _estado("21.5"))
    for estado in ("playing", "paused", "idle", "off", "on", "buffering"):
        poner("parlante_sala", "estado", None, _estado(estado))
    poner("parlante_sala", "pausa", None, _estado("paused"))
    poner("parlante_sala", "play", None, _estado("playing"))
    poner("parlante_sala", "volumen", "200", _estado("playing"))
    poner("rutina_noche", "estado", None, on, off, _estado("raro"))
    poner("rutina_noche", "activar", None, on)
    poner("rutina_noche", "desactivar", None, off)
    poner("tele", "estado", None, on, off, _estado("unavailable"))
    for accion in ("abrir", "youtube", "boton"):
        poner("tele", accion, " ", on)
    poner("tele", "pantalla", "girar", on)
    poner("tele", "volumen", "200", on)
    poner("enchufe_sala", "volar", None, on)
    poner("inexistente", "estado", None, on)
    poner("clima_ir", "modo", "auto", frio)
    return filas


async def _resultados_dispositivo(tmp: Path) -> str:
    config = _config(tmp, aparatos=_APARATOS)
    devices = config.dispositivos
    tabla = _Tabla()

    async def correr(caso, nombre, accion, valor, casa, *, segundos=3.0, **extra):
        r = await ejecutar(
            casa, nombre, accion, valor, devices=extra.pop("devices", devices),
            confirm_seconds=segundos, state=extra.pop("state", SessionState()), **extra,
        )
        tabla.anotar(caso, r.ok, r.spoken)

    def entidad(nombre: str) -> str:
        return devices[nombre].entidad if nombre in devices else "sensor.ninguno"

    for nombre, accion, valor, antes, despues in _filas_de_ordenes():
        for modo in ("aplica", "no_cambia", "falla", "sin_respuesta", "se_cae"):
            casa = _Casa({entidad(nombre): antes}, modo, despues)
            # La orden que pide confirmar se confirma dos segundos después.
            sesion, reloj = SessionState(), [100.0]
            extra = dict(state=sesion, now=lambda: reloj[0], segundos=3.0)
            if accion in devices[nombre].confirmar:
                await correr(f"{nombre} {accion} {valor} [{modo}] pide", nombre, accion, valor, casa, **extra)
                reloj[0] += 2.0
                extra["confirmado"] = True
            # Solo la orden que sí se aplica espera; las demás vencen al tiro.
            if modo != "aplica":
                extra["segundos"] = 0.0
            await correr(f"{nombre} {accion} {valor} [{modo}]", nombre, accion, valor, casa, **extra)

    for indice, (nombre, accion, valor, antes, _) in enumerate(_filas_sin_orden()):
        casa = _Casa({entidad(nombre): antes})
        await correr(f"{indice:02d} {nombre} {accion} {valor} en {antes['state']}", nombre, accion, valor, casa)

    for nombre, disp in devices.items():
        accion = "pulsar" if disp.tipo == "boton" else "estado"
        caida = _Casa({disp.entidad: _estado("unavailable")})
        await correr(f"no responde: {nombre}", nombre, accion, None, caida)

    # Fuera de `_APARATOS` para no sumar un aparato a los cuerpos.
    puerta = {"puerta_sala": Dispositivo("puerta_sala", "sensor", "binary_sensor.ejemplo")}
    for estado in ("on", "off"):
        casa = _Casa({"binary_sensor.ejemplo": _estado(estado)})
        await correr(f"binario {estado}", "puerta_sala", "estado", None, casa, devices=puerta)

    apagado = _Casa({})
    apagado.estados[CONTROL] = _estado("off")
    await correr("control apagado", "enchufe_sala", "encender", None, apagado)
    await correr("control apagado al pedir confirmación", "clima_sala", "apagar", None, apagado)
    await correr("sin tiempo", "enchufe_sala", "encender", None, _Casa({}), deadline=0.0)
    solo = {"rutina": Dispositivo("rutina_fija", "automatizacion", "automation.fija", opciones={"solo_estado": True})}
    await correr("solo consulta", "rutina", "activar", None, _Casa({}), devices=solo)

    pedidos = [
        ("clima_sala", "temperatura", "24"), ("clima_sala", "temperatura", "50"),
        ("clima_sala", "modo", "turbo"), ("clima_sala", "ventilador", "turbo"),
        ("clima_ir", "temperatura", "21"), ("clima_ir", "modo", "turbo"),
        ("perfil", "elegir", "turbo"), ("parlante_sala", "volumen", "200"),
        ("tele", "pantalla", "girar"), ("tele", "abrir", None),
        ("enchufe_sala", "encender", None), ("clima_ir", "ventilador", "turbo"),
    ]
    for nombre, accion, valor in pedidos:
        con_confirmar = {
            nombre: Dispositivo(
                nombre, devices[nombre].tipo, devices[nombre].entidad,
                confirmar=frozenset({accion}), opciones={"solo_envio": devices[nombre].opciones.get("solo_envio", False)},
            )
        }
        casa = _Casa({devices[nombre].entidad: _estado("cool", **_CLIMA, options=["normal"])})
        await correr(f"al confirmar: {nombre} {accion} {valor}", nombre, accion, valor, casa, devices=con_confirmar)
        casa = _Casa({devices[nombre].entidad: _estado("unavailable")})
        await correr(f"al confirmar sin respuesta: {nombre} {accion} {valor}", nombre, accion, valor, casa, devices=con_confirmar)
    return _json(tabla)


class _Luces:
    def __init__(self, control="on", estado="off", queda="igual", manda=True) -> None:
        self.control, self.estado, self.queda, self.manda = control, estado, queda, manda

    async def get_state(self, entidad: str, timeout_s: float | None = None):
        return self.control if entidad == CONTROL else self.estado

    async def turn(self, entidad: str, on: bool, timeout_s: float | None = None) -> bool:
        if self.queda == "aplica":
            self.estado = "on" if on else "off"
        elif self.queda != "igual":
            self.estado = self.queda
        return self.manda


class _LuzLenta(_Luces):
    def __init__(self, plazo: float) -> None:
        super().__init__()
        self.plazo = plazo

    async def get_state(self, entidad: str, timeout_s: float | None = None):
        if entidad != CONTROL:
            # La respuesta llega cuando el plazo de la orden ya venció.
            while asyncio.get_running_loop().time() <= self.plazo:
                await asyncio.sleep(0.01)
        return await super().get_state(entidad)


async def _resultados_luz(tmp: Path) -> str:
    config = _config(tmp, proveedor="openai", luces=True)
    tabla = _Tabla()

    async def correr(caso, ha, area="living", estado="on", segundos=3.0, **extra):
        r = await aplicar_luz(ha, area, estado, lights=LUCES, confirm_seconds=segundos, **extra)
        tabla.anotar(caso, r.ok, r.spoken)

    for area in LUCES:
        for estado, antes in (("on", "off"), ("off", "on")):
            await correr(f"{area} {estado}", _Luces(estado=antes, queda="aplica"), area, estado)
            await correr(f"{area} ya {estado}", _Luces(estado=estado), area, estado)
        await correr(f"{area} no responde", _Luces(estado="unavailable"), area)
    await correr("no permitida", _Luces(), area="desvan")
    await correr("control apagado", _Luces(control="off"))
    await correr("casa sin lectura", object())
    await correr("no la manda", _Luces(manda=False))
    await correr("sin confirmar", _Luces(), segundos=0.0)
    await correr("se cae al mandar", _Luces(queda="unavailable"))
    plazo = asyncio.get_running_loop().time() + 0.5
    await correr("sin tiempo para mandar", _LuzLenta(plazo), deadline=plazo)

    dichos: list[str] = []

    class Socket:
        async def send_json(self, mensaje: dict) -> None:
            dichos.append(mensaje["content"])

    casos = {
        "openai sin pedido": "",
        "openai no es de luz": "cuéntame algo",
        "openai pedido": "prende la luz del living",
    }
    for caso, pedido in casos.items():
        await _handle(Socket(), _Luces(queda="aplica"), pedido, "d1", CONTROL, config)
        tabla[caso] = dichos[-1]
    return _json(tabla)


def _herramientas(config: Config, *, encargos=None, recordatorios=None, casa=None) -> Herramientas:
    # Como en el servidor: con memoria local las notas van a `data_dir`.
    notas = (
        MemoriaLocal(config.data_dir, timezone=ZONA, clock=lambda: AHORA)
        if config.memoria_local else casa
    )
    memoria = MemoriaCasa(
        home_assistant=lambda: notas,
        memoria=lambda: None,
        preparador=lambda: None,
        # Sin tareas de reintento: aquí solo importa la frase.
        detenido=lambda: True,
    )
    return Herramientas(
        lambda: config,
        encargos=lambda: encargos,
        recordatorios=lambda: recordatorios,
        memoria_casa=memoria,
        casa=lambda: casa,
        permitido=lambda _slot: True,
    )


async def _llamar(
    herramientas: Herramientas, tabla: _Tabla, caso: str, nombre: str, argumentos: dict,
    *, call_id: str = "c1",
) -> None:
    slot = _Slot(device="tablet", token_sha256="x", started=0.0, session_id="sess-1")
    respuesta = await herramientas.ejecutar(slot, call_id, nombre, argumentos)
    cuerpo = json.loads(respuesta.text)
    tabla.anotar(caso, not cuerpo["is_error"], cuerpo["result"])


async def _resultados_despacho(tmp: Path) -> str:
    """Rechazos que dice la tabla de herramientas antes de tocar nada."""
    tabla = _Tabla()
    con = _herramientas(_config(tmp / "con", luces=True, aparatos=_APARATOS), casa=_Casa({}))
    sin = _herramientas(_config(tmp / "sin", casa=False))
    await _llamar(con, tabla, "herramienta desconocida", "inventada", {})
    await _llamar(con, tabla, "luz no permitida", "luz", {"area": "desvan", "estado": "on"})
    await _llamar(con, tabla, "luz con argumentos de más", "luz", {"area": "living"})
    await _llamar(con, tabla, "dispositivo argumentos de más", "dispositivo", {"otra": 1})
    await _llamar(con, tabla, "dispositivo tipos malos", "dispositivo", {"nombre": 1, "accion": "estado"})
    await _llamar(con, tabla, "dispositivo fuera de lista", "dispositivo", {"nombre": "x", "accion": "estado"})
    # Sin casa la memoria sigue: `olvidar` borra lo que `recordar` acaba de guardar.
    for nombre in ("luz", "recordar", "olvidar", "encargar", "crear_recordatorio"):
        await _llamar(sin, tabla, f"sin {nombre}", nombre, {"texto": "algo"})
    return _json(tabla)


class _Notas:
    """`responde` es el resultado del POST enviado; `aplica`, cuándo se ve el cambio."""

    def __init__(
        self, notas: list[str] | None, *, manda: bool = True, responde: bool = True,
        aplica: str = "ya",
    ) -> None:
        self.notas, self.manda, self.responde, self.aplica = notas, manda, responde, aplica
        self.pendiente: Callable[[], None] | None = None

    async def memoria(self, timeout_s=None):
        # La confirmación lee con 0,5 s o menos; la relectura final, con más.
        if self.pendiente is not None and timeout_s > 0.5:
            self.pendiente()
            self.pendiente = None
        return None if self.notas is None else list(self.notas)

    async def memoria_script(self, script, texto, *, timeout_s, envio):
        if not self.manda:
            return False
        envio.sent = True

        def cambiar() -> None:
            if script == "asistente_recordar":
                self.notas.append(f"2030-03-13: {texto}")
            else:
                self.notas.remove(texto)

        if self.aplica == "ya":
            cambiar()
        elif self.aplica == "tarde":
            self.pendiente = cambiar
        return self.responde


async def _resultados_memoria(tmp: Path) -> str:
    config = _config(tmp)
    tabla = _Tabla()
    base = ["2030-01-02: té verde en la tarde", "2030-01-03: té negro en la mañana", "riego los lunes"]
    casos = [
        ("recordar", "recordar", {"texto": "La cena es a las ocho"}, _Notas([])),
        ("recordar secreto", "recordar", {"texto": "la clave es 1234"}, _Notas([])),
        ("recordar largo", "recordar", {"texto": "a" * 201}, _Notas([])),
        ("recordar mal pedido", "recordar", {"otra": "x"}, _Notas([])),
        ("recordar no sale", "recordar", {"texto": "nota"}, _Notas([], manda=False)),
        ("olvidar", "olvidar", {"texto": "riego"}, _Notas(list(base))),
        ("olvidar varias", "olvidar", {"texto": "en la"}, _Notas(list(base))),
        ("olvidar ninguna", "olvidar", {"texto": "piscina"}, _Notas(list(base))),
        ("olvidar muy corto", "olvidar", {"texto": "a"}, _Notas(list(base))),
        ("olvidar mal pedido", "olvidar", {"otra": "x"}, _Notas(list(base))),
        ("olvidar no sale", "olvidar", {"texto": "riego"}, _Notas(list(base), manda=False)),
    ]
    # El POST sale y no responde, o responde y la confirmación no ve el cambio.
    dudas = {
        "sin respuesta, se ve al releer": dict(responde=False),
        "sin respuesta, no se ve": dict(responde=False, aplica="nunca"),
        "no se ve a tiempo, aparece al releer": dict(aplica="tarde"),
        "no se ve": dict(aplica="nunca"),
    }
    for duda, modo in dudas.items():
        casos.append((f"recordar {duda}", "recordar", {"texto": "nota"}, _Notas([], **modo)))
        casos.append((f"olvidar {duda}", "olvidar", {"texto": "riego"}, _Notas(list(base), **modo)))
    for caso, nombre, argumentos, casa in casos:
        await _llamar(_herramientas(config, casa=casa), tabla, caso, nombre, argumentos)
    return _json(tabla)


class _Roto:
    """Almacén que solo falla, para las frases de cada excepción."""

    def __init__(self, error: Exception) -> None:
        self.error = error

    def __getattr__(self, _nombre: str):
        def fallar(*_args, **_kwargs):
            raise self.error

        return fallar


async def _resultados_encargos(tmp: Path) -> str:
    config = _config(tmp, encargos=True)
    tabla = _Tabla()
    reloj = [AHORA]
    numeros = itertools.count(1)

    def almacen(nombre: str, **extra) -> Encargos:
        return Encargos(
            tmp / nombre, clock=lambda: reloj[0], monotonic=lambda: 0.0, timezone=ZONA,
            espera_s=0.0, id_factory=lambda: f"e{next(numeros)}", **extra,
        )

    async def llamar(store, caso, nombre, argumentos, call_id="c1"):
        await _llamar(_herramientas(config, encargos=store), tabla, caso, nombre, argumentos, call_id=call_id)

    vacio = almacen("vacio")
    await llamar(vacio, "consultar vacío sin computador", "consultar_encargos", {})
    vacio.tomar()
    await llamar(vacio, "consultar vacío", "consultar_encargos", {})

    pedido = {"texto": "ordena las fotos del viaje y arma un álbum compartido"}
    estados = {
        "en espera": [], "tomado": [], "trabajando": ["trabajando"], "espera ok": ["espera_ok"],
        "listo": ["listo"], "fallido": ["fallido"], "dudoso": ["fallido"], "cancelado": [],
    }
    for caso, reportes in estados.items():
        store = almacen(f"rep_{caso}")
        await llamar(store, f"{caso}: nuevo", "encargar", pedido)
        ident = store.consultar()["activos"][0]["id"]
        if caso not in ("en espera", "cancelado"):
            store.tomar()
        for reporte in reportes:
            store.reportar(ident, reporte, resumen="Quedó\tun resumen de prueba", dudoso=caso == "dudoso")
        if caso == "cancelado":
            await llamar(store, f"{caso}: cancelar", "cancelar_encargo", {"id": ident}, "c2")
            tabla[f"{caso}: resumen guardado"] = store.obtener(ident)["resumen"]
        await llamar(store, f"{caso}: repetido", "encargar", pedido)
        await llamar(store, f"{caso}: consultar", "consultar_encargos", {})

    tomado = almacen("tomado")
    await llamar(tomado, "cancelar tomado: nuevo", "encargar", pedido)
    ident = tomado.tomar()["id"]
    await llamar(tomado, "cancelar tomado", "cancelar_encargo", {"id": ident}, "c2")
    tabla["cancelar tomado: resumen guardado"] = tomado.obtener(ident)["resumen"]

    vence = almacen("vence", tomar_timeout_s=10.0, intentos_max=2)
    await llamar(vence, "puente mudo: nuevo", "encargar", pedido)
    for intento in (1, 2):
        ident = vence.tomar()["id"]
        reloj[0] += 11.0
        tabla[f"puente mudo {intento}: resumen guardado"] = vence.obtener(ident)["resumen"]
        await llamar(vence, f"puente mudo {intento}: consultar", "consultar_encargos", {})
    reloj[0] = AHORA

    viejo = almacen("viejo")
    await llamar(viejo, "sin noticias: nuevo", "encargar", {"texto": "algo corto"})
    viejo.tomar()
    viejo.reportar(viejo.consultar()["activos"][0]["id"], "trabajando")
    reloj[0] += 25 * 3600.0
    await llamar(viejo, "sin noticias", "consultar_encargos", {})
    reloj[0] = AHORA

    lleno = almacen("lleno", activos=1)
    await llamar(lleno, "límite activos: primero", "encargar", {"texto": "primero"})
    await llamar(lleno, "límite activos", "encargar", {"texto": "segundo"}, "c2")
    diario = almacen("diario", por_dia=1)
    await llamar(diario, "límite diario: primero", "encargar", {"texto": "primero"})
    await llamar(diario, "límite diario", "encargar", {"texto": "segundo"}, "c2")
    await llamar(diario, "texto corto", "encargar", {"texto": "a"}, "c3")

    listo = almacen("terminado")
    await llamar(listo, "cancelar terminado: nuevo", "encargar", pedido)
    ident = listo.tomar()["id"]
    listo.reportar(ident, "listo")
    await llamar(listo, "cancelar terminado", "cancelar_encargo", {"id": ident}, "c2")

    for caso, error in (
        ("no existe", NoExiste()), ("cambio inválido", EstadoInvalido()),
        ("ilegible", Corrupto()),
    ):
        await llamar(_Roto(error), caso, "cancelar_encargo", {"id": "e0"})
    for nombre, argumentos in (
        ("encargar", pedido), ("consultar_encargos", {}), ("cancelar_encargo", {"id": "e0"}),
    ):
        await llamar(_Roto(OSError()), f"sin disco: {nombre}", nombre, argumentos)
    return _json(tabla)


async def _resultados_recordatorios(tmp: Path) -> str:
    config = _config(tmp, recordatorios=True)
    tabla = _Tabla()
    reloj = [AHORA]
    numeros = itertools.count(1)

    def almacen(nombre: str, **extra) -> Recordatorios:
        return Recordatorios(
            tmp / nombre, clock=lambda: reloj[0], timezone=ZONA,
            id_factory=lambda: f"r{next(numeros)}", **extra,
        )

    async def llamar(store, caso, nombre, argumentos):
        await _llamar(_herramientas(config, recordatorios=store), tabla, caso, nombre, argumentos)

    crear = "crear_recordatorio"
    cancelar = "cancelar_recordatorio"
    consultar = "consultar_recordatorios"

    store = almacen("base")
    await llamar(store, "consultar vacío", consultar, {})
    for tipo in ("recordatorio", "alarma", "temporizador"):
        argumentos = {"tipo": tipo, "en_minutos": 5}
        await llamar(store, f"crear {tipo}", crear, argumentos)
        await llamar(store, f"repetir {tipo}", crear, argumentos)
    await llamar(store, "consultar con títulos por defecto", consultar, {})

    errores = {
        "tipo": {"tipo": "cita", "en_minutos": 1},
        "texto vacío": {"tipo": "alarma", "texto": " ", "en_minutos": 1},
        "día desconocido": {"tipo": "alarma", "dia": "ayer", "hora": "09:00"},
        "día con minutos": {"tipo": "alarma", "dia": "hoy", "en_minutos": 1},
        "minutos con hora": {"tipo": "alarma", "en_minutos": 1, "hora": "09:00"},
        "minutos fuera": {"tipo": "alarma", "en_minutos": 0},
        "sin hora": {"tipo": "alarma"},
        "día con fecha": {"tipo": "alarma", "dia": "hoy", "hora": "11:00", "fecha": "2030-04-01"},
        "día con repetición": {"tipo": "alarma", "dia": "hoy", "hora": "11:00", "repeticion": "diaria"},
        "hora sin formato": {"tipo": "alarma", "hora": "nueve"},
        "hora ambigua fuera": {"tipo": "alarma", "hora": "13:00", "ambigua": True},
        "hora fuera": {"tipo": "alarma", "hora": "25:00"},
        "minuto fuera": {"tipo": "alarma", "hora": "09:70"},
        "repetición desconocida": {"tipo": "alarma", "hora": "09:00", "repeticion": "mensual"},
        "días sin lista": {"tipo": "alarma", "hora": "09:00", "repeticion": "dias"},
        "días vacíos": {"tipo": "alarma", "hora": "09:00", "dias": []},
        "días fuera": {"tipo": "alarma", "hora": "09:00", "dias": [9]},
        "días sin repetición por días": {"tipo": "alarma", "hora": "09:00", "dias": [1], "repeticion": "diaria"},
        "fecha con repetición": {"tipo": "alarma", "hora": "09:00", "fecha": "2030-04-01", "repeticion": "diaria"},
        "fecha sin formato": {"tipo": "alarma", "hora": "09:00", "fecha": "pronto"},
        "fecha que no existe": {"tipo": "alarma", "hora": "09:00", "fecha": "2030-02-30"},
        "fecha corta que no existe": {"tipo": "alarma", "hora": "09:00", "fecha": "02-30"},
        "fecha lejana": {"tipo": "alarma", "hora": "09:00", "fecha": "2032-01-01"},
        "fecha pasada": {"tipo": "alarma", "hora": "09:00", "fecha": "2030-01-01"},
        "hora pasada": {"tipo": "alarma", "hora": "09:00", "fecha": "2030-03-13"},
    }
    for caso, argumentos in errores.items():
        await llamar(almacen(f"error_{caso}"), caso, crear, argumentos)

    corto = almacen("corto", texto_max=config.recordatorios_texto_max, max_activos=1)
    largo = "a" * (config.recordatorios_texto_max + 1)
    await llamar(corto, "texto largo", crear, {"tipo": "alarma", "texto": largo, "en_minutos": 1})
    await llamar(corto, "límite: primero", crear, {"tipo": "alarma", "en_minutos": 1})
    await llamar(corto, "límite", crear, {"tipo": "alarma", "en_minutos": 2})

    varios = almacen("varios")
    for indice, hora in enumerate(("11:00", "12:00")):
        await llamar(varios, f"té {indice}", crear, {"tipo": "alarma", "texto": f"té {indice}", "hora": hora})
    await llamar(varios, "cancelar ambiguo", cancelar, {"texto": "té"})
    await llamar(varios, "cancelar hora sin nada", cancelar, {"hora": "07:00"})
    await llamar(varios, "cancelar texto sin nada", cancelar, {"texto": "Yoga"})
    await llamar(varios, "cancelar id sin nada", cancelar, {"id": "zz"})
    await llamar(varios, "cancelar sin criterio", cancelar, {"ambigua": True})
    await llamar(varios, "cancelar hora mala", cancelar, {"hora": "99:00"})
    await llamar(varios, "cancelar por hora", cancelar, {"hora": "11:00"})
    await llamar(almacen("nada"), "cancelar hora con todo vacío", cancelar, {"hora": "07:00"})

    for tipo in ("temporizador", "alarma"):
        agotado = almacen(f"agotado_{tipo}")
        reloj[0] = AHORA
        await llamar(agotado, f"agotado {tipo}: crear", crear, {"tipo": tipo, "texto": "pan", "en_minutos": 1})
        ident = agotado.consultar()[0]["id"]
        for indice in range(6):
            await llamar(
                agotado, f"agotado {tipo}: otra {indice}", crear,
                {"tipo": "alarma", "texto": f"otra {indice}", "en_minutos": 100 + indice},
            )
        aviso = agotado.avisos(now=AHORA + 60)[0]
        agotado.confirmar(aviso["ocurrencia"], envio=aviso.get("envio"), now=AHORA + 60)
        # Lo que sonó 10 minutos sin que nadie lo apague queda agotado.
        reloj[0] = AHORA + 60 + 601
        await llamar(agotado, f"cancelar agotado {tipo}", cancelar, {"id": ident})
    reloj[0] = AHORA

    muchos = almacen("muchos")
    for indice in range(12):
        muchos.crear("recordatorio", texto=f"cosa {indice}", en_minutos=10 + indice)
    await llamar(muchos, "consultar más de diez", consultar, {})

    for nombre, argumentos in (
        (crear, {"tipo": "alarma", "en_minutos": 1}), (consultar, {}), (cancelar, {"id": "r0"}),
    ):
        await llamar(_Roto(OSError()), f"sin disco: {nombre}", nombre, argumentos)
    return _json(tabla)


class _Vigente:
    def vigente(self, _aviso: dict) -> bool:
        return True

    def confirmar(self, *_args, **_kwargs) -> None:
        pass


class _Telefono:
    def __init__(self) -> None:
        self.mensajes: list[str] = []

    async def aviso_recordatorio(self, mensaje: str, **_kwargs) -> bool:
        self.mensajes.append(mensaje)
        return True


async def _avisos_y_fechas(tmp: Path) -> str:
    config = _config(tmp, recordatorios=True)
    tabla = _Tabla()
    telefono = _Telefono()
    avisos = Avisos(config, _Vigente, lambda: telefono)
    base = {"ocurrencia": "r1:1", "vencimiento": int(AHORA), "tipo": "alarma", "texto": "pan"}
    casos = {
        "aviso": base,
        "aviso atrasado": {**base, "atrasado": True},
        "aviso sin tipo ni texto": {"ocurrencia": "r1:1", "vencimiento": int(AHORA)},
        "perdido uno": {"perdido": True, "perdido_id": "p1", "cuantos": 1, "texto": "pan"},
        "perdido varios": {"perdido": True, "perdido_id": "p1", "cuantos": 3, "texto": "pan"},
        "perdido sin texto": {"perdido": True, "perdido_id": "p1"},
    }
    for caso, aviso in casos.items():
        await avisos.enviar(aviso)
        tabla[caso] = telefono.mensajes[-1]

    # Hoy, mañana, los siete días de la semana y los doce meses.
    fechas = [datetime(2030, 3, dia, 9, 5, tzinfo=TZ) for dia in range(13, 22)]
    fechas += [datetime(2030, mes, 1, 0, 0, tzinfo=TZ) for mes in range(4, 13)]
    fechas += [datetime(2031, mes, 1, 23, 59, tzinfo=TZ) for mes in range(1, 4)]
    for fecha in fechas:
        tabla[fecha.strftime("%Y-%m-%d %H:%M")] = describir(fecha.timestamp(), AHORA, TZ)
    return _json(tabla)


# --- La prueba -------------------------------------------------------------------

CASOS: dict[str, Callable[[Path], Awaitable[str]]] = {
    **{f"cuerpo_gemini_{nombre}": _cuerpo_gemini(nombre) for nombre in _GEMINI},
    **{f"cuerpo_openai_{nombre}": _cuerpo_openai(nombre) for nombre in _OPENAI},
    "resultados_dispositivo": _resultados_dispositivo,
    "resultados_luz": _resultados_luz,
    "resultados_despacho": _resultados_despacho,
    "resultados_memoria": _resultados_memoria,
    "resultados_encargos": _resultados_encargos,
    "resultados_recordatorios": _resultados_recordatorios,
    "avisos_y_fechas": _avisos_y_fechas,
}


@pytest.mark.parametrize("nombre", CASOS)
async def test_dice_lo_mismo_que_la_dorada(tmp_path: Path, nombre: str) -> None:
    esperado = (DATOS / f"{nombre}.json").read_text(encoding="utf-8")
    assert await CASOS[nombre](tmp_path) == esperado


def test_no_sobran_archivos_dorados() -> None:
    assert sorted(ruta.name for ruta in DATOS.iterdir()) == sorted(f"{nombre}.json" for nombre in CASOS)


async def _escribir() -> None:
    DATOS.mkdir(exist_ok=True)
    for nombre, construir in CASOS.items():
        with tempfile.TemporaryDirectory() as tmp:
            (DATOS / f"{nombre}.json").write_text(await construir(Path(tmp)), encoding="utf-8")


if __name__ == "__main__":
    if sys.argv[1:] != ["--escribir"]:
        sys.exit("uso: uv run python tests/test_idioma_dorado.py --escribir")
    asyncio.run(_escribir())
