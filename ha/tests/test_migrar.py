"""Migración de los datos guardados de una instalación de HA con nombres jarvis_."""

from __future__ import annotations

import json
import os
import pathlib
import shutil
import sqlite3
import stat
import subprocess
import sys
import tarfile

import pytest
import yaml
from homeassistant.util import slugify

from paquetes import MODULOS, cargar

import migrar

HA_DIR = pathlib.Path(__file__).resolve().parents[1]


def _guardar(ruta, datos) -> None:
    ruta.parent.mkdir(parents=True, exist_ok=True)
    ruta.write_text(json.dumps(datos, ensure_ascii=False, indent=2), encoding="utf-8")


def test_migra_notas_contadores_interruptores_registro_y_secretos(tmp_path) -> None:
    storage = tmp_path / ".storage"
    _guardar(
        storage / "core.restore_state",
        {
            "version": 1,
            "minor_version": 1,
            "key": "core.restore_state",
            "data": [
                {
                    "state": {
                        "entity_id": "sensor.jarvis_memoria",
                        "state": "2",
                        "attributes": {
                            "friendly_name": "Jarvis memoria",
                            "notas": ["2026-12-01: una", "2026-12-02: dos"],
                        },
                    },
                    "last_seen": 10.0,
                },
                {
                    "state": {
                        "entity_id": "counter.jarvis_hoy",
                        "state": "7",
                        "attributes": {"friendly_name": "Tsukumo solicitudes hoy"},
                    }
                },
                {
                    "state": {
                        "entity_id": "input_boolean.jarvis_control",
                        "state": "on",
                        "attributes": {},
                    }
                },
                {
                    "state": {
                        "entity_id": "light.sala",
                        "state": "on",
                        "attributes": {},
                    }
                },
            ],
        },
    )
    _guardar(
        storage / "core.entity_registry",
        {
            "version": 1,
            "minor_version": 12,
            "key": "core.entity_registry",
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "original_name": "Jarvis memoria",
                        "platform": "template",
                    },
                    {
                        "entity_id": "binary_sensor.jarvis_core",
                        "unique_id": "jarvis_core_salud",
                        "original_name": "Jarvis Core",
                        "platform": "rest",
                    },
                    {
                        "entity_id": "automation.jarvis_modo_pasivo_borrador",
                        "unique_id": "jarvis_pasivo",
                        "original_name": "Jarvis: modo pasivo (borrador)",
                        "platform": "automation",
                    },
                    {
                        "entity_id": "light.sala",
                        "unique_id": "sala",
                        "original_name": "Sala",
                        "platform": "mqtt",
                    },
                ]
            },
        },
    )
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text(
        "# claves\n"
        "jarvis_core_salud_url: \"https://jarvis-core.local:8443/v1/health\"\n"
        "jarvis_telefono: notify.iphone\n",
        encoding="utf-8",
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["restore_state"] == 3
    assert resultado["entity_registry"] == 3
    assert resultado["secretos"] == 2
    estados = json.loads((storage / "core.restore_state").read_text(encoding="utf-8"))
    por_id = {item["state"]["entity_id"]: item["state"] for item in estados["data"]}
    assert por_id["sensor.asistente_memoria"]["attributes"]["notas"] == [
        "2026-12-01: una",
        "2026-12-02: dos",
    ]
    assert por_id["sensor.asistente_memoria"]["attributes"]["friendly_name"] == (
        "Asistente memoria"
    )
    assert por_id["counter.asistente_hoy"]["state"] == "7"
    assert por_id["input_boolean.asistente_control"]["state"] == "on"
    assert por_id["light.sala"]["state"] == "on"
    assert "sensor.jarvis_memoria" not in por_id

    registro = json.loads(
        (storage / "core.entity_registry").read_text(encoding="utf-8")
    )
    entidades = {e["entity_id"]: e for e in registro["data"]["entities"]}
    assert entidades["sensor.asistente_memoria"]["unique_id"] == "asistente_memoria"
    assert entidades["sensor.asistente_memoria"]["original_name"] == "Asistente memoria"
    assert entidades["binary_sensor.asistente_core"]["unique_id"] == (
        "asistente_core_salud"
    )
    assert entidades["binary_sensor.asistente_core"]["original_name"] == "Asistente Core"
    assert entidades["automation.asistente_modo_pasivo_borrador"]["unique_id"] == (
        "asistente_pasivo"
    )
    assert entidades["automation.asistente_modo_pasivo_borrador"]["original_name"] == (
        "Asistente: modo pasivo (borrador)"
    )
    assert entidades["light.sala"]["unique_id"] == "sala"

    texto_secretos = secretos.read_text(encoding="utf-8")
    assert "jarvis_core_salud_url" not in texto_secretos
    assert "jarvis_telefono" not in texto_secretos
    assert (
        'asistente_core_salud_url: "https://jarvis-core.local:8443/v1/health"'
        in texto_secretos
    )
    assert "asistente_telefono: notify.iphone" in texto_secretos
    assert texto_secretos.startswith("# claves\n")


def test_migrar_dos_veces_no_cambia_nada_mas(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.restore_state",
        {
            "version": 1,
            "data": [
                {
                    "state": {
                        "entity_id": "input_boolean.jarvis_pasivo",
                        "state": "off",
                        "attributes": {},
                    }
                }
            ],
        },
    )
    migrar.migrar(tmp_path)
    primero = (tmp_path / ".storage" / "core.restore_state").read_text(
        encoding="utf-8"
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["restore_state"] == 0
    assert resultado["entity_registry"] == 0
    assert (tmp_path / ".storage" / "core.restore_state").read_text(
        encoding="utf-8"
    ) == primero


def test_recorder_cambia_entity_id_y_conserva_historial_por_metadata_id(tmp_path) -> None:
    ruta = tmp_path / "home-assistant_v2.db"
    con = sqlite3.connect(ruta)
    con.executescript(
        """
        CREATE TABLE states_meta (
            metadata_id INTEGER PRIMARY KEY,
            entity_id TEXT UNIQUE
        );
        CREATE TABLE statistics_meta (
            id INTEGER PRIMARY KEY,
            statistic_id TEXT UNIQUE
        );
        CREATE TABLE states (
            state_id INTEGER PRIMARY KEY,
            metadata_id INTEGER,
            state TEXT
        );
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria'), (2, 'counter.jarvis_hoy');
        INSERT INTO states (state_id, metadata_id, state) VALUES (10, 1, '2');
        INSERT INTO statistics_meta (id, statistic_id)
        VALUES (5, 'counter.jarvis_hoy');
        """
    )
    con.commit()
    con.close()

    resultado = migrar.migrar(tmp_path)

    assert resultado["recorder"] == 3
    con = sqlite3.connect(ruta)
    try:
        assert list(
            con.execute("SELECT metadata_id, entity_id FROM states_meta ORDER BY 1")
        ) == [(1, "sensor.asistente_memoria"), (2, "counter.asistente_hoy")]
        assert list(
            con.execute("SELECT state_id, metadata_id, state FROM states")
        ) == [(10, 1, "2")]
        assert list(
            con.execute("SELECT id, statistic_id FROM statistics_meta")
        ) == [(5, "counter.asistente_hoy")]
    finally:
        con.close()


def test_recorder_omite_si_la_entidad_nueva_ya_tiene_datos(tmp_path) -> None:
    ruta = tmp_path / "home-assistant_v2.db"
    con = sqlite3.connect(ruta)
    con.executescript(
        """
        CREATE TABLE states_meta (metadata_id INTEGER PRIMARY KEY, entity_id TEXT UNIQUE);
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria'), (2, 'sensor.asistente_memoria');
        """
    )
    con.commit()
    con.close()

    resultado = migrar.migrar(tmp_path)

    assert resultado["recorder"] == 0
    assert resultado["recorder_omitidos"]
    con = sqlite3.connect(ruta)
    try:
        assert list(
            con.execute("SELECT metadata_id, entity_id FROM states_meta ORDER BY 1")
        ) == [(1, "sensor.jarvis_memoria"), (2, "sensor.asistente_memoria")]
    finally:
        con.close()


def test_secretos_con_clave_nueva_repetida_no_modifica_el_archivo(tmp_path) -> None:
    secretos = tmp_path / "secrets.yaml"
    original = "jarvis_telefono: notify.iphone\nasistente_telefono: notify.otro\n"
    secretos.write_text(original, encoding="utf-8")

    with pytest.raises(ValueError, match="asistente_telefono"):
        migrar.migrar(tmp_path)

    assert secretos.read_text(encoding="utf-8") == original


def test_instalacion_limpia_no_falla(tmp_path) -> None:
    resultado = migrar.migrar(tmp_path)

    assert resultado == {
        "restore_state": 0,
        "entity_registry": 0,
        "recorder": 0,
        "recorder_omitidos": [],
        "secretos": 0,
    }


def _esperados_del_proyecto() -> tuple[
    dict[str, str],
    dict[str, str],
    dict[str, str],
    dict[str, str],
    dict[str, str | None],
]:
    entidades: set[str] = set()
    unicos: set[str] = set()
    plataformas: dict[str, str] = {}
    unique_ids_entidad: dict[str, str | None] = {}
    for ruta in sorted(MODULOS.glob("*/*.yaml")):
        datos = cargar(ruta)
        for dominio in ("input_boolean", "input_number", "input_text", "counter", "script"):
            for clave in (datos.get(dominio) or {}):
                if isinstance(clave, str) and clave.startswith("asistente_"):
                    entidad = f"{dominio}.{clave}"
                    entidades.add(entidad)
                    unicos.add(clave)
                    plataformas[entidad] = dominio
                    unique_ids_entidad[entidad] = clave
        for automatizacion in datos.get("automation") or []:
            alias = automatizacion.get("alias")
            entidad = None
            if isinstance(alias, str) and slugify(alias).startswith("asistente_"):
                entidad = f"automation.{slugify(alias)}"
                entidades.add(entidad)
            id_automatizacion = automatizacion.get("id")
            if isinstance(id_automatizacion, str) and id_automatizacion.startswith(
                "asistente_"
            ):
                unicos.add(id_automatizacion)
            if entidad is not None:
                plataformas[entidad] = "automation"
                unique_ids_entidad[entidad] = (
                    id_automatizacion
                    if isinstance(id_automatizacion, str)
                    else None
                )
        for seccion in ("template", "rest"):
            for bloque in datos.get(seccion) or []:
                for dominio in ("sensor", "binary_sensor"):
                    for sensor in bloque.get(dominio) or []:
                        nombre = sensor.get("name")
                        entidad = None
                        if isinstance(nombre, str) and slugify(nombre).startswith(
                            "asistente_"
                        ):
                            entidad = f"{dominio}.{slugify(nombre)}"
                            entidades.add(entidad)
                        unique_id = sensor.get("unique_id")
                        if isinstance(unique_id, str) and unique_id.startswith(
                            "asistente_"
                        ):
                            unicos.add(unique_id)
                        if entidad is not None:
                            plataformas[entidad] = seccion
                            unique_ids_entidad[entidad] = (
                                unique_id if isinstance(unique_id, str) else None
                            )
    class Cargador(yaml.SafeLoader):
        pass

    Cargador.add_multi_constructor("!", lambda loader, sufijo, nodo: None)
    configuracion = yaml.load(
        (HA_DIR / "configuration.yaml").read_text(encoding="utf-8"),
        Loader=Cargador,
    )
    for grupo in configuracion.get("notify") or []:
        nombre = grupo.get("name")
        if isinstance(nombre, str) and nombre.startswith("asistente_"):
            entidad = f"notify.{nombre}"
            entidades.add(entidad)
            plataformas[entidad] = str(grupo.get("platform"))
            unique_ids_entidad[entidad] = None
    referencias = set()
    for seccion in ("recorder", "logbook"):
        excluidas = (configuracion.get(seccion) or {}).get("exclude") or {}
        referencias.update(excluidas.get("entities") or [])
    assert referencias <= entidades

    secretos = yaml.safe_load(
        (HA_DIR / "secrets.example.yaml").read_text(encoding="utf-8")
    )
    claves_secretas = {
        clave for clave in secretos if clave.startswith("asistente_")
    }

    def a_viejo(valor: str) -> str:
        dominio, punto, objeto = valor.partition(".")
        if not punto:
            return valor.replace("asistente_", "jarvis_", 1)
        return f"{dominio}.{objeto.replace('asistente_', 'jarvis_', 1)}"

    return (
        {a_viejo(valor): valor for valor in sorted(entidades)},
        {a_viejo(valor): valor for valor in sorted(unicos)},
        {a_viejo(valor): valor for valor in sorted(claves_secretas)},
        {a_viejo(clave): valor for clave, valor in sorted(plataformas.items())},
        {
            a_viejo(clave): (a_viejo(valor) if valor is not None else None)
            for clave, valor in sorted(unique_ids_entidad.items())
        },
    )


def test_lista_explicita_coincide_con_modulos_y_configuracion() -> None:
    entidades, unicos, secretos, plataformas, unique_ids_entidad = (
        _esperados_del_proyecto()
    )

    assert migrar.ENTIDADES == entidades
    assert migrar.UNIQUE_IDS == unicos
    assert migrar.SECRETOS == secretos
    assert migrar.PLATAFORMAS == plataformas
    assert migrar.UNIQUE_ID_POR_ENTIDAD == unique_ids_entidad


def _crear_db(ruta: pathlib.Path) -> None:
    con = sqlite3.connect(ruta)
    con.executescript(
        """
        CREATE TABLE states_meta (
            metadata_id INTEGER PRIMARY KEY,
            entity_id TEXT UNIQUE
        );
        CREATE TABLE statistics_meta (
            id INTEGER PRIMARY KEY,
            statistic_id TEXT UNIQUE
        );
        CREATE TABLE states (
            state_id INTEGER PRIMARY KEY,
            metadata_id INTEGER,
            state TEXT
        );
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria'), (2, 'counter.jarvis_hoy'),
               (3, 'conversation.jarvis_chat');
        INSERT INTO states (state_id, metadata_id, state) VALUES (10, 1, '2');
        INSERT INTO statistics_meta (id, statistic_id)
        VALUES (5, 'counter.jarvis_hoy');
        """
    )
    con.commit()
    con.close()


def test_secretos_conserva_todo_lo_que_no_es_la_clave_y_armar_lo_lee(
    tmp_path,
) -> None:
    secretos = tmp_path / "secrets.yaml"
    original = (
        "# comentario jarvis_telefono: no tocar\r\n"
        'jarvis_core_salud_url: "https://ejemplo.local:8443/v1/health"  # url\r\n'
        "jarvis_telefono: notify.iphone\r\n"
        "otra_clave: valor\r\n"
        "jarvis_clima: 'weather.home'\n"
        "jarvis_tarea_ia: ai_task.ejemplo\n"
        "jarvis_echo_evento_voz: event.ejemplo_evento_de_voz\n"
        "jarvis_echo_hablar: notify.ejemplo_hablar"
    )
    secretos.write_bytes(original.encode("utf-8"))

    resultado = migrar.migrar(tmp_path)

    assert resultado["secretos"] == 6
    esperado = (
        "# comentario jarvis_telefono: no tocar\r\n"
        'asistente_core_salud_url: "https://ejemplo.local:8443/v1/health"  # url\r\n'
        "asistente_telefono: notify.iphone\r\n"
        "otra_clave: valor\r\n"
        "asistente_clima: 'weather.home'\n"
        "asistente_tarea_ia: ai_task.ejemplo\n"
        "asistente_echo_evento_voz: event.ejemplo_evento_de_voz\n"
        "asistente_echo_hablar: notify.ejemplo_hablar"
    )
    assert secretos.read_bytes().decode("utf-8") == esperado
    valores = yaml.safe_load(secretos.read_text(encoding="utf-8"))
    assert valores == {
        "asistente_core_salud_url": "https://ejemplo.local:8443/v1/health",
        "asistente_telefono": "notify.iphone",
        "otra_clave": "valor",
        "asistente_clima": "weather.home",
        "asistente_tarea_ia": "ai_task.ejemplo",
        "asistente_echo_evento_voz": "event.ejemplo_evento_de_voz",
        "asistente_echo_hablar": "notify.ejemplo_hablar",
    }
    destino = tmp_path / "packages"
    subprocess.run(
        [
            sys.executable,
            str(HA_DIR / "armar.py"),
            str(destino),
            "--secretos",
            str(secretos),
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    assert (destino / "asistente_memoria.yaml").is_file()


def test_no_toca_conversation_ni_entidades_ni_secretos_ajenos(tmp_path, capsys) -> None:
    storage = tmp_path / ".storage"
    _guardar(
        storage / "core.restore_state",
        {
            "version": 1,
            "data": [
                {
                    "state": {
                        "entity_id": "sensor.jarvis_memoria",
                        "state": "1",
                        "attributes": {
                            "friendly_name": "Jarvis memoria",
                            "notas": ["2026-12-01: una"],
                        },
                    }
                },
                {
                    "state": {
                        "entity_id": "conversation.jarvis_chat",
                        "state": "unknown",
                        "attributes": {"friendly_name": "Jarvis Chat"},
                    }
                },
                {
                    "state": {
                        "entity_id": "light.jarvis_escritorio",
                        "state": "on",
                        "attributes": {"friendly_name": "Jarvis: escritorio"},
                    }
                },
            ],
        },
    )
    _guardar(
        storage / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "original_name": "Jarvis memoria",
                        "platform": "template",
                    },
                    {
                        "entity_id": "conversation.jarvis_chat",
                        "unique_id": "chat_agent",
                        "original_name": "Jarvis Chat",
                        "platform": "conversation",
                    },
                    {
                        "entity_id": "light.jarvis_escritorio",
                        "unique_id": "jarvis_desk_01",
                        "original_name": "Jarvis escritorio",
                        "platform": "mqtt",
                    },
                ]
            },
        },
    )
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text(
        "jarvis_telefono: notify.iphone\njarvis_api_propia: token-propio\n",
        encoding="utf-8",
    )
    _crear_db(tmp_path / "home-assistant_v2.db")

    codigo = migrar.main([str(tmp_path)])
    salida = capsys.readouterr().out

    assert codigo == 0
    estados = json.loads((storage / "core.restore_state").read_text(encoding="utf-8"))
    por_id = {item["state"]["entity_id"]: item["state"] for item in estados["data"]}
    assert set(por_id) == {
        "sensor.asistente_memoria",
        "conversation.jarvis_chat",
        "light.jarvis_escritorio",
    }
    assert por_id["conversation.jarvis_chat"]["attributes"]["friendly_name"] == (
        "Jarvis Chat"
    )
    assert por_id["light.jarvis_escritorio"]["attributes"]["friendly_name"] == (
        "Jarvis: escritorio"
    )
    registro = json.loads(
        (storage / "core.entity_registry").read_text(encoding="utf-8")
    )
    entidades = {e["entity_id"]: e for e in registro["data"]["entities"]}
    assert entidades["conversation.jarvis_chat"]["unique_id"] == "chat_agent"
    assert entidades["light.jarvis_escritorio"]["unique_id"] == "jarvis_desk_01"
    texto_secretos = secretos.read_text(encoding="utf-8")
    assert "asistente_telefono: notify.iphone" in texto_secretos
    assert "jarvis_api_propia: token-propio" in texto_secretos
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT metadata_id, entity_id FROM states_meta ORDER BY 1")
        ) == [
            (1, "sensor.asistente_memoria"),
            (2, "counter.asistente_hoy"),
            (3, "conversation.jarvis_chat"),
        ]
    finally:
        con.close()
    for valor in (
        "conversation.jarvis_chat",
        "light.jarvis_escritorio",
        "jarvis_desk_01",
        "jarvis_api_propia",
    ):
        assert f"no tocado: {valor}" in salida


def _base_old(tmp_path: pathlib.Path) -> None:
    storage = tmp_path / ".storage"
    _guardar(
        storage / "core.restore_state",
        {
            "version": 1,
            "data": [
                {
                    "state": {
                        "entity_id": "sensor.jarvis_memoria",
                        "state": "1",
                        "attributes": {
                            "friendly_name": "Jarvis memoria",
                            "notas": ["2026-12-01: una"],
                        },
                    }
                },
                {
                    "state": {
                        "entity_id": "input_boolean.jarvis_control",
                        "state": "on",
                        "attributes": {},
                    }
                },
            ],
        },
    )
    _guardar(
        storage / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "original_name": "Jarvis memoria",
                        "platform": "template",
                    }
                ]
            },
        },
    )
    (tmp_path / "secrets.yaml").write_text(
        "jarvis_telefono: notify.iphone\n", encoding="utf-8"
    )
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    con.executescript(
        """
        CREATE TABLE states_meta (metadata_id INTEGER PRIMARY KEY, entity_id TEXT UNIQUE);
        CREATE TABLE statistics_meta (id INTEGER PRIMARY KEY, statistic_id TEXT UNIQUE);
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria');
        INSERT INTO statistics_meta (id, statistic_id)
        VALUES (5, 'counter.jarvis_hoy');
        """
    )
    con.commit()
    con.close()


def _instantanea(raiz: pathlib.Path) -> dict[str, bytes]:
    return {
        str(ruta.relative_to(raiz)): ruta.read_bytes()
        for ruta in sorted(raiz.rglob("*"))
        if ruta.is_file()
    }


def test_destino_asistente_existente_en_estado_detiene_sin_escribir(tmp_path) -> None:
    _base_old(tmp_path)
    _guardar(
        tmp_path / ".storage" / "core.restore_state",
        {
            "version": 1,
            "data": [
                {
                    "state": {
                        "entity_id": "sensor.jarvis_memoria",
                        "state": "1",
                        "attributes": {"notas": ["nota vieja"]},
                    }
                },
                {
                    "state": {
                        "entity_id": "sensor.asistente_memoria",
                        "state": "0",
                        "attributes": {"notas": []},
                    }
                },
            ],
        },
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError, match=r"sensor\.asistente_memoria"):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_destino_asistente_existente_en_registro_detiene_sin_escribir(tmp_path) -> None:
    _base_old(tmp_path)
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "original_name": "Jarvis memoria",
                        "platform": "template",
                    },
                    {
                        "entity_id": "sensor.asistente_memoria",
                        "unique_id": "asistente_memoria",
                        "original_name": "Asistente memoria",
                        "platform": "template",
                    },
                ]
            },
        },
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError, match=r"sensor\.asistente_memoria"):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_json_invalido_no_escribe_nada(tmp_path) -> None:
    _base_old(tmp_path)
    (tmp_path / ".storage" / "core.entity_registry").write_text(
        "{invalido", encoding="utf-8"
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_base_bloqueada_no_escribe_nada(tmp_path) -> None:
    _base_old(tmp_path)
    antes = _instantanea(tmp_path)
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    con.execute("BEGIN EXCLUSIVE")
    try:
        with pytest.raises(sqlite3.OperationalError):
            migrar.migrar(tmp_path)
    finally:
        con.rollback()
        con.close()

    assert _instantanea(tmp_path) == antes


def test_conserva_permisos_y_dueno(tmp_path) -> None:
    _base_old(tmp_path)
    rutas = [
        tmp_path / ".storage" / "core.restore_state",
        tmp_path / ".storage" / "core.entity_registry",
        tmp_path / "secrets.yaml",
    ]
    modos = [0o600, 0o640, 0o644]
    for ruta, modo in zip(rutas, modos):
        ruta.chmod(modo)
    antes = {ruta: (ruta.stat().st_uid, ruta.stat().st_gid) for ruta in rutas}

    migrar.migrar(tmp_path)

    for ruta, modo in zip(rutas, modos):
        assert stat.S_IMODE(ruta.stat().st_mode) == modo
        assert (ruta.stat().st_uid, ruta.stat().st_gid) == antes[ruta]
    assert not [
        ruta
        for ruta in tmp_path.rglob("*")
        if ruta.is_file() and ruta.name.startswith(".")
    ]


@pytest.mark.parametrize(
    "objetivo",
    ["secrets.yaml", "core.restore_state", "core.entity_registry"],
)
def test_fallo_a_mitad_se_resuelve_repitiendo(tmp_path, monkeypatch, objetivo) -> None:
    _base_old(tmp_path)
    original = migrar._escribir_atomico

    def falla(ruta, contenido):
        if ruta.name == objetivo:
            raise OSError("disco lleno")
        return original(ruta, contenido)

    monkeypatch.setattr(migrar, "_escribir_atomico", falla)
    with pytest.raises(OSError):
        migrar.migrar(tmp_path)
    estado = _instantanea(tmp_path)
    for nombre in ("core.restore_state", "core.entity_registry"):
        assert json.loads(estado[f".storage/{nombre}"].decode("utf-8"))
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT entity_id FROM states_meta ORDER BY 1")
        ) == [("sensor.jarvis_memoria",)]
    finally:
        con.close()

    monkeypatch.setattr(migrar, "_escribir_atomico", original)
    resultado = migrar.migrar(tmp_path)

    assert resultado["recorder"] == 2
    estados = json.loads(
        (tmp_path / ".storage" / "core.restore_state").read_text(encoding="utf-8")
    )
    assert {item["state"]["entity_id"] for item in estados["data"]} == {
        "sensor.asistente_memoria",
        "input_boolean.asistente_control",
    }
    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    assert [e["entity_id"] for e in registro["data"]["entities"]] == [
        "sensor.asistente_memoria"
    ]
    assert "asistente_telefono: notify.iphone" in (
        tmp_path / "secrets.yaml"
    ).read_text(encoding="utf-8")
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT entity_id FROM states_meta ORDER BY 1")
        ) == [("sensor.asistente_memoria",)]
        assert list(
            con.execute("SELECT statistic_id FROM statistics_meta ORDER BY 1")
        ) == [("counter.asistente_hoy",)]
    finally:
        con.close()
    assert not [
        ruta
        for ruta in tmp_path.rglob("*")
        if ruta.is_file() and ruta.name.startswith(".")
    ]


def test_fallo_al_confirmar_bd_se_resuelve_repitiendo(tmp_path, monkeypatch) -> None:
    _base_old(tmp_path)
    original = migrar._confirmar

    def falla(con):
        raise sqlite3.OperationalError("disco lleno")

    monkeypatch.setattr(migrar, "_confirmar", falla)
    with pytest.raises(sqlite3.OperationalError):
        migrar.migrar(tmp_path)
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT entity_id FROM states_meta ORDER BY 1")
        ) == [("sensor.jarvis_memoria",)]
    finally:
        con.close()
    assert "asistente_telefono: notify.iphone" in (
        tmp_path / "secrets.yaml"
    ).read_text(encoding="utf-8")

    monkeypatch.setattr(migrar, "_confirmar", original)
    resultado = migrar.migrar(tmp_path)

    assert resultado["restore_state"] == 0
    assert resultado["entity_registry"] == 0
    assert resultado["secretos"] == 0
    assert resultado["recorder"] == 2
    con = sqlite3.connect(tmp_path / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT entity_id FROM states_meta ORDER BY 1")
        ) == [("sensor.asistente_memoria",)]
        assert list(
            con.execute("SELECT statistic_id FROM statistics_meta ORDER BY 1")
        ) == [("counter.asistente_hoy",)]
    finally:
        con.close()


def test_simular_muestra_cambios_y_no_escribe(tmp_path, capsys) -> None:
    _base_old(tmp_path)
    antes = _instantanea(tmp_path)

    codigo = migrar.main([str(tmp_path), "--simular"])
    salida = capsys.readouterr().out

    assert codigo == 0
    assert "sensor.jarvis_memoria -> sensor.asistente_memoria" in salida
    assert "jarvis_telefono -> asistente_telefono" in salida
    assert "states_meta" in salida
    assert _instantanea(tmp_path) == antes


def test_migra_deleted_entities_del_proyecto(tmp_path) -> None:
    _base_old(tmp_path)
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [],
                "deleted_entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "name": "Jarvis memoria",
                        "platform": "template",
                    },
                    {
                        "entity_id": "light.jarvis_ajena",
                        "unique_id": "jarvis_ajena_old",
                        "name": "Jarvis: ajena",
                        "platform": "mqtt",
                    },
                ],
            },
        },
    )

    resultado = migrar.migrar(tmp_path)

    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    borradas = registro["data"]["deleted_entities"]
    assert borradas[0] == {
        "entity_id": "sensor.asistente_memoria",
        "unique_id": "asistente_memoria",
        "name": "Asistente memoria",
        "platform": "template",
    }
    assert borradas[1] == {
        "entity_id": "light.jarvis_ajena",
        "unique_id": "jarvis_ajena_old",
        "name": "Jarvis: ajena",
        "platform": "mqtt",
    }
    assert resultado["entity_registry"] == 1


def test_recorder_en_wal_con_archivos_wal_y_shm_migra_bien(tmp_path) -> None:
    ruta = tmp_path / "home-assistant_v2.db"
    escritor = sqlite3.connect(ruta)
    assert escritor.execute("PRAGMA journal_mode=WAL").fetchone() == ("wal",)
    escritor.executescript(
        """
        CREATE TABLE states_meta (metadata_id INTEGER PRIMARY KEY, entity_id TEXT UNIQUE);
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria');
        """
    )
    escritor.commit()
    lector = sqlite3.connect(ruta)
    lector.execute("SELECT count(*) FROM states_meta").fetchone()
    escritor.close()
    assert (tmp_path / "home-assistant_v2.db-wal").is_file()
    assert (tmp_path / "home-assistant_v2.db-shm").is_file()

    resultado = migrar.migrar(tmp_path)

    assert resultado["recorder"] == 1
    lector.close()
    con = sqlite3.connect(ruta)
    try:
        assert list(
            con.execute("SELECT metadata_id, entity_id FROM states_meta")
        ) == [(1, "sensor.asistente_memoria")]
    finally:
        con.close()
    assert not (tmp_path / "home-assistant_v2.db-wal").exists()
    assert not (tmp_path / "home-assistant_v2.db-shm").exists()


def test_guia_detiene_antes_de_respaldar_y_comprueba_el_respaldo() -> None:
    contenido = (HA_DIR / "README.md").read_text(encoding="utf-8")
    despliegue = contenido.split("### Orden de despliegue", 1)[1].split(
        "### Nombres", 1
    )[0]
    assert despliegue.index("Detén Core, la skill y Home Assistant") < (
        despliegue.index("**Respalda**")
    )
    bloque_respaldo = _bloque_guia(contenido, "tar -czf")
    assert "tar -tzf" in bloque_respaldo
    bloque_vuelta = _bloque_guia(contenido, "tar -xzf")
    assert bloque_vuelta.index("tar -tzf") < bloque_vuelta.index("rm ")


def test_guia_de_migracion_es_exacta_y_cubre_datos_propios() -> None:
    guia = (HA_DIR / "README.md").read_text(encoding="utf-8")

    assert "No reemplaces `configuration.yaml`" in guia
    assert "reemplaza `configuration.yaml` por el nuevo" not in guia
    assert "- sensor.jarvis_memoria         → - sensor.asistente_memoria" in guia
    assert "name: jarvis_aviso` → `name: asistente_aviso" in guia
    assert "deleted_entities" in guia
    assert "home-assistant_v2.db-wal" in guia
    assert "home-assistant_v2.db-shm" in guia
    assert ".storage/lovelace*" in guia
    assert "automations.yaml" in guia and "scripts.yaml" in guia and "scenes.yaml" in guia
    assert "--simular" in guia
    assert "no tocado" in guia


def test_punta_a_punta_respaldo_migracion_armar_y_vuelta_atras(tmp_path) -> None:
    config = tmp_path / "config"
    config.mkdir()
    storage = config / ".storage"
    _guardar(
        storage / "core.restore_state",
        {
            "version": 1,
            "data": [
                {
                    "state": {
                        "entity_id": "sensor.jarvis_memoria",
                        "state": "2",
                        "attributes": {
                            "friendly_name": "Jarvis memoria",
                            "notas": ["2026-12-01: una", "2026-12-02: dos"],
                        },
                    }
                },
                {
                    "state": {
                        "entity_id": "counter.jarvis_hoy",
                        "state": "7",
                        "attributes": {},
                    }
                },
                {
                    "state": {
                        "entity_id": "input_number.jarvis_tope",
                        "state": "40",
                        "attributes": {},
                    }
                },
                {
                    "state": {
                        "entity_id": "input_boolean.jarvis_control",
                        "state": "on",
                        "attributes": {},
                    }
                },
                {
                    "state": {
                        "entity_id": "input_boolean.jarvis_pasivo",
                        "state": "on",
                        "attributes": {},
                    }
                },
                {
                    "state": {
                        "entity_id": "input_text.jarvis_tele_conexion",
                        "state": "media_player.tv|media_player.echo|tv_speaker|1|0",
                        "attributes": {},
                    }
                },
            ],
        },
    )
    _guardar(
        storage / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "original_name": "Jarvis memoria",
                        "platform": "template",
                    },
                    {
                        "entity_id": "binary_sensor.jarvis_core",
                        "unique_id": "jarvis_core_salud",
                        "original_name": "Jarvis Core",
                        "platform": "rest",
                    },
                ],
                "deleted_entities": [
                    {
                        "entity_id": "binary_sensor.jarvis_core_caido",
                        "unique_id": "jarvis_core_caido",
                        "name": "Jarvis Core caido",
                        "platform": "template",
                    }
                ],
            },
        },
    )
    (config / "configuration.yaml").write_text(
        "homeassistant:\n  name: Mi casa\nrecorder:\n  exclude:\n    entities:\n"
        "      - sensor.jarvis_memoria\n",
        encoding="utf-8",
    )
    secretos = config / "secrets.yaml"
    secretos.write_text(
        "# claves de ejemplo\r\n"
        'jarvis_core_salud_url: "https://ejemplo.local:8443/v1/health"\r\n'
        "jarvis_telefono: notify.iphone\r\n"
        "jarvis_clima: weather.home\r\n"
        "jarvis_tarea_ia: ai_task.ejemplo\r\n"
        "jarvis_echo_evento_voz: event.ejemplo_evento_de_voz\r\n"
        "jarvis_echo_hablar: notify.ejemplo_hablar",
        encoding="utf-8",
    )
    _guardar(
        storage / "core.config_entries",
        {"version": 1, "data": {"entries": []}},
    )
    _crear_db(config / "home-assistant_v2.db")
    paquetes = config / "packages"
    paquetes.mkdir()
    (paquetes / "jarvis_memoria.yaml").write_text("script: {}\n", encoding="utf-8")

    respaldo = tmp_path / "respaldo.tgz"
    with tarfile.open(respaldo, "w:gz") as archivo:
        archivo.add(config, arcname="config")
    original = _instantanea(config)

    resultado = migrar.migrar(config)
    assert resultado["restore_state"] == 6
    assert resultado["entity_registry"] == 3
    assert resultado["recorder"] == 3
    assert resultado["secretos"] == 6

    estados = json.loads(
        (storage / "core.restore_state").read_text(encoding="utf-8")
    )
    por_id = {item["state"]["entity_id"]: item["state"] for item in estados["data"]}
    assert por_id["sensor.asistente_memoria"]["attributes"]["notas"] == [
        "2026-12-01: una",
        "2026-12-02: dos",
    ]
    assert por_id["counter.asistente_hoy"]["state"] == "7"
    assert por_id["input_number.asistente_tope"]["state"] == "40"
    assert por_id["input_boolean.asistente_control"]["state"] == "on"
    assert por_id["input_boolean.asistente_pasivo"]["state"] == "on"
    assert por_id["input_text.asistente_tele_conexion"]["state"] == (
        "media_player.tv|media_player.echo|tv_speaker|1|0"
    )
    registro = json.loads(
        (storage / "core.entity_registry").read_text(encoding="utf-8")
    )
    entidades = {e["entity_id"]: e for e in registro["data"]["entities"]}
    assert entidades["binary_sensor.asistente_core"]["original_name"] == "Asistente Core"
    assert entidades["binary_sensor.asistente_core"]["unique_id"] == (
        "asistente_core_salud"
    )
    assert registro["data"]["deleted_entities"][0]["entity_id"] == (
        "binary_sensor.asistente_core_caido"
    )
    assert yaml.safe_load(secretos.read_text(encoding="utf-8"))[
        "asistente_telefono"
    ] == "notify.iphone"
    con = sqlite3.connect(config / "home-assistant_v2.db")
    try:
        assert list(
            con.execute("SELECT metadata_id, entity_id FROM states_meta ORDER BY 1")
        ) == [
            (1, "sensor.asistente_memoria"),
            (2, "counter.asistente_hoy"),
            (3, "conversation.jarvis_chat"),
        ]
        assert list(
            con.execute("SELECT state_id, metadata_id, state FROM states")
        ) == [(10, 1, "2")]
        assert list(
            con.execute("SELECT id, statistic_id FROM statistics_meta")
        ) == [(5, "counter.asistente_hoy")]
    finally:
        con.close()
    for viejo in paquetes.glob("jarvis*.yaml"):
        viejo.unlink()
    paquetes.rmdir()
    subprocess.run(
        [
            sys.executable,
            str(HA_DIR / "armar.py"),
            str(paquetes),
            "jarvis",
            "memoria",
            "volumen",
            "vigia",
            "recordatorios",
            "tele",
            "tele_reinicio",
            "--secretos",
            str(secretos),
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    assert sorted(ruta.name for ruta in paquetes.iterdir()) == [
        "asistente.yaml",
        "asistente_memoria.yaml",
        "asistente_recordatorios.yaml",
        "asistente_tele.yaml",
        "asistente_tele_reinicio.yaml",
        "asistente_vigia.yaml",
        "asistente_volumen.yaml",
    ]

    for ruta in list(config.iterdir()):
        if ruta.is_dir():
            shutil.rmtree(ruta)
        else:
            ruta.unlink()
    with tarfile.open(respaldo, "r:gz") as archivo:
        archivo.extractall(tmp_path, filter="data")
    assert _instantanea(config) == original


def _bloques_sh(contenido: str) -> list[str]:
    bloques = []
    for parte in contenido.split("```sh\n")[1:]:
        bloque, _, _ = parte.partition("```")
        bloques.append(bloque)
    return bloques


def _bloque_guia(contenido: str, marca: str) -> str:
    [bloque] = [bloque for bloque in _bloques_sh(contenido) if marca in bloque]
    return bloque


def _shells_disponibles() -> list[str]:
    shells = [shell for shell in ("bash", "zsh") if shutil.which(shell)]
    if not shells:
        pytest.skip("no hay bash ni zsh")
    return shells


def _caso_guia(
    caso: pathlib.Path,
    *,
    con_wal: bool,
    yamls: tuple[str, ...],
) -> tuple[pathlib.Path, pathlib.Path, pathlib.Path]:
    config = caso / "config"
    fuera = caso / "fuera"
    otro = caso / "otro"
    for carpeta in (config / ".storage", config / "packages", fuera, otro):
        carpeta.mkdir(parents=True, exist_ok=True)
    (config / ".storage" / "core.restore_state").write_text(
        '{"version": 1, "data": []}\n', encoding="utf-8"
    )
    (config / ".storage" / "lovelace.dashboard").write_text(
        '{"version": 1, "data": {}}\n', encoding="utf-8"
    )
    (config / "configuration.yaml").write_text(
        "homeassistant:\n  name: Mi casa\n", encoding="utf-8"
    )
    (config / "secrets.yaml").write_text(
        "jarvis_telefono: notify.iphone\n", encoding="utf-8"
    )
    (config / "packages" / "jarvis_memoria.yaml").write_text(
        "script: {}\n", encoding="utf-8"
    )
    (config / "home-assistant_v2.db").write_bytes(b"base")
    if con_wal:
        (config / "home-assistant_v2.db-wal").write_bytes(b"wal")
        (config / "home-assistant_v2.db-shm").write_bytes(b"shm")
    for nombre in yamls:
        (config / nombre).write_text("# propio\n", encoding="utf-8")
    return config, fuera / "respaldo-ha-antes-asistente.tgz", otro


def _ejecutar_guia(
    shell: str, bloque: str, config: pathlib.Path, respaldo: pathlib.Path, cwd: pathlib.Path
) -> subprocess.CompletedProcess[str]:
    script = bloque.replace(
        "/ruta/a/config", str(config)
    ).replace("/ruta/al/respaldo-ha-antes-asistente.tgz", str(respaldo))
    return subprocess.run(
        [shell, "-c", script],
        cwd=cwd,
        capture_output=True,
        text=True,
    )


@pytest.mark.parametrize(
    ("con_wal", "yamls"),
    [
        (True, ("automations.yaml", "scripts.yaml", "scenes.yaml")),
        (False, ()),
        (False, ("automations.yaml",)),
    ],
)
def test_guia_respaldo_y_vuelta_atras_en_bash_y_zsh(
    tmp_path, con_wal: bool, yamls: tuple[str, ...]
) -> None:
    contenido = (HA_DIR / "README.md").read_text(encoding="utf-8")
    bloque_respaldo = _bloque_guia(contenido, "tar -czf")
    bloque_vuelta = _bloque_guia(contenido, "tar -xzf")
    for shell in _shells_disponibles():
        caso = tmp_path / shell
        config, respaldo, otro = _caso_guia(
            caso, con_wal=con_wal, yamls=yamls
        )
        original = _instantanea(config)

        resultado = _ejecutar_guia(
            shell, bloque_respaldo, config, respaldo, otro
        )

        assert resultado.returncode == 0, resultado.stderr
        assert respaldo.is_file()
        assert not respaldo.is_relative_to(config)
        assert stat.S_IMODE(respaldo.stat().st_mode) == 0o600
        with tarfile.open(respaldo, "r:gz") as archivo:
            nombres = {
                miembro.name.removeprefix("./")
                for miembro in archivo.getmembers()
            }
        esperados = {
            ".storage/core.restore_state",
            ".storage/lovelace.dashboard",
            "configuration.yaml",
            "secrets.yaml",
            "packages/jarvis_memoria.yaml",
            "home-assistant_v2.db",
        } | set(yamls)
        if con_wal:
            esperados |= {
                "home-assistant_v2.db-wal",
                "home-assistant_v2.db-shm",
            }
        assert esperados <= nombres
        for opcional in (
            "home-assistant_v2.db-wal",
            "home-assistant_v2.db-shm",
            "automations.yaml",
            "scripts.yaml",
            "scenes.yaml",
        ):
            if opcional not in esperados:
                assert opcional not in nombres

        (config / "configuration.yaml").write_text(
            "homeassistant:\n  name: Cambiada\n", encoding="utf-8"
        )
        (config / "secrets.yaml").write_text(
            "asistente_telefono: notify.otro\n", encoding="utf-8"
        )
        (config / ".storage" / "core.restore_state").write_text(
            '{"version": 1, "data": [{"state": {"entity_id": "sensor.asistente_memoria"}}]}\n',
            encoding="utf-8",
        )
        (config / "packages" / "jarvis_memoria.yaml").unlink()
        (config / "packages" / "asistente_memoria.yaml").write_text(
            "script: {}\n", encoding="utf-8"
        )
        for nombre in yamls:
            (config / nombre).write_text("# editado\n", encoding="utf-8")
        (config / "home-assistant_v2.db").write_bytes(b"base migrada")
        (config / "home-assistant_v2.db-wal").write_bytes(b"wal nuevo")
        (config / "home-assistant_v2.db-shm").write_bytes(b"shm nuevo")
        distinto = _instantanea(config)
        assert distinto != original

        vuelta = _ejecutar_guia(shell, bloque_vuelta, config, respaldo, otro)

        assert vuelta.returncode == 0, vuelta.stderr
        assert _instantanea(config) == original


@pytest.mark.parametrize("shell", ["bash", "zsh"])
def test_guia_vuelta_atras_comprueba_el_respaldo_antes_de_borrar(
    tmp_path, shell: str
) -> None:
    if shutil.which(shell) is None:
        pytest.skip(f"no está {shell}")
    contenido = (HA_DIR / "README.md").read_text(encoding="utf-8")
    bloque_respaldo = _bloque_guia(contenido, "tar -czf")
    bloque_vuelta = _bloque_guia(contenido, "tar -xzf")
    caso = tmp_path / shell
    config, respaldo, otro = _caso_guia(
        caso,
        con_wal=True,
        yamls=("automations.yaml", "scripts.yaml", "scenes.yaml"),
    )
    resultado = _ejecutar_guia(shell, bloque_respaldo, config, respaldo, otro)
    assert resultado.returncode == 0, resultado.stderr
    (config / "packages" / "jarvis_memoria.yaml").unlink()
    (config / "packages" / "asistente_memoria.yaml").write_text(
        "script: {}\n", encoding="utf-8"
    )
    (config / "home-assistant_v2.db-wal").write_bytes(b"wal migrado")
    antes = _instantanea(config)
    respaldo.write_bytes(b"esto no es un tgz")

    vuelta = _ejecutar_guia(shell, bloque_vuelta, config, respaldo, otro)

    assert vuelta.returncode != 0
    assert _instantanea(config) == antes


def test_no_toca_ajenas_con_mismo_unique_id_en_otra_plataforma(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "original_name": "Jarvis memoria",
                    },
                    {
                        "entity_id": "sensor.mi_sensor_mqtt",
                        "unique_id": "jarvis_memoria",
                        "platform": "mqtt",
                        "original_name": "Jarvis: sensor propio",
                    },
                    {
                        "entity_id": "switch.mi_switch",
                        "unique_id": "jarvis_pasivo",
                        "platform": "esphome",
                        "original_name": "Jarvis: enchufe",
                    },
                ]
            },
        },
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["entity_registry"] == 1
    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    entidades = {e["entity_id"]: e for e in registro["data"]["entities"]}
    assert entidades["sensor.asistente_memoria"]["unique_id"] == "asistente_memoria"
    assert entidades["sensor.mi_sensor_mqtt"] == {
        "entity_id": "sensor.mi_sensor_mqtt",
        "unique_id": "jarvis_memoria",
        "platform": "mqtt",
        "original_name": "Jarvis: sensor propio",
    }
    assert entidades["switch.mi_switch"] == {
        "entity_id": "switch.mi_switch",
        "unique_id": "jarvis_pasivo",
        "platform": "esphome",
        "original_name": "Jarvis: enchufe",
    }


def test_ajena_con_entity_id_o_unique_id_de_la_lista_aparece_en_no_tocados(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "sensor_mqtt_propio",
                        "platform": "mqtt",
                        "original_name": "Jarvis memoria",
                    },
                    {
                        "entity_id": "sensor.mi_sensor_mqtt",
                        "unique_id": "jarvis_memoria",
                        "platform": "mqtt",
                        "original_name": "Jarvis: sensor propio",
                    },
                ]
            },
        },
    )
    antes = _instantanea(tmp_path)

    resultado, acciones, no_tocados = migrar.simular(tmp_path)

    assert resultado["entity_registry"] == 0
    assert acciones == []
    assert "sensor.jarvis_memoria (core.entity_registry)" in no_tocados
    assert "jarvis_memoria (core.entity_registry)" in no_tocados
    assert _instantanea(tmp_path) == antes


def test_entity_id_de_la_lista_con_plataforma_ajena_no_es_proyecto(tmp_path) -> None:
    original = {
        "version": 1,
        "data": {
            "entities": [
                {
                    "entity_id": "sensor.jarvis_memoria",
                    "unique_id": "sensor_mqtt_propio",
                    "platform": "mqtt",
                    "original_name": "Jarvis memoria",
                }
            ]
        },
    }
    _guardar(tmp_path / ".storage" / "core.entity_registry", original)
    antes = _instantanea(tmp_path)

    resultado = migrar.migrar(tmp_path)

    assert resultado["entity_registry"] == 0
    assert _instantanea(tmp_path) == antes


def test_manual_rename_conserva_entity_id_y_solo_cambia_unique_id(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.mi_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "original_name": "Jarvis memoria",
                    }
                ],
                "deleted_entities": [
                    {
                        "entity_id": "binary_sensor.mi_caido",
                        "unique_id": "jarvis_core_caido",
                        "platform": "template",
                        "name": "Jarvis Core caido",
                    }
                ],
            },
        },
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["entity_registry"] == 2
    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    assert registro["data"]["entities"] == [
        {
            "entity_id": "sensor.mi_memoria",
            "unique_id": "asistente_memoria",
            "platform": "template",
            "original_name": "Jarvis memoria",
        }
    ]
    assert registro["data"]["deleted_entities"] == [
        {
            "entity_id": "binary_sensor.mi_caido",
            "unique_id": "asistente_core_caido",
            "platform": "template",
            "name": "Jarvis Core caido",
        }
    ]


def test_migra_deleted_repetidas_y_compartidas_con_activa(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "original_name": "Jarvis memoria",
                    }
                ],
                "deleted_entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria_viejo",
                        "platform": "template",
                        "name": "Jarvis memoria",
                    },
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "uid_2",
                        "platform": "template",
                        "name": None,
                    },
                ],
            },
        },
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["entity_registry"] == 3
    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    assert registro["data"]["entities"][0]["entity_id"] == "sensor.asistente_memoria"
    assert registro["data"]["entities"][0]["unique_id"] == "asistente_memoria"
    borradas = registro["data"]["deleted_entities"]
    assert [entrada["entity_id"] for entrada in borradas] == [
        "sensor.asistente_memoria",
        "sensor.asistente_memoria",
    ]
    assert [entrada["unique_id"] for entrada in borradas] == [
        "jarvis_memoria_viejo",
        "uid_2",
    ]
    assert borradas[0]["name"] == "Asistente memoria"
    assert borradas[1]["name"] is None


def test_destino_asistente_existente_en_deleted_detiene_sin_escribir(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [],
                "deleted_entities": [
                    {
                        "entity_id": "sensor.asistente_memoria",
                        "unique_id": "asistente_memoria",
                        "platform": "template",
                        "name": "Asistente memoria",
                    },
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "name": "Jarvis memoria",
                    },
                ],
            },
        },
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError, match="asistente_memoria"):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_colision_de_clave_en_activa_con_otro_entity_id_detiene_sin_escribir(
    tmp_path,
) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "original_name": "Jarvis memoria",
                    },
                    {
                        "entity_id": "sensor.otra_cosa",
                        "unique_id": "asistente_memoria",
                        "platform": "template",
                        "original_name": "Otra cosa",
                    },
                ]
            },
        },
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError, match="asistente_memoria"):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_colision_de_entity_id_en_activa_con_otra_clave_detiene_sin_escribir(
    tmp_path,
) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "original_name": "Jarvis memoria",
                    },
                    {
                        "entity_id": "sensor.asistente_memoria",
                        "unique_id": "clave_ajena",
                        "platform": "template",
                        "original_name": "Asistente memoria",
                    },
                ]
            },
        },
    )
    antes = _instantanea(tmp_path)

    with pytest.raises(ValueError, match=r"sensor\.asistente_memoria"):
        migrar.migrar(tmp_path)

    assert _instantanea(tmp_path) == antes


def test_activa_y_borrada_pueden_compartir_clave_y_entity_id(tmp_path) -> None:
    _guardar(
        tmp_path / ".storage" / "core.entity_registry",
        {
            "version": 1,
            "data": {
                "entities": [
                    {
                        "entity_id": "sensor.asistente_memoria",
                        "unique_id": "asistente_memoria",
                        "platform": "template",
                        "original_name": "Asistente memoria",
                    }
                ],
                "deleted_entities": [
                    {
                        "entity_id": "sensor.jarvis_memoria",
                        "unique_id": "jarvis_memoria",
                        "platform": "template",
                        "name": "Jarvis memoria",
                    }
                ],
            },
        },
    )

    resultado = migrar.migrar(tmp_path)

    assert resultado["entity_registry"] == 1
    registro = json.loads(
        (tmp_path / ".storage" / "core.entity_registry").read_text(encoding="utf-8")
    )
    assert registro["data"]["entities"][0]["entity_id"] == "sensor.asistente_memoria"
    assert registro["data"]["deleted_entities"][0] == {
        "entity_id": "sensor.asistente_memoria",
        "unique_id": "asistente_memoria",
        "platform": "template",
        "name": "Asistente memoria",
    }


def test_secretos_ignora_claves_anidadas_y_bloques_multilinea(tmp_path) -> None:
    secretos = tmp_path / "secrets.yaml"
    original = (
        "mi_mapa:\n"
        "  jarvis_telefono: valor_anidado_no_tocar\n"
        "  asistente_core_salud_url: tampoco_es_clave\n"
        "texto_multilinea: |\n"
        "  jarvis_core_salud_url: no_es_clave\n"
        "  jarvis_echo_hablar: no_es_clave\n"
        "otra_clave: valor\n"
    )
    secretos.write_bytes(original.encode("utf-8"))

    resultado = migrar.migrar(tmp_path)

    assert resultado["secretos"] == 0
    assert secretos.read_bytes() == original.encode("utf-8")


def test_secretos_migra_solo_primer_nivel_aunque_haya_repetidas_anidadas(
    tmp_path,
) -> None:
    secretos = tmp_path / "secrets.yaml"
    original = (
        "# comentario\n"
        "jarvis_telefono: notify.iphone # inline\n"
        "'jarvis_clima': 'weather.home'\n"
        '"jarvis_tarea_ia" : "ai_task.ejemplo"\n'
        "mi_bloque:\n"
        "  jarvis_telefono: valor_anidado_no_tocar\n"
        "  jarvis_echo_hablar: tambien_anidado\n"
        "texto_multilinea: |\n"
        "  jarvis_core_salud_url: no_es_clave\n"
        "  asistente_telefono: no_existe_como_clave\n"
        "jarvis_echo_evento_voz: event.voz"
    )
    esperado = (
        "# comentario\n"
        "asistente_telefono: notify.iphone # inline\n"
        "'asistente_clima': 'weather.home'\n"
        '"asistente_tarea_ia" : "ai_task.ejemplo"\n'
        "mi_bloque:\n"
        "  jarvis_telefono: valor_anidado_no_tocar\n"
        "  jarvis_echo_hablar: tambien_anidado\n"
        "texto_multilinea: |\n"
        "  jarvis_core_salud_url: no_es_clave\n"
        "  asistente_telefono: no_existe_como_clave\n"
        "asistente_echo_evento_voz: event.voz"
    )
    secretos.write_bytes(original.encode("utf-8"))

    resultado = migrar.migrar(tmp_path)

    assert resultado["secretos"] == 4
    assert secretos.read_bytes() == esperado.encode("utf-8")


def test_checkpoint_ocupado_avisa_y_datos_quedan_confirmados(tmp_path, capsys) -> None:
    ruta = tmp_path / "home-assistant_v2.db"
    escritor = sqlite3.connect(ruta)
    assert escritor.execute("PRAGMA journal_mode=WAL").fetchone() == ("wal",)
    escritor.executescript(
        """
        CREATE TABLE states_meta (metadata_id INTEGER PRIMARY KEY, entity_id TEXT UNIQUE);
        INSERT INTO states_meta (metadata_id, entity_id)
        VALUES (1, 'sensor.jarvis_memoria');
        """
    )
    escritor.commit()
    lector = sqlite3.connect(ruta, isolation_level=None)
    try:
        lector.execute("BEGIN")
        assert lector.execute("SELECT entity_id FROM states_meta").fetchall() == [
            ("sensor.jarvis_memoria",)
        ]

        codigo = migrar.main([str(tmp_path)])
        capturado = capsys.readouterr()

        assert codigo == 0
        assert "ocupado" in capturado.err.lower()
        assert "confirmad" in capturado.err.lower()
        assert "migrar.py" in capturado.err
        con = sqlite3.connect(ruta)
        try:
            assert list(con.execute("SELECT entity_id FROM states_meta")) == [
                ("sensor.asistente_memoria",)
            ]
        finally:
            con.close()
    finally:
        lector.execute("ROLLBACK")
        lector.close()
        escritor.close()
