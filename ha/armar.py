#!/usr/bin/env python3
"""Arma la carpeta de paquetes que carga Home Assistant a partir de `ha/modulos/`.

    python3 ha/armar.py DESTINO [MODULO ...] --secretos RUTA/secrets.yaml

`--modulos-extra CARPETA` (se puede repetir) suma módulos propios que viven
fuera del repo, con la misma forma que `ha/modulos/`. Se detiene si una de esas
carpetas no trae ningún módulo (subcarpeta con `.yaml`) o si se nombra un módulo
sin `.yaml`.

Sin módulos, van todos. DESTINO no debe existir o debe estar vacío. No escribe
nada si un módulo no existe o está repetido, si dos traen un archivo con el
mismo nombre o si falta una clave `!secret`. Del archivo de secretos solo lee
los nombres.
"""

from __future__ import annotations

import argparse
import pathlib
import re
import shutil
import sys

MODULOS = pathlib.Path(__file__).resolve().parent / "modulos"


def _paquetes(modulo: pathlib.Path) -> list[pathlib.Path]:
    """Los .yaml que aporta un módulo; sin ninguno, no lo es."""
    return sorted(r for r in modulo.glob("*.yaml") if r.name != "secrets.yaml")


def main() -> None:
    analizador = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    analizador.add_argument("destino", type=pathlib.Path)
    analizador.add_argument("modulos", nargs="*", help="por defecto, todos")
    analizador.add_argument("--secretos", type=pathlib.Path, required=True)
    analizador.add_argument(
        "--modulos-extra",
        type=pathlib.Path,
        action="append",
        default=[],
        metavar="CARPETA",
        help="más módulos, fuera del repo",
    )
    args = analizador.parse_args()

    carpetas: dict[str, pathlib.Path] = {}
    for raiz in [MODULOS, *args.modulos_extra]:
        if not raiz.is_dir():
            sys.exit(f"No existe la carpeta de módulos {raiz}.")
        if raiz != MODULOS and not any(
            _paquetes(ruta) for ruta in raiz.iterdir() if ruta.is_dir()
        ):
            sys.exit(f"La carpeta {raiz} no tiene ningún módulo (subcarpetas con .yaml).")
        for ruta in sorted(raiz.iterdir()):
            if not ruta.is_dir():
                continue
            otra = carpetas.setdefault(ruta.name, ruta)
            if otra != ruta:
                sys.exit(f"Módulo repetido: {ruta.name}, en {otra} y en {ruta}.")

    disponibles = sorted(carpetas)
    elegidos = sorted(set(args.modulos)) or disponibles
    desconocidos = [modulo for modulo in elegidos if modulo not in disponibles]
    if desconocidos:
        sys.exit(
            f"Módulos desconocidos: {', '.join(desconocidos)}. "
            f"Hay: {', '.join(disponibles)}."
        )

    archivos: dict[str, pathlib.Path] = {}
    for modulo in elegidos:
        paquetes = _paquetes(carpetas[modulo])
        if modulo in args.modulos and not paquetes:
            sys.exit(f"Sin ningún .yaml: {carpetas[modulo]}.")
        for ruta in paquetes:
            if not ruta.is_file():
                sys.exit(f"No es un archivo legible: {ruta}.")
            otro = archivos.setdefault(ruta.name, ruta)
            if otro != ruta:
                sys.exit(f"Chocan {otro.parent.name} y {modulo}: ambos traen {ruta.name}.")

    if not args.secretos.is_file():
        sys.exit(f"No existe el archivo de secretos {args.secretos}.")
    definidas = set(
        re.findall(r"(?m)^([\w-]+)[ \t]*:", args.secretos.read_text(encoding="utf-8"))
    )
    pedidas: set[str] = set()
    for ruta in archivos.values():
        sin_comentarios = re.sub(r"(?m)(^|\s)#.*$", "", ruta.read_text(encoding="utf-8"))
        pedidas.update(re.findall(r"!secret\s+[\"']?([\w-]+)", sin_comentarios))
    if pedidas - definidas:
        sys.exit(f"Faltan en {args.secretos}: {', '.join(sorted(pedidas - definidas))}.")

    if args.destino.exists() and (
        not args.destino.is_dir() or any(args.destino.iterdir())
    ):
        sys.exit(f"{args.destino} ya existe y no está vacío.")
    args.destino.mkdir(parents=True, exist_ok=True)
    for nombre, ruta in archivos.items():
        shutil.copyfile(ruta, args.destino / nombre)
    print(f"{len(archivos)} paquetes en {args.destino}")


if __name__ == "__main__":
    main()
