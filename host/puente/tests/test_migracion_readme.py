"""Ejecuta los bloques de comandos de la migración y la vuelta atrás del README."""

from __future__ import annotations

import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest

RAIZ = Path(__file__).resolve().parents[1]
README = RAIZ / "README.md"

LAUNCHCTL = """#!/bin/sh
estado="$HOME/.fake-launchctl"
registro="$HOME/.fake-launchctl.log"
touch "$estado"
echo "$@" >> "$registro"
case "$1" in
  bootstrap)
    etiqueta=$(basename "$3" .plist)
    if grep -qx "$etiqueta" "$estado"; then
      echo "Bootstrap failed: 5: Input/output error: already bootstrapped $etiqueta" >&2
      exit 5
    fi
    echo "$etiqueta" >> "$estado"
    ;;
  bootout)
    etiqueta="${2##*/}"
    grep -vx "$etiqueta" "$estado" > "$estado.tmp" || true
    mv "$estado.tmp" "$estado"
    ;;
  print)
    etiqueta="${2##*/}"
    if grep -qx "$etiqueta" "$estado"; then
      echo "state = running"
      echo "pid = 123"
      exit 0
    fi
    exit 1
    ;;
esac
"""

PS = """#!/bin/sh
echo "123 /opt/homebrew/bin/python3.12 /tmp/puente.py --config /tmp/tsukumo-puente/config.toml"
"""


def _seccion(texto: str, inicio: str, fin: str) -> str:
    desde = texto.index(inicio) + len(inicio)
    hasta = texto.index(fin, desde)
    return texto[desde:hasta]


def _bloques_por_paso(seccion: str) -> list[list[str]]:
    pasos: list[list[str]] = []
    bloque: list[str] | None = None
    etiqueta = ""
    for linea in seccion.splitlines():
        if bloque is None:
            if re.match(r"^\d+\. ", linea):
                pasos.append([])
            if linea.strip().startswith("```"):
                etiqueta = linea.strip()[3:]
                bloque = []
        elif linea.strip() == "```":
            if etiqueta == "sh":
                pasos[-1].append(textwrap.dedent("\n".join(bloque)))
            bloque = None
            etiqueta = ""
        else:
            bloque.append(linea)
    return pasos


def _pasos_del_readme() -> tuple[list[list[str]], list[list[str]]]:
    texto = README.read_text(encoding="utf-8")
    migracion = _seccion(
        texto, "## Migrar una instalación existente", "### Volver atrás"
    )
    vuelta = _seccion(texto, "### Volver atrás", "## Cómo se comporta")
    return _bloques_por_paso(migracion), _bloques_por_paso(vuelta)


@unittest.skipUnless(
    sys.platform == "darwin",
    "the migration blocks use macOS launchd and `stat -f` from host/puente/README.md",
)
class TestMigracionDelReadme(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.home = self.tmp / "home"
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        for nombre, guion in (("launchctl", LAUNCHCTL), ("ps", PS)):
            ruta = self.bin / nombre
            ruta.write_text(guion, encoding="utf-8")
            ruta.chmod(0o755)
        self.env = {
            **os.environ,
            "HOME": str(self.home),
            "PATH": f"{self.bin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
        }
        self.migracion, self.vuelta = _pasos_del_readme()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    @property
    def viejo_estado(self) -> Path:
        return self.home / "Library" / "Application Support" / "jarvis-puente"

    @property
    def nuevo_estado(self) -> Path:
        return self.home / "Library" / "Application Support" / "tsukumo-puente"

    @property
    def vieja_config(self) -> Path:
        return self.home / ".config" / "jarvis-puente"

    @property
    def nueva_config(self) -> Path:
        return self.home / ".config" / "tsukumo-puente"

    @property
    def respaldo(self) -> Path:
        return (
            self.home
            / "Library"
            / "Application Support"
            / "tsukumo-puente-respaldo-viejo"
        )

    @property
    def launch_agents(self) -> Path:
        return self.home / "Library" / "LaunchAgents"

    def _instalacion_vieja(self) -> None:
        self.viejo_estado.mkdir(parents=True)
        (self.viejo_estado / "abiertos.json").write_text("{}", encoding="utf-8")
        (self.viejo_estado / "intentos.json").write_text("{}", encoding="utf-8")
        (self.viejo_estado / "espacios.json").write_text(
            '{"espacios": {}}', encoding="utf-8"
        )
        self.vieja_config.mkdir(parents=True)
        self.vieja_config.chmod(0o700)
        (self.vieja_config / "config.toml").write_text(
            'token_file = "~/.config/jarvis-puente/puente-token"\n'
            'state_dir = "~/Library/Application Support/jarvis-puente"\n',
            encoding="utf-8",
        )
        (self.vieja_config / "config.toml").chmod(0o600)
        (self.vieja_config / "puente-token").write_text("a" * 64, encoding="utf-8")
        (self.vieja_config / "puente-token").chmod(0o600)
        self.launch_agents.mkdir(parents=True)
        for nombre in ("com.jarvis.puente.plist", "com.jarvis.tunel.plist"):
            (self.launch_agents / nombre).write_text("<plist/>", encoding="utf-8")
        logs = self.home / "Library" / "Logs"
        logs.mkdir(parents=True)
        (logs / "jarvis-puente.log").write_text("viejo\n", encoding="utf-8")
        (logs / "jarvis-tunel.log").write_text("viejo\n", encoding="utf-8")
        (logs / "tsukumo-puente.log").write_text("nuevo\n", encoding="utf-8")
        (logs / "tsukumo-tunel.log").write_text("nuevo\n", encoding="utf-8")

    def _cargados(self) -> set[str]:
        archivo = self.home / ".fake-launchctl"
        if not archivo.exists():
            return set()
        return {linea for linea in archivo.read_text(encoding="utf-8").splitlines() if linea}

    def _correr(self, guion: str) -> None:
        resultado = subprocess.run(
            ["/bin/sh", "-eu", "-c", guion],
            env=self.env,
            capture_output=True,
            text=True,
        )
        self.assertEqual(
            resultado.returncode,
            0,
            f"falló el bloque:\n{guion}\n--- stdout ---\n{resultado.stdout}\n"
            f"--- stderr ---\n{resultado.stderr}",
        )

    def _paso(self, pasos: list[list[str]], indice: int) -> None:
        for guion in pasos[indice]:
            self._correr(guion)

    def _instalar_plists_nuevos(self) -> None:
        for nombre in ("com.tsukumo.tunel.plist", "com.tsukumo.puente.plist"):
            shutil.copy(RAIZ / "launchd" / nombre, self.launch_agents / nombre)
        for nombre in ("com.tsukumo.tunel", "com.tsukumo.puente"):
            subprocess.run(
                [
                    str(self.bin / "launchctl"),
                    "bootstrap",
                    f"gui/{os.getuid()}",
                    str(self.launch_agents / f"{nombre}.plist"),
                ],
                env=self.env,
                check=True,
            )

    def test_migracion_paso_a_paso_y_vuelta_atras(self) -> None:
        self.assertEqual(len(self.migracion), 8)
        self.assertEqual(len(self.vuelta), 4)
        self._instalacion_vieja()
        self._instalar_y_cargar_viejos()

        self._paso(self.migracion, 0)
        self.assertTrue((self.viejo_estado / "abiertos.json").exists())

        self._paso(self.migracion, 1)
        self.assertFalse(any(self.launch_agents.glob("com.jarvis.*")))
        self.assertTrue((self.respaldo / "com.jarvis.puente.plist").exists())
        self.assertEqual(self._cargados(), set())

        self._paso(self.migracion, 2)
        self.assertFalse(self.vieja_config.exists())
        self.assertTrue((self.nueva_config / "config.toml").is_file())
        self.assertEqual((self.nueva_config / "puente-token").stat().st_mode & 0o777, 0o600)

        self._paso(self.migracion, 3)
        self.assertFalse(self.viejo_estado.exists())
        self.assertTrue((self.nuevo_estado / "abiertos.json").exists())

        self._paso(self.migracion, 4)
        enlace = self.vieja_config / "config.toml"
        self.assertTrue(enlace.is_symlink())
        self.assertEqual(enlace.resolve(), (self.nueva_config / "config.toml").resolve())

        self._instalar_plists_nuevos()
        self._paso(self.migracion, 5)
        self.assertEqual(
            self._cargados(), {"com.tsukumo.puente", "com.tsukumo.tunel"}
        )
        self.assertFalse((self.launch_agents / "com.jarvis.puente.plist").exists())

        self._paso(self.migracion, 6)
        logs = self.home / "Library" / "Logs"
        self.assertFalse((logs / "jarvis-puente.log").exists())
        self.assertFalse((logs / "jarvis-tunel.log").exists())
        self.assertTrue((self.respaldo / "com.jarvis.tunel.plist").exists())

        self._paso(self.migracion, 7)
        self.assertFalse(self.vieja_config.exists())
        self.assertTrue((self.nuevo_estado / "abiertos.json").exists())

        for indice in range(len(self.vuelta)):
            if indice == 1:
                self._editar_config_nueva()
            self._paso(self.vuelta, indice)
        self._comprobar_instalacion_vieja()

    def _instalar_y_cargar_viejos(self) -> None:
        for nombre in ("com.jarvis.tunel", "com.jarvis.puente"):
            subprocess.run(
                [
                    str(self.bin / "launchctl"),
                    "bootstrap",
                    f"gui/{os.getuid()}",
                    str(self.launch_agents / f"{nombre}.plist"),
                ],
                env=self.env,
                check=True,
            )
        self.assertEqual(
            self._cargados(), {"com.jarvis.puente", "com.jarvis.tunel"}
        )

    def _editar_config_nueva(self) -> None:
        for carpeta in (self.vieja_config, self.nueva_config):
            ruta = carpeta / "config.toml"
            if ruta.is_file() and not ruta.is_symlink():
                texto = ruta.read_text(encoding="utf-8")
                ruta.write_text(
                    texto.replace("tsukumo-puente", "jarvis-puente"), encoding="utf-8"
                )
                return

    def _comprobar_instalacion_vieja(self) -> None:
        self.assertTrue((self.vieja_config / "config.toml").is_file())
        self.assertFalse((self.vieja_config / "config.toml").is_symlink())
        self.assertFalse(self.nueva_config.exists())
        self.assertTrue((self.viejo_estado / "abiertos.json").exists())
        self.assertFalse(self.nuevo_estado.exists())
        self.assertTrue((self.launch_agents / "com.jarvis.puente.plist").exists())
        self.assertTrue((self.launch_agents / "com.jarvis.tunel.plist").exists())
        self.assertFalse((self.launch_agents / "com.tsukumo.puente.plist").exists())
        self.assertFalse((self.launch_agents / "com.tsukumo.tunel.plist").exists())
        self.assertEqual(
            self._cargados(), {"com.jarvis.puente", "com.jarvis.tunel"}
        )

    def test_volver_atras_sirve_desde_cualquier_paso(self) -> None:
        for corte in range(len(self.migracion) + 1):
            with self.subTest(corte=corte):
                self._limpiar_home()
                self._instalacion_vieja()
                self._instalar_y_cargar_viejos()
                for indice in range(corte):
                    if indice == 5:
                        self._instalar_plists_nuevos()
                    self._paso(self.migracion, indice)
                for indice in range(len(self.vuelta)):
                    self._paso(self.vuelta, indice)
                self._comprobar_instalacion_vieja()

    def _limpiar_home(self) -> None:
        if self.home.exists():
            shutil.rmtree(self.home)
        self.home.mkdir()


if __name__ == "__main__":
    unittest.main()
