"""Cobertura de caminos de error y bordes de puente.py."""

from __future__ import annotations

import base64
import builtins
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import time
import types
import unittest
from unittest import mock

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import puente  # noqa: E402
import estado as estado_mod  # noqa: E402
import orca_cli  # noqa: E402
import core_cliente  # noqa: E402

from test_puente import (  # noqa: E402
    PIN,
    ClienteFalso,
    CoreFalso,
    SaludFalsa,
    TestConfig,
    _config,
    _encargo,
    _orca_falso,
    _token_file,
)


class ClienteQueFalla:
    """Acepta o falla cada reporte con el error indicado."""

    def __init__(self, error: BaseException | None = None) -> None:
        self.error = error
        self.reportes: list[tuple[str, str, dict]] = []

    def tomar(self):
        return None

    def reportar(self, encargo_id, estado, **kwargs):
        self.reportes.append((encargo_id, estado, kwargs))
        if self.error is not None:
            raise self.error


class TestDerYFallback(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_tlv_rechaza_cabeceras_truncadas(self) -> None:
        for datos in (b"", b"\x30\x80", b"\x30\x82\x01", b"\x30\x05\x00"):
            with self.subTest(datos=datos):
                with self.assertRaises(ValueError):
                    core_cliente._tlv(datos, 0)

    def test_spki_pin_rechaza_certificados_con_forma_invalida(self) -> None:
        with self.assertRaises(ValueError):
            core_cliente.spki_pin(b"\x04\x00")
        with self.assertRaises(ValueError):
            core_cliente.spki_pin(b"\x30\x02\x04\x00")
        with self.assertRaises(ValueError):
            core_cliente.spki_pin(b"\x30\x02\x30\x00")
        contenido = b"\x02\x00" * 5 + b"\x04\x00"
        tbs = b"\x30" + bytes([len(contenido)]) + contenido
        der = b"\x30" + bytes([len(tbs)]) + tbs
        with self.assertRaises(ValueError):
            core_cliente.spki_pin(der)

    def test_sin_tomllib_el_puente_sale_con_mensaje_claro(self) -> None:
        codigo = (RAIZ / "core_cliente.py").read_text(encoding="utf-8")
        real_import = builtins.__import__

        def sin_tomllib(nombre, *args, **kwargs):
            if nombre == "tomllib":
                raise ModuleNotFoundError("No module named 'tomllib'")
            return real_import(nombre, *args, **kwargs)

        import contextlib
        import io

        salida = io.StringIO()
        with mock.patch.object(builtins, "__import__", sin_tomllib):
            with contextlib.redirect_stderr(salida):
                with self.assertRaises(SystemExit) as error:
                    exec(
                        compile(codigo, str(RAIZ / "core_cliente.py"), "exec"),
                        {"__name__": "core_cliente_sin_tomllib", "__file__": str(RAIZ / "core_cliente.py")},
                    )
        self.assertEqual(error.exception.code, 1)
        self.assertIn("3.11", salida.getvalue())

    def test_extraer_y_errores_recorren_listas_y_formas_invalidas(self) -> None:
        self.assertEqual(
            puente._extraer([{"a": 1}, {"sessionId": "orca_1"}], ("sessionId",)), "orca_1"
        )
        self.assertIsNone(core_cliente._error_de(b"\xff"))
        self.assertIsNone(core_cliente._error_de(b"{roto"))
        self.assertIsNone(core_cliente._error_de(b"[]"))
        self.assertIsNone(puente._json_de(123))
        self.assertTrue(orca_cli._es_lanzamiento({"ok": True}))
        self.assertTrue(orca_cli._es_lanzamiento({"nested": {"sessionId": "s"}}))
        self.assertFalse(orca_cli._es_lanzamiento({"nested": {}}))


class TestConfigInvalida(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _escribir(self, token: Path | str, *, url: str = "https://127.0.0.1:8443",
                  pin: str = PIN, worktree: str = "/tmp/worktree",
                  binary: str = '"orca"', state_dir: str | None = None,
                  extra: str = "") -> Path:
        ruta = self.tmp / "config.toml"
        if state_dir is None:
            state_dir = f'"{self.tmp / "estado"}"'
        ruta.write_text(
            f"""
[core]
url = "{url}"
pin = "{pin}"
token_file = "{token}"

[orca]
binary = {binary}
worktree = "{worktree}"

[puente]
state_dir = {state_dir}
{extra}
""",
            encoding="utf-8",
        )
        return ruta

    def _error(self, ruta: Path) -> str:
        with self.assertRaises(puente.ErrorPuente) as error:
            puente.load_config(ruta)
        return str(error.exception)

    def test_token_inexistente_o_no_regular_no_arranca(self) -> None:
        self.assertIn("no se pudo leer el token", self._error(self._escribir(self.tmp / "falta")))
        carpeta = self.tmp / "carpeta-token"
        carpeta.mkdir()
        self.assertIn("archivo regular", self._error(self._escribir(carpeta)))

    def test_token_con_bytes_invalidos_no_arranca(self) -> None:
        token = self.tmp / "token-roto"
        token.write_bytes(b"\xff\xfe")
        token.chmod(0o600)
        self.assertIn("no se pudo leer el token", self._error(self._escribir(token)))

    def test_faltan_tablas_o_campos_de_core(self) -> None:
        token = _token_file(self.tmp)
        ruta = self.tmp / "sin-tablas.toml"
        ruta.write_text('[core]\nurl = "https://x"\n', encoding="utf-8")
        self.assertIn("faltan las tablas", self._error(ruta))
        ruta.write_text(
            f"""
[core]
url = 5
pin = "{PIN}"
token_file = "{token}"

[orca]
worktree = "/tmp/worktree"

[puente]
state_dir = "{self.tmp / 'estado'}"
""",
            encoding="utf-8",
        )
        self.assertIn("core necesita", self._error(ruta))

    def test_url_pin_y_worktree_invalidos(self) -> None:
        token = _token_file(self.tmp)
        self.assertIn("https", self._error(self._escribir(token, url="http://x")))
        self.assertIn("sha256/", self._error(self._escribir(token, pin="abc")))
        self.assertIn("base64", self._error(self._escribir(token, pin="sha256/!!!")))
        corto = "sha256/" + base64.b64encode(b"x" * 16).decode("ascii")
        self.assertIn("sha256", self._error(self._escribir(token, pin=corto)))
        self.assertIn("worktree", self._error(self._escribir(token, worktree="")))

    def test_orca_y_state_dir_invalidos(self) -> None:
        token = _token_file(self.tmp)
        self.assertIn(
            "tienen que ser texto", self._error(self._escribir(token, binary="5"))
        )
        self.assertIn(
            "state_dir", self._error(self._escribir(token, state_dir='""'))
        )

    def test_plazo_booleano_no_es_valido(self) -> None:
        token = _token_file(self.tmp)
        self.assertIn(
            "interval_seconds",
            self._error(self._escribir(token, extra="interval_seconds = true")),
        )


class TestClienteCobertura(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_corte_de_conexion_al_pedir_es_core_no_disponible(self) -> None:
        class ConexionRota:
            def request(self, *_args, **_kwargs) -> None:
                raise OSError("cortado")

            def close(self) -> None:
                pass

        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        cliente = puente.Cliente(config)
        with mock.patch.object(cliente, "_conectar", return_value=ConexionRota()):
            with self.assertRaises(puente.CoreNoDisponible) as error:
                cliente.tomar()
        self.assertIn("se cortó", str(error.exception))

    def test_tomar_interpreta_estado_y_forma_del_cuerpo(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            config = _config(
                Path(carpeta), url=f"https://127.0.0.1:{core.puerto}", pin=PIN
            )
            cliente = puente.Cliente(config)
            valido = {"id": "abcd1234", "texto": "ordena", "intento": 1}
            core.respuestas["/v1/puente/tomar"] = (200, json.dumps(valido).encode())
            self.assertEqual(cliente.tomar(), valido)
            core.respuestas["/v1/puente/tomar"] = (200, b"[]")
            with self.assertRaises(puente.ErrorPuente):
                cliente.tomar()
            core.respuestas["/v1/puente/tomar"] = (200, b'{"id": 5}')
            with self.assertRaises(puente.ErrorPuente):
                cliente.tomar()
            core.respuestas["/v1/puente/tomar"] = (200, b"{roto")
            with self.assertRaises(puente.ErrorPuente):
                cliente.tomar()
            core.respuestas["/v1/puente/tomar"] = (500, b"{}")
            with self.assertRaises(puente.ErrorPuente) as error:
                cliente.tomar()
            self.assertIn("500", str(error.exception))

    def test_reportar_incluye_la_sesion_solo_si_se_indica(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        cliente = puente.Cliente(config)
        vistos: list[dict | None] = []

        def pedir(_metodo, _ruta, cuerpo=None):
            vistos.append(cuerpo)
            return 200, b""

        with mock.patch.object(cliente, "_pedir", pedir):
            cliente.reportar(
                "aaaa1111", "trabajando", resumen="x", intento=1, orca_session_id="orca_1"
            )
            cliente.reportar("aaaa1111", "listo", intento=1)
        self.assertEqual(vistos[0]["orca_session_id"], "orca_1")
        self.assertNotIn("orca_session_id", vistos[1])


class TestArchivosYCola(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.estado = self.tmp / "estado"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_escribir_json_limpia_el_temporal_aunque_falle(self) -> None:
        destino = self.tmp / "datos.json"
        with mock.patch.object(estado_mod.json, "dump", side_effect=OSError("lleno")), (
            mock.patch.object(estado_mod.os, "unlink", side_effect=OSError("no"))
        ):
            with self.assertRaises(OSError):
                puente._escribir_json(destino, {"a": 1})
        self.assertFalse(destino.exists())
        self.assertTrue(destino.with_name("datos.json.tmp").exists())

    def test_bloquear_estado_con_ruta_imposible_da_error_claro(self) -> None:
        archivo = self.tmp / "no-es-carpeta"
        archivo.write_text("x", encoding="utf-8")
        with self.assertRaises(puente.ErrorPuente) as error:
            puente.bloquear_estado(archivo / "estado")
        self.assertIn("no se pudo crear o abrir", str(error.exception))

    def test_apartar_ilegible_evita_chocar_con_el_nombre(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        ruta = self.estado / estado_mod.REPORTES
        ruta.write_text("{roto", encoding="utf-8")
        fijo = "20200101T000000Z"
        (self.estado / f"{estado_mod.REPORTES}.ilegible-{fijo}").write_text("viejo", encoding="utf-8")
        with mock.patch.object(estado_mod.time, "strftime", return_value=fijo):
            with self.assertLogs("puente", level="WARNING"):
                estado_mod._apartar_ilegible(ruta)
        self.assertFalse(ruta.exists())
        nuevo = self.estado / f"{estado_mod.REPORTES}.ilegible-{fijo}-1"
        self.assertEqual(nuevo.read_text(encoding="utf-8"), "{roto")

    def test_apartar_si_el_disco_no_deja_es_cola_ilegible(self) -> None:
        with mock.patch.object(estado_mod, "_apartar_ilegible", side_effect=OSError("EIO")):
            with self.assertRaises(puente.ColaIlegible) as error:
                estado_mod._apartar(self.estado / estado_mod.REPORTES)
        self.assertIn("no se pudo apartar", str(error.exception))

    def test_leer_reportes_aparta_codificacion_y_forma_invalidas(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        ruta = self.estado / estado_mod.REPORTES
        ruta.write_bytes(b"\xff\xfe")
        self.assertEqual(puente.leer_reportes(self.estado), [])
        self.assertFalse(ruta.exists())
        ruta.write_text('{"reportes": "no es lista"}', encoding="utf-8")
        self.assertEqual(puente.leer_reportes(self.estado), [])
        self.assertFalse(ruta.exists())
        self.assertEqual(len(list(self.estado.glob(estado_mod.REPORTES + ".ilegible-*"))), 2)

    def test_leer_rechazados_tolera_json_roto_pero_no_os_error_ni_bytes(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        ruta = self.estado / estado_mod.RECHAZADOS
        ruta.write_text("{roto", encoding="utf-8")
        self.assertEqual(estado_mod.leer_rechazados(self.estado), [])
        ruta.write_text('{"reportes": 5}', encoding="utf-8")
        self.assertEqual(estado_mod.leer_rechazados(self.estado), [])
        ruta.write_bytes(b"\xff\xfe")
        with self.assertRaises(puente.EstadoIlegible):
            estado_mod.leer_rechazados(self.estado)

    def test_archivar_rechazado_recorta_al_maximo(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        inicial = [{"id": f"{indice:08x}"} for indice in range(estado_mod.RECHAZADOS_MAX)]
        puente._escribir_json(self.estado / estado_mod.RECHAZADOS, {"reportes": inicial})
        puente.archivar_rechazado(
            self.estado, {"id": "ffffffff", "resumen": "privado"}, 400
        )
        items = estado_mod.leer_rechazados(self.estado)
        self.assertEqual(len(items), estado_mod.RECHAZADOS_MAX)
        self.assertEqual(items[0]["id"], "00000001")
        self.assertEqual(items[-1]["id"], "ffffffff")
        self.assertNotIn("resumen", items[-1])

    def test_encolar_valida_forma_y_errores_de_candado_y_cierre(self) -> None:
        with self.assertRaises(puente.ErrorPuente):
            puente.encolar_reporte(self.estado, {"id": 1})
        reporte = {"id": "aaaa1111", "estado": "listo", "intento": 1}
        with mock.patch.object(estado_mod, "_candado_corto", side_effect=OSError("EACCES")):
            with self.assertRaises(core_cliente.NoSePudoGuardar) as error:
                puente.encolar_reporte(self.estado, reporte)
        self.assertIn("no se pudo abrir la cola", str(error.exception))
        with mock.patch.object(estado_mod.os, "close", side_effect=OSError("EBADF")):
            self.assertTrue(puente.encolar_reporte(self.estado, reporte))
        self.assertEqual([item["id"] for item in puente.leer_reportes(self.estado)], ["aaaa1111"])


class TestEjecutarYProcesos(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_matar_grupo_si_falla_el_grupo_y_kill_es_tolerante(self) -> None:
        muertes: list[int] = []

        class ProcesoMalo:
            pid = 999999

            def kill(self) -> None:
                muertes.append(self.pid)
                raise OSError("ya no existe")

        with mock.patch.object(
            orca_cli.os, "killpg", side_effect=ProcessLookupError()
        ) as killpg:
            proceso = ProcesoMalo()
            orca_cli._matar_grupo(proceso)
        killpg.assert_called_once_with(proceso.pid, orca_cli.signal.SIGKILL)
        assert muertes == [proceso.pid]

    def test_recoger_insiste_dos_veces_si_el_proceso_no_sale(self) -> None:
        class ProcesoColgado:
            pid = 999999

            def wait(self, timeout=None):
                raise subprocess.TimeoutExpired("x", timeout)

            def kill(self) -> None:
                pass

        with mock.patch.object(orca_cli.os, "killpg") as killpg:
            orca_cli._recoger(ProcesoColgado())
        self.assertEqual(killpg.call_count, 2)

    def test_ejecutar_tolera_error_al_leer_las_tuberias(self) -> None:
        orca = _orca_falso(self.tmp, "print('hola')\n")
        real_popen = subprocess.Popen
        real_read = os.read
        estado = {"activo": False}

        def leer(fd: int, cantidad: int) -> bytes:
            if estado["activo"]:
                raise OSError("EIO")
            return real_read(fd, cantidad)

        def popen(*args, **kwargs):
            proceso = real_popen(*args, **kwargs)
            estado["activo"] = True
            return proceso

        with mock.patch.object(orca_cli.subprocess, "Popen", popen), mock.patch.object(
            orca_cli.os, "read", leer
        ):
            resultado = puente._ejecutar([str(orca)], 5)
        self.assertEqual(resultado.returncode, 0)
        self.assertEqual(resultado.stdout, b"")
        self.assertEqual(resultado.stderr, b"")

    def test_ejecutar_tolera_error_al_cerrar_los_flujos(self) -> None:
        class Flujo:
            def __init__(self, fd: int) -> None:
                self.fd = fd

            def fileno(self) -> int:
                return self.fd

            def close(self) -> None:
                os.close(self.fd)
                raise OSError("cerrado")

        class Proceso:
            pid = 999999
            returncode = 0

            def __init__(self, salida: Flujo, error: Flujo) -> None:
                self.stdout = salida
                self.stderr = error

            def wait(self, timeout=None) -> int:
                return 0

        r1, w1 = os.pipe()
        os.write(w1, b'{"ok": true}')
        os.close(w1)
        r2, w2 = os.pipe()
        os.close(w2)
        proceso = Proceso(Flujo(r1), Flujo(r2))
        with mock.patch.object(orca_cli.subprocess, "Popen", return_value=proceso):
            resultado = puente._ejecutar(["falso"], 5)
        self.assertEqual(resultado.returncode, 0)
        self.assertEqual(resultado.stdout, b'{"ok": true}')
        self.assertEqual(resultado.stderr, b"")

    def test_ejecutar_plazo_vencido_justo_al_cerrar_tuberias(self) -> None:
        orca = _orca_falso(self.tmp, "pass\n")
        llamadas = {"n": 0}

        def monotonic() -> float:
            llamadas["n"] += 1
            return 0.0 if llamadas["n"] <= 2 else 100.0

        with mock.patch.object(
            orca_cli, "time", types.SimpleNamespace(monotonic=monotonic)
        ):
            with self.assertRaises(subprocess.TimeoutExpired):
                puente._ejecutar([str(orca)], 5)


class TestSaludOrcaCobertura(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _cfg(self, orca: Path, health: float = 5) -> puente.Config:
        return _config(
            self.tmp, url="https://127.0.0.1:9", pin=PIN, orca=orca, health=health
        )

    def test_salida_excesiva_no_es_saludable(self) -> None:
        orca = _orca_falso(
            self.tmp, "import sys\nsys.stdout.write('x' * (1024 * 1024 + 10))\n"
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)
        self.assertIn("demasiada salida", motivo)

    def test_codigo_de_error_conocido_y_desconocido_no_son_saludables(self) -> None:
        conocido = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"ok": False, "error": {"code": "runtime_unavailable"}}))\n',
        )
        ok, motivo = puente.SaludOrca(self._cfg(conocido)).comprobar()
        self.assertFalse(ok)
        self.assertIn("no está abierto", motivo)
        desconocido = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"ok": False, "error": {"code": "raro"}}))\n',
        )
        ok, motivo = puente.SaludOrca(self._cfg(desconocido)).comprobar()
        self.assertFalse(ok)
        self.assertIn("código no reconocido", motivo)

    def test_runtime_sin_grafo_o_sin_forma_no_es_saludable(self) -> None:
        grafo = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"ok": True, "result": {"runtime": {"state": "graph_not_ready", "reachable": False}}}))\n',
        )
        ok, motivo = puente.SaludOrca(self._cfg(grafo)).comprobar()
        self.assertFalse(ok)
        self.assertIn("grafo no está listo", motivo)
        sin_runtime = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"ok": True, "result": {"runtime": "raro"}}))\n',
        )
        ok, motivo = puente.SaludOrca(self._cfg(sin_runtime)).comprobar()
        self.assertFalse(ok)
        self.assertIn("no está alcanzable", motivo)


class TestRecuperarYReentregado(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _real(self, cliente, salud=None) -> puente.Puente:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        return puente.Puente(config, cliente=cliente, salud=salud or SaludFalsa())

    def _escribir_estado(self, real: puente.Puente, datos: dict) -> None:
        real.config.state_dir.mkdir(parents=True, exist_ok=True)
        real.state_file.write_text(json.dumps(datos), encoding="utf-8")

    def _escribir_abiertos(self, real: puente.Puente, datos: dict) -> None:
        real.config.state_dir.mkdir(parents=True, exist_ok=True)
        real.historial_file.write_text(json.dumps(datos), encoding="utf-8")

    def test_reportando_con_rechazo_definitivo_limpia_el_estado(self) -> None:
        for error in (puente.ReporteRechazado(409), puente.ReporteInvalido()):
            with self.subTest(error=type(error).__name__):
                cliente = ClienteQueFalla(error)
                real = self._real(cliente)
                self._escribir_estado(
                    real,
                    {
                        "phase": "reportando",
                        "encargo_id": "abc12300",
                        "intento": 1,
                        "orca_session_id": "orca_1",
                    },
                )
                with self.assertLogs("puente", level="WARNING"):
                    self.assertTrue(real.recuperar())
                self.assertFalse(real.state_file.exists())
                abiertos = json.loads(real.historial_file.read_text(encoding="utf-8"))
                self.assertEqual(abiertos["abc12300"]["estado"], "abierto")

    def test_reportando_con_un_error_pasajero_conserva_el_estado(self) -> None:
        real = self._real(ClienteQueFalla(puente.ErrorPuente("500")))
        pendiente = {
            "phase": "reportando",
            "encargo_id": "abc12300",
            "intento": 1,
            "orca_session_id": "orca_1",
        }
        self._escribir_estado(real, pendiente)
        with self.assertLogs("puente", level="WARNING"):
            self.assertTrue(real.recuperar())
        self.assertEqual(json.loads(real.state_file.read_text(encoding="utf-8")), pendiente)

    def test_lanzando_con_un_chat_de_otro_intento_se_reporta_fallido(self) -> None:
        cliente = ClienteQueFalla(puente.CoreNoDisponible("sin Core"))
        real = self._real(cliente)
        self._escribir_estado(real, {"phase": "lanzando", "encargo_id": "abc12300", "intento": 2})
        self._escribir_abiertos(
            real,
            {"abc12300": {"estado": "abierto", "intento": 1, "orca_session_id": None, "cuando": 4e9}},
        )
        with self.assertLogs("puente", level="WARNING"):
            self.assertFalse(real.recuperar())
        abiertos = json.loads(real.historial_file.read_text(encoding="utf-8"))
        self.assertEqual(abiertos["abc12300"]["estado"], "pudo")

    def test_reportando_si_no_puede_recordar_abierto_no_sigue(self) -> None:
        real = self._real(ClienteQueFalla())
        self._escribir_estado(
            real,
            {"phase": "reportando", "encargo_id": "abc12300", "intento": 1},
        )
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertFalse(real.recuperar())

    def test_fallando_sin_resumen_ni_dudoso_usa_texto_y_dudoso_por_defecto(self) -> None:
        cliente = ClienteQueFalla()
        real = self._real(cliente)
        self._escribir_estado(
            real, {"phase": "fallando", "encargo_id": "abc12300", "intento": 1}
        )
        self.assertTrue(real.recuperar())
        _, estado, kwargs = cliente.reportes[0]
        self.assertEqual(estado, "fallido")
        self.assertEqual(kwargs["resumen"], "No pude abrir el chat del encargo.")
        self.assertIs(kwargs["dudoso"], True)

    def test_fallando_con_core_caido_o_rechazo_conserva_o_limpia(self) -> None:
        caido = ClienteQueFalla(puente.CoreNoDisponible("túnel caído"))
        real = self._real(caido)
        self._escribir_estado(
            real, {"phase": "fallando", "encargo_id": "abc12300", "intento": 1}
        )
        with self.assertLogs("puente", level="WARNING"):
            self.assertFalse(real.recuperar())
        self.assertTrue(real.state_file.exists())

        rechazo = ClienteQueFalla(puente.ErrorPuente("503"))
        real = self._real(rechazo)
        self._escribir_estado(
            real, {"phase": "fallando", "encargo_id": "abc12300", "intento": 1}
        )
        with self.assertLogs("puente", level="WARNING"):
            self.assertTrue(real.recuperar())
        self.assertTrue(real.state_file.exists())

    def test_fallando_si_no_puede_olvidar_avisa(self) -> None:
        real = self._real(ClienteQueFalla())
        self._escribir_estado(
            real, {"phase": "fallando", "encargo_id": "abc12300", "intento": 1}
        )
        with mock.patch.object(
            real, "_olvidar", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertFalse(real.recuperar())

    def test_fase_desconocida_no_toma_trabajo(self) -> None:
        real = self._real(ClienteQueFalla())
        self._escribir_estado(
            real, {"phase": "rara", "encargo_id": "abc12300", "intento": 1}
        )
        with self.assertLogs("puente", level="ERROR"):
            self.assertFalse(real.recuperar())

    def test_lanzando_con_historial_roto_no_sigue(self) -> None:
        real = self._real(ClienteQueFalla())
        self._escribir_estado(
            real, {"phase": "lanzando", "encargo_id": "abc12300", "intento": 1}
        )
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertFalse(real.recuperar())

    def test_lanzando_con_core_caido_reintenta(self) -> None:
        real = self._real(ClienteQueFalla(puente.CoreNoDisponible("túnel caído")))
        self._escribir_estado(
            real, {"phase": "lanzando", "encargo_id": "abc12300", "intento": 1}
        )
        with self.assertLogs("puente", level="WARNING"):
            self.assertFalse(real.recuperar())
        self.assertTrue(real.state_file.exists())

    def test_lanzando_si_no_puede_olvidar_avisa(self) -> None:
        real = self._real(ClienteQueFalla())
        self._escribir_estado(
            real, {"phase": "lanzando", "encargo_id": "abc12300", "intento": 1}
        )
        with mock.patch.object(
            real, "_olvidar", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertFalse(real.recuperar())

    def test_estado_que_no_es_objeto_o_pendiente_sin_id_es_ilegible(self) -> None:
        real = self._real(ClienteQueFalla())
        real.config.state_dir.mkdir(parents=True, exist_ok=True)
        real.state_file.write_text("[]", encoding="utf-8")
        with self.assertRaises(puente.EstadoIlegible):
            real._leer_estricto(real.state_file)
        real.state_file.write_text('{"phase": "lanzando"}', encoding="utf-8")
        with self.assertRaises(puente.EstadoIlegible):
            real._pendiente()

    def test_podar_descarta_formas_invalidas_y_respeta_el_tope(self) -> None:
        real = self._real(ClienteQueFalla())
        ahora = time.time()
        datos = {
            "bien": {"cuando": ahora},
            "malo": "no dict",
            "sin_cuando": {"estado": "abierto"},
        }
        self.assertEqual(list(real._podar_abiertos(datos, None)), ["bien"])
        frescos = {
            f"{indice:08x}": {"cuando": ahora - indice} for indice in range(205)
        }
        frescos["pendiente"] = {"cuando": ahora - 10000}
        recortados = real._podar_abiertos(frescos, "pendiente")
        self.assertEqual(len(recortados), 201)
        self.assertIn("pendiente", recortados)
        sin_pendiente = real._podar_abiertos(frescos, None)
        self.assertEqual(len(sin_pendiente), 200)
        self.assertNotIn("pendiente", sin_pendiente)

    def test_borrar_estado_tolera_oserror(self) -> None:
        real = self._real(ClienteQueFalla())
        real.state_file.mkdir(parents=True)
        real._borrar_estado()
        self.assertTrue(real.state_file.is_dir())

    def test_fallar_tolera_historial_ilegible(self) -> None:
        real = self._real(ClienteQueFalla())
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                real._fallar({"id": "abc12300", "intento": 1}, "motivo", abierto=True)
        self.assertFalse(real.state_file.exists())
        aceptado = ClienteQueFalla()
        real = self._real(aceptado)
        with mock.patch.object(
            real, "_olvidar", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                real._fallar({"id": "abc12300", "intento": 1}, "motivo", abierto=False)
        self.assertEqual(aceptado.reportes[0][1], "fallido")

    def test_fallar_sin_poder_recordar_que_pudo_abrirse_no_reporta(self) -> None:
        cliente = ClienteQueFalla()
        real = self._real(cliente)
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                real._fallar({"id": "abc12300", "intento": 1}, "motivo", abierto=True)
        self.assertEqual(cliente.reportes, [])
        self.assertFalse(real.state_file.exists())

    def test_lanzar_si_no_puede_recordar_el_chat_avisa(self) -> None:
        orca = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"outcome": {"sessionId": "orca_1"}}))\n',
        )
        config = _config(
            self.tmp, url="https://127.0.0.1:9", pin=PIN, orca=orca
        )
        real = puente.Puente(config, cliente=ClienteQueFalla(), salud=SaludFalsa())
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertFalse(real._lanzar(_encargo()))

    def test_reentregado_con_historial_ilegible_no_lanza(self) -> None:
        real = self._real(ClienteQueFalla())
        with mock.patch.object(
            real, "_abiertos", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertTrue(real._reentregado({"id": "abc12300", "intento": 1}))

    def test_reentregado_sin_registro_y_con_caida_conserva_o_reintenta(self) -> None:
        for error in (puente.CoreNoDisponible("túnel caído"), puente.ErrorPuente("503")):
            with self.subTest(error=type(error).__name__):
                cliente = ClienteQueFalla(error)
                real = self._real(cliente)
                with self.assertLogs("puente", level="WARNING"):
                    self.assertTrue(real._reentregado({"id": "abc12300", "intento": 2}))
                self.assertTrue(real.state_file.exists())

    def test_reentregado_con_chat_abierto_y_rechazo_no_abre_otro(self) -> None:
        real = self._real(ClienteQueFalla(puente.ErrorPuente("503")))
        self._escribir_abiertos(
            real,
            {
                "abc12300": {
                    "estado": "abierto",
                    "intento": 1,
                    "orca_session_id": "orca_1",
                    "cuando": time.time(),
                }
            },
        )
        with self.assertLogs("puente", level="WARNING"):
            self.assertTrue(real._reentregado({"id": "abc12300", "intento": 2}))

    def test_reentregado_con_chat_abierto_si_falla_historial_igual_reporta(self) -> None:
        cliente = ClienteQueFalla()
        real = self._real(cliente)
        self._escribir_abiertos(
            real,
            {
                "abc12300": {
                    "estado": "abierto",
                    "intento": 1,
                    "orca_session_id": "orca_1",
                    "cuando": time.time(),
                }
            },
        )
        with mock.patch.object(
            real, "_recordar_abierto", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertTrue(real._reentregado({"id": "abc12300", "intento": 2}))
        self.assertEqual(cliente.reportes[0][1], "trabajando")

    def test_reentregado_dudoso_con_caida_conserva_el_estado(self) -> None:
        for error in (puente.CoreNoDisponible("túnel caído"), puente.ErrorPuente("503")):
            with self.subTest(error=type(error).__name__):
                real = self._real(ClienteQueFalla(error))
                self._escribir_abiertos(
                    real,
                    {
                        "abc12300": {
                            "estado": "pudo",
                            "intento": 1,
                            "orca_session_id": None,
                            "cuando": time.time(),
                        }
                    },
                )
                with self.assertLogs("puente", level="WARNING"):
                    self.assertTrue(real._reentregado({"id": "abc12300", "intento": 2}))
                self.assertTrue(real.state_file.exists())

    def test_reentregado_dudoso_tolera_historial_roto_al_olvidar(self) -> None:
        cliente = ClienteQueFalla()
        real = self._real(cliente)
        self._escribir_abiertos(
            real,
            {
                "abc12300": {
                    "estado": "pudo",
                    "intento": 1,
                    "orca_session_id": None,
                    "cuando": time.time(),
                }
            },
        )
        with mock.patch.object(
            real, "_olvidar", side_effect=puente.EstadoIlegible("roto")
        ):
            with self.assertLogs("puente", level="ERROR"):
                self.assertTrue(real._reentregado({"id": "abc12300", "intento": 2}))
        self.assertEqual(cliente.reportes[0][1], "fallido")

    def test_leer_pendientes_errores_de_candado_y_cierre(self) -> None:
        real = self._real(ClienteQueFalla())
        with mock.patch.object(
            puente, "_candado_corto", side_effect=OSError("EACCES")
        ):
            with self.assertRaises(puente.ColaIlegible):
                real._leer_pendientes()
        with mock.patch.object(puente.os, "close", side_effect=OSError("EBADF")):
            self.assertEqual(real._leer_pendientes(), [])


class TestIntentos(unittest.TestCase):
    """intentos.json se poda como abiertos.json y nunca se pisa si no se entiende."""

    def setUp(self) -> None:
        carpeta = tempfile.TemporaryDirectory()
        self.addCleanup(carpeta.cleanup)
        config = _config(Path(carpeta.name), url="https://127.0.0.1:9", pin=PIN)
        self.real = puente.Puente(config, cliente=ClienteQueFalla(None), salud=SaludFalsa())
        self.archivo = self.real.intentos_file

    def _guardado(self) -> dict:
        return json.loads(self.archivo.read_text(encoding="utf-8"))

    def test_poda_lo_que_ya_no_puede_volver(self) -> None:
        viejo = time.time() - 31 * 86400
        self.archivo.write_text(
            json.dumps(
                {
                    "viejo": {"intento": 1, "cuando": viejo},
                    "fresco": {"intento": 2, "cuando": time.time()},
                }
            ),
            encoding="utf-8",
        )
        self.real._recordar_intento("nuevo", 3)
        self.assertEqual(sorted(self._guardado()), ["fresco", "nuevo"])
        self.assertEqual(self.real.intento_de("fresco"), 2)
        self.assertEqual(self.real.intento_de("nuevo"), 3)

    def test_no_pasa_del_tope_y_conserva_el_que_anota(self) -> None:
        antes = time.time() - 3600
        self.archivo.write_text(
            json.dumps(
                {f"id{n}": {"intento": 1, "cuando": antes - n} for n in range(puente.HISTORIAL_MAX)}
            ),
            encoding="utf-8",
        )
        self.real._recordar_intento("nuevo", 1)
        self.assertEqual(self.real.intento_de("nuevo"), 1)
        self.assertEqual(len(self._guardado()), puente.HISTORIAL_MAX)
        self.assertNotIn(f"id{puente.HISTORIAL_MAX - 1}", self._guardado())

    def test_el_formato_anterior_se_conserva_con_fecha(self) -> None:
        self.archivo.write_text(json.dumps({"antes": 2}), encoding="utf-8")
        self.assertEqual(self.real.intento_de("antes"), 2)
        self.real._recordar_intento("nuevo", 1)
        self.assertEqual(self._guardado()["antes"]["intento"], 2)
        self.assertIsInstance(self._guardado()["antes"]["cuando"], float)

    def test_ilegible_se_aparta_y_se_avisa(self) -> None:
        for contenido in (b"{roto", b"\xff\xfe", b"[1]"):
            with self.subTest(contenido=contenido):
                for resto in self.archivo.parent.glob("intentos.json*"):
                    resto.unlink()
                self.archivo.write_bytes(contenido)
                with self.assertLogs("puente", level="WARNING") as registro:
                    self.real._recordar_intento("nuevo", 1)
                apartados = list(self.archivo.parent.glob("intentos.json.ilegible-*"))
                self.assertEqual([a.read_bytes() for a in apartados], [contenido])
                self.assertIn(apartados[0].name, "\n".join(registro.output))
                self.assertEqual(self.real.intento_de("nuevo"), 1)

    def test_ilegible_que_no_se_puede_apartar_no_se_pisa(self) -> None:
        self.archivo.write_text("{roto", encoding="utf-8")
        with mock.patch.object(Path, "rename", side_effect=OSError("disco")):
            with self.assertLogs("puente", level="WARNING"):
                self.real._recordar_intento("nuevo", 1)
        self.assertEqual(self.archivo.read_text(encoding="utf-8"), "{roto")

    def test_leer_un_ilegible_no_lo_toca(self) -> None:
        # encargo_cli.py lee mientras el puente puede estar escribiendo.
        self.archivo.write_text("{roto", encoding="utf-8")
        self.assertIsNone(self.real.intento_de("nuevo"))
        self.assertEqual(self.archivo.read_text(encoding="utf-8"), "{roto")


class TestIdsEnDisco(unittest.TestCase):
    """Un id leído del disco llega a la URL de Core solo con el formato de Core."""

    MALOS = ("abcd123", "abcd12345", "ABCD1234", "abcd123g", "abcd1234\n", "../tomar", "")

    def setUp(self) -> None:
        carpeta = tempfile.TemporaryDirectory()
        self.addCleanup(carpeta.cleanup)
        self.tmp = Path(carpeta.name)

    def _real(self, cliente) -> puente.Puente:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        real = puente.Puente(config, cliente=cliente, salud=SaludFalsa())
        real.config.state_dir.mkdir(parents=True, exist_ok=True)
        return real

    def test_solo_vale_el_formato_de_core(self) -> None:
        self.assertTrue(puente.id_valido("0123abef"))
        for malo in (*self.MALOS, None, 12345678):
            with self.subTest(id=malo):
                self.assertFalse(puente.id_valido(malo))

    def test_un_lanzamiento_pendiente_con_id_invalido_es_estado_ilegible(self) -> None:
        for fase in ("lanzando", "reportando", "fallando"):
            with self.subTest(fase=fase):
                cliente = ClienteQueFalla()
                real = self._real(cliente)
                texto = json.dumps({"phase": fase, "encargo_id": "../tomar", "intento": 1})
                real.state_file.write_text(texto, encoding="utf-8")
                with self.assertLogs("puente", level="ERROR"):
                    self.assertFalse(real.recuperar())
                self.assertEqual(cliente.reportes, [])
                self.assertEqual(real.state_file.read_text(encoding="utf-8"), texto)
                self.assertFalse(real.intentos_file.exists())

    def test_un_espacio_con_id_invalido_no_se_consulta_ni_arrastra_a_los_demas(self) -> None:
        consultados: list[str] = []

        class Cliente(ClienteQueFalla):
            def estado(self, encargo_id):
                consultados.append(encargo_id)
                raise puente.CoreNoDisponible("sin Core")

        real = self._real(Cliente())
        registro = {"intento": 1, "worktree_id": "repo::/w/uno"}
        (real.config.state_dir / estado_mod.ESPACIOS).write_text(
            json.dumps(
                {
                    "espacios": {
                        "../tomar": [registro],
                        "abcd1234": [{**registro, "worktree_id": "repo::/w/dos"}],
                    }
                }
            ),
            encoding="utf-8",
        )
        with self.assertLogs("puente", level="WARNING") as avisos:
            for _ in range(2):
                real.cierre.cerrar_espacios()
        self.assertEqual(consultados, ["abcd1234"])
        self.assertIn("id inválido", "\n".join(avisos.output))
        self.assertEqual(list(puente.leer_espacios(real.config.state_dir)), ["abcd1234"])


class TestBucleYEntrada(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _config_valida(self, orca: Path, url: str = "https://127.0.0.1:8443") -> Path:
        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        texto = ruta.read_text(encoding="utf-8")
        texto = texto.replace("https://127.0.0.1:8443", url)
        texto = texto.replace('binary = "orca"', f'binary = "{orca}"')
        ruta.write_text(texto, encoding="utf-8")
        return ruta

    def test_correr_avisa_del_error_inesperado_y_sigue(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        real = puente.Puente(config, cliente=ClienteFalso([]), salud=SaludFalsa())
        with mock.patch.object(
            real, "una_vez", side_effect=RuntimeError("raro")
        ), mock.patch.object(puente.time, "sleep", side_effect=KeyboardInterrupt()):
            with self.assertLogs("puente", level="WARNING") as log:
                with self.assertRaises(KeyboardInterrupt):
                    real.correr()
        self.assertIn("error inesperado", "\n".join(log.output))

    def test_verificar_entorno_exige_python_311(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        with mock.patch.object(puente.sys, "version_info", (3, 10, 0)):
            with self.assertRaises(puente.ErrorPuente) as error:
                puente.verificar_entorno(config)
        self.assertIn("3.11", str(error.exception))

    def test_main_se_niega_a_arrancar_con_estado_viejo_y_sin_el_nuevo(self) -> None:
        import contextlib
        import io

        viejo = self.tmp / "Library" / "Application Support" / "jarvis-puente"
        viejo.mkdir(parents=True)
        nuevo = self.tmp / "Library" / "Application Support" / "tsukumo-puente"
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config = puente.Config(**{**config.__dict__, "state_dir": nuevo})
        salida = io.StringIO()
        with mock.patch.dict(os.environ, {"HOME": str(self.tmp)}), mock.patch.object(
            puente, "load_config", return_value=config
        ), mock.patch.object(puente, "verificar_entorno"), mock.patch.object(
            puente.logging, "basicConfig"
        ), contextlib.redirect_stderr(salida):
            codigo = puente.main(["--config", "x", "--once"])
        self.assertEqual(codigo, 1)
        mensaje = salida.getvalue()
        self.assertIn(str(viejo), mensaje)
        self.assertIn(str(nuevo), mensaje)
        self.assertIn("mueve o retira", mensaje)
        self.assertFalse(nuevo.exists())

    def test_main_once_con_core_falso_sale_cero(self) -> None:
        orca = _orca_falso(
            self.tmp,
            'import json\nprint(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))\n',
        )
        with CoreFalso() as core:
            ruta = self._config_valida(orca, f"https://127.0.0.1:{core.puerto}")
            with mock.patch.object(puente.logging, "basicConfig"):
                codigo = puente.main(["--config", str(ruta), "--once"])
        self.assertEqual(codigo, 0)

    def test_main_sin_once_corre_el_bucle(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)

        class PuenteQueCorta:
            def __init__(self, _config) -> None:
                self.corrio = False

            def correr(self) -> None:
                self.corrio = True
                raise KeyboardInterrupt()

        fd = os.open(os.devnull, os.O_RDONLY)
        creados: list[PuenteQueCorta] = []

        def crear(_config):
            instancia = PuenteQueCorta(_config)
            creados.append(instancia)
            return instancia

        with mock.patch.object(puente, "load_config", return_value=config), (
            mock.patch.object(puente, "verificar_entorno")
        ), mock.patch.object(puente, "bloquear_estado", return_value=fd), mock.patch.object(
            puente, "Puente", side_effect=crear
        ), mock.patch.object(puente.logging, "basicConfig"):
            with self.assertRaises(KeyboardInterrupt):
                puente.main(["--config", "x"])
        self.assertTrue(creados[0].corrio)

    def test_main_con_otro_puente_sale_dos(self) -> None:
        orca = _orca_falso(self.tmp, "pass\n")
        ruta = self._config_valida(orca)
        config = puente.load_config(ruta)
        candado = puente.bloquear_estado(config.state_dir)
        import contextlib
        import io

        salida = io.StringIO()
        try:
            with contextlib.redirect_stderr(salida), mock.patch.object(
                puente.logging, "basicConfig"
            ):
                codigo = puente.main(["--config", str(ruta), "--once"])
        finally:
            os.close(candado)
        self.assertEqual(codigo, 2)
        self.assertIn("ya hay otro puente", salida.getvalue())

    def test_main_distingue_core_caido_de_config_mala(self) -> None:
        import contextlib
        import io

        salida = io.StringIO()
        with mock.patch.object(
            puente, "load_config", side_effect=puente.CoreNoDisponible("túnel caído")
        ), contextlib.redirect_stderr(salida), mock.patch.object(
            puente.logging, "basicConfig"
        ):
            codigo = puente.main(["--config", "x", "--once"])
        self.assertEqual(codigo, 0)
        self.assertIn("Core no está disponible", salida.getvalue())
        salida = io.StringIO()
        with mock.patch.object(
            puente, "load_config", side_effect=puente.ErrorPuente("config mala")
        ), contextlib.redirect_stderr(salida), mock.patch.object(
            puente.logging, "basicConfig"
        ):
            codigo = puente.main(["--config", "x", "--once"])
        self.assertEqual(codigo, 1)
        self.assertIn("config mala", salida.getvalue())

    def test_ejecutar_como_script_sale_con_el_codigo_de_main(self) -> None:
        import contextlib
        import io

        salida = io.StringIO()
        with mock.patch.object(
            sys, "argv", ["puente", "--config", str(self.tmp / "no-existe.toml")]
        ), contextlib.redirect_stderr(salida), mock.patch.object(
            puente.logging, "basicConfig"
        ):
            with self.assertRaises(SystemExit) as error:
                runpy.run_path(str(RAIZ / "puente.py"), run_name="__main__")
        self.assertEqual(error.exception.code, 1)


if __name__ == "__main__":
    unittest.main()
