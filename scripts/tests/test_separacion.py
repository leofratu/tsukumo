"""`scripts/separacion.py` ve un cruce plantado y deja pasar lo propio."""

import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

GUION = Path(__file__).resolve().parents[1] / "separacion.py"
BASE = (
    "core/nucleo/__init__.py",
    "skill/skill_voz/__init__.py",
    "host/puente/puente.py",
    "core/tests/test_core.py",
    "docs/nota.md",
    "android/app/src/main/core/A.kt",
    "contratos/app/x.json",
)
# Sin paquete raíz ni fuentes de la app el detector no puede revisar.
APP = {
    "android/app/build.gradle.kts": 'android {\n    namespace = "a.b.app"\n}\n',
    "android/app/src/main/java/a/b/app/App.kt": "package a.b.app\n",
}


class Separacion(unittest.TestCase):
    def revisar(self, archivo, contenido="", enlace_a=None):
        with tempfile.TemporaryDirectory() as tmp:
            raiz = Path(tmp)
            subprocess.run(["git", "init", "-q", tmp], check=True)
            for ruta, texto in APP.items():
                (raiz / ruta).parent.mkdir(parents=True, exist_ok=True)
                (raiz / ruta).write_text(texto, encoding="utf-8")
            for ruta in (*BASE, archivo):
                destino = raiz / ruta
                destino.parent.mkdir(parents=True, exist_ok=True)
                if ruta == archivo and enlace_a:
                    destino.symlink_to(enlace_a)
                else:
                    destino.write_text(contenido if ruta == archivo else "", encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(GUION), tmp], capture_output=True, text=True
            )

    def test_ve_cada_forma_de_cruce(self):
        casos = {
            ("core/t.py", 'sys.path.insert(0, str(RAIZ / "host" / "puente"))\n'): "host/puente",
            ("core/t.py", "import puente\n"): "import puente",
            ("core/t.py", 'd = CORE.parent / "docs" / "nota.md"\n'): "docs/nota.md",
            ("host/puente/t.py", "from nucleo import server\n"): "import nucleo",
            ("skill/skill_voz/t.py", "import nucleo\n"): "import nucleo",
            ("skill/skill_voz/t.py", 'p = RAIZ / "docs" / "nota.md"\n'): "docs/nota.md",
            ("android/T.kt", 'val f = File("../../docs/nota.md")\n'): "docs/nota.md",
            ("core/t.sh", 'cat "$ROOT/host/puente/puente.py"\n'): "host/puente/puente.py",
            ("core/tests/t.py", 'p = "../../docs/nota.md"\n'): "docs/nota.md",
            ("ha/pytest.ini", "pythonpath = ../core/tests\n"): "core/tests",
            ("ha/setup.cfg", "pythonpath = ../core/tests\n"): "core/tests",
        }
        for (archivo, contenido), esperado in casos.items():
            with self.subTest(contenido=contenido):
                resultado = self.revisar(archivo, contenido)
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                self.assertIn(f"{archivo}:1: {esperado}", resultado.stdout)

    def test_vigila_la_carpeta_del_paquete_nucleo(self):
        casos = {
            ("core/nucleo/t.py", 'p = "../../docs/nota.md"\n'): "docs/nota.md",
            ("host/puente/t.py", "from nucleo import server\n"): "import nucleo",
            ("host/puente/t.py", "import nucleo\n"): "import nucleo",
        }
        for (archivo, contenido), esperado in casos.items():
            with self.subTest(contenido=contenido):
                resultado = self.revisar(archivo, contenido)
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                self.assertIn(f"{archivo}:1: {esperado}", resultado.stdout)

    def test_ve_los_enlaces_a_otra_parte(self):
        casos = {
            "ha/enlace.py": "core/nucleo/__init__.py",
            "ha/carpeta": "core/nucleo",
        }
        for enlace, final in casos.items():
            with self.subTest(enlace=enlace):
                resultado = self.revisar(enlace, enlace_a=f"../{final}")
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                self.assertIn(f"{enlace}:1: enlace a {final}", resultado.stdout)

    def test_deja_lo_propio_los_contratos_y_las_menciones(self):
        casos = (
            ("core/t.py", 'c = RAIZ / "contratos" / "app" / "x.json"\n'),
            ("core/t.py", "import nucleo\n"),
            ("skill/skill_voz/t.py", "import skill_voz\n"),
            ("core/t.py", "# ver docs/nota.md\n"),
            ("core/t.py", 'h = tmp_path / "docs"\nu = "http://docs"\n'),
            ("android/T.kt", 'val f = File("src/main/core/A.kt")\n'),
        )
        for archivo, contenido in casos:
            with self.subTest(contenido=contenido):
                resultado = self.revisar(archivo, contenido)
                self.assertEqual(resultado.returncode, 0, resultado.stdout + resultado.stderr)

class Circulos(unittest.TestCase):
    """Los paquetes de la app no dependen unos de otros en círculo."""

    RAIZ_APP = "android/app/src/main/java/a/b/app"

    def revisar(self, fuentes):
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True)
            gradle = "android/app/build.gradle.kts"
            for ruta, contenido in {gradle: APP[gradle], **fuentes}.items():
                destino = Path(tmp) / ruta
                destino.parent.mkdir(parents=True, exist_ok=True)
                destino.write_text(contenido, encoding="utf-8")
            return subprocess.run(
                [sys.executable, str(GUION), tmp], capture_output=True, text=True
            )

    def fuente(self, paquete, *lineas, juego="main"):
        carpeta = self.RAIZ_APP.replace("/main/", f"/{juego}/")
        declarado = f"a.b.app.{paquete}".rstrip(".")
        archivo = "/".join(filter(None, (carpeta, paquete.replace(".", "/"), f"F{juego}.kt")))
        return archivo, "\n".join((f"package {declarado}", *lineas)) + "\n"

    def test_ve_un_circulo_y_dice_donde_esta_cada_lado(self):
        casos = {
            "import": "import a.b.app.uno.Cosa",
            "comodín": "import a.b.app.uno.*",
            "nombre completo": "val c = a.b.app.uno.Cosa()",
        }
        for caso, vuelta in casos.items():
            with self.subTest(caso=caso):
                ida = self.fuente("uno", "import a.b.app.Raiz")
                regreso = self.fuente("", vuelta)
                resultado = self.revisar(dict((ida, regreso)))
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                self.assertIn(f"{ida[0]}:2: círculo: uno -> raíz", resultado.stdout)
                self.assertIn(f"{regreso[0]}:2: círculo: raíz -> uno", resultado.stdout)

    def test_ve_un_circulo_largo(self):
        resultado = self.revisar(dict((
            self.fuente("uno", "import a.b.app.dos.Cosa"),
            self.fuente("dos", "import a.b.app.dos.sub.Cosa"),
            self.fuente("dos.sub", "import a.b.app.uno.Cosa"),
            self.fuente("", "val x = 1"),
        )))
        self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
        for lado in ("uno -> dos", "dos -> dos.sub", "dos.sub -> uno"):
            self.assertIn(f"círculo: {lado}", resultado.stdout)

    def test_deja_lo_que_no_es_un_circulo(self):
        casos = {
            "lo generado": ("import a.b.app.R", "import a.b.app.BuildConfig", "val t = a.b.app.R.string.x"),
            "cadenas y comentarios": (
                'const val A = "a.b.app.uno.STOP"',
                "// a.b.app.uno.Cosa",
                "/** [a.b.app.uno.Cosa]",
                " * a.b.app.uno.Otra */",
                'val s = """\na.b.app.uno.Cosa\n"""',
            ),
        }
        for caso, lineas in casos.items():
            with self.subTest(caso=caso):
                resultado = self.revisar(dict((
                    self.fuente("uno", "import a.b.app.Raiz"),
                    self.fuente("", *lineas),
                )))
                self.assertEqual(resultado.returncode, 0, resultado.stdout + resultado.stderr)

    def test_las_pruebas_de_la_app_no_cuentan(self):
        resultado = self.revisar(dict((
            self.fuente("uno", "import a.b.app.Raiz"),
            self.fuente("", "val x = 1"),
            self.fuente("", "import a.b.app.uno.Cosa", juego="test"),
            self.fuente("", "import a.b.app.uno.Cosa", juego="androidTest"),
        )))
        self.assertEqual(resultado.returncode, 0, resultado.stdout + resultado.stderr)

    def test_el_dialecto_cuenta_como_parte_de_webrtc(self):
        ida_y_vuelta = (
            self.fuente("webrtc", "import a.b.app.webrtc.dialect.Cosa"),
            self.fuente("webrtc.dialect", "import a.b.app.webrtc.Cosa"),
            self.fuente("", "val x = 1"),
        )
        self.assertEqual(self.revisar(dict(ida_y_vuelta)).returncode, 0)
        # Pero un círculo que pasa por el dialecto se ve igual.
        resultado = self.revisar(dict((
            *ida_y_vuelta,
            self.fuente("uno", "import a.b.app.webrtc.Cosa"),
            self.fuente("webrtc.dialect.x", "val x = 1"),
            (f"{self.RAIZ_APP}/webrtc/dialect/G.kt", "package a.b.app.webrtc.dialect\nimport a.b.app.uno.Cosa\n"),
        )))
        self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
        self.assertIn("círculo: webrtc -> uno", resultado.stdout)
        self.assertIn("círculo: uno -> webrtc", resultado.stdout)

    def test_revisa_las_fuentes_de_cada_variante(self):
        for juego in ("debug", "release"):
            with self.subTest(juego=juego):
                ida = self.fuente("uno", "import a.b.app.Raiz", juego=juego)
                regreso = self.fuente("", "import a.b.app.uno.Cosa", juego=juego)
                resultado = self.revisar(dict((ida, regreso)))
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                self.assertIn(f"{regreso[0]}:2: círculo: raíz -> uno", resultado.stdout)

    def test_ve_un_import_con_alias(self):
        resultado = self.revisar(dict((
            self.fuente("uno", "import a.b.app.Raiz"),
            self.fuente("", "import a.b.app.uno.Cosa as Otra"),
        )))
        self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
        self.assertIn("círculo: raíz -> uno", resultado.stdout)

    def test_ve_un_nombre_completo_dentro_de_una_plantilla(self):
        casos = {
            "cadena": 'val s = "v=${a.b.app.uno.X}"',
            "cadena larga": 'val s = """\n${a.b.app.uno.X}\n"""',
        }
        for caso, linea in casos.items():
            with self.subTest(caso=caso):
                ida = self.fuente("uno", "import a.b.app.Raiz")
                regreso = self.fuente("", linea)
                resultado = self.revisar(dict((ida, regreso)))
                self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
                numero = 2 + linea.count("\n") // 2
                self.assertIn(f"{regreso[0]}:{numero}: círculo: raíz -> uno", resultado.stdout)
        # Escapada no es una plantilla: es texto.
        resultado = self.revisar(dict((
            self.fuente("uno", "import a.b.app.Raiz"),
            self.fuente("", 'val s = "\\${a.b.app.uno.X}"'),
        )))
        self.assertEqual(resultado.returncode, 0, resultado.stdout + resultado.stderr)

    def test_un_paquete_ajeno_no_lo_deja_ciego(self):
        ajeno = (
            "android/app/src/main/java/a/b/appx/F.kt",
            "package a.b.appx\nimport a.b.app.uno.Cosa\n",
        )
        ida = self.fuente("uno", "import a.b.app.Raiz")
        resultado = self.revisar(dict((ida, self.fuente("", "import a.b.app.uno.Cosa"), ajeno)))
        self.assertEqual(resultado.returncode, 1, resultado.stdout + resultado.stderr)
        self.assertIn(f"{ida[0]}:2: círculo: uno -> raíz", resultado.stdout)
        # Y lo ajeno no suma lados: no cuenta como el paquete raíz.
        resultado = self.revisar(dict((ida, self.fuente("", "val x = 1"), ajeno)))
        self.assertEqual(resultado.returncode, 0, resultado.stdout + resultado.stderr)

    def test_falla_si_no_puede_revisar_los_circulos(self):
        fuente = self.fuente("", "val x = 1")
        gradle = "android/app/build.gradle.kts"
        casos = {
            "sin fuentes": ({}, "ninguna fuente"),
            "solo ajenas": (
                {"android/app/src/main/java/org/v/F.kt": "package org.v\n"},
                "ninguna fuente",
            ),
            "sin namespace": ({fuente[0]: fuente[1], gradle: "android {}\n"}, "namespace"),
        }
        for caso, (fuentes, mensaje) in casos.items():
            with self.subTest(caso=caso):
                resultado = self.revisar(fuentes)
                self.assertEqual(resultado.returncode, 2, resultado.stdout + resultado.stderr)
                self.assertIn(mensaje, resultado.stderr)


if __name__ == "__main__":
    unittest.main()
