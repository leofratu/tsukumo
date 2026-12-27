"""Pruebas de setup.sh en un repositorio temporal con HOME aislado."""

from __future__ import annotations

import os
from pathlib import Path
import pty
import select
import shutil
import signal
import subprocess
import tempfile
import termios
import time
import tomllib
import unittest

RAIZ = Path(__file__).resolve().parents[2]


class Setup(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.fuera = Path(tmp.name)
        self.repo = self.fuera / "repo"
        (self.repo / "core").mkdir(parents=True)
        shutil.copy(RAIZ / "setup.sh", self.repo / "setup.sh")
        shutil.copy(RAIZ / "core" / "config.minimo.toml", self.repo / "core" / "config.minimo.toml")
        (self.repo / "setup.sh").chmod(0o755)
        self.home = self.fuera / "home"
        self.home.mkdir()
        self.bin = self.fuera / "bin"
        self.bin.mkdir()
        self.uv_log = self.fuera / "uv.log"
        self.uv = self.bin / "uv"
        self.uv.write_text(
            "#!/bin/sh\n"
            f"printf '%s\\n' \"$*\" >> '{self.uv_log}'\n"
            'exit "${FAKE_UV_EXIT:-0}"\n',
            encoding="utf-8",
        )
        self.uv.chmod(0o755)
        self.env_base = {
            **os.environ,
            "HOME": str(self.home),
            "PATH": f"{self.bin}:{os.environ.get('PATH', '/usr/bin:/bin')}",
            "NUCLEO_GEMINI_KEY": "fake-key-for-setup-test",
            "NUCLEO_HOST": "127.0.0.1",
            "NUCLEO_TIMEZONE": "America/Santiago",
        }

    @property
    def config_dir(self) -> Path:
        return self.home / ".config" / "nucleo"

    @property
    def data_dir(self) -> Path:
        return self.home / ".local" / "share" / "nucleo"

    def corre(self, env=None, stdin=None) -> subprocess.CompletedProcess:
        entorno = self.env_base.copy()
        if env is not None:
            entorno.update(env)
        return subprocess.run(
            ["bash", str(self.repo / "setup.sh")],
            env=entorno,
            input=stdin,
            capture_output=True,
            text=True,
        )

    def test_no_interactivo_crea_todo_con_rutas_absolutas_y_modo_600(self):
        r = self.corre()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn("fake-key-for-setup-test", r.stdout + r.stderr)

        config = tomllib.loads((self.config_dir / "config.toml").read_text(encoding="utf-8"))
        self.assertEqual(config["server"]["host"], "127.0.0.1")
        self.assertEqual(config["server"]["data_dir"], str(self.data_dir))
        self.assertEqual(config["gemini"]["key_file"], str(self.config_dir / "gemini_key"))
        self.assertEqual(config["budget"]["timezone"], "America/Santiago")

        key_file = self.config_dir / "gemini_key"
        self.assertEqual(key_file.read_text(encoding="utf-8"), "fake-key-for-setup-test\n")
        self.assertEqual(key_file.stat().st_mode & 0o777, 0o600)
        self.assertTrue(self.data_dir.is_dir())

        env_file = self.repo / ".env"
        self.assertEqual(
            env_file.read_text(encoding="utf-8"),
            f"CORE_UID={os.getuid()}\nCORE_GID={os.getgid()}\n",
        )
        log = self.uv_log.read_text(encoding="utf-8")
        self.assertIn("--check", log)
        self.assertIn(str(self.config_dir / "config.toml"), log)
        self.assertIn("docker compose up -d --build", r.stdout)

    def test_no_sobrescribe_config_clave_ni_env(self):
        for nombre, ruta in (
            ("config", self.config_dir / "config.toml"),
            ("clave", self.config_dir / "gemini_key"),
            ("env", self.repo / ".env"),
        ):
            with self.subTest(nombre=nombre):
                for sobrante in (
                    self.config_dir / "config.toml",
                    self.config_dir / "gemini_key",
                    self.repo / ".env",
                ):
                    if sobrante.exists():
                        sobrante.unlink()
                ruta.parent.mkdir(parents=True, exist_ok=True)
                ruta.write_text("existing\n", encoding="utf-8")
                r = self.corre()
                self.assertNotEqual(r.returncode, 0)
                self.assertIn(f"{ruta} already exists", r.stderr)
                self.assertEqual(ruta.read_text(encoding="utf-8"), "existing\n")

    def test_rechaza_direcciones_no_concretas(self):
        for host in ("0.0.0.0", "::"):
            with self.subTest(host=host):
                r = self.corre(env={"NUCLEO_HOST": host})
                self.assertNotEqual(r.returncode, 0)
                self.assertFalse((self.config_dir / "config.toml").exists())
                self.assertFalse((self.config_dir / "gemini_key").exists())

    def test_rechaza_zona_horaria_desconocida(self):
        r = self.corre(env={"NUCLEO_TIMEZONE": "No/Existe"})
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse((self.config_dir / "config.toml").exists())

    def test_interactivo_pide_la_clave_y_usa_la_ip_y_zona_sugeridas(self):
        entorno = {
            "NUCLEO_GEMINI_KEY": "",
            "NUCLEO_HOST": "",
            "NUCLEO_TIMEZONE": "",
        }
        r = self.corre(env=entorno, stdin="clave-introductiva\n\n\n")
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn("clave-introductiva", r.stdout + r.stderr)
        config = tomllib.loads((self.config_dir / "config.toml").read_text(encoding="utf-8"))
        self.assertNotIn(config["server"]["host"], ("0.0.0.0", "::"))
        self.assertTrue(config["budget"]["timezone"])
        self.assertEqual(
            (self.config_dir / "gemini_key").read_text(encoding="utf-8"),
            "clave-introductiva\n",
        )

    def test_acepta_zona_por_formato_si_falta_zoneinfo(self):
        r = self.corre(
            env={
                "NUCLEO_ZONEINFO_DIR": str(self.fuera / "sin-zoneinfo"),
                "NUCLEO_TIMEZONE": "Custom/Zone",
            }
        )
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        config = tomllib.loads((self.config_dir / "config.toml").read_text(encoding="utf-8"))
        self.assertEqual(config["budget"]["timezone"], "Custom/Zone")

    def test_rechaza_una_carpeta_como_zona_horaria(self):
        r = self.corre(env={"NUCLEO_TIMEZONE": "America"})
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse((self.config_dir / "config.toml").exists())

    def test_check_fallido_borra_solo_lo_creado(self):
        self.data_dir.mkdir(parents=True)
        sentinel = self.data_dir / "sentinel"
        sentinel.write_text("keep", encoding="utf-8")
        r = self.corre(env={"FAKE_UV_EXIT": "1"})
        self.assertNotEqual(r.returncode, 0)
        self.assertIn("removed", r.stderr)
        self.assertFalse((self.config_dir / "config.toml").exists())
        self.assertFalse((self.config_dir / "gemini_key").exists())
        self.assertFalse((self.repo / ".env").exists())
        self.assertEqual(sentinel.read_text(encoding="utf-8"), "keep")
        self.assertTrue(self.data_dir.is_dir())

    def test_check_fallido_quita_las_carpetas_que_creo(self):
        r = self.corre(env={"FAKE_UV_EXIT": "1"})
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse(self.config_dir.exists())
        self.assertFalse(self.data_dir.exists())

    def test_rechaza_ipv4_con_octeto_fuera_de_rango(self):
        r = self.corre(env={"NUCLEO_HOST": "999.1.1.1"})
        self.assertNotEqual(r.returncode, 0)
        self.assertFalse((self.config_dir / "config.toml").exists())

    def test_ctrl_c_mientras_pide_la_clave_restaura_el_eco(self):
        master, slave = pty.openpty()
        env = self.env_base.copy()
        env["NUCLEO_GEMINI_KEY"] = ""
        proc = subprocess.Popen(
            ["bash", str(self.repo / "setup.sh")],
            stdin=slave,
            stdout=slave,
            stderr=slave,
            env=env,
            close_fds=True,
        )
        os.close(slave)
        try:
            buf = b""
            deadline = time.time() + 10
            while time.time() < deadline and b"Gemini API key" not in buf:
                rlist, _, _ = select.select([master], [], [], 0.2)
                if rlist:
                    try:
                        buf += os.read(master, 4096)
                    except OSError:
                        break
            self.assertIn(b"Gemini API key", buf)
            time.sleep(0.1)
            os.kill(proc.pid, signal.SIGINT)
            proc.wait(timeout=10)
            time.sleep(0.1)
            lflag = termios.tcgetattr(master)[3]
            self.assertTrue(lflag & termios.ECHO, "terminal echo was not restored")
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
            os.close(master)


if __name__ == "__main__":
    unittest.main()
