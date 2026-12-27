"""Los valores de la casa salen de `!secret` y el YAML cargado no cambia."""

from __future__ import annotations

import re

from homeassistant.util.yaml import Secrets, load_yaml_dict
from paquetes import (
    EJEMPLO,
    cargar,
    paquete,
    paquetes,
    secretos_de_ejemplo,
)

# (archivo, ruta dentro del YAML cargado, valor que estaba escrito en el paquete)
ANTES = [
    (
        "asistente.yaml",
        ("automation", 2, "variables", "echo_voice_event_entity"),
        "event.echo_prueba_evento_de_voz",
    ),
    (
        "asistente.yaml",
        ("automation", 2, "triggers", 0, "entity_id"),
        "event.echo_prueba_evento_de_voz",
    ),
    (
        "asistente.yaml",
        ("automation", 2, "variables", "echo_speak_entity"),
        "notify.echo_prueba_hablar",
    ),
    (
        "asistente_memoria.yaml",
        ("script", "asistente_pronostico", "variables", "entidad_clima"),
        "weather.home",
    ),
    (
        "asistente_memoria.yaml",
        ("automation", 0, "variables", "ai_task_entity"),
        "ai_task.claude_ai_task",
    ),
    (
        "asistente_recordatorios.yaml",
        ("script", "asistente_recordatorio_aviso", "sequence", 0, "variables", "telefono"),
        "notify.iphone",
    ),
    (
        "asistente_vigia.yaml",
        ("rest", 0, "resource"),
        "https://jarvis-core.local:8443/v1/health",
    ),
    ("asistente_vigia.yaml", ("automation", 0, "variables", "telefono"), "notify.iphone"),
]


def _claves_usadas() -> set[str]:
    return {
        clave
        for ruta in paquetes()
        for clave in re.findall(r"!secret +(\w+)", ruta.read_text(encoding="utf-8"))
    }


def test_el_ejemplo_tiene_justo_las_claves_que_piden_los_paquetes() -> None:
    assert _claves_usadas() == set(secretos_de_ejemplo())


def test_con_el_ejemplo_los_paquetes_cargan_los_mismos_valores_que_antes() -> None:
    for archivo, ruta, esperado in ANTES:
        valor = cargar(paquete(archivo))
        for paso in ruta:
            valor = valor[paso]
        assert valor == esperado, f"{archivo} {ruta}"


def test_los_valores_de_la_casa_no_quedan_escritos_en_los_paquetes() -> None:
    for archivo, _, esperado in ANTES:
        texto = (paquete(archivo)).read_text(encoding="utf-8")
        sin_comentarios = re.sub(r"(?m)^\s*#.*$", "", texto)
        assert esperado not in sin_comentarios, f"{archivo} {esperado}"


def test_home_assistant_lee_cada_paquete_igual_que_las_pruebas(tmp_path) -> None:
    (tmp_path / "secrets.yaml").write_text(
        EJEMPLO.read_text(encoding="utf-8"), encoding="utf-8"
    )
    (tmp_path / "packages").mkdir()
    for ruta in paquetes():
        copia = tmp_path / "packages" / ruta.name
        copia.write_text(ruta.read_text(encoding="utf-8"), encoding="utf-8")
        assert load_yaml_dict(str(copia), Secrets(tmp_path)) == cargar(ruta), ruta.name
