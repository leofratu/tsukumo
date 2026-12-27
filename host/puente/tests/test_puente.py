"""Pruebas del puente del Mac con orca falso y un Core HTTPS local."""

from __future__ import annotations

import json
import os
import plistlib
import shlex
import signal
import sys
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import unittest

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))

import puente  # noqa: E402
import estado as estado_mod  # noqa: E402
import orca_cli  # noqa: E402
import core_cliente  # noqa: E402

FIXTURES = Path(__file__).with_name("fixtures")
CERT = FIXTURES / "cert.pem"
KEY = FIXTURES / "key.pem"
# El certificado de prueba tiene CN core.invalid: las pruebas conectan a
# 127.0.0.1, así que pasar demuestra que solo se valida el pin y no el nombre.
PIN = "sha256/Gp7T3WMVhCsPDTJMqU84s7ZS9vJtaOW2xKz2xTu4SR0="
TOKEN = "a" * 64


class CoreFalso:
    def __init__(self) -> None:
        self.visto: list[tuple[str, str]] = []
        self.respuestas: dict[str, tuple[int, bytes]] = {
            "/v1/puente/tomar": (204, b""),
        }
        dueno = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                largo = int(self.headers.get("Content-Length") or 0)
                self.rfile.read(largo)
                dueno.visto.append((self.path, self.headers.get("Authorization", "")))
                estado, cuerpo = dueno.respuestas.get(self.path, (404, b"{}"))
                self.send_response(estado)
                self.send_header("Content-Length", str(len(cuerpo)))
                self.end_headers()
                self.wfile.write(cuerpo)

            def do_GET(self) -> None:  # noqa: N802
                dueno.visto.append((self.path, self.headers.get("Authorization", "")))
                estado, cuerpo = dueno.respuestas.get(self.path, (404, b"{}"))
                self.send_response(estado)
                self.send_header("Content-Length", str(len(cuerpo)))
                self.end_headers()
                self.wfile.write(cuerpo)

            def log_message(self, *_args) -> None:
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        contexto = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        contexto.load_cert_chain(CERT, KEY)
        self.httpd.socket = contexto.wrap_socket(self.httpd.socket, server_side=True)
        self.puerto = self.httpd.server_address[1]
        self.httpd.handle_error = lambda *_args: None
        self.hilo = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    def __enter__(self) -> "CoreFalso":
        self.hilo.start()
        return self

    def __exit__(self, *_args) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.hilo.join(timeout=2)


def _token_file(tmp: Path, modo: int = 0o600) -> Path:
    ruta = tmp / "puente-token"
    ruta.write_text(TOKEN + "\n", encoding="utf-8")
    ruta.chmod(modo)
    return ruta


def _config(
    tmp: Path,
    *,
    url: str,
    pin: str,
    orca: Path | None = None,
    timeout: float = 10,
    health: float = 5,
) -> puente.Config:
    return puente.Config(
        core_url=url,
        pin=pin,
        token_file=_token_file(tmp),
        worktree="/tmp/worktree-falso",
        state_dir=tmp / "estado",
        orca_bin=str(orca) if orca else "orca",
        launch_timeout=timeout,
        health_timeout=health,
    )


class SaludFalsa:
    """Responde a la comprobación de Orca con el guion indicado."""

    def __init__(self, respuestas: list[tuple[bool, str]] | None = None) -> None:
        self.respuestas = list(respuestas) if respuestas else [(True, "")]
        self.llamadas = 0

    def comprobar(self) -> tuple[bool, str]:
        self.llamadas += 1
        if len(self.respuestas) > 1:
            return self.respuestas.pop(0)
        return self.respuestas[0]


class ClienteCaido:
    def __init__(self) -> None:
        self.reportes: list[dict] = []

    def tomar(self):
        raise puente.CoreNoDisponible("túnel caído")

    def reportar(self, *args, **kwargs):
        self.reportes.append({"args": args, **kwargs})


class ClienteReporte:
    def __init__(self) -> None:
        self.falla = True
        self.reportes: list[dict] = []

    def tomar(self):
        return None

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **_extra):
        if self.falla:
            raise puente.CoreNoDisponible("túnel caído")
        self.reportes.append(
            {
                "id": encargo_id,
                "estado": estado,
                "intento": intento,
                "sesion": orca_session_id,
                "dudoso": _extra.get("dudoso"),
            }
        )


class ClienteFalso:
    def __init__(self, encargos: list[dict | None]) -> None:
        self.encargos = list(encargos)
        self.reportes: list[dict] = []

    def tomar(self):
        return self.encargos.pop(0) if self.encargos else None

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **extra):
        self.reportes.append(
            {
                "id": encargo_id,
                "estado": estado,
                "resumen": resumen,
                "intento": intento,
                "sesion": orca_session_id,
                "dudoso": extra.get("dudoso"),
            }
        )


def _orca_falso(tmp: Path, cuerpo: str) -> Path:
    ruta = tmp / "orca"
    ruta.write_text("#!/usr/bin/env python3\n" + cuerpo, encoding="utf-8")
    ruta.chmod(0o755)
    return ruta


def _encargo(texto: str = "ordena los respaldos", intento: int = 1) -> dict:
    return {"id": "abc12300", "texto": texto, "intento": intento}


class TestPin(unittest.TestCase):
    def test_el_pin_del_certificado_de_prueba(self) -> None:
        der = ssl.PEM_cert_to_DER_cert(CERT.read_text(encoding="ascii"))
        self.assertEqual(core_cliente.spki_pin(der), PIN)

    def test_un_pin_incorrecto_no_manda_el_token(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            tmp = Path(carpeta)
            config = _config(
                tmp,
                url=f"https://127.0.0.1:{core.puerto}",
                pin="sha256/" + "A" * 43 + "=",
            )
            cliente = puente.Cliente(config)
            with self.assertRaises(core_cliente.PinIncorrecto):
                cliente.tomar()
            self.assertEqual(core.visto, [])

    def test_el_pin_correcto_manda_el_token_y_lee_204(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            tmp = Path(carpeta)
            config = _config(tmp, url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
            self.assertIsNone(puente.Cliente(config).tomar())
            self.assertEqual(core.visto, [("/v1/puente/tomar", f"Bearer {TOKEN}")])

    def test_los_codigos_del_reporte_deciden_si_es_definitivo(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            tmp = Path(carpeta)
            config = _config(tmp, url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
            cliente = puente.Cliente(config)
            ruta = "/v1/puente/encargos/aaaa1111"
            core.respuestas[ruta] = (400, b"{}")
            with self.assertRaises(puente.ReporteInvalido) as invalido:
                cliente.reportar("aaaa1111", "listo", intento=1)
            self.assertEqual(invalido.exception.estado, 400)
            # Un 404 sin encargo_not_found es Core no disponible, no un
            # encargo cerrado: con encargos apagados o una Core vieja.
            core.respuestas[ruta] = (404, b"{}")
            with self.assertRaises(puente.CoreNoDisponible):
                cliente.reportar("aaaa1111", "listo", intento=1)
            core.respuestas[ruta] = (404, b'{"error": "encargo_not_found"}')
            with self.assertRaises(puente.ReporteRechazado) as cerrado:
                cliente.reportar("aaaa1111", "listo", intento=1)
            self.assertEqual(cerrado.exception.estado, 404)
            core.respuestas[ruta] = (409, b"{}")
            with self.assertRaises(puente.ReporteRechazado) as conflicto:
                cliente.reportar("aaaa1111", "listo", intento=1)
            self.assertEqual(conflicto.exception.estado, 409)
            core.respuestas[ruta] = (401, b"{}")
            with self.assertRaises(puente.CoreNoDisponible):
                cliente.reportar("aaaa1111", "listo", intento=1)
            core.respuestas[ruta] = (500, b"{}")
            with self.assertRaises(puente.ErrorPuente):
                cliente.reportar("aaaa1111", "listo", intento=1)

    def test_reportar_devuelve_el_encargo_que_respondio_core(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            tmp = Path(carpeta)
            config = _config(tmp, url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
            cuerpo = json.dumps(
                {"id": "aaaa1111", "estado": "espera_ok", "intento": 1}
            ).encode("utf-8")
            core.respuestas["/v1/puente/encargos/aaaa1111"] = (200, cuerpo)
            devuelto = puente.Cliente(config).reportar(
                "aaaa1111", "fallido", intento=1, dudoso=True
            )
            assert devuelto is not None
            assert devuelto["estado"] == "espera_ok"

    def test_estado_lee_la_consulta_y_distingue_errores(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            tmp = Path(carpeta)
            config = _config(tmp, url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
            cliente = puente.Cliente(config)
            ruta = "/v1/puente/encargos/aaaa1111"
            cuerpo = json.dumps(
                {"id": "aaaa1111", "estado": "listo", "intento": 2, "estado_desde": 10.5}
            ).encode("utf-8")
            core.respuestas[ruta] = (200, cuerpo)
            datos = cliente.estado("aaaa1111")
            assert datos["estado"] == "listo"
            assert datos["intento"] == 2
            core.respuestas[ruta] = (404, b'{"error": "encargo_not_found"}')
            with self.assertRaises(core_cliente.NoExiste):
                cliente.estado("aaaa1111")
            core.respuestas[ruta] = (404, b"{}")
            with self.assertRaises(puente.CoreNoDisponible):
                cliente.estado("aaaa1111")
            core.respuestas[ruta] = (401, b"{}")
            with self.assertRaises(puente.CoreNoDisponible):
                cliente.estado("aaaa1111")
            core.respuestas[ruta] = (200, b'{"id": "aaaa1111", "estado": 3}')
            with self.assertRaises(puente.ErrorPuente):
                cliente.estado("aaaa1111")


class TestConfig(unittest.TestCase):
    def _escribir(self, tmp: Path, token: Path, *, extra: str = "") -> Path:
        ruta = tmp / "config.toml"
        ruta.write_text(
            f"""
[core]
url = "https://127.0.0.1:8443"
pin = "{PIN}"
token_file = "{token}"

[orca]
binary = "orca"
worktree = "/tmp/worktree"

[puente]
state_dir = "{tmp / 'estado'}"
{extra}
""",
            encoding="utf-8",
        )
        return ruta

    def test_un_token_con_permisos_abiertos_no_arranca(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            tmp = Path(carpeta)
            token = _token_file(tmp, modo=0o644)
            with self.assertRaises(puente.ErrorPuente):
                puente.load_config(self._escribir(tmp, token))

    def test_verificar_entorno_exige_un_orca_que_exista(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            config = _config(Path(carpeta), url="https://127.0.0.1:9", pin=PIN)
            config = puente.Config(**{**config.__dict__, "orca_bin": "/no/existe/orca"})
            with self.assertRaises(puente.ErrorPuente) as error:
                puente.verificar_entorno(config)
            self.assertIn("no se encontró orca.binary", str(error.exception))

    def test_las_plantillas_usan_python_311_y_batchmode(self) -> None:
        principal = (RAIZ / "launchd" / "com.tsukumo.puente.plist").read_text(encoding="utf-8")
        tunel = (RAIZ / "launchd" / "com.tsukumo.tunel.plist").read_text(encoding="utf-8")
        self.assertIn("/opt/homebrew/bin/python3.12", principal)
        self.assertNotIn("/usr/bin/python3", principal)
        self.assertIn("BatchMode=yes", tunel)

    def test_los_plists_tienen_etiqueta_y_logs_con_nombre_nuevo(self) -> None:
        esperados = {
            "com.tsukumo.puente.plist": (
                "com.tsukumo.puente",
                "/Users/tu-usuario/Library/Logs/tsukumo-puente.log",
            ),
            "com.tsukumo.tunel.plist": (
                "com.tsukumo.tunel",
                "/Users/tu-usuario/Library/Logs/tsukumo-tunel.log",
            ),
        }
        for nombre, (etiqueta, log) in esperados.items():
            with self.subTest(plist=nombre):
                with (RAIZ / "launchd" / nombre).open("rb") as archivo:
                    datos = plistlib.load(archivo)
                self.assertEqual(datos["Label"], etiqueta)
                self.assertEqual(datos["StandardOutPath"], log)
                self.assertEqual(datos["StandardErrorPath"], log)

    def test_config_valida(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            tmp = Path(carpeta)
            config = puente.load_config(self._escribir(tmp, _token_file(tmp)))
            self.assertEqual(config.interval, 15.0)
            self.assertEqual(config.agent, "claude")
            self.assertEqual(config.surface, "chat")
            self.assertEqual(config.health_timeout, 5.0)

    def test_health_timeout_llega_a_config(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            tmp = Path(carpeta)
            ruta = self._escribir(
                tmp, _token_file(tmp), extra="health_timeout_seconds = 3.5"
            )
            self.assertEqual(puente.load_config(ruta).health_timeout, 3.5)

    def test_los_plazos_rechazan_inf_y_nan(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            for valor in ("inf", "-inf", "nan"):
                with self.subTest(clave=clave, valor=valor):
                    with tempfile.TemporaryDirectory() as carpeta:
                        tmp = Path(carpeta)
                        ruta = self._escribir(
                            tmp, _token_file(tmp), extra=f"{clave} = {valor}"
                        )
                        with self.assertRaises(puente.ErrorPuente) as error:
                            puente.load_config(ruta)
                        self.assertIn(clave, str(error.exception))

    def test_los_plazos_tienen_un_maximo_de_un_dia(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            with self.subTest(clave=clave):
                with tempfile.TemporaryDirectory() as carpeta:
                    tmp = Path(carpeta)
                    ruta = self._escribir(
                        tmp, _token_file(tmp), extra=f"{clave} = 86401"
                    )
                    with self.assertRaises(puente.ErrorPuente) as error:
                        puente.load_config(ruta)
                    self.assertIn(clave, str(error.exception))

    def test_un_entero_de_400_cifras_es_error_de_config_y_no_overflow(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            with self.subTest(clave=clave):
                with tempfile.TemporaryDirectory() as carpeta:
                    tmp = Path(carpeta)
                    ruta = self._escribir(
                        tmp, _token_file(tmp), extra=f"{clave} = 1{'0' * 400}"
                    )
                    with self.assertRaises(puente.ErrorPuente) as error:
                        puente.load_config(ruta)
                    self.assertIn(clave, str(error.exception))

    def test_un_plazo_de_5001_cifras_es_error_de_config_y_no_traceback(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            with self.subTest(clave=clave):
                with tempfile.TemporaryDirectory() as carpeta:
                    tmp = Path(carpeta)
                    ruta = self._escribir(
                        tmp, _token_file(tmp), extra=f"{clave} = 1{'0' * 5000}"
                    )
                    with self.assertRaises(puente.ErrorPuente):
                        puente.load_config(ruta)

    def test_un_plazo_float_respeta_el_maximo(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            with self.subTest(clave=clave):
                with tempfile.TemporaryDirectory() as carpeta:
                    tmp = Path(carpeta)
                    ruta = self._escribir(
                        tmp, _token_file(tmp), extra=f"{clave} = 86401.0"
                    )
                    with self.assertRaises(puente.ErrorPuente) as error:
                        puente.load_config(ruta)
                    self.assertIn(clave, str(error.exception))

    def test_un_plazo_float_gigante_es_error_de_config(self) -> None:
        for clave in ("health_timeout_seconds", "launch_timeout_seconds", "interval_seconds"):
            with self.subTest(clave=clave):
                with tempfile.TemporaryDirectory() as carpeta:
                    tmp = Path(carpeta)
                    ruta = self._escribir(
                        tmp, _token_file(tmp), extra=f"{clave} = 1e300"
                    )
                    with self.assertRaises(puente.ErrorPuente) as error:
                        puente.load_config(ruta)
                    self.assertIn(clave, str(error.exception))

    def test_la_plantilla_usa_el_ejecutable_real_y_documenta_el_entorno_limpio(self) -> None:
        plantilla = (RAIZ / "config.example.toml").read_text(encoding="utf-8")
        self.assertIn(
            'binary = "/Applications/Orca.app/Contents/Resources/bin/orca"', plantilla
        )
        self.assertNotIn('binary = "/usr/local/bin/orca"', plantilla)
        self.assertIn(
            'env -i HOME="$HOME" PATH=/usr/bin:/bin:/usr/sbin:/sbin', plantilla
        )
        readme = (RAIZ / "README.md").read_text(encoding="utf-8")
        self.assertIn("status --json", readme)
        self.assertIn("/usr/local/bin/orca", readme)

    def test_una_config_relativa_queda_en_ruta_absoluta(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            tmp = Path(carpeta)
            ruta = self._escribir(tmp, _token_file(tmp))
            relativa = Path(os.path.relpath(ruta, Path.cwd()))
            self.assertFalse(relativa.is_absolute())
            config = puente.load_config(relativa)
            self.assertTrue(config.config_path.is_absolute())
            self.assertEqual(config.config_path, ruta.resolve())


class ClienteGuion:
    """Entrega encargos en orden y permite fallar reportes o tomas."""

    def __init__(self, entregas: list[dict | None]) -> None:
        self.entregas = list(entregas)
        self.reportes: list[dict] = []
        self.fallan_reportes = 0
        self.falla_tomar = False

    def tomar(self):
        if self.falla_tomar:
            raise puente.CoreNoDisponible("túnel caído")
        return self.entregas.pop(0) if self.entregas else None

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **_extra):
        if self.fallan_reportes > 0:
            self.fallan_reportes -= 1
            raise puente.CoreNoDisponible("túnel caído")
        self.reportes.append(
            {
                "id": encargo_id,
                "estado": estado,
                "resumen": resumen,
                "intento": intento,
                "sesion": orca_session_id,
            }
        )


class ClienteRechaza(ClienteGuion):
    def __init__(self, entregas: list[dict | None]) -> None:
        super().__init__(entregas)
        self.rechaza = True

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **_extra):
        if self.rechaza and estado == "trabajando":
            raise puente.ErrorPuente("Core respondió 409")
        super().reportar(
            encargo_id,
            estado,
            resumen=resumen,
            intento=intento,
            orca_session_id=orca_session_id,
        )


class TestLecturaJson(unittest.TestCase):
    SANO = {"ok": True, "result": {"runtime": {"reachable": True}}}

    def test_todo_stdout_es_un_objeto(self) -> None:
        texto = '{"ok": true, "result": {}}\n'
        self.assertEqual(puente._json_de(texto, "salud"), {"ok": True, "result": {}})

    def test_un_aviso_json_detras_no_tapa_el_estado_sano(self) -> None:
        texto = (
            '{"ok": true, "result": {"runtime": {"reachable": true}}}\n'
            '{"level": "info"}\n'
        )
        self.assertEqual(puente._json_de(texto, "salud"), self.SANO)

    def test_un_objeto_sin_cerrar_delante_no_tapa_el_estado_sano(self) -> None:
        texto = '{"x":\n{"ok": true, "result": {}}\n'
        self.assertEqual(puente._json_de(texto, "salud"), {"ok": True, "result": {}})

    def test_un_error_y_un_estado_sano_contradicen_y_no_es_sano(self) -> None:
        texto = (
            '{"ok": false, "error": {"code": "runtime_error"}}\n'
            '{"ok": true, "result": {"runtime": {"reachable": true}}}\n'
        )
        datos = puente._json_de(texto, "salud")
        self.assertIsNotNone(datos)
        self.assertIs(datos["ok"], False)

    def test_el_tope_de_intentos_no_esconde_la_respuesta_al_final(self) -> None:
        texto = '{"level": "info"}\n' * 100 + '{"ok": true, "result": {}}\n'
        self.assertEqual(puente._json_de(texto, "salud"), {"ok": True, "result": {}})

    def test_un_lanzamiento_ambiguo_es_dudoso_y_conserva_operation_id(self) -> None:
        texto = (
            '{"ok": false, "error": {"message": "x"}, "operationId": "op-1"}\n'
            '{"outcome": {"kind": "structured", "sessionId": "s"}}\n'
        )
        datos = puente._json_de(texto, "lanzamiento")
        self.assertIs(datos.get("_ambiguo"), True)
        self.assertEqual(puente._extraer(datos, ("operationId",)), "op-1")

    def test_el_operation_id_anidado_no_se_pierde_al_combinar(self) -> None:
        texto = (
            '{"error": {"data": {"operationId": "op-n"}}}\n'
            '{"outcome": {"kind": "structured", "sessionId": "s"}}\n'
        )
        datos = puente._json_de(texto, "lanzamiento")
        self.assertIs(datos.get("_ambiguo"), True)
        self.assertEqual(puente._extraer(datos, ("operationId",)), "op-n")

    def test_dos_ids_distintos_anidados_no_eligen_ninguno(self) -> None:
        texto = (
            '{"error": {"data": {"operationId": "op-ajeno"}}}\n'
            '{"error": {"data": {"operationId": "op-real"}}}\n'
        )
        datos = puente._json_de(texto, "lanzamiento")
        self.assertIs(datos.get("_ambiguo"), True)
        self.assertIsNone(puente._extraer(datos, ("operationId",)))

    def test_el_mismo_id_en_dos_respuestas_anidadas_se_conserva(self) -> None:
        texto = (
            '{"error": {"data": {"operationId": "op-real"}}}\n'
            '{"error": {"code": "x", "data": {"operationId": "op-real"}}}\n'
        )
        datos = puente._json_de(texto, "lanzamiento")
        self.assertIs(datos.get("_ambiguo"), True)
        self.assertEqual(puente._extraer(datos, ("operationId",)), "op-real")

    def test_un_objeto_anidado_al_inicio_de_linea_no_contradice_al_exterior(self) -> None:
        texto = (
            "aviso\n"
            '{"outcome":\n'
            '{"kind": "structured", "sessionId": "outer"}}\n'
        )
        self.assertEqual(
            puente._json_de(texto, "lanzamiento"),
            {"outcome": {"kind": "structured", "sessionId": "outer"}},
        )

    def test_sin_objeto_json_devuelve_none(self) -> None:
        self.assertIsNone(puente._json_de("solo texto { suelto", "salud"))
        self.assertIsNone(puente._json_de("[1, 2, 3]", "salud"))

    def test_respuestas_grandes_tardan_menos_de_un_segundo(self) -> None:
        casos = {
            "avisos y json sano": '{"level": "info"}\n' * (1024 * 1024 // 17)
            + '{"ok": true, "result": {}}',
            "comillas": '{"' * (1024 * 1024 // 2),
            "anidado": '{"a":' * 900 + "1" * 4400 + "}" * 900,
            "llaves": "{" * (1024 * 1024),
        }
        for nombre, texto in casos.items():
            with self.subTest(nombre=nombre):
                inicio = time.monotonic()
                puente._json_de(texto, "salud")
                self.assertLess(time.monotonic() - inicio, 1.0)

    def test_un_objeto_demasiado_anidado_no_lanza(self) -> None:
        texto = "aviso\n" + '{"a":' * 20000 + "0" + "}" * 20000
        self.assertIsNone(puente._json_de(texto, "salud"))


class TestMotivos(unittest.TestCase):
    def test_operacion_desconocida_dice_que_no_se_sabe_si_se_abrio(self) -> None:
        motivo = orca_cli.ES.motivos["agent_session_operation_unknown"]
        self.assertIn("no se sabe si el chat alcanzó a abrirse", motivo)


class TestSaludOrca(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _cfg(self, orca: Path, health: float = 5) -> puente.Config:
        return _config(
            self.tmp,
            url="https://127.0.0.1:9",
            pin=PIN,
            orca=orca,
            health=health,
        )

    def test_un_orca_roto_no_se_toma_el_encargo_y_no_filtra_su_stderr(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import sys
sys.stderr.write("Unable to determine Orca.app path from symlink: /usr/local/bin/orca\\n")
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        real = puente.Puente(self._cfg(orca), cliente=cliente)
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(real.una_vez())
        self.assertEqual(len(cliente.encargos), 1)
        self.assertEqual(cliente.reportes, [])
        registro = "\n".join(capturado.output)
        self.assertNotIn("Unable to determine", registro)
        self.assertIn("código de salida 1", registro)

    def test_llaves_en_stderr_no_ocultan_un_stdout_sano(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
sys.stderr.write("opts { a: 1 }\\n")
print(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertTrue(ok, motivo)

    def test_llaves_en_stdout_antes_del_json_no_ocultan_un_estado_sano(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print("aviso { esto: no es json }")
print(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertTrue(ok, motivo)

    def test_ok_falso_no_es_saludable_aunque_el_runtime_este_alcanzable(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": False, "result": {"runtime": {"state": "ready", "reachable": True}}}))
""",
        )
        ok, _motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)

    def test_runtime_no_alcanzable_no_es_saludable(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": True, "result": {"runtime": {"state": "not_running", "reachable": False}}}))
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)
        self.assertIn("no está abierto", motivo)

    def test_codigo_de_salida_no_cero_no_es_saludable_aunque_el_json_sea_bueno(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))
sys.exit(1)
""",
        )
        ok, _motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)

    def test_un_orca_inexistente_es_motivo_y_no_excepcion(self) -> None:
        config = self._cfg(Path("/no/existe/orca"))
        ok, motivo = puente.SaludOrca(config).comprobar()
        self.assertFalse(ok)
        self.assertIn("no se pudo ejecutar Orca", motivo)

    def test_json_muy_anidado_o_un_entero_enorme_no_revientan(self) -> None:
        variantes = {
            "anidado": '{"a":' * 4000 + "1" + "}" * 4000,
            "entero": '{"x": 1' + "0" * 5000 + "}",
        }
        for nombre, salida in variantes.items():
            with self.subTest(nombre=nombre):
                orca = _orca_falso(
                    self.tmp,
                    f"import sys\nsys.stdout.write({salida!r})\n",
                )
                ok, _motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
                self.assertFalse(ok)

    def test_stdout_no_utf8_no_revienta(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import sys
sys.stdout.buffer.write(b"\\xff\\xfe esto no es json\\n")
""",
        )
        ok, _motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)

    def test_un_byte_invalido_en_stderr_con_stdout_sano_es_saludable(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
sys.stdout.write(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))
sys.stderr.buffer.write(b"\\xff\\xfe\\n")
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertTrue(ok, motivo)

    def test_orca_caido_que_se_recupera_avisa_una_sola_vez_cada_cosa(self) -> None:
        salud = SaludFalsa([(False, "Orca no responde."), (False, "Orca no responde."), (True, "")])
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        real = puente.Puente(config, cliente=ClienteFalso([]), salud=salud)
        with self.assertLogs("puente", level="WARNING") as caido:
            self.assertFalse(real.una_vez())
            self.assertFalse(real.una_vez())
        avisos = [linea for linea in caido.output if "no responde" in linea]
        self.assertEqual(len(avisos), 1)
        with self.assertLogs("puente", level="INFO") as recuperado:
            real.una_vez()
        vueltas = [linea for linea in recuperado.output if "volvió" in linea]
        self.assertEqual(len(vueltas), 1)

    def test_la_primera_vuelta_sana_no_avisa_que_volvio(self) -> None:
        real = puente.Puente(
            _config(self.tmp, url="https://127.0.0.1:9", pin=PIN),
            cliente=ClienteFalso([]),
            salud=SaludFalsa([(True, "")]),
        )
        with self.assertLogs("puente", level="INFO") as capturado:
            real.una_vez()
        self.assertFalse(any("volvió" in linea for linea in capturado.output))

    def test_json_con_error_no_es_saludable(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": False, "result": {"runtime": {"reachable": False}}}))
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertFalse(ok)
        self.assertIn("runtime", motivo)

    def test_json_ok_con_runtime_alcanzable_es_saludable(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": True, "result": {"runtime": {"state": "ready", "reachable": True}}}))
""",
        )
        ok, motivo = puente.SaludOrca(self._cfg(orca)).comprobar()
        self.assertTrue(ok)
        self.assertEqual(motivo, "")

    def test_plazo_vencido_no_es_saludable(self) -> None:
        orca = _orca_falso(self.tmp, "import time\ntime.sleep(5)\n")
        ok, motivo = puente.SaludOrca(self._cfg(orca, health=0.2)).comprobar()
        self.assertFalse(ok)
        self.assertIn("tiempo", motivo)


class TestEjecutar(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _muerto(self, pid: int, limite: float = 3) -> bool:
        fin = time.monotonic() + limite
        while time.monotonic() < fin:
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                return True
            time.sleep(0.02)
        return False

    def _matar(self, pid: int) -> None:
        for gestor in (lambda: os.killpg(pid, signal.SIGKILL), lambda: os.kill(pid, signal.SIGKILL)):
            try:
                gestor()
            except OSError:
                pass

    def test_un_proceso_que_cierra_sus_tuberias_y_sigue_vivo_no_cuelga(self) -> None:
        pid_file = self.tmp / "vivo.pid"
        orca = _orca_falso(
            self.tmp,
            "import os, time\n"
            f"open({str(pid_file)!r}, 'w').write(str(os.getpid()))\n"
            "os.close(1)\n"
            "os.close(2)\n"
            "time.sleep(300)\n",
        )
        resultado: dict[str, BaseException] = {}

        def correr() -> None:
            try:
                puente._ejecutar([str(orca)], 5.0)
            except BaseException as exc:  # noqa: BLE001
                resultado["error"] = exc

        hilo = threading.Thread(target=correr, daemon=True)
        hilo.start()
        hilo.join(30)
        pid = int(pid_file.read_text(encoding="utf-8"))
        try:
            self.assertFalse(
                hilo.is_alive(), "el puente sigue esperando a un proceso sin tuberías"
            )
            self.assertIsInstance(resultado.get("error"), subprocess.TimeoutExpired)
        finally:
            self._matar(pid)

    def test_el_nieto_muere_aunque_el_lider_ya_haya_salido(self) -> None:
        pid_file = self.tmp / "nieto-lider.pid"
        orca = _orca_falso(
            self.tmp,
            "import subprocess\n"
            "hijo = subprocess.Popen(['sleep', '300'])\n"
            f"open({str(pid_file)!r}, 'w').write(str(hijo.pid))\n",
        )
        pid: int | None = None
        try:
            with self.assertRaises(subprocess.TimeoutExpired):
                puente._ejecutar([str(orca)], 5.0)
            pid = int(pid_file.read_text(encoding="utf-8"))
            self.assertTrue(self._muerto(pid, limite=20), "el nieto sobrevivió al plazo")
        finally:
            if pid is None:
                try:
                    pid = int(pid_file.read_text(encoding="utf-8"))
                except (OSError, ValueError):
                    pid = None
            if pid is not None:
                self._matar(pid)


class TestLanzamiento(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        os.environ["FAKE_LOG"] = str(self.tmp / "argv.json")

    def tearDown(self) -> None:
        os.environ.pop("FAKE_LOG", None)
        self._tmp.cleanup()

    def _puente(self, orca: Path, cliente: ClienteFalso, timeout: float = 10) -> puente.Puente:
        config = _config(
            self.tmp,
            url="https://127.0.0.1:9",
            pin=PIN,
            orca=orca,
            timeout=timeout,
        )
        return puente.Puente(config, cliente=cliente, salud=SaludFalsa())

    def test_exito_reporta_trabajando_con_la_sesion(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_sesion_1"},
                  "receipt": {"detail": "ok"}}))
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        self.assertEqual(
            cliente.reportes,
            [
                {
                    "id": "abc12300",
                    "estado": "trabajando",
                    "resumen": "",
                    "intento": 1,
                    "sesion": "orca_sesion_1",
                    "dudoso": None,
                }
            ],
        )

    def test_pasa_el_texto_exacto_sin_shell_y_sin_token(self) -> None:
        texto = 'arregla "$(rm -rf /)" y `echo hola`\nsegunda línea'
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
""",
        )
        cliente = ClienteFalso([_encargo(texto)])
        self._puente(orca, cliente).una_vez()
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        prompt = argv[argv.index("--prompt") + 1]
        self.assertIn(texto, prompt)
        self.assertNotIn(TOKEN, json.dumps(argv))
        self.assertEqual(argv[:2], ["worktree", "create"])
        self.assertIn("--surface", argv)
        self.assertEqual(argv[argv.index("--surface") + 1], "chat")
        self.assertEqual(argv[argv.index("--repo") + 1], "path:/tmp/worktree-falso")
        self.assertEqual(argv[argv.index("--name") + 1], "encargo-abc12300")
        self.assertIn("--no-parent", argv)
        self.assertEqual(argv[argv.index("--agent") + 1], "claude")

    def test_salida_no_cero_reporta_fallido_con_el_codigo_conocido(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "selector_not_found", "message": "no hay cupo"}}))
sys.exit(2)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("no se encontró el proyecto", cliente.reportes[-1]["resumen"])
        self.assertNotIn("no hay cupo", cliente.reportes[-1]["resumen"])
        self.assertIs(cliente.reportes[-1]["dudoso"], False)

    def test_un_codigo_desconocido_dice_codigo_no_reconocido_sin_copiarlo(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "weird_failure_mode", "message": "detalle libre"}}))
sys.exit(2)
""",
        )
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        resumen = cliente.reportes[-1]["resumen"]
        self.assertIn("código no reconocido", resumen)
        self.assertNotIn("weird_failure_mode", resumen)
        self.assertNotIn("detalle libre", resumen)
        self.assertNotIn("detalle libre", "\n".join(capturado.output))

    def test_un_codigo_con_salto_final_no_se_copia_ni_es_conocido(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "selector_not_found\\n"}}))
sys.exit(2)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        resumen = cliente.reportes[-1]["resumen"]
        self.assertIn("código no reconocido", resumen)
        self.assertNotIn("selector_not_found", resumen)

    def test_un_codigo_con_texto_libre_no_se_muestra(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "Falla: el pedido secreto", "message": "detalle libre"}}))
sys.exit(2)
""",
        )
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        resumen = cliente.reportes[-1]["resumen"]
        self.assertNotIn("secreto", resumen)
        self.assertNotIn("detalle libre", resumen)
        self.assertNotIn("secreto", "\n".join(capturado.output))
        self.assertIn("código no reconocido", resumen)

    def test_json_invalido_reporta_fallido(self) -> None:
        orca = _orca_falso(self.tmp, 'print("esto no es json")\n')
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")

    def test_fallo_sin_json_registra_el_codigo_y_no_el_stderr(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import sys
sys.stderr.write("\\n  camino de Orca roto \\x1b[31m\\nsegunda línea\\n")
sys.exit(3)
""",
        )
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        resumen = cliente.reportes[-1]["resumen"]
        self.assertIn("código de salida 3", resumen)
        self.assertNotIn("camino de Orca roto", resumen)
        self.assertNotIn("\x1b", resumen)
        self.assertNotIn("segunda línea", resumen)
        registro = "\n".join(capturado.output)
        self.assertIn("abc12300", registro)
        self.assertIn("código de salida 3", registro)
        self.assertNotIn("camino de Orca roto", registro)

    def test_el_prompt_en_stderr_no_aparece_en_log_ni_resumen(self) -> None:
        texto = "borra los respaldos viejos"
        orca = _orca_falso(
            self.tmp,
            """
import sys
prompt = sys.argv[sys.argv.index("--prompt") + 1]
sys.stderr.write(prompt + "\\n")
sys.exit(4)
""",
        )
        cliente = ClienteFalso([_encargo(texto)])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        resumen = cliente.reportes[-1]["resumen"]
        self.assertNotIn(texto, resumen)
        self.assertNotIn(texto, "\n".join(capturado.output))
        self.assertIn("código de salida 4", resumen)

    def test_llaves_en_stderr_no_ocultan_un_lanzamiento_sano(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
sys.stderr.write("opts { a: 1 }\\n")
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_sesion_1"}}))
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_un_byte_invalido_en_stderr_no_impide_abrir(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
sys.stderr.buffer.write(b"\\xff\\xfe opciones { a: 1 }\\n")
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_un_orca_inexistente_reporta_fallido_sin_excepcion(self) -> None:
        config = _config(
            self.tmp,
            url="https://127.0.0.1:9",
            pin=PIN,
            orca=Path("/no/existe/orca"),
        )
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING"):
            self.assertFalse(
                puente.Puente(config, cliente=cliente, salud=SaludFalsa()).una_vez()
            )
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("no se pudo ejecutar orca", cliente.reportes[-1]["resumen"].lower())

    def test_la_salida_enorme_se_corta_y_no_cuelga(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import sys
sys.stdout.write("x" * (3 * 1024 * 1024))
sys.stdout.flush()
""",
        )
        cliente = ClienteFalso([_encargo()])
        inicio = time.monotonic()
        with self.assertLogs("puente", level="WARNING"):
            self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertLess(time.monotonic() - inicio, 15)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_no_quedan_procesos_nietos_vivos(self) -> None:
        pid_file = self.tmp / "nieto.pid"
        orca = _orca_falso(
            self.tmp,
            "import os, subprocess\n"
            "hijo = subprocess.Popen(['sleep', '300'])\n"
            f"open({str(pid_file)!r}, 'w').write(str(hijo.pid))\n"
            "hijo.wait()\n",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente, timeout=5.0).una_vez())
        pid = int(pid_file.read_text(encoding="utf-8"))
        # Muerto el grupo, el nieto sigue visible hasta que lo recoge el
        # sistema; uno que quedó vivo dura mucho más que este plazo.
        limite = time.monotonic() + 20
        while True:
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                return
            if time.monotonic() > limite:
                os.kill(pid, signal.SIGKILL)
                self.fail("el nieto sigue vivo")
            time.sleep(0.01)

    def test_respuesta_perdida_no_abre_un_segundo_chat(self) -> None:
        orca = _orca_falso(self.tmp, "import time\ntime.sleep(5)\n")
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente, timeout=0.2).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("no sé", cliente.reportes[-1]["resumen"].lower())

    def test_reintenta_con_retry_launch_y_no_lanza_de_nuevo(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"error": {"message": "respuesta perdida", "operationId": "op-9"}}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-9")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_dos_respuestas_de_lanzamiento_contradictorias_son_dudosas(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": False, "error": {"message": "sin cupo"}}))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_la_operacion_desconocida_sin_id_es_dudosa(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "agent_session_operation_unknown"}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)
        self.assertIn("no se sabe", cliente.reportes[-1]["resumen"])

    def test_el_launch_outcome_desconocido_sin_id_es_dudoso(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, sys
print(json.dumps({"error": {"code": "runtime_error",
                            "data": {"launchOutcome": "unknown"}}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_el_ambiguo_anidado_reintenta_con_retry_launch(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"error": {"data": {"operationId": "op-n"}}}))
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-n")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_dos_ids_distintos_no_reintenta_y_es_dudoso(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"error": {"data": {"operationId": "op-ajeno"}}}))
print(json.dumps({"error": {"data": {"operationId": "op-real"}}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertNotIn("--retry-launch", argv)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_una_respuesta_con_dos_ids_no_reintenta_y_es_dudosa(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"warnings": [{"operationId": "aj"}],
                  "error": {"data": {"operationId": "re"}}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertNotIn("--retry-launch", argv)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_una_respuesta_con_un_id_anidado_reintenta(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"error": {"data": {"operationId": "op-n"}}}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-n")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_una_respuesta_con_operacion_en_lista_reintenta(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"warnings": [{"operationId": "op-l"}]}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-l")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_una_respuesta_con_operation_id_snake_reintenta(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"error": {"data": {"operation_id": "op-s"}}}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-s")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_el_mismo_id_en_dos_respuestas_reintenta_con_ese_id(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
argv = sys.argv[1:]
open(os.environ["FAKE_LOG"], "w").write(json.dumps(argv))
if "--retry-launch" in argv:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s2"}}))
else:
    print(json.dumps({"error": {"data": {"operationId": "op-real"}}}))
    print(json.dumps({"error": {"code": "x", "data": {"operationId": "op-real"}}}))
    sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertEqual(argv[argv.index("--retry-launch") + 1], "op-real")
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")

    def test_muerte_por_senal_sin_salida_es_dudosa(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, signal, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
os.kill(os.getpid(), signal.SIGKILL)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertNotIn("--retry-launch", argv)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_codigo_distinto_de_cero_con_session_id_es_dudoso_y_no_relanza(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"outcome": {"sessionId": "s"}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        argv = json.loads((self.tmp / "argv.json").read_text(encoding="utf-8"))
        self.assertNotIn("--retry-launch", argv)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_un_id_en_el_reenvio_no_relanza_otra_vez(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
ruta = os.environ["FAKE_LOG"] + ".calls"
try:
    previas = len(open(ruta).read().splitlines())
except FileNotFoundError:
    previas = 0
with open(ruta, "a") as f:
    f.write("x\\n")
if previas >= 3:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s3"}}))
    sys.exit(0)
print(json.dumps({"error": {"data": {"operationId": "op-n"}}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        llamadas = (self.tmp / "argv.json.calls").read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(llamadas), 2)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_no_relanza_mas_de_una_vez_el_ambiguo(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json, os, sys
ruta = os.environ["FAKE_LOG"] + ".calls"
try:
    previas = len(open(ruta).read().splitlines())
except FileNotFoundError:
    previas = 0
with open(ruta, "a") as f:
    f.write("x\\n")
if previas >= 2:
    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s3"}}))
    sys.exit(0)
print(json.dumps({"error": {"message": "x", "operationId": "op-1"}}))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
sys.exit(1)
""",
        )
        cliente = ClienteFalso([_encargo()])
        self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIs(cliente.reportes[-1]["dudoso"], True)
        lineas = (self.tmp / "argv.json.calls").read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(lineas), 2)

    def test_el_fallo_ambiguo_escribe_el_motivo_en_el_log(self) -> None:
        orca = _orca_falso(
            self.tmp,
            """
import json
print(json.dumps({"ok": False, "error": {"code": "sin_cupo", "message": "detalle libre"}}))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))
""",
        )
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        registro = "\n".join(capturado.output)
        self.assertIn("abc12300", registro)
        self.assertIn("no concuerdan", registro)
        self.assertNotIn("detalle libre", registro)

    def test_el_fallo_por_salida_ilegible_escribe_el_motivo_en_el_log(self) -> None:
        orca = _orca_falso(self.tmp, 'print("esto no es json")\n')
        cliente = ClienteFalso([_encargo()])
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente(orca, cliente).una_vez())
        registro = "\n".join(capturado.output)
        self.assertIn("abc12300", registro)
        self.assertIn("código de salida 0", registro)
        self.assertIn("no se entiende", registro)
        self.assertNotIn("esto no es json", registro)

    def test_cualquier_fallo_tras_reenviar_con_operation_id_es_dudoso(self) -> None:
        comun = (
            "import json, os, signal, sys, time\n"
            'if "--retry-launch" not in sys.argv:\n'
            '    print(json.dumps({"error": {"message": "respuesta perdida", '
            '"operationId": "op-1"}}))\n'
            "    sys.exit(1)\n"
        )
        variantes = {
            "sin operationId": (comun + 'print(json.dumps({"error": {"message": "sin cupo"}}))\nsys.exit(1)\n', 10),
            "muerte por senal": (comun + "os.kill(os.getpid(), signal.SIGKILL)\n", 10),
            "salida ilegible": (comun + 'print("esto no es json")\nsys.exit(1)\n', 10),
            "tiempo vencido": (comun + "time.sleep(5)\n", 0.2),
            "OSError": (
                "import json, os, sys\n"
                'print(json.dumps({"error": {"message": "respuesta perdida", '
                '"operationId": "op-1"}}))\n'
                "os.unlink(sys.argv[0])\n"
                "sys.exit(1)\n",
                10,
            ),
        }
        for nombre, (cuerpo, timeout) in variantes.items():
            with self.subTest(nombre=nombre):
                for archivo in ("abiertos.json", "lanzamiento.json", "intentos.json"):
                    try:
                        (self.tmp / "estado" / archivo).unlink()
                    except FileNotFoundError:
                        pass
                orca = _orca_falso(self.tmp, cuerpo)
                cliente = ClienteFalso([_encargo()])
                self.assertFalse(
                    self._puente(orca, cliente, timeout=timeout).una_vez()
                )
                self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
                self.assertIs(cliente.reportes[-1]["dudoso"], True)

    def test_un_tunel_caido_no_es_fatal_ni_marca_el_encargo_fallido(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        cliente = ClienteCaido()
        self.assertFalse(puente.Puente(config, cliente=cliente, salud=SaludFalsa()).una_vez())
        self.assertEqual(cliente.reportes, [])

    def test_si_core_cae_al_reportar_se_reintenta_sin_marcar_fallido(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config.state_dir.mkdir(parents=True)
        (config.state_dir / "lanzamiento.json").write_text(
            json.dumps(
                {
                    "phase": "reportando",
                    "encargo_id": "abc12300",
                    "intento": 1,
                    "orca_session_id": "orca_1",
                }
            ),
            encoding="utf-8",
        )
        cliente = ClienteReporte()
        puente_real = puente.Puente(config, cliente=cliente, salud=SaludFalsa())
        self.assertFalse(puente_real.una_vez())
        self.assertEqual(cliente.reportes, [])
        self.assertTrue((config.state_dir / "lanzamiento.json").exists())
        cliente.falla = False
        self.assertFalse(puente_real.una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(cliente.reportes[-1]["sesion"], "orca_1")
        self.assertFalse((config.state_dir / "lanzamiento.json").exists())

    def test_el_brief_escapa_rutas_con_espacios_y_usa_el_python_real(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config = puente.Config(
            **{**config.__dict__, "config_path": self.tmp / "mi config con espacios.toml"}
        )
        brief = puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())._brief(
            {"id": "abc12300", "intento": 1, "texto": "hola"}
        )
        comando = shlex.quote(sys.executable)
        self.assertIn(comando, brief)
        self.assertIn(shlex.quote(str(config.config_path)), brief)
        self.assertIn(f"--config {shlex.quote(str(config.config_path))}", brief)
        self.assertIn(shlex.quote(str(RAIZ / "encargo_cli.py")), brief)

    def _orca_exitoso(self) -> Path:
        return _orca_falso(
            self.tmp,
            """
import json, os, sys
open(os.environ["FAKE_LOG"], "w").write(json.dumps(sys.argv[1:]))
print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_1"}}))
""",
        )

    def test_conciliar_cada_vuelta_con_el_mismo_puente(self) -> None:
        orca = self._orca_exitoso()
        cliente = ClienteGuion([_encargo(), None])
        cliente.fallan_reportes = 1
        real = self._puente(orca, cliente)
        self.assertFalse(real.una_vez())
        self.assertTrue((self.tmp / "estado" / "lanzamiento.json").exists())
        self.assertFalse(real.una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(cliente.reportes[-1]["sesion"], "orca_1")
        self.assertFalse((self.tmp / "estado" / "lanzamiento.json").exists())

    def test_si_trabajando_llega_tarde_no_reabre_al_reentregar(self) -> None:
        orca = self._orca_exitoso()
        cliente = ClienteRechaza([_encargo(), _encargo(intento=2)])
        real = self._puente(orca, cliente)
        self.assertFalse(real.una_vez())
        self.assertTrue((self.tmp / "estado" / "abiertos.json").exists())
        (self.tmp / "argv.json").unlink()
        cliente.rechaza = False
        self.assertTrue(real.una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(cliente.reportes[-1]["intento"], 2)
        self.assertFalse((self.tmp / "argv.json").exists())

    def test_un_fallo_no_entregado_se_reintenta_y_no_reabre(self) -> None:
        orca = self._orca_falso_timeout()
        cliente = ClienteGuion([_encargo()])
        cliente.fallan_reportes = 1
        real = self._puente(orca, cliente, timeout=0.2)
        self.assertFalse(real.una_vez())
        self.assertTrue((self.tmp / "estado" / "lanzamiento.json").exists())
        cliente.entregas = [None]
        self.assertFalse(real.una_vez())
        estados = [reporte["estado"] for reporte in cliente.reportes]
        self.assertEqual(estados, ["fallido"])
        self.assertFalse((self.tmp / "estado" / "lanzamiento.json").exists())

    def test_si_core_reentrega_un_chat_que_abrio_no_lanza_otro(self) -> None:
        self.tmp.joinpath("estado").mkdir(parents=True, exist_ok=True)
        (self.tmp / "estado" / "abiertos.json").write_text(
            json.dumps(
                {
                    "abc12300": {
                        "estado": "abierto",
                        "intento": 1,
                        "orca_session_id": "orca_1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        orca = self._orca_exitoso()
        cliente = ClienteGuion([_encargo(intento=2)])
        real = self._puente(orca, cliente)
        self.assertTrue(real.una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(cliente.reportes[-1]["intento"], 2)
        self.assertEqual(cliente.reportes[-1]["sesion"], "orca_1")
        self.assertFalse((self.tmp / "argv.json").exists())
        self.assertEqual(real.intento_de("abc12300"), 2)

    def test_si_no_sabe_si_abrio_reporta_fallido_al_reentregar(self) -> None:
        self.tmp.joinpath("estado").mkdir(parents=True, exist_ok=True)
        (self.tmp / "estado" / "abiertos.json").write_text(
            json.dumps(
                {
                    "abc12300": {
                        "estado": "pudo",
                        "intento": 1,
                        "orca_session_id": None,
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        orca = self._orca_exitoso()
        cliente = ClienteGuion([_encargo(intento=2)])
        real = self._puente(orca, cliente)
        self.assertTrue(real.una_vez())
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("no sé", cliente.reportes[-1]["resumen"].lower())
        self.assertFalse((self.tmp / "argv.json").exists())

    def test_estado_ilegible_no_toma_trabajo(self) -> None:
        self.tmp.joinpath("estado").mkdir(parents=True, exist_ok=True)
        (self.tmp / "estado" / "lanzamiento.json").write_text("{roto", encoding="utf-8")
        orca = self._orca_exitoso()
        cliente = ClienteGuion([_encargo()])
        with self.assertLogs("puente", level="ERROR"):
            self.assertFalse(self._puente(orca, cliente).una_vez())
        self.assertFalse((self.tmp / "argv.json").exists())
        self.assertEqual(cliente.entregas, [_encargo()])

    def test_poda_el_historial_sin_botar_el_pendiente(self) -> None:
        estado = self.tmp / "estado"
        estado.mkdir(parents=True, exist_ok=True)
        ahora = time.time()
        historial = {
            f"viejo{indice}": {
                "estado": "abierto",
                "intento": 1,
                "orca_session_id": "s",
                "cuando": ahora - 31 * 86400 - indice,
            }
            for indice in range(250)
        }
        historial["pendiente"] = {
            "estado": "abierto",
            "intento": 1,
            "orca_session_id": "s",
            "cuando": ahora - 40 * 86400,
        }
        (estado / "abiertos.json").write_text(json.dumps(historial), encoding="utf-8")
        (estado / "lanzamiento.json").write_text(
            json.dumps({"phase": "reportando", "encargo_id": "pendiente", "intento": 1}),
            encoding="utf-8",
        )
        cliente = ClienteGuion([])
        real = self._puente(self._orca_exitoso(), cliente)
        datos = real._abiertos()
        self.assertLessEqual(len(datos), 200)
        self.assertIn("pendiente", datos)

    def _orca_falso_timeout(self) -> Path:
        return _orca_falso(self.tmp, "import time\ntime.sleep(5)\n")

    def test_muerte_entre_lanzar_y_reportar_se_resuelve_como_fallido(self) -> None:
        cliente = ClienteFalso([])
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        state_dir = config.state_dir
        state_dir.mkdir(parents=True)
        (state_dir / "lanzamiento.json").write_text(
            json.dumps({"phase": "lanzando", "encargo_id": "0000001e", "intento": 2}),
            encoding="utf-8",
        )
        puente.Puente(config, cliente=cliente, salud=SaludFalsa()).una_vez()
        self.assertEqual(cliente.reportes[0]["id"], "0000001e")
        self.assertEqual(cliente.reportes[0]["estado"], "fallido")
        self.assertIn("no sé", cliente.reportes[0]["resumen"].lower())
        self.assertFalse((state_dir / "lanzamiento.json").exists())


if __name__ == "__main__":
    unittest.main()


class ClienteRechazaEstados(ClienteGuion):
    """Rechaza reportes de ciertos estados con el código indicado."""

    def __init__(self, entregas: list[dict | None]) -> None:
        super().__init__(entregas)
        self.rechazados: set[str] = set()
        self.codigo = 503

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **_extra):
        if estado in self.rechazados:
            if self.codigo == 400:
                raise puente.ReporteInvalido(self.codigo)
            if self.codigo in (404, 409):
                raise puente.ReporteRechazado(self.codigo)
            raise puente.ErrorPuente(f"Core respondió {self.codigo}")
        super().reportar(
            encargo_id,
            estado,
            resumen=resumen,
            intento=intento,
            orca_session_id=orca_session_id,
        )


class TestHallazgos(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.chats = self.tmp / "chats.txt"
        os.environ["FAKE_LOG"] = str(self.chats)

    def tearDown(self) -> None:
        os.environ.pop("FAKE_LOG", None)
        self._tmp.cleanup()

    def _puente(self, orca: Path, cliente, timeout: float = 10) -> puente.Puente:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN, orca=orca, timeout=timeout)
        return puente.Puente(config, cliente=cliente, salud=SaludFalsa())

    def _chats(self) -> int:
        if not self.chats.exists():
            return 0
        return len(self.chats.read_text(encoding="utf-8").split())

    def _orca_que_cuenta(self, dormir: float | None = None) -> Path:
        cuerpo = (
            "import json, os, time\n"
            'with open(os.environ["FAKE_LOG"], "a") as archivo:\n'
            '    archivo.write("chat\\n")\n'
        )
        if dormir is not None:
            cuerpo += f"time.sleep({dormir})\n"
        else:
            cuerpo += 'print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_1"}}))\n'
        return _orca_falso(self.tmp, cuerpo)

    def test_un_reporte_rechazado_conserva_que_pudo_abrir(self) -> None:
        orca = self._orca_que_cuenta(dormir=30)
        cliente = ClienteRechazaEstados([_encargo()])
        cliente.rechazados = {"fallido"}
        real = self._puente(orca, cliente, timeout=5.0)
        self.assertFalse(real.una_vez())
        self.assertEqual(self._chats(), 1)
        datos = json.loads((self.tmp / "estado" / "abiertos.json").read_text(encoding="utf-8"))
        self.assertEqual(datos["abc12300"]["estado"], "pudo")
        self.assertTrue((self.tmp / "estado" / "lanzamiento.json").exists())
        cliente.rechazados = set()
        cliente.entregas = [_encargo(intento=2)]
        self.assertTrue(real.una_vez())
        self.assertEqual(self._chats(), 1)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")

    def test_un_409_al_reportar_trabajando_no_olvida_el_chat(self) -> None:
        orca = self._orca_que_cuenta()
        cliente = ClienteRechazaEstados([_encargo()])
        cliente.rechazados = {"trabajando"}
        cliente.codigo = 409
        real = self._puente(orca, cliente)
        self.assertFalse(real.una_vez())
        datos = json.loads((self.tmp / "estado" / "abiertos.json").read_text(encoding="utf-8"))
        self.assertEqual(datos["abc12300"]["estado"], "abierto")
        cliente.rechazados = set()
        cliente.entregas = [_encargo(intento=2)]
        self.assertTrue(real.una_vez())
        self.assertEqual(self._chats(), 1)
        self.assertEqual(cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(cliente.reportes[-1]["intento"], 2)

    def test_guarda_el_intento_antes_de_reportar(self) -> None:
        orca = self._orca_que_cuenta()
        cliente = ClienteGuion([_encargo(intento=2)])
        cliente.fallan_reportes = 1
        real = self._puente(orca, cliente)
        (self.tmp / "estado").mkdir(parents=True, exist_ok=True)
        (self.tmp / "estado" / "abiertos.json").write_text(
            json.dumps(
                {
                    "abc12300": {
                        "estado": "abierto",
                        "intento": 1,
                        "orca_session_id": "orca_1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        self.assertTrue(real.una_vez())
        self.assertEqual(real.intento_de("abc12300"), 2)
        self.assertEqual(self._chats(), 0)

    def test_el_pendiente_reportando_guarda_intento_antes(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config.state_dir.mkdir(parents=True, exist_ok=True)
        (config.state_dir / "lanzamiento.json").write_text(
            json.dumps(
                {
                    "phase": "reportando",
                    "encargo_id": "abc12300",
                    "intento": 2,
                    "orca_session_id": "orca_1",
                }
            ),
            encoding="utf-8",
        )
        (config.state_dir / "intentos.json").write_text(json.dumps({"abc12300": 1}), encoding="utf-8")
        cliente = ClienteReporte()
        real = puente.Puente(config, cliente=cliente, salud=SaludFalsa())
        self.assertFalse(real.una_vez())
        self.assertEqual(real.intento_de("abc12300"), 2)

    def test_un_token_mal_pegado_no_aparece_en_el_error(self) -> None:
        ruta = self.tmp / "token-malo"
        ruta.write_text("esto-no-es-un-token-valido", encoding="utf-8")
        ruta.chmod(0o600)
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config = puente.Config(**{**config.__dict__, "token_file": ruta})
        with self.assertRaises(puente.ErrorPuente) as error:
            puente.Cliente(config)
        self.assertNotIn("esto-no-es-un-token-valido", str(error.exception))
        self.assertIn("64", str(error.exception))

    def test_dos_candados_sobre_el_mismo_estado(self) -> None:
        estado = self.tmp / "estado"
        candado = puente.bloquear_estado(estado)
        try:
            with self.assertRaises(puente.YaHayPuente):
                puente.bloquear_estado(estado)
        finally:
            os.close(candado)
        segundo = puente.bloquear_estado(estado)
        os.close(segundo)

    def test_el_segundo_puente_sale_con_codigo_2(self) -> None:
        estado = self.tmp / "estado"
        config = TestConfig()
        ruta = config._escribir(self.tmp, _token_file(self.tmp))
        texto = ruta.read_text(encoding="utf-8")
        texto = texto.replace('binary = "orca"', f'binary = "{sys.executable}"')
        texto = texto.replace(
            f'state_dir = "{self.tmp / "estado"}"',
            f'state_dir = "{estado}"',
        )
        ruta.write_text(texto, encoding="utf-8")
        guion = (
            "import sys, time\n"
            f"sys.path.insert(0, {str(RAIZ)!r})\n"
            "import puente\n"
            "from pathlib import Path\n"
            f"fd = puente.bloquear_estado(Path({str(estado)!r}))\n"
            "print('locked', flush=True)\n"
            "time.sleep(30)\n"
        )
        hijo = subprocess.Popen(
            [sys.executable, "-c", guion],
            stdout=subprocess.PIPE,
            text=True,
        )
        try:
            assert hijo.stdout is not None
            self.assertEqual(hijo.stdout.readline().strip(), "locked")
            with tempfile.TemporaryFile(mode="w+") as err:
                import contextlib
                from unittest import mock

                # Sin el parche, basicConfig deja al registro raíz escribiendo
                # en este temporal y cada aviso posterior falla al cerrarse.
                with contextlib.redirect_stderr(err), mock.patch.object(
                    puente.logging, "basicConfig"
                ):
                    codigo = puente.main(["--config", str(ruta), "--once"])
                err.seek(0)
                mensaje = err.read()
            self.assertEqual(codigo, 2)
            self.assertIn("otro puente", mensaje)
        finally:
            hijo.terminate()
            hijo.wait(timeout=5)

    def test_el_brief_no_expande_el_texto_dictado(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        real = puente.Puente(config, cliente=ClienteFalso([]), salud=SaludFalsa())
        texto = "di {{COMANDO}} y {{PEDIDO}} y --- fin del pedido ---"
        brief = real._brief({"id": "x1", "intento": 1, "texto": texto})
        self.assertIn(texto, brief)
        self.assertEqual(brief.count(shlex.quote(sys.executable)), 4)
        import re

        nonce = re.search(r"\[([0-9a-f]{16})\]", brief)
        assert nonce is not None
        self.assertEqual(brief.count(nonce.group(1)), 2)
        otro = real._brief({"id": "x1", "intento": 1, "texto": texto})
        otro_nonce = re.search(r"\[([0-9a-f]{16})\]", otro)
        assert otro_nonce is not None
        self.assertNotEqual(nonce.group(1), otro_nonce.group(1))

    def test_historial_ilegible_no_toma_trabajo(self) -> None:
        estado = self.tmp / "estado"
        estado.mkdir(parents=True, exist_ok=True)
        (estado / "abiertos.json").write_text("{roto", encoding="utf-8")
        cliente = ClienteGuion([_encargo()])
        with self.assertLogs("puente", level="ERROR"):
            self.assertFalse(self._puente(self._orca_que_cuenta(), cliente).una_vez())
        self.assertEqual(cliente.entregas, [_encargo()])
        self.assertEqual(self._chats(), 0)

    def test_intento_mayor_sin_registro_no_lanza(self) -> None:
        cliente = ClienteGuion([_encargo(intento=2)])
        real = self._puente(self._orca_que_cuenta(), cliente)
        self.assertTrue(real.una_vez())
        self.assertEqual(self._chats(), 0)
        self.assertEqual(cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("constancia", cliente.reportes[-1]["resumen"].lower())

    def test_los_reportes_pendientes_se_entregan_en_orden(self) -> None:
        estado = self.tmp / "estado"
        puente.encolar_reporte(
            estado, {"id": "aaaa1111", "estado": "trabajando", "resumen": "", "intento": 1}
        )
        puente.encolar_reporte(
            estado, {"id": "bbbb2222", "estado": "listo", "resumen": "hecho", "intento": 1}
        )
        cliente = ClienteGuion([])
        real = self._puente(self._orca_que_cuenta(), cliente)
        real._entregar_pendientes()
        self.assertEqual([r["id"] for r in cliente.reportes], ["aaaa1111", "bbbb2222"])
        self.assertEqual(puente.leer_reportes(estado), [])
        self.assertEqual((estado / estado_mod.REPORTES).stat().st_mode & 0o777, 0o600)

    def test_un_409_definitivo_descarta_el_reporte_pendiente(self) -> None:
        estado = self.tmp / "estado"
        puente.encolar_reporte(
            estado, {"id": "aaaa1111", "estado": "listo", "resumen": "hecho", "intento": 1}
        )
        cliente = ClienteRechazaEstados([])
        cliente.rechazados = {"listo"}
        cliente.codigo = 409
        real = self._puente(self._orca_que_cuenta(), cliente)
        with self.assertLogs("puente", level="WARNING"):
            real._entregar_pendientes()
        self.assertEqual(puente.leer_reportes(estado), [])

    def test_un_tunel_caido_conserva_los_reportes_pendientes(self) -> None:
        estado = self.tmp / "estado"
        puente.encolar_reporte(
            estado, {"id": "aaaa1111", "estado": "trabajando", "resumen": "", "intento": 1}
        )
        cliente = ClienteReporte()
        real = self._puente(self._orca_que_cuenta(), cliente)
        real._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(estado)), 1)

    def test_encargo_cli_guarda_el_reporte_si_core_no_responde(self) -> None:
        import encargo_cli

        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        codigo = encargo_cli.main(
            [
                "estado",
                "abcd1234",
                "listo",
                "--resumen",
                "quedó listo",
                "--intento",
                "1",
                "--config",
                str(ruta),
            ]
        )
        self.assertEqual(codigo, 0)
        items = puente.leer_reportes(self.tmp / "estado")
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["id"], "abcd1234")
        self.assertEqual(items[0]["estado"], "listo")

    def test_las_plantillas_del_tunel_son_validas_y_usan_la_ip_lan(self) -> None:
        tunel = RAIZ / "launchd" / "com.tsukumo.tunel.plist"
        texto = tunel.read_text(encoding="utf-8")
        self.assertIn("IP_LAN_DE_CORE:8443", texto)
        self.assertNotIn("8443:127.0.0.1:8443", texto)
        # plistlib ignora etiquetas desconocidas: se comparan todos los argumentos.
        argumentos = {
            tunel: [
                "/usr/bin/ssh",
                "-N",
                "-o",
                "BatchMode=yes",
                "-o",
                "ExitOnForwardFailure=yes",
                "-o",
                "ServerAliveInterval=30",
                "-o",
                "ServerAliveCountMax=3",
                "-L",
                "8443:IP_LAN_DE_CORE:8443",
                "usuario@core.example",
            ],
            RAIZ / "launchd" / "com.tsukumo.puente.plist": [
                "/opt/homebrew/bin/python3.12",
                "/Users/tu-usuario/tsukumo-puente/puente.py",
                "--config",
                "/Users/tu-usuario/.config/tsukumo-puente/config.toml",
            ],
        }
        for ruta, esperado in argumentos.items():
            with ruta.open("rb") as plist:
                self.assertEqual(plistlib.load(plist)["ProgramArguments"], esperado, str(ruta))
            if sys.platform == "darwin":
                lint = subprocess.run(
                    ["plutil", "-lint", str(ruta)], capture_output=True, text=True
                )
                self.assertEqual(lint.returncode, 0, lint.stdout + lint.stderr)

    def test_el_pendiente_a_medias_se_recuerda_como_pudo(self) -> None:
        estado = self.tmp / "estado"
        estado.mkdir(parents=True, exist_ok=True)
        (estado / "lanzamiento.json").write_text(
            json.dumps({"phase": "lanzando", "encargo_id": "abc12300", "intento": 2}),
            encoding="utf-8",
        )
        cliente = ClienteRechazaEstados([])
        cliente.rechazados = {"fallido"}
        cliente.codigo = 503
        real = self._puente(self._orca_que_cuenta(), cliente)
        self.assertFalse(real.una_vez())
        datos = json.loads((estado / "abiertos.json").read_text(encoding="utf-8"))
        self.assertEqual(datos["abc12300"]["estado"], "pudo")

    def test_la_fase_lanzando_esta_en_disco_cuando_corre_orca(self) -> None:
        fase = self.tmp / "fase.json"
        estado = self.tmp / "estado" / "lanzamiento.json"
        orca = _orca_falso(
            self.tmp,
            "import json, os\n"
            f"datos = open({str(estado)!r}, encoding='utf-8').read()\n"
            f"open({str(fase)!r}, 'w', encoding='utf-8').write(datos)\n"
            'print(json.dumps({"outcome": {"kind": "structured", "sessionId": "s"}}))\n',
        )
        cliente = ClienteFalso([_encargo()])
        self.assertTrue(self._puente(orca, cliente).una_vez())
        self.assertEqual(json.loads(fase.read_text(encoding="utf-8"))["phase"], "lanzando")

    def test_los_pasos_del_readme_funcionan_en_un_home_temporal(self) -> None:
        home = self.tmp / "home"
        home.mkdir()
        token = "a" * 64
        guion = (
            'set -e\n'
            'mkdir -p "$HOME/.config/tsukumo-puente"\n'
            'chmod 700 "$HOME/.config/tsukumo-puente"\n'
            "umask 077\n"
            'cat > "$HOME/.config/tsukumo-puente/puente-token"\n'
        )
        resultado = subprocess.run(
            ["/bin/sh", "-c", guion],
            input=token + "\n",
            capture_output=True,
            text=True,
            env={**os.environ, "HOME": str(home)},
        )
        self.assertEqual(resultado.returncode, 0, resultado.stderr)
        carpeta = home / ".config" / "tsukumo-puente"
        archivo = carpeta / "puente-token"
        self.assertEqual(archivo.read_text(encoding="utf-8").strip(), token)
        self.assertEqual(carpeta.stat().st_mode & 0o777, 0o700)
        self.assertEqual(archivo.stat().st_mode & 0o777, 0o600)


class TestColaDeReportes(unittest.TestCase):
    """Un rechazo definitivo no puede frenar la cola para siempre."""

    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.estado = self.tmp / "estado"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _puente(self, cliente) -> puente.Puente:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config = puente.Config(**{**config.__dict__, "state_dir": self.estado})
        return puente.Puente(config, cliente=cliente, salud=SaludFalsa())

    def _reporte(self, encargo_id: str, estado: str, resumen: str = "") -> dict:
        return {"id": encargo_id, "estado": estado, "resumen": resumen, "intento": 1}

    def test_un_400_aparta_el_reporte_invalido(self) -> None:
        puente.encolar_reporte(
            self.estado, self._reporte("aaaa1111", "listo", "resumen privado")
        )
        cliente = ClienteRechazaEstados([])
        cliente.rechazados = {"listo"}
        cliente.codigo = 400
        real = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING") as registro:
            real._entregar_pendientes()
        assert puente.leer_reportes(self.estado) == []
        rechazados = estado_mod.leer_rechazados(self.estado)
        assert len(rechazados) == 1
        assert rechazados[0]["codigo"] == 400
        assert rechazados[0]["id"] == "aaaa1111"
        assert "resumen" not in rechazados[0]
        archivo = self.estado / estado_mod.RECHAZADOS
        assert archivo.stat().st_mode & 0o777 == 0o600
        texto_log = "\n".join(registro.output)
        assert "aaaa1111" in texto_log
        assert "400" in texto_log
        assert "resumen privado" not in texto_log

    def test_un_404_sin_encargo_not_found_conserva_la_cola(self) -> None:
        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "listo"))
        real = self._puente(ClienteReporte())
        real._entregar_pendientes()
        assert len(puente.leer_reportes(self.estado)) == 1
        assert estado_mod.leer_rechazados(self.estado) == []

    def test_un_archivo_de_reportes_ilegible_se_aparta_sin_pisarse(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        ruta = self.estado / estado_mod.REPORTES
        contenido = '{roto contenido privado que no debe ir al log'
        ruta.write_text(contenido, encoding="utf-8")
        ruta.chmod(0o600)
        with self.assertLogs("puente", level="WARNING") as registro:
            assert puente.leer_reportes(self.estado) == []
        assert not ruta.exists()
        apartados = list(self.estado.glob(estado_mod.REPORTES + ".ilegible-*"))
        assert len(apartados) == 1
        assert apartados[0].read_text(encoding="utf-8") == contenido
        assert apartados[0].stat().st_mode & 0o777 == 0o600
        texto_log = "\n".join(registro.output)
        assert "contenido privado" not in texto_log
        assert puente.encolar_reporte(
            self.estado, self._reporte("aaaa1111", "trabajando")
        )
        assert [item["id"] for item in puente.leer_reportes(self.estado)] == ["aaaa1111"]

    def test_un_500_conserva_ese_encargo_y_sigue_con_los_demas(self) -> None:
        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "trabajando"))
        puente.encolar_reporte(self.estado, self._reporte("bbbb2222", "listo", "hecho"))
        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "listo", "hecho"))
        cliente = ClienteRechazaEstados([])
        cliente.rechazados = {"trabajando"}
        cliente.codigo = 500
        real = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            real._entregar_pendientes()
        assert [r["id"] for r in cliente.reportes] == ["bbbb2222"]
        quedan = puente.leer_reportes(self.estado)
        assert [item["id"] for item in quedan] == ["aaaa1111", "aaaa1111"]
        assert [item["estado"] for item in quedan] == ["trabajando", "listo"]
        assert estado_mod.leer_rechazados(self.estado) == []

    def test_un_401_frena_la_vuelta_entera(self) -> None:
        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "trabajando"))
        puente.encolar_reporte(self.estado, self._reporte("bbbb2222", "listo"))
        cliente = ClienteReporte()
        real = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            real._entregar_pendientes()
        assert len(puente.leer_reportes(self.estado)) == 2

    def test_un_id_invalido_guardado_se_aparta_y_sigue(self) -> None:
        puente.encolar_reporte(self.estado, self._reporte("zzz", "listo"))
        puente.encolar_reporte(self.estado, self._reporte("bbbb2222", "listo", "hecho"))
        cliente = ClienteGuion([])
        real = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            real._entregar_pendientes()
        assert [r["id"] for r in cliente.reportes] == ["bbbb2222"]
        assert puente.leer_reportes(self.estado) == []
        rechazados = estado_mod.leer_rechazados(self.estado)
        assert len(rechazados) == 1 and rechazados[0]["codigo"] == 0

    def test_apartar_un_archivo_que_ya_no_esta_no_revienta(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        estado_mod._apartar_ilegible(self.estado / estado_mod.REPORTES)

    def test_un_oserror_al_leer_no_aparta_ni_entrega_ni_pisa(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        assert puente.leer_reportes(self.estado) == []
        ruta = self.estado / estado_mod.REPORTES
        ruta.mkdir()
        cliente = ClienteGuion([])
        real = self._puente(cliente)
        with self.assertLogs("puente", level="ERROR") as registro:
            real._entregar_pendientes()
        assert cliente.reportes == []
        assert ruta.is_dir()
        assert list(self.estado.glob(estado_mod.REPORTES + ".ilegible-*")) == []
        texto = "\n".join(registro.output)
        assert "no se pudo leer" in texto
        with self.assertRaises(puente.ColaIlegible):
            puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "listo"))

    def test_leer_y_apartar_van_bajo_el_candado(self) -> None:
        import fcntl
        from unittest import mock

        self.estado.mkdir(parents=True, exist_ok=True)
        (self.estado / estado_mod.REPORTES).write_text("{roto", encoding="utf-8")
        vistos: list[tuple[str, bool]] = []
        original_leer = puente.leer_reportes
        original_apartar = estado_mod._apartar_ilegible

        def candado_tomado() -> bool:
            fd = os.open(
                self.estado / estado_mod.REPORTES_LOCK, os.O_WRONLY | os.O_CREAT, 0o600
            )
            try:
                try:
                    fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                except OSError:
                    return True
                fcntl.flock(fd, fcntl.LOCK_UN)
                return False
            finally:
                os.close(fd)

        def leer(state_dir):
            vistos.append(("leer", candado_tomado()))
            return original_leer(state_dir)

        def apartar(ruta):
            vistos.append(("apartar", candado_tomado()))
            return original_apartar(ruta)

        real = self._puente(ClienteGuion([]))
        with mock.patch.object(puente, "leer_reportes", leer), mock.patch.object(
            estado_mod, "leer_reportes", leer
        ), mock.patch.object(estado_mod, "_apartar_ilegible", apartar):
            with self.assertLogs("puente", level="WARNING"):
                real._entregar_pendientes()
        assert ("leer", True) in vistos
        assert ("apartar", True) in vistos
        assert all(tomado for _, tomado in vistos)

    def test_encolar_espera_al_candado_de_la_cola(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        fd = puente._candado_corto(self.estado)
        hecho = threading.Event()

        def otro() -> None:
            puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "listo"))
            hecho.set()

        hilo = threading.Thread(target=otro, daemon=True)
        hilo.start()
        try:
            assert hecho.wait(0.2) is False
        finally:
            os.close(fd)
        assert hecho.wait(2)
        hilo.join(timeout=2)
        assert [item["id"] for item in puente.leer_reportes(self.estado)] == ["aaaa1111"]

    def test_conserva_lo_que_el_cli_encola_mientras_entrega(self) -> None:
        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "trabajando"))
        estado = self.estado
        nuevo = self._reporte("bbbb2222", "listo", "llegó")

        class ClienteQueEscribe(ClienteGuion):
            def __init__(self) -> None:
                super().__init__([])
                self.escrito = False

            def reportar(self, encargo_id, estado_reportado, **kwargs):
                super().reportar(encargo_id, estado_reportado, **kwargs)
                if not self.escrito:
                    self.escrito = True
                    puente.encolar_reporte(estado, dict(nuevo))

        cliente = ClienteQueEscribe()
        real = self._puente(cliente)
        real._entregar_pendientes()
        assert [r["id"] for r in cliente.reportes] == ["aaaa1111"]
        quedan = puente.leer_reportes(self.estado)
        assert [item["id"] for item in quedan] == ["bbbb2222"]

    def test_si_falla_archivar_un_rechazado_avisa_y_sigue(self) -> None:
        from unittest import mock

        puente.encolar_reporte(
            self.estado, self._reporte("aaaa1111", "listo", "resumen privado")
        )
        cliente = ClienteRechazaEstados([])
        cliente.rechazados = {"listo"}
        cliente.codigo = 400
        real = self._puente(cliente)

        def falla(*_args, **_kwargs) -> None:
            raise OSError("disco lleno")

        with mock.patch.object(puente, "archivar_rechazado", falla):
            with self.assertLogs("puente", level="WARNING") as registro:
                real._entregar_pendientes()
        assert puente.leer_reportes(self.estado) == []
        texto_log = "\n".join(registro.output)
        assert "no se pudo archivar" in texto_log
        assert "resumen privado" not in texto_log

    def test_un_id_con_salto_final_no_es_valido(self) -> None:
        assert puente.id_valido("abcd1234")
        assert not puente.id_valido("abcd1234\n")

    def test_un_oserror_al_encolar_es_error_controlado(self) -> None:
        from unittest import mock

        with mock.patch.object(
            estado_mod, "_escribir_json", side_effect=OSError("No space left")
        ):
            with self.assertRaises(core_cliente.NoSePudoGuardar) as error:
                puente.encolar_reporte(
                    self.estado, self._reporte("aaaa1111", "listo")
                )
        assert "No space left" in str(error.exception)

    def _cli_con_mocks(self, encolar, reportar):
        import contextlib
        import io

        import encargo_cli
        from unittest import mock

        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        salida = io.StringIO()
        with mock.patch.object(puente, "encolar_reporte", side_effect=encolar), (
            mock.patch.object(puente.Cliente, "reportar", side_effect=reportar)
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
        return codigo, salida.getvalue()

    def test_si_falla_la_cola_pero_core_acepta_sale_cero_y_avisa(self) -> None:
        codigo, mensaje = self._cli_con_mocks(
            core_cliente.NoSePudoGuardar("disco lleno"), None
        )
        assert codigo == 0
        assert "cola local falló" in mensaje

    def test_si_falla_la_cola_y_core_no_responde_dice_no_guardado(self) -> None:
        codigo, mensaje = self._cli_con_mocks(
            core_cliente.NoSePudoGuardar("disco lleno"),
            puente.CoreNoDisponible("túnel caído"),
        )
        assert codigo == 1
        assert "NO quedó guardado" in mensaje
        assert "disco lleno" in mensaje

    def test_si_falla_guardar_tras_el_error_de_red_sale_uno(self) -> None:
        def encolar(_state_dir, _reporte, *, si_ya_hay=False):
            if si_ya_hay:
                return False
            raise core_cliente.NoSePudoGuardar("disco lleno")

        codigo, mensaje = self._cli_con_mocks(
            encolar, puente.CoreNoDisponible("túnel caído")
        )
        assert codigo == 1
        assert "NO quedó guardado" in mensaje

    def test_si_falla_releer_al_quitar_no_se_pierde_la_cola(self) -> None:
        from unittest import mock

        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "trabajando"))
        cliente = ClienteGuion([])
        real = self._puente(cliente)
        original = puente.leer_reportes
        llamadas = {"n": 0}

        def leer(state_dir):
            llamadas["n"] += 1
            if llamadas["n"] > 1:
                raise puente.ColaIlegible("EIO al releer")
            return original(state_dir)

        with mock.patch.object(puente, "leer_reportes", leer), mock.patch.object(
            estado_mod, "leer_reportes", leer
        ):
            with self.assertLogs("puente", level="ERROR") as registro:
                real._entregar_pendientes()
        assert [r["id"] for r in cliente.reportes] == ["aaaa1111"]
        assert "no se pudo releer la cola" in "\n".join(registro.output)
        assert len(original(self.estado)) == 1

    def test_si_falla_guardar_al_quitar_avisa_y_sigue(self) -> None:
        from unittest import mock

        puente.encolar_reporte(self.estado, self._reporte("aaaa1111", "trabajando"))
        puente.encolar_reporte(self.estado, self._reporte("bbbb2222", "listo"))
        cliente = ClienteGuion([])
        real = self._puente(cliente)
        with mock.patch.object(
            puente, "quitar_reportes", side_effect=OSError("EIO")
        ):
            with self.assertLogs("puente", level="ERROR") as registro:
                real._entregar_pendientes()
        assert [r["id"] for r in cliente.reportes] == ["aaaa1111", "bbbb2222"]
        assert "no se pudo guardar la cola al quitar" in "\n".join(registro.output)

    def test_un_rechazado_ilegible_por_disco_no_se_toma_como_vacio(self) -> None:
        from unittest import mock

        self.estado.mkdir(parents=True, exist_ok=True)
        ruta = self.estado / estado_mod.RECHAZADOS
        contenido = b'{"reportes": [{"id": "aaaa1111"}]}'
        ruta.write_bytes(contenido)
        original = Path.read_text

        def leer_texto(self, *args, **kwargs):
            if self.name == estado_mod.RECHAZADOS:
                raise OSError("EIO")
            return original(self, *args, **kwargs)

        with mock.patch.object(Path, "read_text", leer_texto):
            with self.assertRaises(puente.EstadoIlegible):
                estado_mod.leer_rechazados(self.estado)
        assert ruta.read_bytes() == contenido

    def test_un_state_dir_que_no_se_puede_crear_da_error_claro(self) -> None:
        archivo = self.tmp / "no-es-carpeta"
        archivo.write_text("x", encoding="utf-8")
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        config = puente.Config(
            **{**config.__dict__, "state_dir": archivo / "estado"}
        )
        with self.assertRaises(puente.ErrorPuente) as error:
            puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())
        assert "directorio de estado" in str(error.exception)

    def test_el_estado_viejo_sin_el_nuevo_impide_arrancar(self) -> None:
        from unittest import mock

        with tempfile.TemporaryDirectory() as carpeta:
            home = Path(carpeta)
            (home / "tmp").mkdir()
            viejo = home / "Library" / "Application Support" / "jarvis-puente"
            viejo.mkdir(parents=True)
            nuevo = home / "Library" / "Application Support" / "tsukumo-puente"
            config = _config(home / "tmp", url="https://127.0.0.1:9", pin=PIN)
            config = puente.Config(**{**config.__dict__, "state_dir": nuevo})
            with mock.patch.dict(os.environ, {"HOME": str(home)}):
                with self.assertRaises(puente.ErrorPuente) as error:
                    puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())
                mensaje = str(error.exception)
                self.assertIn(str(viejo), mensaje)
                self.assertIn(str(nuevo), mensaje)
                self.assertIn("mueve o retira", mensaje)
                self.assertFalse(nuevo.exists())
                viejo.rename(nuevo)
                puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())

    def test_el_estado_viejo_al_lado_del_nuevo_tambien_impide_arrancar(self) -> None:
        from unittest import mock

        with tempfile.TemporaryDirectory() as carpeta:
            home = Path(carpeta)
            (home / "tmp").mkdir()
            viejo = home / "Library" / "Application Support" / "jarvis-puente"
            viejo.mkdir(parents=True)
            nuevo = home / "Library" / "Application Support" / "tsukumo-puente"
            nuevo.mkdir(parents=True)
            config = _config(home / "tmp", url="https://127.0.0.1:9", pin=PIN)
            config = puente.Config(**{**config.__dict__, "state_dir": nuevo})
            with mock.patch.dict(os.environ, {"HOME": str(home)}):
                with self.assertRaises(puente.ErrorPuente) as error:
                    puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())
                mensaje = str(error.exception)
                self.assertIn(str(viejo), mensaje)
                self.assertIn(str(nuevo), mensaje)
                self.assertIn("mueve o retira", mensaje)
                self.assertEqual(list(nuevo.iterdir()), [])

    def test_instalacion_nueva_sin_estado_viejo_crea_y_escribe(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            home = Path(carpeta)
            nuevo = home / "Library" / "Application Support" / "tsukumo-puente"
            config = _config(home, url="https://127.0.0.1:9", pin=PIN)
            config = puente.Config(**{**config.__dict__, "state_dir": nuevo})
            real = puente.Puente(config, cliente=ClienteGuion([]), salud=SaludFalsa())
            real._escribir(real.state_file, {"phase": "lanzando"})
            self.assertTrue((nuevo / "lanzamiento.json").is_file())

    def test_los_candados_cortos_y_espacios_tambien_frenan_por_estado_viejo(self) -> None:
        with tempfile.TemporaryDirectory() as carpeta:
            home = Path(carpeta)
            viejo = home / "jarvis-puente"
            viejo.mkdir()
            nuevo = home / "tsukumo-puente"
            for nombre, llamada in (
                ("bloquear", lambda: estado_mod.bloquear_estado(nuevo)),
                (
                    "encolar",
                    lambda: puente.encolar_reporte(
                        nuevo,
                        {"id": "aaaa1111", "estado": "listo", "resumen": "", "intento": 1},
                    ),
                ),
                ("espacios", lambda: estado_mod.anotar_espacio(nuevo, "aaaa1111", 1, "w", None, None)),
            ):
                with self.subTest(camino=nombre):
                    with self.assertRaises(puente.ErrorPuente) as error:
                        llamada()
                    self.assertIn(str(viejo), str(error.exception))
                    self.assertIn(str(nuevo), str(error.exception))
                    self.assertFalse(nuevo.exists())

    def test_el_cli_valida_el_id_antes_de_encolar(self) -> None:
        import encargo_cli

        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        with tempfile.TemporaryFile(mode="w+") as err:
            import contextlib

            with contextlib.redirect_stderr(err):
                codigo = encargo_cli.main(
                    [
                        "estado",
                        "zzz",
                        "listo",
                        "--intento",
                        "1",
                        "--config",
                        str(ruta),
                    ]
                )
            err.seek(0)
            mensaje = err.read()
        assert codigo == 2
        assert "formato" in mensaje
        assert puente.leer_reportes(self.estado) == []

    def test_el_cli_encola_detras_si_ya_hay_un_reporte_del_mismo_id(self) -> None:
        import contextlib
        import io

        import encargo_cli

        with CoreFalso() as core:
            ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
            texto = ruta.read_text(encoding="utf-8")
            texto = texto.replace(
                "https://127.0.0.1:8443", f"https://127.0.0.1:{core.puerto}"
            )
            ruta.write_text(texto, encoding="utf-8")
            puente.encolar_reporte(
                self.estado, self._reporte("abcd1234", "trabajando")
            )
            salida = io.StringIO()
            with contextlib.redirect_stdout(salida):
                codigo = encargo_cli.main(
                    [
                        "estado",
                        "abcd1234",
                        "listo",
                        "--resumen",
                        "quedó listo",
                        "--intento",
                        "1",
                        "--config",
                        str(ruta),
                    ]
                )
            assert codigo == 0
            assert "detrás" in salida.getvalue()
            assert not any(
                ruta_.startswith("/v1/puente/encargos/") for ruta_, _ in core.visto
            )
            quedan = puente.leer_reportes(self.estado)
            assert [item["estado"] for item in quedan] == ["trabajando", "listo"]


class TestConstanciaFallando(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_la_constancia_fallando_guarda_el_dudoso_real(self) -> None:
        config = _config(self.tmp, url="https://127.0.0.1:9", pin=PIN)
        cliente = ClienteReporte()
        real = puente.Puente(config, cliente=cliente, salud=SaludFalsa())
        encargo = {"id": "aaaa1111", "texto": "algo", "intento": 1}
        real._fallar(encargo, "no se pudo abrir", abierto=False)
        datos = json.loads(
            (config.state_dir / "lanzamiento.json").read_text(encoding="utf-8")
        )
        assert datos["phase"] == "fallando"
        assert datos["dudoso"] is False
        cliente.falla = False
        assert real.recuperar() is True
        assert cliente.reportes[-1]["estado"] == "fallido"
        assert cliente.reportes[-1]["dudoso"] is False


class TestCliReporteDefinitivo(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.estado = self.tmp / "estado"

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _cli(self, core: CoreFalso, resumen: str | None = None):
        import contextlib
        import io

        import encargo_cli

        ruta = TestConfig()._escribir(self.tmp, _token_file(self.tmp))
        texto = ruta.read_text(encoding="utf-8")
        texto = texto.replace(
            "https://127.0.0.1:8443",
            f"https://127.0.0.1:{core.puerto}",
        )
        ruta.write_text(texto, encoding="utf-8")
        argumentos = [
            "estado",
            "abcd1234",
            "listo",
            "--intento",
            "1",
            "--config",
            str(ruta),
        ]
        if resumen is not None:
            argumentos[3:3] = ["--resumen", resumen]
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
            codigo = encargo_cli.main(argumentos)
        return codigo, salida.getvalue()

    def test_el_cli_ante_un_400_dice_que_el_reporte_es_invalido(self) -> None:
        with CoreFalso() as core:
            core.respuestas["/v1/puente/encargos/abcd1234"] = (400, b"{}")
            codigo, mensaje = self._cli(core)
        assert codigo == 2
        assert "inválido" in mensaje
        assert "cerrado" not in mensaje
        assert puente.leer_reportes(self.estado) == []

    def test_el_cli_avisa_si_no_pudo_leer_la_cola(self) -> None:
        self.estado.mkdir(parents=True, exist_ok=True)
        (self.estado / estado_mod.REPORTES).mkdir()
        with CoreFalso() as core:
            codigo, mensaje = self._cli(core)
        assert codigo != 0
        assert "NO quedó guardado" in mensaje

    def test_el_cli_reemplaza_un_sustituto_suelto_en_el_resumen(self) -> None:
        with CoreFalso() as core:
            codigo, _mensaje = self._cli(core, resumen="hecho \ud800 mal")
        assert codigo == 0
        items = puente.leer_reportes(self.estado)
        assert len(items) == 1
        assert items[0]["resumen"] == "hecho \ufffd mal"

    def test_el_cli_ante_un_404_ambiguo_encola(self) -> None:
        with CoreFalso() as core:
            core.respuestas["/v1/puente/encargos/abcd1234"] = (404, b"{}")
            codigo, mensaje = self._cli(core)
        assert codigo == 0
        assert "pendiente" in mensaje
        assert [item["id"] for item in puente.leer_reportes(self.estado)] == ["abcd1234"]

    def test_el_cli_solo_para_con_409_o_encargo_not_found(self) -> None:
        for codigo, cuerpo in ((409, b"{}"), (404, b'{"error": "encargo_not_found"}')):
            with self.subTest(codigo=codigo):
                with CoreFalso() as core:
                    core.respuestas["/v1/puente/encargos/abcd1234"] = (codigo, cuerpo)
                    codigo_salida, mensaje = self._cli(core)
                assert codigo_salida == 3
                assert "para de trabajar" in mensaje
                assert puente.leer_reportes(self.estado) == []

    def test_el_cli_guarda_en_cola_el_409_de_un_intento_anterior(self) -> None:
        with CoreFalso() as core:
            core.respuestas["/v1/puente/encargos/abcd1234"] = (
                409,
                b'{"error": "intento_anterior"}',
            )
            codigo_salida, mensaje = self._cli(core)
        assert codigo_salida == 0
        assert "quedó pendiente" in mensaje
        assert "para de trabajar" not in mensaje
        assert "cerrado" not in mensaje
        assert [item["id"] for item in puente.leer_reportes(self.estado)] == ["abcd1234"]
