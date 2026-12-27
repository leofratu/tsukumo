#!/usr/bin/env python3
"""Ninguna parte usa archivos de otra; solo `contratos/` es común.

Además, los paquetes de la app no dependen unos de otros en círculo.

Uso: python3 scripts/separacion.py [raíz]. Sin dependencias. Imprime
`archivo:línea: ruta` por cada cruce y `archivo:línea: círculo: paquete ->
paquete` por cada lado de un círculo. Sale con 0 si no hay, 1 si hay y 2 si no
pudo revisar.

Es una revisión del texto, no un análisis: ve las rutas escritas en el código
(enteras o armadas por trozos), los enlaces simbólicos y los imports de Python.
No mira comentarios de línea ni Markdown: ahí una ruta es una mención.

Los círculos se buscan bajo el `namespace` de `android/app/build.gradle.kts`; lo
de otro paquete raíz se ignora. Dentro de una cadena solo se ve lo que va en una
plantilla `${...}` sin llaves ni comillas dentro.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
from pathlib import Path

PARTES = ("core", "skill", "android", "ha", "host/puente", "wakeword")
# Lo demás de la raíz que una parte tampoco puede usar.
AJENAS = ("docs", "demo", "scripts", "pruebas-conjuntas")
CODIGO = {
    ".py", ".kt", ".kts", ".java", ".gradle", ".sh", ".mjs", ".js", ".toml",
    ".yaml", ".yml", ".xml", ".properties", ".cfg", ".ini",
}

_UNION = re.compile(r"""(["'])\s*[,/+]\s*\1""")
_CADENA = re.compile(r""""([^"\n]*)"|'([^'\n]*)'""")
_RUTA = re.compile(r"[\w.$~{}/-]*/[\w.$~{}/-]*")
# Lo que suele nombrar la raíz o salir de la parte: `RAIZ / "core"`.
_DESDE_RAIZ = re.compile(r"(?i:\b(?:ra[ií]z|root|repo)\b|\.parent\b|\bparents\[\d+\])\)*\s*/$")
_IMPORT = re.compile(r"^\s*(?:from\s+(\w+)|import\s+([\w., ]+))")

# El código de la app, sin sus pruebas.
_FUENTE_APP = re.compile(r"android/app/src/(?!test|androidTest)[^/]+/(?:java|kotlin)/.+\.(?:kt|java)$")
# Cadenas y comentarios: ahí un nombre es una mención.
_NO_CODIGO = re.compile(
    r'''"""[\s\S]*?"""|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|//[^\n]*|/\*[\s\S]*?\*/'''
)
_PLANTILLA = re.compile(r"(?<!\\)\$\{([^{}\"]*)\}")
_GRADLE_APP = "android/app/build.gradle.kts"
_NAMESPACE = re.compile(r'^[ \t]*namespace[ \t]*=[ \t]*"([\w.]+)"', re.MULTILINE)
_PAQUETE = re.compile(r"^[ \t]*package[ \t]+([\w.]+)", re.MULTILINE)
# Clases que genera la compilación en el paquete raíz.
_GENERADAS = ("R", "BuildConfig")
# El dialecto usa los tipos de `webrtc` y al revés: se revisan como uno solo.
JUNTOS = {"webrtc.dialect": "webrtc"}


def parte_de(ruta: str) -> str | None:
    return next((p for p in PARTES if ruta == p or ruta.startswith(p + "/")), None)


def modulos(raiz: Path, archivos: list[str]) -> dict[str, str]:
    """Módulo o paquete de Python importable -> la parte que lo tiene."""
    hallados: dict[str, str] = {}
    for base, parte in (("core", "core"), ("skill", "skill"), ("host/puente", "host/puente")):
        for archivo in archivos:
            if not archivo.startswith(base + "/") or not archivo.endswith(".py"):
                continue
            trozos = archivo[len(base) + 1 :].split("/")
            if len(trozos) == 1:
                hallados[trozos[0][:-3]] = parte
            elif trozos[1:] == ["__init__.py"]:
                hallados[trozos[0]] = parte
    return hallados


def destino(raiz: Path, archivo: str, parte: str, ruta: str) -> str | None:
    """La ruta del repo, fuera de la parte, a la que apunta `ruta`."""
    limpia = re.sub(r"^(?:\$\{?\w+\}?/|\.{1,2}/|/)+", "", ruta).rstrip("/")
    # Escrita desde la raíz: `docs/x`, `../core/x`, `"$ROOT/host/puente"`.
    for ajena in (*PARTES, *AJENAS):
        if ajena != parte and (limpia == ajena or limpia.startswith(ajena + "/")):
            if (raiz / limpia).exists() and (limpia != ajena or ruta != ajena):
                return limpia
    # Relativa al propio archivo y saliendo de la parte.
    if ruta.startswith("..") or ("/../" in ruta and not ruta.startswith(("/", "$"))):
        final = os.path.normpath(os.path.join(os.path.dirname(archivo), ruta))
        if not final.startswith("..") and final != "." and (raiz / final).exists():
            if parte_de(final) != parte and not f"{final}/".startswith("contratos/"):
                return final
    return None


def rutas_de(linea: str, shell: bool) -> list[str]:
    unida = _UNION.sub("/", linea)
    halladas = []
    for cadena in _CADENA.finditer(unida):
        texto = cadena.group(1) if cadena.group(1) is not None else cadena.group(2)
        antes = unida[: cadena.start()].rstrip()
        if "://" in texto or " " in texto and not shell:
            continue  # una URL o prosa
        if texto in (*PARTES, *AJENAS) and _DESDE_RAIZ.search(antes):
            halladas.append(f"./{texto}")  # `RAIZ / "core"`
        halladas.extend(_RUTA.findall(texto))
    if shell:
        halladas.extend(_RUTA.findall(_CADENA.sub(" ", unida)))
    return halladas


def cruces(raiz: Path, archivos: list[str]) -> list[str]:
    importables = modulos(raiz, archivos)
    hallados = []
    for archivo in archivos:
        parte = parte_de(archivo)
        camino = raiz / archivo
        if parte is None:
            continue
        if camino.is_symlink():
            final = os.path.relpath(camino.resolve(), raiz.resolve())
            if parte_de(final) != parte and not final.startswith("contratos/"):
                hallados.append(f"{archivo}:1: enlace a {final}")
            continue
        nombre = camino.name
        if camino.suffix not in CODIGO and nombre != "Dockerfile" or not camino.is_file():
            continue
        lineas = camino.read_text(encoding="utf-8", errors="replace").splitlines()
        for numero, linea in enumerate(lineas, 1):
            if linea.lstrip().startswith(("#", "//", "*", "/*", "<!--")):
                continue
            for ruta in rutas_de(linea, camino.suffix in (".sh", ".ini", ".cfg") or nombre == "Dockerfile"):
                final = destino(raiz, archivo, parte, ruta)
                if final:
                    hallados.append(f"{archivo}:{numero}: {final}")
            importado = _IMPORT.match(linea) if camino.suffix == ".py" else None
            if importado:
                nombres = importado.group(1) or importado.group(2)
                for trozo in nombres.split(","):
                    modulo = (trozo.split() or [""])[0].split(".")[0]
                    if importables.get(modulo, parte) != parte:
                        hallados.append(f"{archivo}:{numero}: import {modulo}")
    return hallados


class SinRevisar(Exception):
    """No hay con qué buscar círculos: no es lo mismo que no encontrarlos."""


def sin_menciones(hallado: re.Match[str]) -> str:
    """Borra una cadena o comentario sin mover líneas y deja las plantillas."""
    texto = hallado[0]
    if not texto.startswith('"'):
        return "\n" * texto.count("\n")
    trozos = _PLANTILLA.split(texto)  # los impares son el código de cada plantilla
    return "".join(f" {t} " if i % 2 else "\n" * t.count("\n") for i, t in enumerate(trozos))


def paquete_raiz(raiz: Path) -> str:
    camino = raiz / _GRADLE_APP
    texto = camino.read_text(encoding="utf-8", errors="replace") if camino.is_file() else ""
    declarado = _NAMESPACE.search(texto)
    if not declarado:
        raise SinRevisar(f"no encontré el `namespace` en {_GRADLE_APP}")
    return declarado[1]


def dependencias(raiz: Path, archivos: list[str]) -> dict[str, dict[str, str]]:
    """Paquete -> paquete que usa -> `archivo:línea` del primer uso.

    Los nombres van sin el paquete raíz de la app, que se llama `raíz`.
    """
    app = paquete_raiz(raiz)
    base = app.split(".")
    fuentes = {}
    for archivo in archivos:
        if not _FUENTE_APP.match(archivo) or not (raiz / archivo).is_file():
            continue
        texto = (raiz / archivo).read_text(encoding="utf-8", errors="replace")
        codigo = _NO_CODIGO.sub(sin_menciones, texto)
        declarado = _PAQUETE.search(codigo)
        if declarado and f"{declarado[1]}.".startswith(f"{app}."):
            fuentes[archivo] = (declarado[1], codigo)
    if not fuentes:
        raise SinRevisar(f"ninguna fuente de la app en el paquete {app}")
    paquetes = {paquete for paquete, _ in fuentes.values()}
    uso = re.compile(rf"(?<![\w.]){re.escape(app)}((?:\.\w+)+)")

    def nombre(trozos: list[str]) -> str:
        relativo = ".".join(trozos[len(base) :])
        return JUNTOS.get(relativo, relativo) or "raíz"

    grafo: dict[str, dict[str, str]] = {}
    for archivo, (paquete, codigo) in fuentes.items():
        origen = nombre(paquete.split("."))
        for numero, linea in enumerate(codigo.split("\n"), 1):
            if _PAQUETE.match(linea):
                continue
            for hallado in uso.finditer(linea):
                trozos = [*base, *hallado[1][1:].split(".")]
                largo = len(trozos)
                while largo > len(base) and ".".join(trozos[:largo]) not in paquetes:
                    largo -= 1
                if largo < len(trozos) and trozos[largo] in _GENERADAS:
                    continue
                destino_ = nombre(trozos[:largo])
                if destino_ != origen:
                    grafo.setdefault(origen, {}).setdefault(destino_, f"{archivo}:{numero}")
    return grafo


def vuelta(grafo: dict[str, dict[str, str]], inicio: str) -> list[str] | None:
    """El camino más corto que sale de `inicio` y vuelve."""
    pendientes, vistos = [[inicio]], set()
    for camino in pendientes:  # crece mientras se recorre: en anchura
        for siguiente in sorted(grafo.get(camino[-1], ())):
            if siguiente == inicio:
                return [*camino, inicio]
            if siguiente not in vistos:
                vistos.add(siguiente)
                pendientes.append([*camino, siguiente])
    return None


def circulos(raiz: Path, archivos: list[str]) -> list[str]:
    grafo = dependencias(raiz, archivos)
    hallados, contados = [], set()
    for paquete in sorted(grafo):
        camino = None if paquete in contados else vuelta(grafo, paquete)
        if camino:
            contados.update(camino)
            hallados.extend(f"{grafo[a][b]}: círculo: {a} -> {b}" for a, b in zip(camino, camino[1:]))
    return hallados


def main(argumentos: list[str]) -> int:
    raiz = Path(argumentos[0]) if argumentos else Path(__file__).resolve().parents[1]
    try:
        salida = subprocess.run(
            ["git", "-C", str(raiz), "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
            check=True,
            capture_output=True,
        ).stdout
    except (OSError, subprocess.CalledProcessError):
        print("separacion.py: no se pudo listar los archivos con git", file=sys.stderr)
        return 2
    archivos = sorted(os.fsdecode(a) for a in salida.split(b"\0") if a)
    hallados = cruces(raiz, archivos)
    lados, sin_revisar = [], None
    try:
        lados = circulos(raiz, archivos)
    except SinRevisar as motivo:
        sin_revisar = motivo
    for hallado in (*hallados, *lados):
        print(hallado)
    if hallados:
        print(f"separacion.py: {len(hallados)} cruce(s) entre partes", file=sys.stderr)
    if lados:
        print("separacion.py: hay paquetes de la app en círculo", file=sys.stderr)
    if sin_revisar:
        print(f"separacion.py: no se revisaron los círculos: {sin_revisar}", file=sys.stderr)
        return 2
    return 1 if hallados or lados else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
