"""Las herramientas de la casa, sin proveedor de voz: cada uno las traduce a la suya."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass
from typing import TYPE_CHECKING

from . import recordatorios
from .dispositivos import _TIPOS, Dispositivo, acciones_de
from .asistente import actual
from .idiomas import textos
from .tipos.tele import altavoces_de

if TYPE_CHECKING:
    from .config import Config


@dataclass(frozen=True)
class Herramienta:
    nombre: str
    descripcion: str
    parametros: dict  # esquema JSON de los argumentos


@dataclass(frozen=True)
class Frases:
    """Lo que el modelo lee de cada herramienta."""

    luz: str
    luz_area: str
    luz_estado: str
    dispositivo: str
    dispositivo_solo_estado: str
    dispositivo_solo_envio: str
    dispositivo_automatizaciones: str
    dispositivo_altavoces: str
    dispositivo_nota_confirmado: str
    dispositivo_nombre: str
    dispositivo_accion: str
    dispositivo_valor: str
    dispositivo_confirmado: str
    encargar: str  # hueco: {ajeno}
    encargar_ajeno_sin_casa: str
    encargar_ajeno_con_luces: str
    encargar_ajeno_sin_luces: str
    encargar_texto: str
    consultar_encargos: str
    cancelar_encargo: str
    cancelar_encargo_id: str
    crear_recordatorio: str
    crear_recordatorio_texto: str
    crear_recordatorio_en_minutos: str  # hueco: {maximo}
    crear_recordatorio_hora: str
    crear_recordatorio_dia: str
    crear_recordatorio_fecha: str
    crear_recordatorio_ambigua: str
    crear_recordatorio_dias: str
    consultar_recordatorios: str
    cancelar_recordatorio: str
    cancelar_recordatorio_id: str
    cancelar_recordatorio_texto: str
    cancelar_recordatorio_hora: str
    cancelar_recordatorio_ambigua: str
    terminar_conversacion: str
    no_es_para_mi: str
    recordar_casa: str
    recordar_sin_casa: str
    recordar_texto: str
    olvidar: str
    olvidar_texto: str


def frases() -> Frases:
    return textos().catalogo


def _objeto(propiedades: dict, obligatorias: list[str] | None = None) -> dict:
    esquema: dict = {"type": "object", "properties": propiedades}
    if obligatorias is not None:
        esquema["required"] = obligatorias
    return esquema


def _campo(tipo: str, descripcion: str) -> dict:
    return {"type": tipo, "description": descripcion}


def luz(lights: Mapping[str, str]) -> Herramienta:
    f = frases()
    return Herramienta(
        "luz",
        f.luz,
        _objeto(
            {
                "area": {"type": "string", "enum": list(lights), "description": f.luz_area},
                "estado": {"type": "string", "enum": ["on", "off"], "description": f.luz_estado},
            },
            ["area", "estado"],
        ),
    )


def dispositivo(devices: Mapping[str, Dispositivo]) -> Herramienta:
    f = frases()
    nombres = list(devices)
    acciones_por_nombre = []
    for nombre, disp in devices.items():
        lista = ", ".join(acciones_de(disp))
        texto = f"{nombre}: {lista}"
        if disp.descripcion:
            texto += f" ({disp.descripcion})"
        parlantes = list(altavoces_de(disp.opciones)) if disp.tipo == "tele" else []
        if parlantes:
            texto += f.dispositivo_altavoces.format(lista=", ".join(parlantes))
        if disp.opciones.get("solo_estado"):
            texto += f.dispositivo_solo_estado
        if disp.opciones.get("solo_envio"):
            texto += f.dispositivo_solo_envio
        acciones_por_nombre.append(texto)
    todas: list[str] = []
    for tipo in _TIPOS:
        del_tipo = [disp for disp in devices.values() if disp.tipo == tipo]
        if not del_tipo:
            continue
        acciones_tipo: list[str] = []
        for disp in del_tipo:
            for accion in acciones_de(disp):
                if accion not in acciones_tipo:
                    acciones_tipo.append(accion)
        if "estado" in acciones_tipo:
            acciones_tipo = [accion for accion in acciones_tipo if accion != "estado"] + ["estado"]
        for accion in acciones_tipo:
            if accion not in todas:
                todas.append(accion)
    automatizaciones = ""
    if any(disp.tipo == "automatizacion" for disp in devices.values()):
        automatizaciones = f.dispositivo_automatizaciones
    return Herramienta(
        "dispositivo",
        f.dispositivo
        + "; ".join(acciones_por_nombre)
        + "."
        + automatizaciones
        + f.dispositivo_nota_confirmado,
        _objeto(
            {
                "nombre": {"type": "string", "enum": nombres, "description": f.dispositivo_nombre},
                "accion": {"type": "string", "enum": todas, "description": f.dispositivo_accion},
                "valor": _campo("string", f.dispositivo_valor),
                "confirmado": _campo("boolean", f.dispositivo_confirmado.format(nombre=actual().nombre)),
            },
            ["nombre", "accion"],
        ),
    )


def encargar(luces: bool = True, casa: bool = True) -> Herramienta:
    """Sin luces o sin casa, la descripción no las nombra."""
    f = frases()
    if not casa:
        ajeno = f.encargar_ajeno_sin_casa
    else:
        ajeno = f.encargar_ajeno_con_luces if luces else f.encargar_ajeno_sin_luces
    return Herramienta(
        "encargar",
        f.encargar.format(ajeno=ajeno),
        _objeto({"texto": _campo("string", f.encargar_texto)}, ["texto"]),
    )


def consultar_encargos() -> Herramienta:
    return Herramienta("consultar_encargos", frases().consultar_encargos, _objeto({}))


def cancelar_encargo() -> Herramienta:
    f = frases()
    return Herramienta(
        "cancelar_encargo",
        f.cancelar_encargo,
        _objeto({"id": _campo("string", f.cancelar_encargo_id)}, ["id"]),
    )


def crear_recordatorio() -> Herramienta:
    f = frases()
    return Herramienta(
        "crear_recordatorio",
        f.crear_recordatorio,
        _objeto(
            {
                "tipo": {"type": "string", "enum": ["recordatorio", "alarma", "temporizador"]},
                "texto": _campo("string", f.crear_recordatorio_texto),
                "en_minutos": _campo(
                    "integer",
                    f.crear_recordatorio_en_minutos.format(maximo=recordatorios.EN_MINUTOS_MAX),
                ),
                "hora": _campo("string", f.crear_recordatorio_hora),
                "dia": {
                    "type": "string",
                    "enum": [
                        "hoy",
                        "mañana",
                        "pasado_mañana",
                        "lunes",
                        "martes",
                        "miércoles",
                        "jueves",
                        "viernes",
                        "sábado",
                        "domingo",
                    ],
                    "description": f.crear_recordatorio_dia,
                },
                "fecha": _campo("string", f.crear_recordatorio_fecha),
                "ambigua": _campo("boolean", f.crear_recordatorio_ambigua),
                "repeticion": {"type": "string", "enum": ["diaria", "laborables", "dias"]},
                "dias": {
                    "type": "array",
                    "items": {"type": "integer"},
                    "description": f.crear_recordatorio_dias,
                },
            },
            ["tipo"],
        ),
    )


def consultar_recordatorios() -> Herramienta:
    return Herramienta("consultar_recordatorios", frases().consultar_recordatorios, _objeto({}))


def cancelar_recordatorio() -> Herramienta:
    f = frases()
    return Herramienta(
        "cancelar_recordatorio",
        f.cancelar_recordatorio,
        _objeto(
            {
                "id": _campo("string", f.cancelar_recordatorio_id),
                "texto": _campo("string", f.cancelar_recordatorio_texto),
                "hora": _campo("string", f.cancelar_recordatorio_hora),
                "ambigua": _campo("boolean", f.cancelar_recordatorio_ambigua),
            }
        ),
    )


def terminar_conversacion() -> Herramienta:
    return Herramienta("terminar_conversacion", frases().terminar_conversacion, _objeto({}))


def no_es_para_mi() -> Herramienta:
    return Herramienta("no_es_para_mi", frases().no_es_para_mi, _objeto({}))


def recordar(casa: bool = True) -> Herramienta:
    f = frases()
    return Herramienta(
        "recordar",
        f.recordar_casa if casa else f.recordar_sin_casa,
        _objeto({"texto": _campo("string", f.recordar_texto)}, ["texto"]),
    )


def olvidar() -> Herramienta:
    f = frases()
    return Herramienta(
        "olvidar", f.olvidar, _objeto({"texto": _campo("string", f.olvidar_texto)}, ["texto"])
    )


def herramientas(config: Config) -> list[Herramienta]:
    """Las que la configuración ofrece, en el orden en que se declaran."""
    luces = bool(config.lights)
    casa = config.con_casa
    lista = [luz(config.lights)] if luces else []
    if config.dispositivos:
        lista.append(dispositivo(config.dispositivos))
    if config.encargos_enabled:
        lista += [encargar(luces, casa), consultar_encargos(), cancelar_encargo()]
    if config.recordatorios_enabled:
        lista += [crear_recordatorio(), consultar_recordatorios(), cancelar_recordatorio()]
    lista += [terminar_conversacion(), no_es_para_mi()]
    if config.con_memoria:
        lista += [recordar(casa), olvidar()]
    return lista
