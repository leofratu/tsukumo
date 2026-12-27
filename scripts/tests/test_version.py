"""Todas las partes declaran la misma versión, también en sus archivos de bloqueo."""
import os
import pathlib
import re
import unittest

RAIZ = pathlib.Path(__file__).resolve().parent.parent.parent

# Sin tomllib: la guarda corre también con python3 anterior a 3.11.
DECLARACIONES = (
    ("core/nucleo/__init__.py", r'^__version__ = "([^"]+)"'),
    ("core/pyproject.toml", r'^version = "([^"]+)"'),
    ("core/uv.lock", r'^name = "nucleo"\nversion = "([^"]+)"'),
    ("skill/pyproject.toml", r'^version = "([^"]+)"'),
    ("skill/uv.lock", r'^name = "skill-voz"\nversion = "([^"]+)"'),
    ("android/app/build.gradle.kts", r'^\s*versionName = "([^"]+)"'),
    ("android/spike-stub/package.json", r'^  "version": "([^"]+)"'),
    ("android/spike-stub/package-lock.json", r'^  "version": "([^"]+)"'),
    ("android/spike-stub/package-lock.json", r'^    "": \{\n      "name": "[^"]+",\n      "version": "([^"]+)"'),
    ("ha/custom_components/tcl_infrared/manifest.json", r'^  "version": "([^"]+)"'),
)

# Cómo se reconoce un archivo que declara la versión de una parte.
MARCAS = {
    "pyproject.toml": r"^version\s*=",
    "package.json": r'"version"\s*:',
    "manifest.json": r'"version"\s*:',  # solo dentro de custom_components
    "build.gradle.kts": r"^\s*versionName\b",
}
GENERADAS = {"node_modules", "build"}  # y las ocultas, como .venv


def archivos_con_version():
    for carpeta, subcarpetas, archivos in os.walk(RAIZ):
        subcarpetas[:] = [s for s in subcarpetas if s not in GENERADAS and not s.startswith(".")]
        for nombre in set(archivos) & set(MARCAS):
            archivo = pathlib.Path(carpeta, nombre)
            ruta = archivo.relative_to(RAIZ)
            if nombre == "manifest.json" and "custom_components" not in ruta.parts:
                continue
            if re.search(MARCAS[nombre], archivo.read_text(encoding="utf-8"), re.M):
                yield ruta.as_posix()


class UnaSolaVersion(unittest.TestCase):
    def test_todas_las_partes_declaran_la_misma(self):
        versiones = {}
        for numero, (ruta, patron) in enumerate(DECLARACIONES):
            halladas = re.findall(patron, (RAIZ / ruta).read_text(encoding="utf-8"), re.M)
            self.assertEqual(len(halladas), 1, f"{ruta}: se esperaba una declaración, hay {halladas}")
            versiones[f"{ruta} [{numero}]"] = halladas[0]
        self.assertEqual(len(set(versiones.values())), 1, versiones)

    def test_no_hay_partes_sin_declarar(self):
        sin_declarar = set(archivos_con_version()) - {ruta for ruta, _ in DECLARACIONES}
        self.assertEqual(sin_declarar, set(), "Faltan en DECLARACIONES")


if __name__ == "__main__":
    unittest.main()
