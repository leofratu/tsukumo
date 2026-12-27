#!/usr/bin/env python3
"""Migra los datos guardados de una instalación de HA con nombres `jarvis_`.

Úsalo con Home Assistant detenido y después de respaldar el directorio de
configuración (por ejemplo con `tar`). Cambia solo las entidades, los
`unique_id` y las seis claves de `secrets.yaml` del proyecto; no toca los
agentes `conversation.*` ni entidades o secretos ajenos, y los informa como
`no tocado`. Primero valida y planea todo: si algo falla no escribe nada.
Tampoco copia paquetes ni `configuration.yaml`: eso se hace con los archivos
nuevos del repositorio.
"""

from __future__ import annotations

import argparse
import json
import os
import pathlib
import re
import sqlite3
import stat
import sys
import tempfile

VIEJO = "jarvis_"
NUEVO = "asistente_"
NOMBRES_VISIBLES = {
    "Jarvis memoria": "Asistente memoria",
    "Jarvis Core": "Asistente Core",
    "Jarvis Core caido": "Asistente Core caido",
}

ENTIDADES: dict[str, str] = {
    "input_boolean.jarvis_pasivo": "input_boolean.asistente_pasivo",
    "input_boolean.jarvis_control": "input_boolean.asistente_control",
    "input_boolean.jarvis_inicio_listo": "input_boolean.asistente_inicio_listo",
    "input_boolean.jarvis_tele_ha_iniciado": (
        "input_boolean.asistente_tele_ha_iniciado"
    ),
    "input_boolean.jarvis_vigia_caida_avisada": (
        "input_boolean.asistente_vigia_caida_avisada"
    ),
    "input_number.jarvis_tope": "input_number.asistente_tope",
    "counter.jarvis_hoy": "counter.asistente_hoy",
    "input_text.jarvis_tele_conexion": "input_text.asistente_tele_conexion",
    "script.jarvis_aviso": "script.asistente_aviso",
    "script.jarvis_recordar": "script.asistente_recordar",
    "script.jarvis_olvidar": "script.asistente_olvidar",
    "script.jarvis_olvidar_exacta": "script.asistente_olvidar_exacta",
    "script.jarvis_pronostico": "script.asistente_pronostico",
    "script.jarvis_recordatorio_aviso": "script.asistente_recordatorio_aviso",
    "script.jarvis_tele_boton": "script.asistente_tele_boton",
    "script.jarvis_tele_abrir": "script.asistente_tele_abrir",
    "script.jarvis_tele_altavoz": "script.asistente_tele_altavoz",
    "script.jarvis_tele_conectar": "script.asistente_tele_conectar",
    "script.jarvis_tele_youtube": "script.asistente_tele_youtube",
    "script.jarvis_tele_sonido": "script.asistente_tele_sonido",
    "script.jarvis_tele_texto": "script.asistente_tele_texto",
    "script.jarvis_tele_reproductor": "script.asistente_tele_reproductor",
    "script.jarvis_tele_pantalla": "script.asistente_tele_pantalla",
    "script.jarvis_volumen": "script.asistente_volumen",
    "automation.jarvis_reiniciar_contador_diario": (
        "automation.asistente_reiniciar_contador_diario"
    ),
    "automation.jarvis_ventana_de_gracia_al_iniciar_ha": (
        "automation.asistente_ventana_de_gracia_al_iniciar_ha"
    ),
    "automation.jarvis_modo_pasivo_borrador": (
        "automation.asistente_modo_pasivo_borrador"
    ),
    "automation.jarvis_comprimir_memoria": "automation.asistente_comprimir_memoria",
    "automation.jarvis_marcar_televisor_listo_al_iniciar_ha": (
        "automation.asistente_marcar_televisor_listo_al_iniciar_ha"
    ),
    "automation.jarvis_devolver_el_sonido_al_salir_de_youtube": (
        "automation.asistente_devolver_el_sonido_al_salir_de_youtube"
    ),
    "automation.jarvis_avisar_si_core_no_responde": (
        "automation.asistente_avisar_si_core_no_responde"
    ),
    "sensor.jarvis_memoria": "sensor.asistente_memoria",
    "binary_sensor.jarvis_core": "binary_sensor.asistente_core",
    "binary_sensor.jarvis_core_caido": "binary_sensor.asistente_core_caido",
    "notify.jarvis_aviso": "notify.asistente_aviso",
}

UNIQUE_IDS: dict[str, str] = {
    "jarvis_pasivo": "asistente_pasivo",
    "jarvis_control": "asistente_control",
    "jarvis_inicio_listo": "asistente_inicio_listo",
    "jarvis_tele_ha_iniciado": "asistente_tele_ha_iniciado",
    "jarvis_vigia_caida_avisada": "asistente_vigia_caida_avisada",
    "jarvis_tope": "asistente_tope",
    "jarvis_hoy": "asistente_hoy",
    "jarvis_tele_conexion": "asistente_tele_conexion",
    "jarvis_aviso": "asistente_aviso",
    "jarvis_recordar": "asistente_recordar",
    "jarvis_olvidar": "asistente_olvidar",
    "jarvis_olvidar_exacta": "asistente_olvidar_exacta",
    "jarvis_pronostico": "asistente_pronostico",
    "jarvis_recordatorio_aviso": "asistente_recordatorio_aviso",
    "jarvis_tele_boton": "asistente_tele_boton",
    "jarvis_tele_abrir": "asistente_tele_abrir",
    "jarvis_tele_altavoz": "asistente_tele_altavoz",
    "jarvis_tele_conectar": "asistente_tele_conectar",
    "jarvis_tele_youtube": "asistente_tele_youtube",
    "jarvis_tele_sonido": "asistente_tele_sonido",
    "jarvis_tele_texto": "asistente_tele_texto",
    "jarvis_tele_reproductor": "asistente_tele_reproductor",
    "jarvis_tele_pantalla": "asistente_tele_pantalla",
    "jarvis_volumen": "asistente_volumen",
    "jarvis_reset_contador_diario": "asistente_reset_contador_diario",
    "jarvis_habilitar_tras_inicio": "asistente_habilitar_tras_inicio",
    "jarvis_memoria_comprimir": "asistente_memoria_comprimir",
    "jarvis_tele_marcar_inicio": "asistente_tele_marcar_inicio",
    "jarvis_tele_volver_sonido": "asistente_tele_volver_sonido",
    "jarvis_vigia_caida": "asistente_vigia_caida",
    "jarvis_memoria": "asistente_memoria",
    "jarvis_core_salud": "asistente_core_salud",
    "jarvis_core_caido": "asistente_core_caido",
}

PLATAFORMAS: dict[str, str] = {
    "automation.jarvis_avisar_si_core_no_responde": "automation",
    "automation.jarvis_comprimir_memoria": "automation",
    "automation.jarvis_devolver_el_sonido_al_salir_de_youtube": "automation",
    "automation.jarvis_marcar_televisor_listo_al_iniciar_ha": "automation",
    "automation.jarvis_modo_pasivo_borrador": "automation",
    "automation.jarvis_reiniciar_contador_diario": "automation",
    "automation.jarvis_ventana_de_gracia_al_iniciar_ha": "automation",
    "binary_sensor.jarvis_core": "rest",
    "binary_sensor.jarvis_core_caido": "template",
    "counter.jarvis_hoy": "counter",
    "input_boolean.jarvis_control": "input_boolean",
    "input_boolean.jarvis_inicio_listo": "input_boolean",
    "input_boolean.jarvis_pasivo": "input_boolean",
    "input_boolean.jarvis_tele_ha_iniciado": "input_boolean",
    "input_boolean.jarvis_vigia_caida_avisada": "input_boolean",
    "input_number.jarvis_tope": "input_number",
    "input_text.jarvis_tele_conexion": "input_text",
    "notify.jarvis_aviso": "group",
    "script.jarvis_aviso": "script",
    "script.jarvis_olvidar": "script",
    "script.jarvis_olvidar_exacta": "script",
    "script.jarvis_pronostico": "script",
    "script.jarvis_recordar": "script",
    "script.jarvis_recordatorio_aviso": "script",
    "script.jarvis_tele_abrir": "script",
    "script.jarvis_tele_altavoz": "script",
    "script.jarvis_tele_boton": "script",
    "script.jarvis_tele_conectar": "script",
    "script.jarvis_tele_pantalla": "script",
    "script.jarvis_tele_reproductor": "script",
    "script.jarvis_tele_sonido": "script",
    "script.jarvis_tele_texto": "script",
    "script.jarvis_tele_youtube": "script",
    "script.jarvis_volumen": "script",
    "sensor.jarvis_memoria": "template",
}

UNIQUE_ID_POR_ENTIDAD: dict[str, str | None] = {
    "automation.jarvis_avisar_si_core_no_responde": "jarvis_vigia_caida",
    "automation.jarvis_comprimir_memoria": "jarvis_memoria_comprimir",
    "automation.jarvis_devolver_el_sonido_al_salir_de_youtube": "jarvis_tele_volver_sonido",
    "automation.jarvis_marcar_televisor_listo_al_iniciar_ha": "jarvis_tele_marcar_inicio",
    "automation.jarvis_modo_pasivo_borrador": "jarvis_pasivo",
    "automation.jarvis_reiniciar_contador_diario": "jarvis_reset_contador_diario",
    "automation.jarvis_ventana_de_gracia_al_iniciar_ha": "jarvis_habilitar_tras_inicio",
    "binary_sensor.jarvis_core": "jarvis_core_salud",
    "binary_sensor.jarvis_core_caido": "jarvis_core_caido",
    "counter.jarvis_hoy": "jarvis_hoy",
    "input_boolean.jarvis_control": "jarvis_control",
    "input_boolean.jarvis_inicio_listo": "jarvis_inicio_listo",
    "input_boolean.jarvis_pasivo": "jarvis_pasivo",
    "input_boolean.jarvis_tele_ha_iniciado": "jarvis_tele_ha_iniciado",
    "input_boolean.jarvis_vigia_caida_avisada": "jarvis_vigia_caida_avisada",
    "input_number.jarvis_tope": "jarvis_tope",
    "input_text.jarvis_tele_conexion": "jarvis_tele_conexion",
    "notify.jarvis_aviso": None,
    "script.jarvis_aviso": "jarvis_aviso",
    "script.jarvis_olvidar": "jarvis_olvidar",
    "script.jarvis_olvidar_exacta": "jarvis_olvidar_exacta",
    "script.jarvis_pronostico": "jarvis_pronostico",
    "script.jarvis_recordar": "jarvis_recordar",
    "script.jarvis_recordatorio_aviso": "jarvis_recordatorio_aviso",
    "script.jarvis_tele_abrir": "jarvis_tele_abrir",
    "script.jarvis_tele_altavoz": "jarvis_tele_altavoz",
    "script.jarvis_tele_boton": "jarvis_tele_boton",
    "script.jarvis_tele_conectar": "jarvis_tele_conectar",
    "script.jarvis_tele_pantalla": "jarvis_tele_pantalla",
    "script.jarvis_tele_reproductor": "jarvis_tele_reproductor",
    "script.jarvis_tele_sonido": "jarvis_tele_sonido",
    "script.jarvis_tele_texto": "jarvis_tele_texto",
    "script.jarvis_tele_youtube": "jarvis_tele_youtube",
    "script.jarvis_volumen": "jarvis_volumen",
    "sensor.jarvis_memoria": "jarvis_memoria",
}

SECRETOS: dict[str, str] = {
    "jarvis_core_salud_url": "asistente_core_salud_url",
    "jarvis_telefono": "asistente_telefono",
    "jarvis_clima": "asistente_clima",
    "jarvis_tarea_ia": "asistente_tarea_ia",
    "jarvis_echo_evento_voz": "asistente_echo_evento_voz",
    "jarvis_echo_hablar": "asistente_echo_hablar",
}

_CLAVE = re.compile(
    r"^(?P<comilla>[\"']?)(?P<clave>[A-Za-z0-9_-]+)(?P=comilla)[ \t]*:"
)
_BLOQUE = re.compile(r"^[ \t]*[|>][0-9+-]*[ \t]*(?:#.*)?$")
_CLAVES_PROYECTO: dict[tuple[str, object, str], str] = {
    (entidad.partition(".")[0], PLATAFORMAS[entidad], unique_id): entidad
    for entidad, unique_id in UNIQUE_ID_POR_ENTIDAD.items()
    if unique_id is not None
}


def _migrar_entity_id(valor: str) -> str:
    return ENTIDADES.get(valor, valor)


def _migrar_unique_id(valor: str) -> str:
    return UNIQUE_IDS.get(valor, valor)


def _migrar_nombre_visible(valor: object) -> object:
    if not isinstance(valor, str):
        return valor
    if valor in NOMBRES_VISIBLES:
        return NOMBRES_VISIBLES[valor]
    if valor.startswith("Jarvis: "):
        return "Asistente: " + valor[len("Jarvis: ") :]
    return valor


def _objeto(valor: str) -> str:
    _dominio, punto, objeto = valor.partition(".")
    return objeto if punto else valor


def _leer_json(ruta: pathlib.Path) -> dict:
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    if not isinstance(datos, dict):
        raise ValueError(f"{ruta}: se esperaba un objeto JSON")
    return datos


def _escribir_atomico(ruta: pathlib.Path, contenido: bytes) -> None:
    estado = ruta.stat() if ruta.exists() else None
    descriptor, temporal_nombre = tempfile.mkstemp(
        prefix=f".{ruta.name}.", suffix=".tmp", dir=ruta.parent
    )
    temporal = pathlib.Path(temporal_nombre)
    try:
        with os.fdopen(descriptor, "wb") as archivo:
            archivo.write(contenido)
            archivo.flush()
            os.fsync(archivo.fileno())
        if estado is not None:
            os.chmod(temporal, stat.S_IMODE(estado.st_mode))
            actual = temporal.stat()
            if (actual.st_uid, actual.st_gid) != (estado.st_uid, estado.st_gid):
                os.chown(temporal, estado.st_uid, estado.st_gid)
        os.replace(temporal, ruta)
        directorio = os.open(
            ruta.parent, os.O_RDONLY | getattr(os, "O_DIRECTORY", 0)
        )
        try:
            os.fsync(directorio)
        finally:
            os.close(directorio)
    except BaseException:
        try:
            temporal.unlink()
        except FileNotFoundError:
            pass
        raise


def _confirmar(con: sqlite3.Connection) -> bool:
    con.commit()
    resultado = con.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
    return bool(resultado and resultado[0])


class _Plan:
    def __init__(self) -> None:
        self.resultado: dict[str, object] = {
            "restore_state": 0,
            "entity_registry": 0,
            "recorder": 0,
            "recorder_omitidos": [],
            "secretos": 0,
        }
        self.acciones: list[str] = []
        self.no_tocados: set[str] = set()
        self.colisiones: list[str] = []
        self.escrituras: list[tuple[pathlib.Path, bytes]] = []
        self.avisos: list[str] = []


def _planear_restore_state(ruta: pathlib.Path, plan: _Plan) -> None:
    if not ruta.is_file():
        return
    datos = _leer_json(ruta)
    items = datos.get("data", [])
    if not isinstance(items, list):
        raise ValueError(f"{ruta}: data no es una lista")
    originales: set[str] = set()
    for item in items:
        estado = item.get("state") if isinstance(item, dict) else None
        if not isinstance(estado, dict):
            continue
        entity_id = estado.get("entity_id")
        if isinstance(entity_id, str):
            originales.add(entity_id)
    destinos: set[str] = set()
    cambios = 0
    for item in items:
        estado = item.get("state") if isinstance(item, dict) else None
        if not isinstance(estado, dict):
            continue
        entity_id = estado.get("entity_id")
        if not isinstance(entity_id, str):
            continue
        objeto = _objeto(entity_id)
        if entity_id not in ENTIDADES:
            if objeto.startswith(VIEJO):
                plan.no_tocados.add(f"{entity_id} (core.restore_state)")
            continue
        nuevo = ENTIDADES[entity_id]
        if nuevo in originales or nuevo in destinos:
            plan.colisiones.append(f"{nuevo} (core.restore_state)")
            continue
        destinos.add(nuevo)
        estado["entity_id"] = nuevo
        cambios += 1
        plan.acciones.append(f"core.restore_state: {entity_id} -> {nuevo}")
        atributos = estado.get("attributes")
        if isinstance(atributos, dict) and "friendly_name" in atributos:
            viejo_nombre = atributos["friendly_name"]
            nuevo_nombre = _migrar_nombre_visible(viejo_nombre)
            if nuevo_nombre != viejo_nombre:
                atributos["friendly_name"] = nuevo_nombre
                plan.acciones.append(
                    f"core.restore_state: {nuevo} friendly_name "
                    f"{viejo_nombre!r} -> {nuevo_nombre!r}"
                )
    if cambios:
        plan.resultado["restore_state"] = cambios
        plan.escrituras.append(
            (
                ruta,
                (
                    json.dumps(datos, ensure_ascii=False, indent=2) + "\n"
                ).encode("utf-8"),
            )
        )


def _clave_registro(
    entity_id: object, platform: object, unique_id: str
) -> tuple[object, object, str]:
    dominio = entity_id.partition(".")[0] if isinstance(entity_id, str) else ""
    return (dominio, platform, unique_id)


def _modo_proyecto(entrada: dict) -> str | None:
    entity_id = entrada.get("entity_id")
    platform = entrada.get("platform")
    unique_id = entrada.get("unique_id")
    if isinstance(entity_id, str) and entity_id in ENTIDADES:
        if platform == PLATAFORMAS[entity_id]:
            return "listada"
        return None
    if (
        isinstance(unique_id, str)
        and unique_id in UNIQUE_IDS
        and isinstance(platform, str)
    ):
        dominio = entity_id.partition(".")[0] if isinstance(entity_id, str) else ""
        if (dominio, platform, unique_id) in _CLAVES_PROYECTO:
            return "renombrada"
    return None


def _planear_grupo(
    entradas: list[dict],
    plan: _Plan,
    *,
    activas: bool,
) -> int:
    originales_ids: set[str] = set()
    originales_claves: set[tuple[object, object, str]] = set()
    for entrada in entradas:
        entity_id = entrada.get("entity_id")
        unique_id = entrada.get("unique_id")
        if activas and isinstance(entity_id, str):
            originales_ids.add(entity_id)
        if isinstance(unique_id, str):
            originales_claves.add(
                _clave_registro(entity_id, entrada.get("platform"), unique_id)
            )
    destinos_ids: set[str] = set()
    destinos_claves: set[tuple[object, object, str]] = set()
    cambios = 0
    for entrada in entradas:
        entity_id = entrada.get("entity_id")
        unique_id = entrada.get("unique_id")
        if isinstance(entity_id, str):
            if (
                _objeto(entity_id).startswith(VIEJO)
                and entity_id not in ENTIDADES
            ):
                plan.no_tocados.add(f"{entity_id} (core.entity_registry)")
        if (
            isinstance(unique_id, str)
            and unique_id.startswith(VIEJO)
            and unique_id not in UNIQUE_IDS
        ):
            plan.no_tocados.add(f"{unique_id} (core.entity_registry)")
        modo = _modo_proyecto(entrada)
        if modo is None:
            if isinstance(entity_id, str) and entity_id in ENTIDADES:
                plan.no_tocados.add(f"{entity_id} (core.entity_registry)")
            if isinstance(unique_id, str) and unique_id in UNIQUE_IDS:
                plan.no_tocados.add(f"{unique_id} (core.entity_registry)")
            continue
        cambio = False
        if modo == "listada":
            viejo_id = entity_id
            assert isinstance(viejo_id, str)
            nuevo_id = ENTIDADES[viejo_id]
            if activas and (
                nuevo_id in originales_ids or nuevo_id in destinos_ids
            ):
                plan.colisiones.append(f"{nuevo_id} (core.entity_registry)")
            else:
                if activas:
                    destinos_ids.add(nuevo_id)
                entrada["entity_id"] = nuevo_id
                entity_id = nuevo_id
                cambio = True
                plan.acciones.append(
                    f"core.entity_registry: {viejo_id} -> {nuevo_id}"
                )
        if isinstance(unique_id, str) and unique_id in UNIQUE_IDS:
            nuevo_uid = UNIQUE_IDS[unique_id]
            clave_nueva = _clave_registro(
                entrada.get("entity_id"), entrada.get("platform"), nuevo_uid
            )
            clave_vieja = _clave_registro(
                entrada.get("entity_id"), entrada.get("platform"), unique_id
            )
            if (
                clave_nueva != clave_vieja
                and (
                    clave_nueva in originales_claves
                    or clave_nueva in destinos_claves
                )
            ):
                plan.colisiones.append(
                    f"unique_id {nuevo_uid} (core.entity_registry)"
                )
            else:
                destinos_claves.add(clave_nueva)
                entrada["unique_id"] = nuevo_uid
                cambio = True
                plan.acciones.append(
                    f"core.entity_registry: unique_id {unique_id} -> {nuevo_uid}"
                )
        if modo == "listada":
            for campo in ("original_name", "name"):
                if campo not in entrada:
                    continue
                valor = entrada[campo]
                nuevo_valor = _migrar_nombre_visible(valor)
                if nuevo_valor != valor:
                    entrada[campo] = nuevo_valor
                    cambio = True
                    plan.acciones.append(
                        f"core.entity_registry: {campo} {valor!r} -> {nuevo_valor!r}"
                    )
        if cambio:
            cambios += 1
    return cambios


def _planear_entity_registry(ruta: pathlib.Path, plan: _Plan) -> None:
    if not ruta.is_file():
        return
    datos = _leer_json(ruta)
    contenedor = datos.get("data", {})
    if not isinstance(contenedor, dict):
        raise ValueError(f"{ruta}: data no es un objeto")
    activas = contenedor.get("entities", [])
    borradas = contenedor.get("deleted_entities", [])
    if not isinstance(activas, list) or not isinstance(borradas, list):
        raise ValueError(f"{ruta}: entities o deleted_entities no es una lista")
    cambios = _planear_grupo(
        [e for e in activas if isinstance(e, dict)], plan, activas=True
    )
    cambios += _planear_grupo(
        [e for e in borradas if isinstance(e, dict)], plan, activas=False
    )
    if cambios:
        plan.resultado["entity_registry"] = cambios
        plan.escrituras.append(
            (
                ruta,
                (
                    json.dumps(datos, ensure_ascii=False, indent=2) + "\n"
                ).encode("utf-8"),
            )
        )


def _partir_salto(linea: str) -> tuple[str, str]:
    if linea.endswith("\r\n"):
        return linea[:-2], "\r\n"
    if linea.endswith("\n"):
        return linea[:-1], "\n"
    if linea.endswith("\r"):
        return linea[:-1], "\r"
    return linea, ""


def _analizar_secretos(
    lineas: list[str],
) -> list[tuple[str, str, re.Match[str] | None]]:
    analizadas: list[tuple[str, str, re.Match[str] | None]] = []
    en_bloque = False
    for linea in lineas:
        cuerpo, salto = _partir_salto(linea)
        if en_bloque:
            if not cuerpo or cuerpo[:1] in (" ", "\t"):
                analizadas.append((cuerpo, salto, None))
                continue
            en_bloque = False
        coincidencia = _CLAVE.match(cuerpo)
        analizadas.append((cuerpo, salto, coincidencia))
        if coincidencia is not None and _BLOQUE.match(
            cuerpo[coincidencia.end() :]
        ):
            en_bloque = True
    return analizadas


def _planear_secretos(ruta: pathlib.Path, plan: _Plan) -> None:
    if not ruta.is_file():
        return
    original = ruta.read_bytes()
    texto = original.decode("utf-8")
    lineas = texto.splitlines(keepends=True)
    analizadas = _analizar_secretos(lineas)
    existentes = {
        coincidencia.group("clave")
        for _cuerpo, _salto, coincidencia in analizadas
        if coincidencia is not None
    }
    nuevas_lineas: list[str] = []
    cambios = 0
    for linea, (cuerpo, salto, coincidencia) in zip(lineas, analizadas):
        if coincidencia is None:
            nuevas_lineas.append(linea)
            continue
        clave = coincidencia.group("clave")
        if clave.startswith(VIEJO) and clave not in SECRETOS:
            plan.no_tocados.add(f"{clave} (secrets.yaml)")
        if clave not in SECRETOS:
            nuevas_lineas.append(linea)
            continue
        nueva_clave = SECRETOS[clave]
        if nueva_clave in existentes:
            raise ValueError(
                f"{ruta}: ya existe {nueva_clave} al renombrar {clave}"
            )
        existentes.add(nueva_clave)
        inicio, fin = coincidencia.span("clave")
        nuevas_lineas.append(cuerpo[:inicio] + nueva_clave + cuerpo[fin:] + salto)
        cambios += 1
        plan.acciones.append(f"secrets.yaml: {clave} -> {nueva_clave}")
    if cambios:
        plan.resultado["secretos"] = cambios
        plan.escrituras.append((ruta, "".join(nuevas_lineas).encode("utf-8")))


def _planear_recorder(
    ruta: pathlib.Path, plan: _Plan, simular: bool
) -> tuple[sqlite3.Connection | None, list[str]]:
    if not ruta.is_file():
        return None, []
    con = sqlite3.connect(ruta, timeout=1.0, isolation_level=None)
    try:
        con.execute("BEGIN EXCLUSIVE")
        tablas = {
            fila[0]
            for fila in con.execute(
                "SELECT name FROM sqlite_master WHERE type = 'table'"
            )
        }
        cambios = 0
        omitidos: list[str] = []
        for tabla, columna in (
            ("states_meta", "entity_id"),
            ("statistics_meta", "statistic_id"),
        ):
            if tabla not in tablas:
                continue
            filas = list(con.execute(f"SELECT {columna} FROM {tabla}"))
            for (valor,) in filas:
                if not isinstance(valor, str):
                    continue
                nuevo = ENTIDADES.get(valor, valor)
                if nuevo == valor:
                    if (
                        _objeto(valor).startswith(VIEJO)
                        and valor not in ENTIDADES
                    ):
                        plan.no_tocados.add(f"{valor} ({tabla})")
                    continue
                existe = con.execute(
                    f"SELECT 1 FROM {tabla} WHERE {columna} = ?", (nuevo,)
                ).fetchone()
                if existe is not None:
                    omitidos.append(f"{tabla}: {valor} (ya existe {nuevo})")
                    continue
                if not simular:
                    con.execute(
                        f"UPDATE {tabla} SET {columna} = ? WHERE {columna} = ?",
                        (nuevo, valor),
                    )
                cambios += 1
                plan.acciones.append(f"{tabla}: {valor} -> {nuevo}")
        plan.resultado["recorder"] = cambios
        plan.resultado["recorder_omitidos"] = omitidos
        return con, omitidos
    except BaseException:
        try:
            con.rollback()
        except sqlite3.Error:
            pass
        con.close()
        raise


def _ejecutar(
    config_dir: pathlib.Path,
    secretos: pathlib.Path | None,
    simular: bool,
) -> tuple[dict[str, object], list[str], list[str]]:
    config_dir = pathlib.Path(config_dir)
    if secretos is None:
        secretos = config_dir / "secrets.yaml"
    plan = _Plan()
    _planear_restore_state(config_dir / ".storage" / "core.restore_state", plan)
    _planear_entity_registry(
        config_dir / ".storage" / "core.entity_registry", plan
    )
    _planear_secretos(secretos, plan)
    if plan.colisiones:
        raise ValueError(
            "Ya existen destinos de la migración: "
            + ", ".join(sorted(set(plan.colisiones)))
        )
    con: sqlite3.Connection | None = None
    try:
        con, _ = _planear_recorder(
            config_dir / "home-assistant_v2.db", plan, simular
        )
        if simular:
            if con is not None:
                con.rollback()
                con.close()
                con = None
        else:
            for ruta, contenido in plan.escrituras:
                _escribir_atomico(ruta, contenido)
            if con is not None and _confirmar(con):
                plan.avisos.append(
                    "no se pudo truncar el WAL porque otra conexión está usando "
                    "la base (checkpoint ocupado). Los datos ya quedaron "
                    "confirmados; detén Home Assistant y las demás conexiones "
                    "que tengan abierta home-assistant_v2.db para que SQLite "
                    "integre el WAL. No hace falta repetir migrar.py."
                )
    except BaseException:
        if con is not None:
            try:
                con.rollback()
            except sqlite3.Error:
                pass
        raise
    finally:
        if con is not None:
            con.close()
    if plan.avisos:
        plan.resultado["avisos"] = list(plan.avisos)
    return plan.resultado, plan.acciones, sorted(plan.no_tocados)


def migrar(
    config_dir: pathlib.Path, secretos: pathlib.Path | None = None
) -> dict[str, object]:
    """Aplica la migración a una carpeta de configuración de HA detenida."""
    resultado, _acciones, _no_tocados = _ejecutar(
        config_dir, secretos, simular=False
    )
    return resultado


def simular(
    config_dir: pathlib.Path, secretos: pathlib.Path | None = None
) -> tuple[dict[str, object], list[str], list[str]]:
    """Calcula la migración sin escribir ningún archivo."""
    return _ejecutar(config_dir, secretos, simular=True)


def main(argv: list[str] | None = None) -> int:
    analizador = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    analizador.add_argument("config_dir", type=pathlib.Path)
    analizador.add_argument(
        "--secretos",
        type=pathlib.Path,
        default=None,
        help="secrets.yaml (por defecto, <config_dir>/secrets.yaml)",
    )
    analizador.add_argument(
        "--simular",
        action="store_true",
        help="muestra qué cambiaría y no escribe nada",
    )
    args = analizador.parse_args(argv)
    try:
        resultado, acciones, no_tocados = _ejecutar(
            args.config_dir, args.secretos, simular=args.simular
        )
    except (OSError, ValueError, sqlite3.Error) as exc:
        print(f"Error: {exc}", file=sys.stderr)
        return 1
    resumen = (
        f"{resultado['restore_state']} estados restaurados, "
        f"{resultado['entity_registry']} entidades registradas, "
        f"{resultado['recorder']} filas del recorder, "
        f"{resultado['secretos']} secretos."
    )
    if args.simular:
        for accion in acciones:
            print(f"Cambiaría: {accion}")
        print(f"Simulación lista (sin escribir): {resumen}")
    else:
        print(f"Migración lista: {resumen}")
    for omitido in resultado["recorder_omitidos"]:
        print(f"Aviso: no se migró {omitido}", file=sys.stderr)
    for aviso in resultado.get("avisos", ()):
        print(f"Aviso: {aviso}", file=sys.stderr)
    for no_tocado in no_tocados:
        print(f"no tocado: {no_tocado}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
