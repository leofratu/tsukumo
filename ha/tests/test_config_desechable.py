"""Cada script de `ha/` entrega al contenedor una configuración con sus secretos.

Un `docker` falso en el PATH guarda una copia del directorio que el script monta
en /config; no se levanta ningún contenedor.
"""

from __future__ import annotations

import os
import shutil
import subprocess
import sys

import pytest
from homeassistant.util.yaml import Secrets, load_yaml_dict
from paquetes import EJEMPLO, HA_DIR, paquetes

SCRIPTS = sorted(str(ruta.relative_to(HA_DIR)) for ruta in HA_DIR.rglob("*.sh"))

DOCKER_FALSO = """\
import os, shutil, sys

args = sys.argv[1:]
if args[:1] == ["run"]:
    for opcion, valor in zip(args, args[1:]):
        if opcion == "-v" and valor.endswith(":/config"):
            shutil.copytree(valor.removesuffix(":/config"), os.environ["CAPTURA"])
"""


def test_estan_los_scripts_conocidos() -> None:
    assert {"check.sh", "container/run.sh"} <= set(SCRIPTS)


def _config_montada(ha_dir, script, tmp_path):
    """Corre el script con el docker falso y devuelve lo que montó en /config."""
    docker = tmp_path / "bin" / "docker"
    docker.parent.mkdir()
    docker.write_text(f"#!{sys.executable}\n{DOCKER_FALSO}", encoding="utf-8")
    docker.chmod(0o755)
    config = tmp_path / "config_montada"

    subprocess.run(
        ["bash", str(ha_dir / script)],
        check=True,
        timeout=60,
        env={
            **os.environ,
            "PATH": f"{docker.parent}{os.pathsep}{os.environ['PATH']}",
            "TMPDIR": str(tmp_path),
            "CAPTURA": str(config),
        },
    )

    return config


@pytest.mark.parametrize("script", SCRIPTS)
def test_el_contenedor_recibe_los_secretos_de_ejemplo(script, tmp_path) -> None:
    config = _config_montada(HA_DIR, script, tmp_path)

    secretos = config / "secrets.yaml"
    assert secretos.is_file(), "el contenedor no recibe secrets.yaml"
    assert secretos.read_bytes() == EJEMPLO.read_bytes()
    for paquete in (config / "packages").glob("*.yaml"):
        load_yaml_dict(str(paquete), Secrets(config))


def _copia_de_ha(tmp_path):
    copia = tmp_path / "repo" / "ha"
    shutil.copytree(HA_DIR, copia, ignore=shutil.ignore_patterns("secrets.yaml"))
    return copia


@pytest.mark.parametrize("script", SCRIPTS)
def test_un_secrets_yaml_enlazado_no_se_sobrescribe(script, tmp_path) -> None:
    ha_dir = _copia_de_ha(tmp_path)
    real = tmp_path / "secrets_reales.yaml"
    real.write_text("clave_privada: no-tocar\n", encoding="utf-8")
    (ha_dir / "secrets.yaml").symlink_to(real)

    config = _config_montada(ha_dir, script, tmp_path)

    assert real.read_text(encoding="utf-8") == "clave_privada: no-tocar\n"
    assert (config / "secrets.yaml").read_bytes() == EJEMPLO.read_bytes()


@pytest.mark.parametrize("script", SCRIPTS)
def test_ningun_secrets_yaml_de_la_casa_llega_al_contenedor(script, tmp_path) -> None:
    ha_dir = _copia_de_ha(tmp_path)
    for carpeta in (ha_dir, ha_dir / "tests"):
        (carpeta / "secrets.yaml").write_text("clave_privada: x\n", encoding="utf-8")

    config = _config_montada(ha_dir, script, tmp_path)

    assert (config / "secrets.yaml").read_bytes() == EJEMPLO.read_bytes()
    assert list(config.rglob("secrets.yaml")) == [config / "secrets.yaml"]


@pytest.mark.parametrize("script", SCRIPTS)
def test_el_contenedor_recibe_todos_los_paquetes(script, tmp_path) -> None:
    config = _config_montada(HA_DIR, script, tmp_path)

    entregados = {ruta.name for ruta in (config / "packages").glob("*.yaml")}
    assert entregados == {ruta.name for ruta in paquetes()}
