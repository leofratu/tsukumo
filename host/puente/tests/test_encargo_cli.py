"""Cobertura de caminos de error del CLI encargo_cli.py."""

from __future__ import annotations

import contextlib
import io
import json
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import encargo_cli  # noqa: E402
import puente  # noqa: E402
import core_cliente  # noqa: E402
import estado as estado_mod  # noqa: E402

from test_puente import TestConfig, _token_file  # noqa: E402


class TestEncargoCobertura(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.estado = self.tmp / "estado"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _ruta_config(self) -> Path:
        return TestConfig()._escribir(self.tmp, _token_file(self.tmp))

    def _ruta_config_en(self, state_dir: Path) -> Path:
        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        texto = ruta.read_text(encoding="utf-8")
        texto = texto.replace("https://127.0.0.1:8443", "https://127.0.0.1:9")
        texto = texto.replace(
            f'state_dir = "{self.tmp / "estado"}"',
            f'state_dir = "{state_dir}"',
        )
        ruta.write_text(texto, encoding="utf-8")
        return ruta

    def test_con_estado_viejo_al_lado_no_crea_la_carpeta_nueva_y_sale_con_reintento(self) -> None:
        viejo = self.tmp / "jarvis-puente"
        viejo.mkdir()
        (viejo / "abiertos.json").write_text("{}", encoding="utf-8")
        nuevo = self.tmp / "tsukumo-puente"
        ruta = self._ruta_config_en(nuevo)
        vistos: list[dict] = []

        def reportar(_cliente, encargo_id, estado, **kwargs):
            vistos.append({"id": encargo_id, "estado": estado, **kwargs})

        with mock.patch.object(puente.Cliente, "reportar", reportar):
            codigo, salida = self._ejecutar(
                ["estado", "abcd1234", "listo", "--intento", "1"], ruta
            )
        self.assertEqual(codigo, 1)
        self.assertIn(str(viejo), salida)
        self.assertIn(str(nuevo), salida)
        self.assertEqual(vistos, [])
        self.assertFalse(nuevo.exists())

    def test_sin_intento_con_estado_viejo_y_nuevo_no_reporta_ni_toca_la_cola(self) -> None:
        viejo = self.tmp / "jarvis-puente"
        viejo.mkdir()
        nuevo = self.tmp / "tsukumo-puente"
        nuevo.mkdir()
        (nuevo / "intentos.json").write_text(json.dumps({"abcd1234": 1}), encoding="utf-8")
        ruta = self._ruta_config_en(nuevo)
        vistos: list[dict] = []

        def reportar(_cliente, encargo_id, estado, **kwargs):
            vistos.append({"id": encargo_id, "estado": estado, **kwargs})

        with mock.patch.object(puente.Cliente, "reportar", reportar):
            codigo, salida = self._ejecutar(["estado", "abcd1234", "listo"], ruta)
        self.assertEqual(codigo, 1)
        self.assertIn(str(viejo), salida)
        self.assertIn(str(nuevo), salida)
        self.assertEqual(vistos, [])
        self.assertFalse((nuevo / estado_mod.REPORTES).exists())
        self.assertFalse((nuevo / estado_mod.REPORTES_LOCK).exists())

    def test_instalacion_nueva_sin_carpeta_vieja_reporta_igual(self) -> None:
        nuevo = self.tmp / "tsukumo-puente"
        ruta = self._ruta_config_en(nuevo)
        vistos: list[dict] = []

        def reportar(_cliente, encargo_id, estado, **kwargs):
            vistos.append({"id": encargo_id, "estado": estado, **kwargs})

        with mock.patch.object(puente.Cliente, "reportar", reportar):
            codigo, salida = self._ejecutar(
                ["estado", "abcd1234", "listo", "--intento", "1"], ruta
            )
        self.assertEqual(codigo, 0)
        self.assertIn("reportado como listo", salida)
        self.assertEqual(vistos[0]["id"], "abcd1234")

    def test_config_por_defecto_es_la_nueva(self) -> None:
        vistos: list[Path] = []

        def cargar(ruta: Path):
            vistos.append(ruta)
            raise puente.ErrorPuente("corte")

        salida = io.StringIO()
        with mock.patch.object(puente, "load_config", side_effect=cargar), contextlib.redirect_stderr(salida):
            codigo = encargo_cli.main(
                ["estado", "abcd1234", "listo", "--intento", "1"]
            )
        self.assertEqual(codigo, 1)
        self.assertEqual(
            vistos, [Path("~/.config/tsukumo-puente/config.toml").expanduser()]
        )

    def _ejecutar(self, argumentos: list[str], ruta: Path) -> tuple[int, str]:
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
            codigo = encargo_cli.main(argumentos + ["--config", str(ruta)])
        return codigo, salida.getvalue()

    def test_sin_intento_busca_el_guardado_para_el_encargo(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        (self.estado / "intentos.json").write_text(
            json.dumps({"abcd1234": 2}), encoding="utf-8"
        )
        vistos: list[dict] = []

        def reportar(_cliente, encargo_id, estado, **kwargs):
            vistos.append({"id": encargo_id, "estado": estado, **kwargs})

        with mock.patch.object(puente.Cliente, "reportar", reportar):
            codigo, salida = self._ejecutar(
                ["estado", "abcd1234", "listo"], self._ruta_config()
            )
        self.assertEqual(codigo, 0)
        self.assertIn("reportado como listo", salida)
        self.assertEqual(vistos[0]["intento"], 2)
        self.assertEqual(vistos[0]["reportante"], "chat")

    def test_sin_intento_guardado_pide_el_intento_a_mano(self) -> None:
        codigo, salida = self._ejecutar(
            ["estado", "abcd1234", "listo"], self._ruta_config()
        )
        self.assertEqual(codigo, 2)
        self.assertIn("no sé qué intento", salida)
        self.assertEqual(puente.leer_reportes(self.estado), [])

    def test_config_ilegible_o_error_de_lectura_sale_uno(self) -> None:
        codigo, salida = self._ejecutar(
            ["estado", "abcd1234", "listo", "--intento", "1"],
            self.tmp / "no-existe.toml",
        )
        self.assertEqual(codigo, 1)
        self.assertIn("no se pudo leer la configuración", salida)
        with mock.patch.object(puente, "load_config", side_effect=OSError("disco")):
            codigo, salida = self._ejecutar(
                ["estado", "abcd1234", "listo", "--intento", "1"], self._ruta_config()
            )
        self.assertEqual(codigo, 1)
        self.assertIn("disco", salida)

    def test_sin_cola_un_rechazo_definitivo_para_y_un_invalido_pide_corregir(self) -> None:
        casos = [
            (puente.ReporteRechazado(409), 3, "para de trabajar"),
            (puente.ReporteInvalido(400), 2, "inválido"),
        ]
        for error, esperado, texto in casos:
            with self.subTest(error=type(error).__name__):
                ruta = self._ruta_config()
                salida = io.StringIO()
                with mock.patch.object(
                    puente, "encolar_reporte", side_effect=core_cliente.NoSePudoGuardar("lleno")
                ), mock.patch.object(
                    puente.Cliente, "reportar", side_effect=error
                ), contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
                    codigo = encargo_cli.main(
                        [
                            "estado",
                            "abcd1234",
                            "listo",
                            "--intento",
                            "1",
                            "--config",
                            str(ruta),
                        ]
                    )
                self.assertEqual(codigo, esperado)
                self.assertIn(texto, salida.getvalue())

    def test_error_de_core_u_oserror_al_enviar_guarda_en_cola(self) -> None:
        for error in (puente.ErrorPuente("Core respondió 503"), OSError("cortado")):
            with self.subTest(error=type(error).__name__):
                if self.estado.exists():
                    (self.estado / estado_mod.REPORTES).unlink(missing_ok=True)
                with mock.patch.object(puente.Cliente, "reportar", side_effect=error):
                    codigo, salida = self._ejecutar(
                        ["estado", "abcd1234", "listo", "--intento", "1"],
                        self._ruta_config(),
                    )
                self.assertEqual(codigo, 0)
                self.assertIn("quedó pendiente", salida)
                items = puente.leer_reportes(self.estado)
                self.assertEqual([item["id"] for item in items], ["abcd1234"])

    def _ejecutar_script(self, nombre: str, argumentos: list[str]) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, str(RAIZ / nombre), *argumentos],
            input="entrada que el CLI no lee\n",
            capture_output=True,
            text=True,
            check=False,
        )

    def test_jarvis_encargo_py_conserva_argumentos_entrada_salida_y_codigo(self) -> None:
        ruta = self._ruta_config()
        casos = (
            (["--help"], 0),
            (["estado", "zzz", "listo", "--intento", "1", "--config", str(ruta)], 2),
        )
        for argumentos, codigo in casos:
            with self.subTest(argumentos=argumentos):
                viejo = self._ejecutar_script("jarvis_encargo.py", argumentos)
                nuevo = self._ejecutar_script("encargo_cli.py", argumentos)
                self.assertEqual((viejo.returncode, viejo.stdout, viejo.stderr),
                                 (nuevo.returncode, nuevo.stdout, nuevo.stderr))
                self.assertEqual(viejo.returncode, codigo)
                if codigo == 2:
                    self.assertIn("formato", viejo.stderr)

    def test_ejecutar_como_script_sale_con_el_codigo_de_main(self) -> None:
        salida = io.StringIO()
        with mock.patch.object(
            sys,
            "argv",
            [
                "encargo_cli",
                "estado",
                "abcd1234",
                "listo",
                "--config",
                str(self.tmp / "no-existe.toml"),
            ],
        ), contextlib.redirect_stderr(salida):
            with self.assertRaises(SystemExit) as error:
                runpy.run_path(str(RAIZ / "encargo_cli.py"), run_name="__main__")
        self.assertEqual(error.exception.code, 1)


if __name__ == "__main__":
    unittest.main()
