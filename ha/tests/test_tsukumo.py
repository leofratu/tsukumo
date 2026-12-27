"""Los textos visibles usan Tsukumo y los identificadores el prefijo asistente_."""

from __future__ import annotations

import re

from homeassistant.util import slugify
from paquetes import MODULOS, cargar

VIEJO = re.compile(r"\bJarvis\b")

CAMPOS_VISIBLES = {"name", "title", "task_name", "description", "message"}


def _textos_visibles(valor: object, ruta: str = ""):
    if isinstance(valor, dict):
        for clave, hijo in valor.items():
            ruta_hijo = f"{ruta}.{clave}" if ruta else str(clave)
            if clave in CAMPOS_VISIBLES and isinstance(hijo, str):
                yield ruta_hijo, hijo
            else:
                yield from _textos_visibles(hijo, ruta_hijo)
    elif isinstance(valor, list):
        for indice, hijo in enumerate(valor):
            yield from _textos_visibles(hijo, f"{ruta}[{indice}]")


def test_ningun_texto_visible_de_los_modulos_usa_el_nombre_viejo() -> None:
    hallazgos: list[str] = []
    for ruta in MODULOS.glob("*/*.yaml"):
        for campo, texto in _textos_visibles(cargar(ruta)):
            if VIEJO.search(texto):
                hallazgos.append(f"{ruta.name}:{campo}: {texto}")
    for ruta in MODULOS.glob("*/*.md"):
        for numero, linea in enumerate(
            ruta.read_text(encoding="utf-8").splitlines(), start=1
        ):
            if VIEJO.search(linea):
                hallazgos.append(f"{ruta.name}:{numero}: {linea}")
    assert hallazgos == []


def _valores_por_clave(valor: object, clave_buscada: str):
    if isinstance(valor, dict):
        for clave, hijo in valor.items():
            if clave == clave_buscada and isinstance(hijo, str):
                yield hijo
            yield from _valores_por_clave(hijo, clave_buscada)
    elif isinstance(valor, list):
        for hijo in valor:
            yield from _valores_por_clave(hijo, clave_buscada)


def _eventos(valor: object):
    if isinstance(valor, dict):
        if isinstance(valor.get("event_type"), str):
            yield valor["event_type"]
        if isinstance(valor.get("event"), str) and "event_data" in valor:
            yield valor["event"]
        for hijo in valor.values():
            yield from _eventos(hijo)
    elif isinstance(valor, list):
        for hijo in valor:
            yield from _eventos(hijo)


def _nombres_con_entity_id_derivado() -> dict[str, str]:
    resultado: dict[str, str] = {}
    for ruta in MODULOS.glob("*/*.yaml"):
        datos = cargar(ruta)
        for indice, entrada in enumerate(datos.get("automation") or []):
            alias = entrada.get("alias")
            if isinstance(alias, str):
                resultado[f"{ruta.name}:automation[{indice}].alias"] = (
                    f"{slugify(alias)} ({alias})"
                )
        for indice, entrada in enumerate(datos.get("rest") or []):
            for dominio in ("binary_sensor", "sensor"):
                for subindice, sensor in enumerate(entrada.get(dominio) or []):
                    nombre = sensor.get("name")
                    if isinstance(nombre, str):
                        resultado[
                            f"{ruta.name}:rest[{indice}].{dominio}[{subindice}].name"
                        ] = f"{slugify(nombre)} ({nombre})"
        for indice, entrada in enumerate(datos.get("template") or []):
            for dominio in ("binary_sensor", "sensor"):
                for subindice, sensor in enumerate(entrada.get(dominio) or []):
                    nombre = sensor.get("name")
                    if isinstance(nombre, str):
                        resultado[
                            f"{ruta.name}:template[{indice}].{dominio}[{subindice}].name"
                        ] = f"{slugify(nombre)} ({nombre})"
    return resultado


def test_identificadores_de_los_modulos_siguen_fijos() -> None:
    paquetes = {ruta.name: cargar(ruta) for ruta in MODULOS.glob("*/*.yaml")}

    def claves(dominio: str) -> list[str]:
        return sorted(
            clave
            for datos in paquetes.values()
            if isinstance(datos.get(dominio), dict)
            for clave in datos[dominio]
        )

    automatizaciones = sorted(
        entrada["id"]
        for datos in paquetes.values()
        for entrada in datos.get("automation") or []
        if isinstance(entrada.get("id"), str)
    )
    unicos = sorted(
        {
            valor
            for datos in paquetes.values()
            for valor in _valores_por_clave(datos, "unique_id")
        }
    )
    eventos = sorted(
        {valor for datos in paquetes.values() for valor in _eventos(datos)}
    )

    assert {
        "input_boolean": claves("input_boolean"),
        "input_number": claves("input_number"),
        "counter": claves("counter"),
        "script": claves("script"),
        "automation_id": automatizaciones,
        "unique_id": unicos,
        "eventos": eventos,
        "nombres_con_entity_id": _nombres_con_entity_id_derivado(),
    } == {
        "input_boolean": [
            "asistente_control",
            "asistente_inicio_listo",
            "asistente_pasivo",
            "asistente_tele_ha_iniciado",
            "asistente_vigia_caida_avisada",
            "prueba_computador",
            "prueba_luz_cocina",
            "prueba_luz_dormitorio",
            "prueba_luz_living",
        ],
        "input_number": ["asistente_tope"],
        "counter": ["asistente_hoy"],
        "script": [
            "asistente_aviso",
            "asistente_olvidar",
            "asistente_olvidar_exacta",
            "asistente_pronostico",
            "asistente_recordar",
            "asistente_recordatorio_aviso",
            "asistente_tele_abrir",
            "asistente_tele_altavoz",
            "asistente_tele_boton",
            "asistente_tele_conectar",
            "asistente_tele_pantalla",
            "asistente_tele_reproductor",
            "asistente_tele_sonido",
            "asistente_tele_texto",
            "asistente_tele_youtube",
            "asistente_volumen",
            "tele_reiniciar",
        ],
        "automation_id": [
            "asistente_habilitar_tras_inicio",
            "asistente_memoria_comprimir",
            "asistente_pasivo",
            "asistente_reset_contador_diario",
            "asistente_tele_marcar_inicio",
            "asistente_tele_volver_sonido",
            "asistente_vigia_caida",
        ],
        "unique_id": [
            "asistente_core_caido",
            "asistente_core_salud",
            "asistente_memoria",
        ],
        "eventos": [
            "asistente_memoria_agregar",
            "asistente_memoria_borrar_exacta",
            "asistente_memoria_olvidar",
            "asistente_memoria_reemplazar",
            "state_changed",
        ],
        "nombres_con_entity_id": {
            "asistente.yaml:automation[0].alias": (
                "asistente_reiniciar_contador_diario (Asistente: reiniciar contador diario)"
            ),
            "asistente.yaml:automation[1].alias": (
                "asistente_ventana_de_gracia_al_iniciar_ha "
                "(Asistente: ventana de gracia al iniciar HA)"
            ),
            "asistente.yaml:automation[2].alias": (
                "asistente_modo_pasivo_borrador (Asistente: modo pasivo (borrador))"
            ),
            "asistente_memoria.yaml:automation[0].alias": (
                "asistente_comprimir_memoria (Asistente: comprimir memoria)"
            ),
            "asistente_memoria.yaml:template[0].sensor[0].name": (
                "asistente_memoria (Asistente memoria)"
            ),
            "asistente_tele.yaml:automation[0].alias": (
                "asistente_marcar_televisor_listo_al_iniciar_ha "
                "(Asistente: marcar televisor listo al iniciar HA)"
            ),
            "asistente_tele.yaml:automation[1].alias": (
                "asistente_devolver_el_sonido_al_salir_de_youtube "
                "(Asistente: devolver el sonido al salir de YouTube)"
            ),
            "asistente_vigia.yaml:automation[0].alias": (
                "asistente_avisar_si_core_no_responde "
                "(Asistente: avisar si Core no responde)"
            ),
            "asistente_vigia.yaml:rest[0].binary_sensor[0].name": (
                "asistente_core (Asistente Core)"
            ),
            "asistente_vigia.yaml:template[0].binary_sensor[0].name": (
                "asistente_core_caido (Asistente Core caido)"
            ),
        },
    }
