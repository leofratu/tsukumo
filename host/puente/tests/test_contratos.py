"""El cliente real del puente produce las peticiones de `contratos/puente/` y lee sus respuestas.

El Core lee los mismos archivos en `core/tests/test_contratos.py`.
"""

from __future__ import annotations

import json
import os
import ssl
import sys
import tempfile
import threading
import time
import unittest
from dataclasses import replace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import core_cliente  # noqa: E402
import estado as estado_mod  # noqa: E402
import puente  # noqa: E402
from test_cierre import (  # noqa: E402
    _ORCA_FALSO,
    WID,
    SaludFalsa,
    _agente,
    _agentes,
    _respuesta_crear,
)
from test_puente import CERT, KEY, PIN, TOKEN, _config  # noqa: E402

CONTRATOS = Path(__file__).resolve().parents[3] / "contratos" / "puente"

# Qué hace el puente con cada caso: la excepción exacta y su motivo, o None si
# devuelve la respuesta. Un caso nuevo sin su línea aquí hace fallar la prueba.
ESPERADO = {
    "tomar": {
        "hay_encargo": None,
        "nada_pendiente": None,
        "sin_registro": (puente.ErrorPuente, None),
        "apagado": (puente.ErrorPuente, None),
        "archivo_ilegible": (puente.ErrorPuente, None),
    },
    "encargo_reportar": {
        "aceptado": None,
        "fallido_dudoso": None,
        "chat_quita_la_duda": None,
        "sin_registro": (puente.CoreNoDisponible, None),
        "invalido": (puente.ReporteInvalido, None),
        "no_existe": (puente.ReporteRechazado, "encargo_not_found"),
        "apagado": (puente.CoreNoDisponible, None),
        "intento_anterior": (puente.ReporteRechazado, "intento_anterior"),
        "conflicto": (puente.ReporteRechazado, "conflict"),
        "archivo_ilegible": (puente.ErrorPuente, None),
    },
    "encargo_estado": {
        "en_curso": None,
        "terminado": None,
        "sin_registro": (puente.CoreNoDisponible, None),
        "no_existe": (core_cliente.NoExiste, None),
        "apagado": (puente.CoreNoDisponible, None),
        "archivo_ilegible": (puente.ErrorPuente, None),
    },
}


class _Core:
    """Core que contesta un solo ejemplo y guarda lo que le llegó."""

    def __init__(self, estado: int, cuerpo: bytes) -> None:
        self.peticiones: list[tuple[str, str, dict, bytes]] = []
        dueno = self

        class Handler(BaseHTTPRequestHandler):
            def _atender(self) -> None:
                largo = int(self.headers.get("Content-Length") or 0)
                dueno.peticiones.append(
                    (self.command, self.path, dict(self.headers), self.rfile.read(largo))
                )
                self.send_response(estado)
                self.send_header("Content-Length", str(len(cuerpo)))
                self.end_headers()
                self.wfile.write(cuerpo)

            do_GET = do_POST = _atender  # noqa: N815

            def log_message(self, *_args) -> None:
                pass

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        contexto = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        contexto.load_cert_chain(CERT, KEY)
        self.httpd.socket = contexto.wrap_socket(self.httpd.socket, server_side=True)
        self.url = f"https://127.0.0.1:{self.httpd.server_address[1]}"
        self.hilo = threading.Thread(target=self.httpd.serve_forever, daemon=True)

    def __enter__(self) -> "_Core":
        self.hilo.start()
        return self

    def __exit__(self, *_args) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.hilo.join(timeout=2)


# Los campos que el puente lee de cada respuesta buena, con su tipo. Los demás
# (como `creado`) no los lee. Los nombres van escritos aquí: salir del mismo
# ejemplo no probaría nada.
LEE = {
    "tomar": {"id": str, "texto": str, "intento": int, "idioma": str},
    "encargo_estado": {"estado": str, "intento": int, "estado_desde": float},
}


def _caso(archivo: str, nombre: str) -> dict:
    contrato = json.loads((CONTRATOS / f"{archivo}.json").read_text(encoding="utf-8"))
    return next(c for c in contrato["casos"] if c["nombre"] == nombre)


def _llamar(cliente: puente.Cliente, archivo: str, parametros: dict, peticion: dict | None):
    if archivo == "tomar":
        return cliente.tomar()
    if archivo == "encargo_estado":
        return cliente.estado(parametros["encargo"])
    datos = dict(peticion)
    return cliente.reportar(parametros["encargo"], datos.pop("estado"), **datos)


class ContratosDelPuenteTest(unittest.TestCase):
    def test_estan_todos_los_casos(self) -> None:
        en_disco = {
            ruta.stem: [c["nombre"] for c in json.loads(ruta.read_text(encoding="utf-8"))["casos"]]
            for ruta in CONTRATOS.glob("*.json")
        }
        self.assertEqual(
            {archivo: sorted(nombres) for archivo, nombres in en_disco.items()},
            {archivo: sorted(casos) for archivo, casos in ESPERADO.items()},
        )

    def test_el_cliente_produce_la_peticion_y_lee_la_respuesta(self) -> None:
        for archivo, casos in ESPERADO.items():
            contrato = json.loads((CONTRATOS / f"{archivo}.json").read_text(encoding="utf-8"))
            for caso in contrato["casos"]:
                with self.subTest(archivo=archivo, caso=caso["nombre"]):
                    self._un_caso(archivo, contrato, caso, casos[caso["nombre"]])

    def _un_caso(self, archivo: str, contrato: dict, caso: dict, esperado) -> None:
        parametros = caso.get("parametros", contrato.get("parametros", {}))
        peticion = caso.get("peticion", contrato.get("peticion"))
        if "respuesta" in caso:
            cuerpo = json.dumps(caso["respuesta"]).encode("utf-8")
        else:
            cuerpo = caso.get("texto", "").encode("utf-8")

        with tempfile.TemporaryDirectory() as tmp, _Core(caso["estado"], cuerpo) as core:
            cliente = puente.Cliente(_config(Path(tmp), url=core.url, pin=PIN))
            if esperado is None:
                devuelto = _llamar(cliente, archivo, parametros, peticion)
                self.assertEqual(devuelto, caso.get("respuesta"))
                if devuelto is not None:
                    for campo, tipo in LEE.get(archivo, {}).items():
                        self.assertIs(type(devuelto.get(campo)), tipo, campo)
            else:
                clase, motivo = esperado
                with self.assertRaises(puente.ErrorPuente) as contexto:
                    _llamar(cliente, archivo, parametros, peticion)
                self.assertIs(type(contexto.exception), clase)
                if motivo is not None:
                    self.assertEqual(contexto.exception.motivo, motivo)
                    # Sin `error`, el puente supone "conflict": se exige que venga.
                    self.assertEqual(caso["respuesta"].get("error"), motivo)

        [(metodo, ruta, cabeceras, enviado)] = core.peticiones
        self.assertEqual(metodo, contrato["metodo"])
        self.assertEqual(ruta, contrato["ruta"].format(**parametros))
        self.assertEqual(cabeceras["Authorization"], f"Bearer {TOKEN}")
        if peticion is None:
            self.assertEqual(enviado, b"")
        else:
            self.assertEqual(json.loads(enviado), peticion)

    def _puente(self, tmp: Path, core: _Core, **relojes) -> puente.Puente:
        """El puente real, con su cliente real y un Orca falso que anota lo que le piden."""
        orca = tmp / "orca"
        orca.write_text(_ORCA_FALSO, encoding="utf-8")
        orca.chmod(0o755)
        entorno = mock.patch.dict(os.environ, {"ORCA_FAKE_DIR": str(tmp)})
        entorno.start()
        self.addCleanup(entorno.stop)
        config = replace(
            _config(tmp, url=core.url, pin=PIN, orca=orca), worktree=str(tmp)
        )
        return puente.Puente(config, salud=SaludFalsa(), **relojes)

    def _llamadas_a_orca(self, tmp: Path) -> list[list[str]]:
        lineas = (tmp / "calls.jsonl").read_text(encoding="utf-8").splitlines()
        return [json.loads(linea) for linea in lineas]

    def test_el_chat_que_se_abre_lleva_el_pedido_y_el_intento(self) -> None:
        caso = _caso("tomar", "hay_encargo")
        cuerpo = json.dumps(caso["respuesta"]).encode("utf-8")
        with tempfile.TemporaryDirectory() as dir_, _Core(caso["estado"], cuerpo) as core:
            tmp = Path(dir_)
            (tmp / "create.json").write_text(
                json.dumps(_respuesta_crear(WID, "sesion-de-ejemplo")), encoding="utf-8"
            )
            self.assertTrue(self._puente(tmp, core).una_vez())
            [crear] = [c for c in self._llamadas_a_orca(tmp) if c[:2] == ["worktree", "create"]]
        prompt = crear[crear.index("--prompt") + 1]
        self.assertIn(f"\n{caso['respuesta']['texto']}\n", prompt)
        self.assertIn(f"Intento: {caso['respuesta']['intento']}\n", prompt)

    def test_la_revision_de_un_espacio_terminado_lo_cierra(self) -> None:
        # Sin `estado`, `intento` o `estado_desde` válidos, el puente no cierra.
        caso = _caso("encargo_estado", "terminado")
        cuerpo = json.dumps(caso["respuesta"]).encode("utf-8")
        with tempfile.TemporaryDirectory() as dir_, _Core(caso["estado"], cuerpo) as core:
            tmp = Path(dir_)
            ahora = time.time()
            (tmp / "agents.json").write_text(
                json.dumps(_agentes([_agente("sesion-de-ejemplo", "done", ahora - 3600)])),
                encoding="utf-8",
            )
            reloj = [0.0]
            p = self._puente(tmp, core, monotonic=lambda: reloj[0])
            estado_mod.anotar_espacio(
                p.config.state_dir, "0a1b2c3d", 1, WID, "sesion-de-ejemplo", None
            )
            p.cierre.cerrar_espacios()
            reloj[0] = p.config.close_idle
            p.cierre.cerrar_espacios()
            llamadas = self._llamadas_a_orca(tmp)
        self.assertEqual(len([c for c in llamadas if c[:2] == ["worktree", "rm"]]), 1)


if __name__ == "__main__":
    unittest.main()
