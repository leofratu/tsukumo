"""Carga los paquetes resolviendo `!secret` con secrets.example.yaml."""

from __future__ import annotations

import pathlib

import yaml

HA_DIR = pathlib.Path(__file__).resolve().parents[1]
EJEMPLO = HA_DIR / "secrets.example.yaml"
MODULOS = HA_DIR / "modulos"


def paquetes() -> list[pathlib.Path]:
    """El YAML de cada módulo, en orden de nombre de archivo."""
    return sorted(MODULOS.glob("*/*.yaml"), key=lambda ruta: ruta.name)


def paquete(nombre: str) -> pathlib.Path:
    [ruta] = MODULOS.glob(f"*/{nombre}")
    return ruta


def secretos_de_ejemplo() -> dict[str, str]:
    return yaml.safe_load(EJEMPLO.read_text(encoding="utf-8"))


def cargar(ruta: pathlib.Path) -> dict:
    """Como yaml.safe_load, con los secretos de ejemplo en vez de los reales."""
    secretos = secretos_de_ejemplo()

    class Cargador(yaml.SafeLoader):
        pass

    Cargador.add_constructor(
        "!secret", lambda loader, nodo: secretos[loader.construct_scalar(nodo)]
    )
    return yaml.load(ruta.read_text(encoding="utf-8"), Loader=Cargador)
