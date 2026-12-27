"""La skill y el script de HA que abre YouTube en la tele hablan el mismo contrato."""

from __future__ import annotations

import ast
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[1]
ACCION = RAIZ / "skill" / "skill_voz" / "youtube" / "accion.py"
TELE_YAML = RAIZ / "ha" / "modulos" / "tele" / "asistente_tele.yaml"


def _script_youtube_fields() -> set[str]:
    fields: set[str] = set()
    in_script = False
    in_fields = False
    for line in TELE_YAML.read_text(encoding="utf-8").splitlines():
        if line == "  asistente_tele_youtube:":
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


def _sent_variables() -> tuple[str, set[str]]:
    tree = ast.parse(ACCION.read_text(encoding="utf-8"))
    entity = ""
    keys: set[str] = set()
    for node in ast.walk(tree):
        targets: list[ast.expr] = []
        value: ast.expr | None = None
        if isinstance(node, ast.Assign):
            targets = node.targets
            value = node.value
        elif isinstance(node, ast.AnnAssign):
            targets = [node.target]
            value = node.value
        if value is None:
            continue
        for target in targets:
            if isinstance(target, ast.Name) and target.id == "_SCRIPT_ENTITY":
                if isinstance(value, ast.Constant) and isinstance(value.value, str):
                    entity = value.value
            if (
                isinstance(target, ast.Name)
                and target.id == "variables"
                and isinstance(value, ast.Dict)
            ):
                for key in value.keys:
                    if isinstance(key, ast.Constant) and isinstance(key.value, str):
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


def test_every_field_sent_by_the_skill_exists_in_the_tele_script() -> None:
    fields = _script_youtube_fields()
    entity, sent = _sent_variables()

    assert entity == "script.asistente_tele_youtube"
    script_name = entity.removeprefix("script.")
    assert TELE_YAML.read_text(encoding="utf-8").count(f"\n  {script_name}:\n") == 1
    assert "entidad" in sent and "video" in sent
    assert sent <= fields, f"campos sin declarar en el script: {sorted(sent - fields)}"
