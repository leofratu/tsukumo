"""Cada camino que dice una frase de encargos, recordatorios o el despacho.

Lo usan las pruebas de idioma: en `es` se comparan byte a byte y con el idioma de
juguete no puede quedar español.
"""

from __future__ import annotations

import asyncio
import itertools
from datetime import datetime
from pathlib import Path
from unittest.mock import patch
from zoneinfo import ZoneInfo

from nucleo import encargos as enc
from nucleo import recordatorios as rec
from nucleo.herramientas import Herramientas
from nucleo.server import _Slot
from test_idioma_dorado import _APARATOS, _config, _herramientas, _Casa, _Roto

# Miércoles 2031-01-15 12:00 UTC.
AHORA = int(datetime(2031, 1, 15, 12, 0, tzinfo=ZoneInfo("UTC")).timestamp())


def _dicho(llamada) -> str:
    try:
        llamada()
    except (enc.EncargosError, rec.RecordatoriosError) as exc:
        return str(exc)
    raise AssertionError("no falló")


def almacen_encargos(tmp: Path, **extra) -> enc.Encargos:
    numeros = itertools.count(1)
    extra.setdefault("id_factory", lambda: f"e{next(numeros)}")
    return enc.Encargos(tmp, clock=lambda: AHORA, espera_s=0.0, **extra)


def de_encargos(tmp: Path) -> list[str]:
    """Los errores del almacén, los resúmenes que guarda y las instrucciones."""
    store = almacen_encargos(tmp / "a", activos=1, tomar_timeout_s=10.0, intentos_max=2)
    store.encargar("algo")
    dicho = [
        _dicho(lambda: store.encargar("otro")),
        _dicho(lambda: store.reportar("e1", "x")),
        _dicho(lambda: store.reportar("e1", "listo", reportante="x")),
        _dicho(lambda: store.reportar("e1", "listo", dudoso="x")),
        _dicho(lambda: store.reportar("e1", "listo", resumen=1)),
        _dicho(lambda: store.reportar("e1", "listo", resumen="a" * 501)),
        _dicho(lambda: store.reportar("e1", "listo", orca_session_id=1)),
        _dicho(lambda: store.reportar("e1", "listo", resumen="\ud800")),
        _dicho(lambda: store.reportar("x", "listo")),
        _dicho(lambda: store.reportar("e1", "listo", intento=7)),
        _dicho(lambda: store.reportar("e1", "trabajando")),
        _dicho(lambda: store.cancelar("x")),
        _dicho(lambda: store.obtener("x")),
        _dicho(lambda: store.estado_puente("x")),
        _dicho(lambda: store.encargar(1)),
        _dicho(lambda: store.encargar("\ud800")),
        _dicho(lambda: store.encargar("a")),
    ]
    store.tomar(AHORA)
    dicho.append(store.obtener("e1", now=AHORA + 11)["resumen"])
    store.tomar(AHORA + 12)
    dicho.append(store.obtener("e1", now=AHORA + 23)["resumen"])
    store.reportar("e1", "listo")
    dicho.append(_dicho(lambda: store.reportar("e1", "espera_ok")))
    dicho.append(_dicho(lambda: store.cancelar("e1")))
    store.reportar("e1", "listo", resumen="")

    diario = almacen_encargos(tmp / "b", por_dia=1)
    diario.encargar("uno")
    dicho.append(_dicho(lambda: diario.encargar("dos")))
    dicho.append(diario.cancelar("e1")["resumen"])
    tomado = almacen_encargos(tmp / "c")
    tomado.encargar("uno")
    tomado.tomar()
    dicho.append(tomado.cancelar("e1")["resumen"])

    fijo = almacen_encargos(tmp / "d", id_factory=lambda: "e1")
    fijo.encargar("uno")
    dicho.append(_dicho(lambda: fijo.encargar("dos")))
    (tmp / "d" / enc.ARCHIVO).write_text("{", encoding="utf-8")
    dicho.append(_dicho(fijo.consultar))
    (tmp / "d" / enc.ARCHIVO).write_text("[]", encoding="utf-8")
    dicho.append(_dicho(fijo.consultar))
    (tmp / "d" / enc.ARCHIVO).write_text('{"encargos":[1]}', encoding="utf-8")
    dicho.append(_dicho(fijo.consultar))
    for luces, casa in ((True, True), (False, True), (True, False)):
        dicho.append(enc.instrucciones(luces, casa))
    return dicho


def de_recordatorios(tmp: Path) -> list[str]:
    """Los errores del almacén que la voz dice tal cual."""
    store = rec.Recordatorios(tmp / "r", clock=lambda: AHORA, timezone="UTC")

    def crear(**extra):
        return lambda: store.crear("alarma", **extra)

    dicho = [
        _dicho(crear(dia="ayer")),
        _dicho(crear(dia="hoy", en_minutos=1)),
        _dicho(crear(ambigua="x")),
        _dicho(crear(en_minutos=1, hora="10:00")),
        _dicho(crear(en_minutos=0)),
        _dicho(crear()),
        _dicho(crear(hora="10:00", dia="hoy", fecha="02-01")),
        _dicho(crear(hora="10:00", dia="hoy", repeticion="diaria")),
        _dicho(crear(hora="10:00", fecha="02-01", repeticion="diaria")),
        _dicho(lambda: store.cancelar(id="x", ambigua="x")),
        _dicho(lambda: store.cancelar(id="x")),
        _dicho(store.cancelar),
        _dicho(lambda: store.cancelar(texto="nada")),
        _dicho(lambda: store.cancelar(hora="09:00")),
    ]
    store.crear("alarma", texto="pan", hora="18:30")
    dicho.append(_dicho(lambda: store.cancelar(hora="09:00")))
    # Por la herramienta: la frase de la excepción con mayúscula y punto.
    voz = _herramientas(_config(tmp / "v", recordatorios=True), recordatorios=store)
    for nombre, argumentos in (
        ("cancelar_recordatorio", {"hora": "09:00"}),
        ("crear_recordatorio", {"tipo": "alarma"}),
    ):
        dicho.append(voz._run_recordatorio_tool(nombre, argumentos)["result"])
    return dicho


class _Almacen:
    """Recordatorios de mentira: devuelve lo que la frase necesita."""

    def __init__(self, **respuestas) -> None:
        self.respuestas = respuestas

    def __getattr__(self, nombre: str):
        return lambda *_args, **_kwargs: self.respuestas[nombre]


def _item(tipo: str = "alarma", **extra) -> dict:
    return {"id": "r1", "tipo": tipo, "texto": "pan", "proxima_texto": "P", "cuando": "C", **extra}


def de_despacho(tmp: Path) -> list[str]:
    """Las frases de `herramientas.py`, con almacenes que fuerzan cada rama."""
    config = _config(tmp, luces=True, aparatos=_APARATOS, encargos=True, recordatorios=True)
    dicho: list[str] = []

    def herramientas(**extra) -> Herramientas:
        return _herramientas(config, casa=_Casa({}), **extra)

    def recordatorios(nombre: str, argumentos: dict, **respuestas) -> None:
        store = _Almacen(**respuestas)
        dicho.append(
            herramientas(recordatorios=store)._run_recordatorio_tool(nombre, argumentos)["result"]
        )

    recordatorios("crear_recordatorio", {}, crear=(_item(), True))
    recordatorios("crear_recordatorio", {}, crear=(_item(), False))
    recordatorios("consultar_recordatorios", {}, consultar=[])
    recordatorios("consultar_recordatorios", {}, consultar=[_item()])
    recordatorios("consultar_recordatorios", {}, consultar=[_item()] * 11)
    for tipo in ("temporizador", "alarma", "recordatorio"):
        recordatorios("cancelar_recordatorio", {"id": "r1"}, cancelar=_item(tipo, agotada=True))
        recordatorios("cancelar_recordatorio", {"id": "r1"}, cancelar=_item(tipo))
    otras = [_item(t) for t in ("temporizador", "alarma", "recordatorio")] * 2
    recordatorios(
        "cancelar_recordatorio", {"texto": "pan"},
        cancelar=_item(agotada=True, otras_activas=otras),
    )
    for error in (
        rec.NecesitaPrecision([_item(), _item()]), rec.TipoInvalido(), rec.TextoInvalido(),
        rec.LimiteActivos(), OSError(),
    ):
        for nombre in ("crear_recordatorio", "consultar_recordatorios", "cancelar_recordatorio"):
            store = _Roto(error)
            dicho.append(
                herramientas(recordatorios=store)._run_recordatorio_tool(nombre, {"id": "r1"})["result"]
            )

    slot = _Slot(device="tablet", token_sha256="x", started=0.0, session_id="s")
    servicio = herramientas()
    for error in (
        enc.NoExiste(), enc.LimiteDiario(), enc.LimiteActivos(), enc.TextoInvalido(),
        enc.TransicionInvalida(), enc.EstadoInvalido(), enc.IntentoInvalido(),
        enc.ResumenInvalido(), enc.Corrupto(), OSError(),
    ):
        for nombre in ("encargar", "consultar_encargos", "cancelar_encargo"):
            roto = herramientas(encargos=_Roto(error))
            dicho.append(roto._run_encargo_tool(slot, nombre, {}, "c")["result"])
    base = {"id": "e1", "texto": "uno dos", "actualizado": AHORA, "resumen": "R"}
    for estado in ("en_espera", "tomado", "trabajando", "espera_ok", "listo", "fallido", "cancelado"):
        dicho.append(servicio._texto_repetido({**base, "estado": estado}))
        dicho.append(servicio._linea_encargo({**base, "estado": estado}))
    dicho.append(servicio._texto_repetido({**base, "estado": "fallido", "dudoso": True}))
    dicho.append(servicio._linea_encargo({**base, "estado": "listo", "sin_noticias": True, "texto": ""}))
    dicho.append(servicio._texto_encargos({}))
    linea = {**base, "estado": "listo"}
    dicho.append(
        servicio._texto_encargos(
            {"activos": [linea, linea], "terminados": [linea, linea], "puente_disponible": True}
        )
    )
    dicho.append(servicio._texto_encargos({"terminados": [linea], "puente_disponible": True}))
    for creado, intento in ((True, 0), (False, 1)):
        store = _Almacen(
            encargar=({**base, "estado": "en_espera"}, creado),
            cancelar={**base, "intento": intento},
        )
        con = herramientas(encargos=store)
        dicho.append(con._run_encargo_tool(slot, "encargar", {}, "c")["result"])
        dicho.append(con._run_encargo_tool(slot, "cancelar_encargo", {}, "c")["result"])
    dicho.extend(asyncio.run(_despachados(servicio, herramientas, slot)))
    return dicho


async def _despachados(servicio: Herramientas, herramientas, slot) -> list[str]:
    loop = asyncio.get_running_loop()
    sin = herramientas()
    dicho = [
        (await servicio._run_tool_inner(slot, "inventada", {}, loop))["result"],
        (await sin._run_encargo_tool_async(slot, "encargar", {}, "c"))["result"],
        (await sin._run_recordatorio_tool_async("crear_recordatorio", {}))["result"],
        sin._run_recordatorio_tool("crear_recordatorio", {})["result"],
        sin._run_encargo_tool(slot, "encargar", {}, "c")["result"],
        (await servicio._run_luz(slot, {"area": "desvan", "estado": "on"}, loop))["result"],
        (await servicio._run_luz(slot, {}, loop))["result"],
    ]
    pedido = {"nombre": next(iter(servicio.config.dispositivos)), "accion": "estado"}
    for argumentos in ({"otra": 1}, {"nombre": 1}, {"nombre": "x", "accion": "estado"}):
        dicho.append((await servicio._run_dispositivo(slot, argumentos, loop))["result"])
    dicho.append((await servicio._run_dispositivo(slot, pedido, loop, loop.time() - 1))["result"])
    # Sin plazo: ni siquiera empieza.
    con = herramientas(encargos=_Roto(OSError()), recordatorios=_Roto(OSError()))
    for nombre in ("encargar", "consultar_encargos", "cancelar_encargo"):
        resultado = await con._run_encargo_tool_async(slot, nombre, {}, "c", loop.time() - 1)
        dicho.append(resultado["result"])
    for nombre in ("crear_recordatorio", "consultar_recordatorios", "cancelar_recordatorio"):
        resultado = await con._run_recordatorio_tool_async(nombre, {}, loop.time() - 1)
        dicho.append(resultado["result"])

    async def sin_terminar(*_args):
        return "no_termino", None

    with patch("nucleo.herramientas._ejecutar_con_candado", sin_terminar):
        for nombre in ("encargar", "consultar_encargos", "cancelar_encargo"):
            dicho.append((await con._run_encargo_tool_async(slot, nombre, {}, "c"))["result"])
        for nombre in ("crear_recordatorio", "consultar_recordatorios", "cancelar_recordatorio"):
            dicho.append((await con._run_recordatorio_tool_async(nombre, {}))["result"])
    return dicho
