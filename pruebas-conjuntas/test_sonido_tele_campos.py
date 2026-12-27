"""La skill y Core hablan con el script de sonido de la tele como con el de YouTube."""

from __future__ import annotations

import ast
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[1]
ACCION = RAIZ / "skill" / "skill_voz" / "youtube" / "accion.py"
TELE_YAML = RAIZ / "ha" / "modulos" / "tele" / "asistente_tele.yaml"
TELE_TIPO = RAIZ / "core" / "nucleo" / "tipos" / "tele.py"


def _script_fields(nombre: str) -> set[str]:
    fields: set[str] = set()
    in_script = False
    in_fields = False
    for line in TELE_YAML.read_text(encoding="utf-8").splitlines():
        if line == f"  {nombre}:":
            in_script = True
            continue
        if in_script and line == "    fields:":
            in_fields = True
            continue
        if not in_fields:
            continue
        if line.strip() and not line.startswith("      "):
            break
        if line.startswith("      ") and not line.startswith("        "):
            name, sep, _ = line.strip().partition(":")
            if sep and name:
                fields.add(name)
        if line.startswith("    sequence:"):
            break
    return fields


def _skill_call(
    entity_var: str, function_name: str
) -> tuple[str, set[str]]:
    tree = ast.parse(ACCION.read_text(encoding="utf-8"))
    entity = ""
    keys: set[str] = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Assign):
            for target in node.targets:
                if (
                    isinstance(target, ast.Name)
                    and target.id == entity_var
                    and isinstance(node.value, ast.Constant)
                    and isinstance(node.value.value, str)
                ):
                    entity = node.value.value
        if not isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            continue
        if node.name != function_name:
            continue
        for sub in ast.walk(node):
            if isinstance(sub, ast.AnnAssign) or isinstance(sub, ast.Assign):
                targets = (
                    [sub.target]
                    if isinstance(sub, ast.AnnAssign)
                    else list(sub.targets)
                )
                value = sub.value
                for target in targets:
                    if (
                        isinstance(target, ast.Name)
                        and target.id == "variables"
                        and isinstance(value, ast.Dict)
                    ):
                        for key in value.keys:
                            if isinstance(key, ast.Constant) and isinstance(
                                key.value, str
                            ):
                                keys.add(key.value)
                    if (
                        isinstance(target, ast.Subscript)
                        and isinstance(target.value, ast.Name)
                        and target.value.id == "variables"
                        and isinstance(target.slice, ast.Constant)
                        and isinstance(target.slice.value, str)
                    ):
                        keys.add(target.slice.value)
    return entity, keys


def _skill_sonido() -> tuple[str, set[str]]:
    return _skill_call("_SONIDO_SCRIPT_ENTITY", "_return_sound")


def _skill_conectar() -> tuple[str, set[str]]:
    return _skill_call("_CONECTAR_SCRIPT_ENTITY", "_connect")


def test_sonido_script_declares_the_fields_the_skill_sends() -> None:
    fields = _script_fields("asistente_tele_sonido")
    entity, sent = _skill_sonido()

    assert {"entidad", "salida_sonido", "altavoz"} <= fields
    assert entity == "script.asistente_tele_sonido"
    assert TELE_YAML.read_text(encoding="utf-8").count("\n  asistente_tele_sonido:\n") == 1
    assert "entidad" in sent
    assert sent <= fields, f"campos sin declarar en el script: {sorted(sent - fields)}"


def test_core_tele_usa_el_mismo_script_de_sonido() -> None:
    texto = TELE_TIPO.read_text(encoding="utf-8")
    assert 'sonido="asistente_tele_sonido"' in texto
    assert _script_fields("asistente_tele_sonido") >= {
        "entidad",
        "salida_sonido",
        "altavoz",
    }


def test_la_skill_y_core_mandan_los_campos_que_acepta_conectar() -> None:
    fields = _script_fields("asistente_tele_conectar")
    entity, sent = _skill_conectar()

    assert {"entidad", "altavoz", "altavoz_fuente"} <= fields
    assert entity == "script.asistente_tele_conectar"
    assert sent <= fields, f"campos sin declarar en el script: {sorted(sent - fields)}"


class _HA:
    def __init__(self) -> None:
        self.calls: list[tuple[str, dict]] = []

    async def read(self, entity: str, timeout_s: float | None = None) -> dict | None:
        del timeout_s
        if entity == "input_boolean.asistente_control":
            return {"state": "on", "attributes": {}}
        return {"state": "on", "attributes": {}}

    async def script(self, name: str, data: dict, timeout_s=None, envio=None):
        del timeout_s, envio
        self.calls.append((name, data))
        return {"resultado": "listo"}


async def test_los_campos_que_manda_core_los_aceptan_los_scripts() -> None:
    from nucleo.dispositivos import Dispositivo, ejecutar

    campos = {
        "asistente_tele_sonido": _script_fields("asistente_tele_sonido"),
        "asistente_tele_conectar": _script_fields("asistente_tele_conectar"),
        "asistente_tele_youtube": _script_fields("asistente_tele_youtube"),
    }
    tele = "media_player.ejemplo_tele"
    altavoces = {
        "living": {
            "entidad": "media_player.echo_living",
            "fuente": "TV Living[Audio]",
        }
    }
    casos = [
        (
            "sonido",
            None,
            {"altavoz": "media_player.parlante"},
            "asistente_tele_sonido",
        ),
        ("sonido", "living", {"altavoces": altavoces}, "asistente_tele_conectar"),
        (
            "youtube",
            "algo",
            {"altavoces": altavoces, "espera_perfil": 5},
            "asistente_tele_youtube",
        ),
    ]
    for accion, valor, opciones, script in casos:
        ha = _HA()
        devices = {"tele": Dispositivo("tele", "tele", tele, opciones=opciones)}
        resultado = await ejecutar(ha, "tele", accion, valor, devices=devices)
        assert resultado is not None and resultado.ok is True
        nombre, datos = ha.calls[-1]
        assert nombre == script
        assert set(datos) <= campos[script], (
            f"{script} no declara: {sorted(set(datos) - campos[script])}"
        )
