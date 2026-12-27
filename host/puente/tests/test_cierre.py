"""Pruebas del cierre automático de los chats de encargos terminados."""

from __future__ import annotations

import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))

import cierre  # noqa: E402
import puente  # noqa: E402
import core_cliente  # noqa: E402
import estado as estado_mod  # noqa: E402
import encargo_cli  # noqa: E402

PIN = "sha256/Gp7T3WMVhCsPDTJMqU84s7ZS9vJtaOW2xKz2xTu4SR0="
TOKEN = "a" * 64
WID = "repo::/tmp/encargos::workspace:w1"
WID2 = "repo::/tmp/encargos::workspace:w2"

_ORCA_FALSO = """#!/usr/bin/env python3
import json, os, sys, time
from pathlib import Path
base = Path(os.environ["ORCA_FAKE_DIR"])
argv = sys.argv[1:]
with (base / "calls.jsonl").open("a", encoding="utf-8") as archivo:
    archivo.write(json.dumps(argv) + "\\n")
if len(argv) >= 2 and argv[0] == "worktree" and argv[1] == "create":
    bruto = (base / "create.json").read_text(encoding="utf-8")
    print(bruto)
    if json.loads(bruto).get("ok") is False:
        sys.exit(1)
elif len(argv) >= 2 and argv[0] == "agent" and argv[1] == "list":
    secuencia = base / "agents_seq.json"
    if secuencia.exists():
        pasos = json.loads(secuencia.read_text(encoding="utf-8"))
        cuenta = base / "agents_count"
        n = int(cuenta.read_text(encoding="utf-8")) if cuenta.exists() else 0
        cuenta.write_text(str(n + 1), encoding="utf-8")
        bruto = json.dumps(pasos[min(n, len(pasos) - 1)])
    else:
        bruto = (base / "agents.json").read_text(encoding="utf-8")
    print(bruto)
elif len(argv) >= 2 and argv[0] == "worktree" and argv[1] == "list":
    ruta = base / "worktrees.json"
    if ruta.exists():
        print(ruta.read_text(encoding="utf-8"))
    else:
        print(json.dumps({"ok": True, "result": {"worktrees": [], "truncated": False}}))
elif len(argv) >= 2 and argv[0] == "worktree" and argv[1] == "rm":
    ruta = base / "rm_mode"
    modo = ruta.read_text(encoding="utf-8").strip() if ruta.exists() else "ok"
    if modo == "ok":
        print(json.dumps({"ok": True, "result": {"removed": True}}))
    elif modo == "not_removed":
        print(json.dumps({"ok": True, "result": {"removed": False}}))
    elif modo == "missing":
        print(json.dumps({"ok": False, "error": {"code": "selector_not_found"}}))
        sys.exit(1)
    elif modo == "hang":
        time.sleep(float((base / "rm_sleep").read_text(encoding="utf-8").strip()))
        print(json.dumps({"ok": True, "result": {"removed": True}}))
    else:
        print(json.dumps({"ok": False, "error": {"code": "runtime_error"}}))
        sys.exit(1)
else:
    print(json.dumps({"ok": True, "result": {}}))
"""


class SaludFalsa:
    def comprobar(self) -> tuple[bool, str]:
        return True, ""


class Reloj:
    def __init__(self, inicio: float = 1_000_000.0) -> None:
        self.ahora = inicio

    def __call__(self) -> float:
        return self.ahora

    def avanza(self, segundos: float) -> None:
        self.ahora += segundos


class ClienteFalso:
    def __init__(self) -> None:
        self.encargos: list[dict] = []
        self.reportes: list[dict] = []
        self.estados: dict[str, object] = {}
        self.consultas: list[str] = []
        self.rechazar: dict[str, str] = {}

    def tomar(self):
        return self.encargos.pop(0) if self.encargos else None

    def estado(self, encargo_id: str) -> dict:
        self.consultas.append(encargo_id)
        valor = self.estados.get(encargo_id)
        if callable(valor):
            valor = valor()
        if isinstance(valor, Exception):
            raise valor
        if valor is None:
            raise core_cliente.NoExiste("no lo conozco")
        return dict(valor)

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **extra):
        motivo = self.rechazar.get(estado)
        if motivo is not None:
            raise puente.ReporteRechazado(409, motivo)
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
        self.estados[encargo_id] = {
            "id": encargo_id,
            "estado": estado,
            "intento": intento,
            "estado_desde": time.time(),
        }
        return dict(self.estados[encargo_id])


class ClientePlan(ClienteFalso):
    def __init__(self) -> None:
        super().__init__()
        self.plan: list[object] = []
        self.llamadas: list[dict] = []

    def reportar(self, encargo_id, estado, *, resumen="", intento, orca_session_id=None, **extra):
        self.llamadas.append(
            {
                "id": encargo_id,
                "estado": estado,
                "resumen": resumen,
                "intento": intento,
                "reportante": extra.get("reportante"),
                "dudoso": extra.get("dudoso"),
            }
        )
        accion = self.plan.pop(0) if self.plan else None
        if isinstance(accion, Exception):
            raise accion
        return super().reportar(
            encargo_id,
            estado,
            resumen=resumen,
            intento=intento,
            orca_session_id=orca_session_id,
            **extra,
        )


def _token_file(tmp: Path) -> Path:
    ruta = tmp / "puente-token"
    ruta.write_text(TOKEN + "\n", encoding="utf-8")
    ruta.chmod(0o600)
    return ruta


def _config(
    tmp: Path,
    *,
    orca: Path,
    worktree: str,
    close_idle: float = 600.0,
    close_timeout: float = 10.0,
    launch_timeout: float = 10.0,
) -> puente.Config:
    return puente.Config(
        core_url="https://127.0.0.1:9",
        pin=PIN,
        token_file=_token_file(tmp),
        worktree=worktree,
        state_dir=tmp / "estado",
        orca_bin=str(orca),
        launch_timeout=launch_timeout,
        health_timeout=5,
        close_idle=close_idle,
        close_timeout=close_timeout,
    )


def _respuesta_crear(worktree_id: str, sesion: str, ruta: str | None = None) -> dict:
    espacio = {"id": worktree_id, "isMainWorktree": False}
    if ruta is not None:
        espacio["path"] = ruta
    return {
        "ok": True,
        "result": {
            "worktree": espacio,
            "launch": {
                "outcome": {"kind": "structured", "sessionId": sesion},
                "worktreeId": worktree_id,
                "operationId": "op-1",
            },
        },
    }


def _agente(sesion: str, estado: str, actualizado: float, wid: str = WID) -> dict:
    return {
        "orcaSessionId": sesion,
        "worktreeId": wid,
        "state": estado,
        "updatedAt": int(actualizado * 1000),
    }


def _agentes(filas: list[dict], *, truncated: bool = False) -> dict:
    return {"ok": True, "result": {"agents": filas, "truncated": truncated}}


def _worktrees(ids: list[str]) -> dict:
    return {
        "ok": True,
        "result": {
            "worktrees": [{"id": i} for i in ids],
            "truncated": False,
        },
    }


class BaseCierre(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.base = self.tmp / "orca-fake"
        self.base.mkdir()
        self.orca = self.tmp / "orca"
        self.orca.write_text(_ORCA_FALSO, encoding="utf-8")
        self.orca.chmod(0o755)
        os.environ["ORCA_FAKE_DIR"] = str(self.base)
        self.worktree = str(self.tmp / "encargos")
        Path(self.worktree).mkdir()
        self.state_dir = self.tmp / "estado"
        self.state_dir.mkdir()
        self.wall = Reloj()
        self.mono = Reloj()
        self.cliente = ClienteFalso()
        self._poner_agentes([])

    def tearDown(self) -> None:
        os.environ.pop("ORCA_FAKE_DIR", None)
        self._tmp.cleanup()

    def _poner_create(self, datos: dict) -> None:
        (self.base / "create.json").write_text(json.dumps(datos), encoding="utf-8")

    def _poner_agentes(self, filas: list[dict], *, truncated: bool = False) -> None:
        (self.base / "agents.json").write_text(
            json.dumps(_agentes(filas, truncated=truncated)), encoding="utf-8"
        )

    def _poner_agentes_seq(self, pasos: list[dict]) -> None:
        ruta = self.base / "agents_seq.json"
        ruta.write_text(json.dumps(pasos), encoding="utf-8")
        cuenta = self.base / "agents_count"
        if cuenta.exists():
            cuenta.unlink()

    def _poner_worktrees(self, ids: list[str]) -> None:
        (self.base / "worktrees.json").write_text(
            json.dumps(_worktrees(ids)), encoding="utf-8"
        )

    def _poner_rm(self, modo: str, sleep: float = 5.0) -> None:
        (self.base / "rm_mode").write_text(modo, encoding="utf-8")
        (self.base / "rm_sleep").write_text(str(sleep), encoding="utf-8")

    def _llamadas(self) -> list[list[str]]:
        ruta = self.base / "calls.jsonl"
        if not ruta.exists():
            return []
        return [
            json.loads(linea)
            for linea in ruta.read_text(encoding="utf-8").splitlines()
            if linea.strip()
        ]

    def _cierres(self) -> list[list[str]]:
        return [
            llamada
            for llamada in self._llamadas()
            if len(llamada) >= 2 and llamada[0] == "worktree" and llamada[1] == "rm"
        ]

    def _creaciones(self) -> list[list[str]]:
        return [
            llamada
            for llamada in self._llamadas()
            if len(llamada) >= 2 and llamada[0] == "worktree" and llamada[1] == "create"
        ]

    def _poner_espacio(
        self,
        encargo_id: str,
        *,
        worktree_id: str = WID,
        sesion: str | None = "s1",
        intento: int = 1,
        ruta: object = ...,
        abierto: float | None = None,
        vio_agente: bool = False,
    ) -> None:
        registro = {
            "encargo_id": encargo_id,
            "intento": intento,
            "worktree_id": worktree_id,
            "orca_session_id": sesion,
            "ruta": self.worktree if ruta is ... else ruta,
            "abierto": time.time() - 1000 if abierto is None else abierto,
        }
        if vio_agente:
            registro["vio_agente"] = True
        ruta_archivo = self.state_dir / estado_mod.ESPACIOS
        if ruta_archivo.exists():
            datos = json.loads(ruta_archivo.read_text(encoding="utf-8"))
        else:
            datos = {"espacios": {}}
        datos["espacios"].setdefault(encargo_id, []).append(registro)
        ruta_archivo.write_text(json.dumps(datos), encoding="utf-8")
        ruta_archivo.chmod(0o600)

    def _espacios(self) -> dict:
        ruta = self.state_dir / estado_mod.ESPACIOS
        if not ruta.exists():
            return {}
        return json.loads(ruta.read_text(encoding="utf-8")).get("espacios", {})

    def _poner_estado(
        self,
        encargo_id: str,
        estado: str,
        *,
        intento: int = 1,
        estado_desde: float | None = None,
    ) -> None:
        self.cliente.estados[encargo_id] = {
            "id": encargo_id,
            "estado": estado,
            "intento": intento,
            "estado_desde": (
                self.wall.ahora - 1000.0 if estado_desde is None else estado_desde
            ),
        }

    def _puente(
        self,
        cliente: ClienteFalso | None = None,
        close_idle: float = 600.0,
        close_timeout: float = 10.0,
        launch_timeout: float = 10.0,
        worktree: str | None = None,
    ) -> puente.Puente:
        config = _config(
            self.tmp,
            orca=self.orca,
            worktree=self.worktree if worktree is None else worktree,
            close_idle=close_idle,
            close_timeout=close_timeout,
            launch_timeout=launch_timeout,
        )
        return puente.Puente(
            config,
            cliente=cliente or self.cliente,
            salud=SaludFalsa(),
            clock=self.wall,
            monotonic=self.mono,
        )

    def _observar(self, p: puente.Puente) -> None:
        p.una_vez()

    def _cerrar(self, p: puente.Puente, umbral: float) -> None:
        p.una_vez()
        self.wall.avanza(umbral)
        self.mono.avanza(umbral)
        p.una_vez()


class TestLanzamientoConEspacio(BaseCierre):
    def test_lanza_en_su_espacio_y_guarda_solo_lo_abierto(self) -> None:
        wid = "repo::/tmp/encargos::workspace:4d885ff4"
        copia = str(self.tmp / "copia-del-encargo")
        self._poner_create(_respuesta_crear(wid, "sesion-1", copia))
        self.cliente.encargos = [{"id": "aaaa1111", "texto": "ordena", "intento": 1}]
        self.assertTrue(self._puente().una_vez())
        argv = self._creaciones()[0]
        self.assertEqual(argv[:2], ["worktree", "create"])
        self.assertEqual(argv[argv.index("--repo") + 1], f"path:{self.worktree}")
        self.assertEqual(argv[argv.index("--name") + 1], "encargo-aaaa1111")
        self.assertIn("--no-parent", argv)
        self.assertEqual(argv[argv.index("--setup") + 1], "skip")
        self.assertEqual(argv[argv.index("--agent") + 1], "claude")
        self.assertEqual(argv[argv.index("--surface") + 1], "chat")
        self.assertEqual(self.cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(self.cliente.reportes[-1]["sesion"], "sesion-1")
        registro = self._espacios()["aaaa1111"][0]
        self.assertEqual(registro["worktree_id"], wid)
        self.assertEqual(registro["orca_session_id"], "sesion-1")
        self.assertEqual(registro["intento"], 1)
        self.assertEqual(registro["ruta"], copia)
        self.assertNotIn("estado", registro)
        self.assertNotIn("estado_desde", registro)

    def test_id_del_espacio_desde_launch_worktree_id(self) -> None:
        wid = "repo::/tmp/encargos::workspace:desde-launch"
        respuesta = _respuesta_crear(wid, "sesion-2")
        respuesta["result"]["worktree"].pop("id")
        self._poner_create(respuesta)
        self.cliente.encargos = [{"id": "aaaa1111", "texto": "ordena", "intento": 1}]
        self.assertTrue(self._puente().una_vez())
        self.assertEqual(self._espacios()["aaaa1111"][0]["worktree_id"], wid)

    def test_no_se_cierra_sin_estado_terminal_aunque_pase_el_plazo(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 5000)])
        self._poner_estado("aaaa1111", "trabajando")
        self._poner_espacio("aaaa1111")
        self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])

    def test_guarda_de_la_raiz_no_anota(self) -> None:
        p = self._puente()
        with self.assertLogs("puente", level="WARNING") as capturado:
            p.cierre.anotar_espacio("aaaa1111", 1, f"repo::{self.worktree}", "s1", self.worktree)
        self.assertEqual(self._espacios(), {})
        self.assertIn("raíz", "\n".join(capturado.output))

    def test_dos_intentos_con_dos_espacios_se_conservan(self) -> None:
        estado_mod.anotar_espacio(self.state_dir, "aaaa1111", 1, WID, "s1", "/a")
        estado_mod.anotar_espacio(self.state_dir, "aaaa1111", 2, WID2, "s2", "/b")
        registros = self._espacios()["aaaa1111"]
        self.assertEqual([r["worktree_id"] for r in registros], [WID, WID2])
        self.assertEqual([r["intento"] for r in registros], [1, 2])

    def test_selector_no_encontrado_avisa_de_la_raiz_y_reporta_fallido(self) -> None:
        self._poner_create({"ok": False, "error": {"code": "selector_not_found"}})
        self.cliente.encargos = [{"id": "aaaa1111", "texto": "ordena", "intento": 1}]
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertFalse(self._puente().una_vez())
        texto = "\n".join(capturado.output)
        self.assertIn("no es la raíz registrada en Orca", texto)
        self.assertEqual(self.cliente.reportes[-1]["estado"], "fallido")
        self.assertIn("no se encontró el proyecto", self.cliente.reportes[-1]["resumen"])


class TestCierrePruebaPositiva(BaseCierre):
    def setUp(self) -> None:
        super().setUp()
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")

    def test_listo_cierra_tras_observar_la_inactividad(self) -> None:
        p = self._puente()
        self._cerrar(p, 600)
        cierres = self._cierres()
        self.assertEqual(len(cierres), 1)
        self.assertEqual(
            cierres[0],
            ["worktree", "rm", "--worktree", f"id:{WID}", "--json"],
        )
        self.assertNotIn("--force", cierres[0])
        self.assertEqual(self._espacios(), {})

    def test_listo_no_cierra_antes_del_plazo(self) -> None:
        p = self._puente()
        p.una_vez()
        self.wall.avanza(300)
        self.mono.avanza(300)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_plazo_configurable(self) -> None:
        self._cerrar(self._puente(close_idle=10.0), 10.0)
        self.assertEqual(len(self._cierres()), 1)

    def test_espera_ok_nunca_se_cierra(self) -> None:
        self._poner_estado("aaaa1111", "espera_ok", estado_desde=self.wall.ahora - 3 * 86400)
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3 * 86400)])
        self._cerrar(self._puente(), 3 * 86400)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_fallido_cierra_a_las_24_horas(self) -> None:
        self._poner_estado(
            "aaaa1111", "fallido", estado_desde=self.wall.ahora - 23 * 3600
        )
        p = self._puente()
        p.una_vez()
        self.wall.avanza(12 * 3600)
        self.mono.avanza(12 * 3600)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(12 * 3600)
        self.mono.avanza(12 * 3600)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_cancelado_cierra_con_el_plazo_de_inactividad(self) -> None:
        self._poner_estado("aaaa1111", "cancelado")
        self._cerrar(self._puente(), 600)
        self.assertEqual(len(self._cierres()), 1)

    def test_trabajando_nunca_se_cierra(self) -> None:
        self._poner_estado("aaaa1111", "trabajando")
        self._cerrar(self._puente(), 3 * 86400)
        self.assertEqual(self._cierres(), [])

    def test_agente_no_done_no_se_cierra(self) -> None:
        for estado in ("working", "waiting", "blocked", "starting", "inventado"):
            with self.subTest(estado=estado):
                self._poner_agentes([_agente("s1", estado, self.wall.ahora - 3600)])
                p = self._puente()
                self._cerrar(p, 3600)
                self.assertEqual(self._cierres(), [])

    def test_otro_chat_del_mismo_espacio_working_impide_cerrar(self) -> None:
        self._poner_agentes(
            [
                _agente("s1", "done", self.wall.ahora - 3600),
                _agente("s2", "working", self.wall.ahora - 10),
            ]
        )
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])

    def test_busca_agentes_por_worktree_id_no_por_sesion(self) -> None:
        self._poner_agentes([_agente("otra-sesion", "done", self.wall.ahora - 3600)])
        self._cerrar(self._puente(), 600)
        self.assertEqual(len(self._cierres()), 1)

    def test_todos_los_agentes_cuentan_para_la_ultima_actividad(self) -> None:
        self._poner_agentes(
            [
                _agente("s1", "done", self.wall.ahora - 3600),
                _agente("s2", "done", self.wall.ahora - 100),
            ]
        )
        p = self._puente()
        p.una_vez()
        self.wall.avanza(550)
        self.mono.avanza(550)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(50)
        self.mono.avanza(50)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_la_ultima_actividad_es_la_mas_reciente_y_no_la_mas_vieja(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        p = self._puente()
        p.una_vez()
        self.wall.avanza(300)
        self.mono.avanza(300)
        self._poner_agentes(
            [
                _agente("s1", "done", self.wall.ahora - 3900),
                _agente("s2", "done", self.wall.ahora),
            ]
        )
        p.una_vez()
        self.wall.avanza(300)
        self.mono.avanza(300)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(300)
        self.mono.avanza(300)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_actividad_despues_de_listo_reinicia_el_plazo(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 100)])
        p = self._puente()
        p.una_vez()
        self.wall.avanza(500)
        self.mono.avanza(500)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self._poner_agentes([_agente("s1", "done", self.wall.ahora)])
        p.una_vez()
        self.wall.avanza(599)
        self.mono.avanza(599)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(1)
        self.mono.avanza(1)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_lista_truncada_no_se_cierra(self) -> None:
        self._poner_agentes(
            [_agente("s1", "done", self.wall.ahora - 3600)], truncated=True
        )
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])

    def test_lista_sin_marca_de_no_truncada_no_se_cierra(self) -> None:
        (self.base / "agents.json").write_text(
            json.dumps({"ok": True, "result": {"agents": [_agente("s1", "done", self.wall.ahora - 3600)]}}),
            encoding="utf-8",
        )
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])

    def test_worktree_list_truncada_no_se_acepta_ni_olvida_el_espacio(self) -> None:
        self._poner_agentes([])
        (self.base / "worktrees.json").write_text(
            json.dumps({"ok": True, "result": {"worktrees": [], "truncated": True}}),
            encoding="utf-8",
        )
        p = self._puente()
        p.una_vez()
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_segunda_consulta_con_otra_ultima_actividad_no_cierra(self) -> None:
        inicio = self.wall.ahora
        self._poner_agentes([_agente("s1", "done", inicio - 3600)])
        p = self._puente()
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        self._poner_agentes_seq(
            [
                _agentes([_agente("s1", "done", inicio - 3600)]),
                _agentes([_agente("s1", "done", inicio - 1000)]),
            ]
        )
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_intento_booleano_en_el_registro_no_se_cierra(self) -> None:
        (self.state_dir / estado_mod.ESPACIOS).unlink()
        self._poner_espacio("aaaa1111", intento=True)
        self._poner_estado("aaaa1111", "listo", intento=1)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(3600)
        self.mono.avanza(3600)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_intento_booleano_en_core_no_se_cierra(self) -> None:
        self.cliente.estados["aaaa1111"] = {
            "id": "aaaa1111",
            "estado": "listo",
            "intento": True,
            "estado_desde": self.wall.ahora - 1000,
        }
        p = self._puente()
        p.una_vez()
        self.wall.avanza(3600)
        self.mono.avanza(3600)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_salto_de_reloj_no_adelanta_las_24_horas_sin_agentes(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        (self.state_dir / estado_mod.ESPACIOS).unlink()
        self._poner_espacio("aaaa1111", vio_agente=True)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(2 * 86400)
        self.mono.avanza(1)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.mono.avanza(86399)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_fallo_puntual_de_consulta_conserva_lo_observado(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        p = self._puente()
        p.una_vez()
        self.wall.avanza(300)
        self.mono.avanza(300)
        self.cliente.estados["aaaa1111"] = puente.ErrorPuente("fallo puntual")
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self._poner_estado("aaaa1111", "listo")
        self.wall.avanza(300)
        self.mono.avanza(300)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_fallo_puntual_no_reinicia_las_24_horas_de_fallido(self) -> None:
        self._poner_estado("aaaa1111", "fallido", estado_desde=self.wall.ahora)
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        p = self._puente()
        p.una_vez()
        self.wall.avanza(20 * 3600)
        self.mono.avanza(20 * 3600)
        self.cliente.estados["aaaa1111"] = puente.ErrorPuente("fallo puntual")
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self._poner_estado("aaaa1111", "fallido", estado_desde=self.wall.ahora - 20 * 3600)
        self.wall.avanza(4 * 3600)
        self.mono.avanza(4 * 3600)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_sin_agentes_con_espacio_existente_espera_24_horas(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        (self.state_dir / estado_mod.ESPACIOS).unlink()
        self._poner_espacio("aaaa1111", vio_agente=True)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(86399)
        self.mono.avanza(86399)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(1)
        self.mono.avanza(1)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_ver_un_agente_se_guarda_y_permite_cerrar_sin_agentes_tras_reiniciar(self) -> None:
        p = self._puente()
        p.una_vez()
        self.assertTrue(self._espacios()["aaaa1111"][0]["vio_agente"])
        self._poner_agentes([])
        self._poner_worktrees([WID])
        p2 = self._puente()
        p2.una_vez()
        self.wall.avanza(86399)
        self.mono.avanza(86399)
        p2.una_vez()
        self.assertEqual(self._cierres(), [])
        self.wall.avanza(1)
        self.mono.avanza(1)
        p2.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_sin_agentes_sin_haber_visto_agente_nunca_cierra_y_avisa_una_vez(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        p = self._puente()
        with self.assertLogs("puente", level="WARNING") as capturado:
            p.una_vez()
            self.wall.avanza(2 * 86400)
            self.mono.avanza(2 * 86400)
            p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())
        self.assertEqual(
            1, "\n".join(capturado.output).count("nunca se vio un agente")
        )

    def test_sin_agentes_y_encargo_abierto_no_se_cierra(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        (self.state_dir / estado_mod.ESPACIOS).unlink()
        self._poner_espacio("aaaa1111", vio_agente=True)
        self._poner_estado("aaaa1111", "trabajando", intento=2)
        self._cerrar(self._puente(), 2 * 86400)
        self.assertEqual(self._cierres(), [])

    def test_sin_agentes_y_espacio_inexistente_se_olvida(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([])
        p = self._puente()
        with self.assertLogs("puente", level="WARNING"):
            p.una_vez()
        self.assertIn("aaaa1111", self._espacios())
        p.una_vez()
        self.assertEqual(self._espacios(), {})
        self.assertEqual(self._cierres(), [])

    def test_estado_desconocido_consulta_fallida_o_sin_ruta_no_cierra(self) -> None:
        casos = [
            {"id": "aaaa1111", "estado": "inventado", "intento": 1, "estado_desde": 1.0},
            puente.CoreNoDisponible("no hay ruta"),
            puente.ErrorPuente("Core respondió 500"),
        ]
        for valor in casos:
            with self.subTest(valor=valor):
                self.cliente.estados["aaaa1111"] = valor
                self._cerrar(self._puente(), 3600)
                self.assertEqual(self._cierres(), [])
                self.assertIn("aaaa1111", self._espacios())

    def test_consulta_a_core_maximo_una_por_minuto_y_espacio(self) -> None:
        self._poner_estado("aaaa1111", "trabajando")
        p = self._puente()
        p.una_vez()
        self.assertEqual(len(self.cliente.consultas), 1)
        self.wall.avanza(30)
        self.mono.avanza(30)
        p.una_vez()
        self.assertEqual(len(self.cliente.consultas), 1)
        self.wall.avanza(31)
        self.mono.avanza(31)
        p.una_vez()
        self.assertEqual(len(self.cliente.consultas), 2)

    def test_espacio_de_intento_anterior_se_cierra_si_core_termino(self) -> None:
        self._poner_estado("aaaa1111", "listo", intento=2)
        self._cerrar(self._puente(), 600)
        self.assertEqual(len(self._cierres()), 1)
        self.assertEqual(self._espacios(), {})

    def test_espacio_de_intento_anterior_no_se_cierra_en_espera_ok(self) -> None:
        self._poner_estado("aaaa1111", "espera_ok", intento=2)
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_espacio_de_intento_anterior_no_se_cierra_si_core_trabaja(self) -> None:
        self._poner_estado("aaaa1111", "trabajando", intento=2)
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_no_cierra_la_raiz_aunque_este_anotada(self) -> None:
        (self.state_dir / estado_mod.ESPACIOS).unlink()
        self._poner_espacio(
            "bbbb2222", worktree_id=f"repo::{self.worktree}", ruta=self.worktree
        )
        self._poner_estado("bbbb2222", "listo")
        p = self._puente()
        p.una_vez()
        p.una_vez()
        self.wall.avanza(3600)
        self.mono.avanza(3600)
        p.una_vez()
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("bbbb2222", self._espacios())


class TestFalloYReintento(BaseCierre):
    def setUp(self) -> None:
        super().setUp()
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")

    def test_fallo_de_cierre_no_frena_la_toma_y_se_reintenta(self) -> None:
        self._poner_rm("fail")
        self._poner_create(_respuesta_crear(WID2, "s2", str(self.worktree)))
        self.cliente.encargos = [{"id": "bbbb2222", "texto": "otra cosa", "intento": 1}]
        p = self._puente()
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.una_vez()
        p.una_vez()
        self.assertEqual(self.cliente.reportes[-1]["id"], "bbbb2222")
        self.assertEqual(self.cliente.reportes[-1]["estado"], "trabajando")
        self.assertIn("bbbb2222", self._espacios())
        self.assertEqual(len(self._cierres()), 1)
        self._poner_rm("ok")

    def test_espera_creciente_por_espacio_tras_cada_fallo(self) -> None:
        self._poner_rm("fail")
        p = self._puente()
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)
        self.mono.avanza(29)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)
        self.mono.avanza(1)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 2)

    def test_aviso_repetido_se_registra_una_vez_por_motivo(self) -> None:
        repo = Path(self.worktree)
        self._git(repo, "init", "-q")
        self._git(repo, "config", "user.email", "prueba@example.com")
        self._git(repo, "config", "user.name", "Prueba")
        (repo / "archivo.txt").write_text("hola\n", encoding="utf-8")
        self._git(repo, "add", "archivo.txt")
        self._git(repo, "commit", "-q", "-m", "inicial")
        (repo / "archivo.txt").write_text("cambiado\n", encoding="utf-8")
        p = self._puente()
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        with self.assertLogs("puente", level="WARNING") as capturado:
            p.una_vez()
            self.mono.avanza(1)
            p.una_vez()
        self.assertEqual(
            1, "\n".join(capturado.output).count("cambios sin guardar")
        )

    def test_plazo_corto_propio_y_un_cierre_por_vuelta(self) -> None:
        self._poner_rm("hang", sleep=5.0)
        self._poner_agentes(
            [
                _agente("s1", "done", self.wall.ahora - 3600),
                _agente("s2", "done", self.wall.ahora - 3600, wid=WID2),
            ]
        )
        self._poner_espacio("bbbb2222", worktree_id=WID2)
        self._poner_estado("bbbb2222", "listo")
        p = self._puente(close_timeout=7.0, launch_timeout=5.0)
        ejecutar_real = cierre._ejecutar

        def ejecutar(argumentos, plazo):
            # Se acorta solo el plazo de cierre y solo para `rm`, que aquí se
            # cuelga; las demás llamadas a Orca tienen que alcanzar a terminar.
            if argumentos[1:3] == ["worktree", "rm"] and plazo == 7.0:
                plazo = 0.2
            return ejecutar_real(argumentos, plazo)

        with mock.patch.object(cierre, "_ejecutar", ejecutar):
            p.una_vez()
            p.una_vez()
            self.wall.avanza(600)
            self.mono.avanza(600)
            inicio = time.monotonic()
            p.una_vez()
            self.assertLess(time.monotonic() - inicio, 1.5)
            self.assertEqual(len(self._cierres()), 1)
            self.mono.avanza(1)
            inicio = time.monotonic()
            p.una_vez()
            self.assertLess(time.monotonic() - inicio, 1.5)
            self.assertEqual(len(self._cierres()), 2)

    def test_reinicio_del_puente_conserva_el_cierre_pendiente(self) -> None:
        self._poner_rm("fail")
        p = self._puente()
        self._cerrar(p, 600)
        self.assertIn("aaaa1111", self._espacios())
        self._poner_rm("ok")
        self._cerrar(self._puente(), 600)
        self.assertNotIn("aaaa1111", self._espacios())

    def test_espacio_inexistente_cuenta_como_cerrado(self) -> None:
        self._poner_rm("missing")
        self._cerrar(self._puente(), 600)
        self.assertEqual(self._espacios(), {})
        self.assertEqual(len(self._cierres()), 1)

    def test_removed_falso_no_cierra(self) -> None:
        self._poner_rm("not_removed")
        self._cerrar(self._puente(), 600)
        self.assertIn("aaaa1111", self._espacios())
        self.assertEqual(len(self._cierres()), 1)

    def test_si_orca_no_responde_no_cierra_ni_pierde_la_constancia(self) -> None:
        (self.base / "agents.json").write_text("esto no es json", encoding="utf-8")
        self._cerrar(self._puente(), 3600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_una_excepcion_en_el_cierre_no_frena_la_toma(self) -> None:
        self._poner_agentes([])
        self._poner_rm("ok")
        self._poner_create(_respuesta_crear(WID2, "s2", str(self.worktree)))
        self.cliente.encargos = [{"id": "bbbb2222", "texto": "otra cosa", "intento": 1}]
        p = self._puente()
        p.cierre.cerrar_espacios = lambda: (_ for _ in ()).throw(RuntimeError("explota"))
        with self.assertLogs("puente", level="WARNING"):
            p.una_vez()
        self.assertEqual(self.cliente.reportes[-1]["id"], "bbbb2222")
        self.assertEqual(self.cliente.reportes[-1]["estado"], "trabajando")

    def test_espacios_ilegible_se_aparta_y_se_sigue_anotando(self) -> None:
        ruta = self.state_dir / estado_mod.ESPACIOS
        ruta.write_text("{roto", encoding="utf-8")
        self._poner_agentes([])
        self._poner_rm("ok")
        self._poner_create(_respuesta_crear(WID2, "s2", str(self.worktree)))
        self.cliente.encargos = [{"id": "bbbb2222", "texto": "otra cosa", "intento": 1}]
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._puente().una_vez()
        apartados = list(self.state_dir.glob(estado_mod.ESPACIOS + ".ilegible-*"))
        self.assertEqual(len(apartados), 1)
        self.assertEqual(apartados[0].read_text(encoding="utf-8"), "{roto")
        self.assertEqual(apartados[0].stat().st_mode & 0o777, 0o600)
        self.assertIn("ilegible", "\n".join(capturado.output))
        self.assertIn("bbbb2222", self._espacios())

    def _git(self, repo: Path, *args: str) -> None:
        subprocess.run(
            ["git", "-C", str(repo), *args],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )


class TestRepoGit(BaseCierre):
    def _git(self, repo: Path, *args: str) -> None:
        subprocess.run(
            ["git", "-C", str(repo), *args],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

    def _repo(self, carpeta: Path | None = None) -> Path:
        repo = Path(self.worktree) if carpeta is None else carpeta
        repo.mkdir(parents=True, exist_ok=True)
        self._git(repo, "init", "-q")
        self._git(repo, "config", "user.email", "prueba@example.com")
        self._git(repo, "config", "user.name", "Prueba")
        (repo / "archivo.txt").write_text("hola\n", encoding="utf-8")
        self._git(repo, "add", "archivo.txt")
        self._git(repo, "commit", "-q", "-m", "inicial")
        return repo

    def _preparar(self, ruta: object, *, estado: str = "listo") -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        self._poner_estado("aaaa1111", estado)
        self._poner_espacio("aaaa1111", ruta=ruta)

    def test_revisa_git_en_la_copia_del_espacio_no_en_la_carpeta_configurada(self) -> None:
        configurada = Path(self.worktree)
        copia = self.tmp / "copia"
        self._repo(copia)
        (copia / "archivo.txt").write_text("cambiado\n", encoding="utf-8")
        self._preparar(str(copia))
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(worktree=str(configurada)), 600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("cambios sin guardar", "\n".join(capturado.output))

    def test_carpeta_configurada_sucia_no_impide_cerrar_la_copia_limpia(self) -> None:
        configurada = self._repo(Path(self.worktree))
        (configurada / "archivo.txt").write_text("cambiado\n", encoding="utf-8")
        copia = self._repo(self.tmp / "copia")
        remoto = self.tmp / "remoto-copia.git"
        subprocess.run(
            ["git", "init", "-q", "--bare", str(remoto)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        self._git(copia, "remote", "add", "origin", str(remoto))
        self._git(copia, "push", "-q", "-u", "origin", "HEAD:main")
        self._preparar(str(copia))
        self._cerrar(self._puente(worktree=str(configurada)), 600)
        self.assertEqual(len(self._cierres()), 1)

    def test_repo_git_con_cambios_sin_guardar_no_se_cierra(self) -> None:
        repo = self._repo()
        (repo / "archivo.txt").write_text("cambiado\n", encoding="utf-8")
        self._preparar(str(repo))
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("cambios sin guardar", "\n".join(capturado.output))
        self.assertIn("aaaa1111", self._espacios())

    def test_repo_git_con_commits_sin_subir_no_se_cierra(self) -> None:
        repo = self._repo()
        self._preparar(str(repo))
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("commits sin subir", "\n".join(capturado.output))

    def test_head_suelto_con_commits_fuera_de_todo_remoto_no_se_cierra(self) -> None:
        repo = self._repo()
        remoto = self.tmp / "remoto.git"
        subprocess.run(
            ["git", "init", "-q", "--bare", str(remoto)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        self._git(repo, "remote", "add", "origin", str(remoto))
        self._git(repo, "push", "-q", "-u", "origin", "HEAD:main")
        self._git(repo, "checkout", "-q", "--detach")
        (repo / "archivo.txt").write_text("nuevo\n", encoding="utf-8")
        self._git(repo, "add", "archivo.txt")
        self._git(repo, "commit", "-q", "-m", "suelto")
        self._preparar(str(repo))
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("commits sin subir", "\n".join(capturado.output))

    def test_repo_git_limpio_y_al_dia_si_se_cierra(self) -> None:
        repo = self._repo()
        remoto = self.tmp / "remoto.git"
        subprocess.run(
            ["git", "init", "-q", "--bare", str(remoto)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        self._git(repo, "remote", "add", "origin", str(remoto))
        self._git(repo, "push", "-q", "-u", "origin", "HEAD:main")
        self._preparar(str(repo))
        self._cerrar(self._puente(), 600)
        self.assertEqual(len(self._cierres()), 1)

    def test_ruta_desconocida_en_un_repo_git_no_se_cierra(self) -> None:
        repo = self._repo()
        self._preparar(None)
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(worktree=str(repo)), 600)
        self.assertEqual(self._cierres(), [])
        self.assertIn("no se conoce la ruta", "\n".join(capturado.output))

    def _remoto(self, repo: Path) -> None:
        remoto = self.tmp / f"remoto-{repo.name}.git"
        subprocess.run(
            ["git", "init", "-q", "--bare", str(remoto)],
            check=True,
            stdout=subprocess.DEVNULL,
        )
        self._git(repo, "remote", "add", "origin", str(remoto))
        self._git(repo, "push", "-q", "-u", "origin", "HEAD:main")

    def _git_falso(self, script: str) -> Path:
        falso = self.tmp / "git-falso"
        falso.mkdir(exist_ok=True)
        git = falso / "git"
        git.write_text("#!/usr/bin/env python3\n" + script, encoding="utf-8")
        git.chmod(0o755)
        return falso

    def _cerrar_con_git_falso(self, repo: Path, script: str) -> tuple[list[list[str]], str]:
        falso = self._git_falso(script)
        viejo = os.environ.get("PATH", "")
        os.environ["PATH"] = f"{falso}:{viejo}"
        try:
            self._preparar(str(repo))
            with self.assertLogs("puente", level="WARNING") as capturado:
                self._cerrar(self._puente(), 600)
        finally:
            os.environ["PATH"] = viejo
        return self._cierres(), "\n".join(capturado.output)

    def test_repo_git_con_archivo_ignorado_no_se_cierra_ni_se_borra(self) -> None:
        repo = self._repo()
        (repo / ".gitignore").write_text("salida/\n", encoding="utf-8")
        self._git(repo, "add", ".gitignore")
        self._git(repo, "commit", "-q", "-m", "ignorar salida")
        self._remoto(repo)
        (repo / "salida").mkdir()
        (repo / "salida" / "informe.pdf").write_text("datos\n", encoding="utf-8")
        self._preparar(str(repo))
        with self.assertLogs("puente", level="WARNING") as capturado:
            self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertTrue((repo / "salida" / "informe.pdf").exists())
        self.assertIn("cambios sin guardar", "\n".join(capturado.output))
        self.assertIn("aaaa1111", self._espacios())

    def test_repo_git_con_repo_anidado_ignorado_no_se_cierra(self) -> None:
        repo = self._repo()
        (repo / ".gitignore").write_text("vendor/\n", encoding="utf-8")
        self._git(repo, "add", ".gitignore")
        self._git(repo, "commit", "-q", "-m", "ignorar vendor")
        self._remoto(repo)
        anidado = repo / "vendor" / "inner"
        anidado.mkdir(parents=True)
        self._git(anidado, "init", "-q")
        self._git(anidado, "config", "user.email", "prueba@example.com")
        self._git(anidado, "config", "user.name", "Prueba")
        (anidado / "aporte.txt").write_text("hola\n", encoding="utf-8")
        self._git(anidado, "add", "aporte.txt")
        self._git(anidado, "commit", "-q", "-m", "propio")
        self._preparar(str(repo))
        self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertTrue((anidado / "aporte.txt").exists())

    def test_repo_git_con_show_untracked_files_no_no_se_cierra(self) -> None:
        repo = self._repo()
        self._remoto(repo)
        self._git(repo, "config", "status.showUntrackedFiles", "no")
        (repo / "nuevo.txt").write_text("nuevo\n", encoding="utf-8")
        self._preparar(str(repo))
        self._cerrar(self._puente(), 600)
        self.assertEqual(self._cierres(), [])
        self.assertTrue((repo / "nuevo.txt").exists())

    def test_git_que_responde_con_error_no_se_cierra(self) -> None:
        repo = self.tmp / "roto"
        (repo / ".git").mkdir(parents=True)
        cierres, log = self._cerrar_con_git_falso(
            repo, "import sys\nsys.exit(1)\n"
        )
        self.assertEqual(cierres, [])
        self.assertIn("no se pudo comprobar el estado de git", log)

    def test_git_rev_parse_con_error_no_se_cierra(self) -> None:
        repo = self.tmp / "roto"
        (repo / ".git").mkdir(parents=True)
        script = (
            "import sys\n"
            "argv = sys.argv[1:]\n"
            "if 'status' in argv:\n"
            "    sys.exit(0)\n"
            "if 'rev-parse' in argv:\n"
            "    sys.stderr.write('error\\n')\n"
            "    sys.exit(1)\n"
            "sys.exit(0)\n"
        )
        cierres, log = self._cerrar_con_git_falso(repo, script)
        self.assertEqual(cierres, [])
        self.assertIn("no se pudo comprobar el estado de git", log)

    def test_git_rev_list_con_error_no_se_cierra(self) -> None:
        repo = self.tmp / "roto"
        (repo / ".git").mkdir(parents=True)
        script = (
            "import sys\n"
            "argv = sys.argv[1:]\n"
            "if 'status' in argv:\n"
            "    sys.exit(0)\n"
            "if 'rev-parse' in argv:\n"
            "    print('abc123')\n"
            "    sys.exit(0)\n"
            "if 'rev-list' in argv:\n"
            "    sys.stderr.write('error\\n')\n"
            "    sys.exit(1)\n"
            "sys.exit(0)\n"
        )
        cierres, log = self._cerrar_con_git_falso(repo, script)
        self.assertEqual(cierres, [])
        self.assertIn("no se pudo comprobar el estado de git", log)

class TestAgentesJustoAntesDeRm(BaseCierre):
    def test_se_vuelve_a_consultar_agentes_justo_antes_de_rm(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")
        p = self._puente()
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        self._poner_agentes_seq(
            [
                _agentes([_agente("s1", "done", self.wall.ahora - 3600)]),
                _agentes([_agente("s1", "working", self.wall.ahora)]),
            ]
        )
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_sin_filas_la_lista_justo_antes_de_rm_tambien_cuenta(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111", vio_agente=True)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(86400)
        self.mono.avanza(86400)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)

    def test_sin_filas_y_segunda_consulta_con_agente_no_se_cierra(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111", vio_agente=True)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(86400)
        self.mono.avanza(86400)
        self._poner_agentes_seq(
            [
                _agentes([]),
                _agentes([_agente("s1", "working", self.wall.ahora)]),
            ]
        )
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_sin_filas_y_segunda_consulta_con_error_no_se_cierra(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([WID])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111", vio_agente=True)
        p = self._puente()
        p.una_vez()
        self.wall.avanza(86400)
        self.mono.avanza(86400)
        self._poner_agentes_seq(
            [
                _agentes([]),
                _agentes([], truncated=True),
            ]
        )
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())


class TestEncargoNoExiste(BaseCierre):
    def _sin_encargo(self) -> None:
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")
        self.cliente.estados["aaaa1111"] = core_cliente.NoExiste("no lo conozco")

    def test_no_existe_y_espacio_inexistente_se_olvida(self) -> None:
        self._poner_agentes([])
        self._poner_worktrees([])
        self._sin_encargo()
        p = self._puente()
        with self.assertLogs("puente", level="WARNING"):
            p.una_vez()
        self.assertIn("aaaa1111", self._espacios())
        self.wall.avanza(30)
        self.mono.avanza(30)
        p.una_vez()
        self.assertEqual(self._espacios(), {})
        self.assertEqual(self._cierres(), [])

    def test_no_existe_y_espacio_vivo_no_cierra_avisa_una_vez_y_espera_creciente(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 3600)])
        self._poner_worktrees([WID])
        self._sin_encargo()
        p = self._puente()
        with self.assertLogs("puente", level="WARNING") as capturado:
            p.una_vez()
            self.assertEqual(len(self.cliente.consultas), 1)
            self.wall.avanza(15)
            self.mono.avanza(15)
            p.una_vez()
            self.assertEqual(len(self.cliente.consultas), 1)
            self.wall.avanza(15)
            self.mono.avanza(15)
            p.una_vez()
            self.assertEqual(len(self.cliente.consultas), 2)
            self.wall.avanza(59)
            self.mono.avanza(59)
            p.una_vez()
            self.assertEqual(len(self.cliente.consultas), 2)
            self.wall.avanza(1)
            self.mono.avanza(1)
            p.una_vez()
            self.assertEqual(len(self.cliente.consultas), 3)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())
        self.assertEqual(
            1, "\n".join(capturado.output).count("no conoce el encargo")
        )

    def test_no_existe_con_worktree_list_truncada_no_olvida(self) -> None:
        self._poner_agentes([])
        (self.base / "worktrees.json").write_text(
            json.dumps({"ok": True, "result": {"worktrees": [], "truncated": True}}),
            encoding="utf-8",
        )
        self._sin_encargo()
        p = self._puente()
        p.una_vez()
        self.assertIn("aaaa1111", self._espacios())
        self.assertEqual(self._cierres(), [])


class TestReloj(BaseCierre):
    def test_salto_hacia_adelante_no_adelanta_el_cierre(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")
        p = self._puente()
        p.una_vez()
        self.wall.avanza(3600)
        self.mono.avanza(1)
        p.una_vez()
        self.assertEqual(self._cierres(), [])
        self.mono.avanza(599)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)


class TestCompatibilidadYMarcas(BaseCierre):
    def _config_toml(self, extra: str = "") -> Path:
        ruta = self.tmp / "config.toml"
        ruta.write_text(
            f"""
[core]
url = "https://127.0.0.1:8443"
pin = "{PIN}"
token_file = "{_token_file(self.tmp)}"

[orca]
binary = "{self.orca}"
worktree = "{self.worktree}"

[puente]
state_dir = "{self.state_dir}"
{extra}
""",
            encoding="utf-8",
        )
        return ruta

    def setUp(self) -> None:
        super().setUp()
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_estado("aaaa1111", "listo")
        self._poner_espacio("aaaa1111")

    def test_config_antigua_sigue_funcionando_con_10_minutos_por_defecto(self) -> None:
        config = puente.load_config(self._config_toml())
        self.assertEqual(config.close_idle, 600.0)
        self.assertEqual(config.close_timeout, 10.0)

    def test_close_idle_y_close_timeout_se_validan(self) -> None:
        config = puente.load_config(self._config_toml("close_idle_seconds = 12.5"))
        self.assertEqual(config.close_idle, 12.5)
        for valor in ("inf", "nan", "0", "-5", "999999"):
            with self.subTest(valor=valor):
                with self.assertRaises(puente.ErrorPuente):
                    puente.load_config(self._config_toml(f"close_idle_seconds = {valor}"))
                with self.assertRaises(puente.ErrorPuente):
                    puente.load_config(
                        self._config_toml(f"close_timeout_seconds = {valor}")
                    )

    def test_encargo_abierto_antiguo_no_se_rompe_ni_se_cierra(self) -> None:
        self._poner_agentes([])
        (self.state_dir / "abiertos.json").write_text(
            json.dumps(
                {
                    "bbbb2222": {
                        "estado": "abierto",
                        "intento": 1,
                        "orca_session_id": "s1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        self.cliente.encargos = [{"id": "bbbb2222", "texto": "sigue", "intento": 2}]
        self.assertTrue(self._puente().una_vez())
        self.assertEqual(self._creaciones(), [])
        self.assertEqual(self.cliente.reportes[-1]["estado"], "trabajando")
        self.assertEqual(self.cliente.reportes[-1]["intento"], 2)

    def test_intento_repetido_no_abre_otro_chat_ni_toca_el_espacio(self) -> None:
        (self.state_dir / "abiertos.json").write_text(
            json.dumps(
                {
                    "aaaa1111": {
                        "estado": "abierto",
                        "intento": 1,
                        "orca_session_id": "s1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        self.cliente.reportes.clear()
        self.cliente.encargos = [{"id": "aaaa1111", "texto": "sigue", "intento": 2}]
        self._puente().una_vez()
        self.assertEqual(self._creaciones(), [])
        self.assertEqual(self._cierres(), [])
        registro = self._espacios()["aaaa1111"][0]
        self.assertEqual(registro["worktree_id"], WID)
        self.assertEqual(self.cliente.reportes[-1]["estado"], "trabajando")

    def test_cola_409_por_intento_anterior_no_cancela_ni_cierra(self) -> None:
        puente.encolar_reporte(
            self.state_dir,
            {"id": "aaaa1111", "estado": "espera_ok", "resumen": "pregunta", "intento": 1},
        )
        self.cliente.rechazar["espera_ok"] = "intento_anterior"
        p = self._puente()
        with self.assertLogs("puente", level="WARNING") as capturado:
            p._entregar_pendientes()
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertIn("intento_anterior", "\n".join(capturado.output))
        registro = self._espacios()["aaaa1111"][0]
        self.assertEqual(
            set(registro), {"encargo_id", "intento", "worktree_id", "orca_session_id", "ruta", "abierto"}
        )
        self._cerrar(p, 600)
        self.assertEqual(len(self._cierres()), 1)

    def test_recuperar_409_por_intento_anterior_no_pierde_el_espacio(self) -> None:
        (self.state_dir / "lanzamiento.json").write_text(
            json.dumps(
                {
                    "phase": "reportando",
                    "encargo_id": "aaaa1111",
                    "intento": 2,
                    "orca_session_id": "s1",
                }
            ),
            encoding="utf-8",
        )
        self.cliente.rechazar["trabajando"] = "intento_anterior"
        p = self._puente()
        with self.assertLogs("puente", level="WARNING") as capturado:
            self.assertTrue(p.recuperar())
        self.assertFalse((self.state_dir / "lanzamiento.json").exists())
        self.assertIn("intento_anterior", "\n".join(capturado.output))
        abiertos = json.loads((self.state_dir / "abiertos.json").read_text(encoding="utf-8"))
        self.assertEqual(abiertos["aaaa1111"]["estado"], "abierto")
        self.assertIn("aaaa1111", self._espacios())

    def test_cli_409_por_intento_anterior_guarda_en_cola_y_sale_cero(self) -> None:
        config = _config(self.tmp, orca=self.orca, worktree=self.worktree)
        self.cliente.rechazar["listo"] = "intento_anterior"
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
            codigo = encargo_cli._enviar_o_guardar(self.cliente, config, reporte, 1)
        self.assertEqual(codigo, 0)
        self.assertIn("quedó pendiente", salida.getvalue())
        self.assertNotIn("para de trabajar", salida.getvalue())
        self.assertEqual(puente.leer_reportes(self.state_dir), [reporte])

    def test_cli_directo_sin_cola_409_por_intento_anterior_guarda_en_cola(self) -> None:
        self.cliente.rechazar["listo"] = "intento_anterior"
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
            codigo = encargo_cli._directo_sin_cola(
                self.cliente, self._puente().config, reporte, 1, "disco lleno"
            )
        self.assertEqual(codigo, 0)
        self.assertIn("quedó pendiente", salida.getvalue())
        self.assertNotIn("para de trabajar", salida.getvalue())
        self.assertEqual(puente.leer_reportes(self.state_dir), [reporte])

    def test_cli_directo_sin_cola_409_por_intento_anterior_sin_cola_sale_uno(self) -> None:
        self.cliente.rechazar["listo"] = "intento_anterior"
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida), contextlib.redirect_stdout(salida):
            with mock.patch.object(
                puente, "encolar_reporte", side_effect=core_cliente.NoSePudoGuardar("lleno")
            ):
                codigo = encargo_cli._directo_sin_cola(
                    self.cliente, self._puente().config, reporte, 1, "disco lleno"
                )
        self.assertEqual(codigo, 1)
        self.assertIn("NO quedó guardado", salida.getvalue())

    def test_cli_directo_sin_cola_409_de_estado_cerrado(self) -> None:
        self.cliente.rechazar["listo"] = "conflict"
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida):
            codigo = encargo_cli._directo_sin_cola(
                self.cliente, self._puente().config, reporte, 1, "disco lleno"
            )
        self.assertEqual(codigo, 3)
        self.assertIn("para de trabajar", salida.getvalue())

    def test_cli_409_de_estado_cerrado_si_pide_parar(self) -> None:
        config = _config(self.tmp, orca=self.orca, worktree=self.worktree)
        self.cliente.rechazar["listo"] = "conflict"
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        salida = io.StringIO()
        with contextlib.redirect_stderr(salida):
            codigo = encargo_cli._enviar_o_guardar(self.cliente, config, reporte, 1)
        self.assertEqual(codigo, 3)
        self.assertIn("para de trabajar", salida.getvalue())

    def test_cli_no_toca_el_archivo_de_espacios_al_reportar(self) -> None:
        antes = json.dumps(self._espacios(), sort_keys=True)
        config = _config(self.tmp, orca=self.orca, worktree=self.worktree)
        reporte = {
            "id": "aaaa1111",
            "estado": "listo",
            "resumen": "hecho",
            "intento": 1,
            "reportante": "chat",
        }
        codigo = encargo_cli._enviar_o_guardar(self.cliente, config, reporte, 1)
        self.assertEqual(codigo, 0)
        self.assertEqual(json.dumps(self._espacios(), sort_keys=True), antes)

    def test_reentrega_actualiza_el_espacio_aunque_el_reporte_falle(self) -> None:
        (self.state_dir / "abiertos.json").write_text(
            json.dumps(
                {
                    "aaaa1111": {
                        "estado": "abierto",
                        "intento": 1,
                        "orca_session_id": "s1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )
        self.cliente.rechazar["trabajando"] = "conflict"
        self.cliente.encargos = [{"id": "aaaa1111", "texto": "sigue", "intento": 2}]
        with self.assertLogs("puente", level="WARNING"):
            self._puente().una_vez()
        registro = self._espacios()["aaaa1111"][0]
        self.assertEqual(registro["intento"], 2)
        self.assertEqual(self._creaciones(), [])

    def test_olvidar_un_espacio_conserva_los_otros_intentos_del_encargo(self) -> None:
        estado_mod.anotar_espacio(self.state_dir, "bbbb2222", 1, WID, "s1", "/a")
        estado_mod.anotar_espacio(self.state_dir, "bbbb2222", 2, WID2, "s2", "/b")
        estado_mod.olvidar_espacio(self.state_dir, "bbbb2222", WID)
        registros = self._espacios()["bbbb2222"]
        self.assertEqual([r["worktree_id"] for r in registros], [WID2])

    def test_listo_que_llega_antes_de_anotar_igual_se_cierra(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_estado("aaaa1111", "listo")
        # El chat reportó listo antes de que volviera la creación del espacio.
        self.cliente.rechazar["trabajando"] = "conflict"
        self._poner_create(_respuesta_crear(WID2, "s2", self.worktree))
        self.cliente.encargos = [{"id": "bbbb2222", "texto": "ordena", "intento": 1}]
        self._poner_estado("bbbb2222", "listo")
        p = self._puente()
        self.assertFalse(p.una_vez())
        self.assertIn("bbbb2222", self._espacios())
        p.una_vez()
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.una_vez()
        self.assertEqual(len(self._cierres()), 1)


class TestReentregaCola(BaseCierre):
    def _estado_en(self, cliente: ClientePlan, estado: str, intento: int) -> None:
        cliente.estados["aaaa1111"] = {
            "id": "aaaa1111",
            "estado": estado,
            "intento": intento,
            "estado_desde": self.wall.ahora - 1000,
        }

    def _limpiar_archivos(self) -> None:
        (self.base / "calls.jsonl").unlink(missing_ok=True)
        for nombre in (
            estado_mod.ESPACIOS,
            estado_mod.ESPACIOS_LOCK,
            estado_mod.REPORTES,
            estado_mod.RECHAZADOS,
            puente.HISTORIAL,
        ):
            ruta = self.state_dir / nombre
            if ruta.exists() and ruta.is_file():
                ruta.unlink()
        for ruta in self.state_dir.glob(estado_mod.REPORTES + ".ilegible-*"):
            ruta.unlink()

    def _poner_abiertos(self, intento: int = 1, estado: str = "abierto") -> None:
        (self.state_dir / puente.HISTORIAL).write_text(
            json.dumps(
                {
                    "aaaa1111": {
                        "estado": estado,
                        "intento": intento,
                        "orca_session_id": "s1",
                        "cuando": time.time(),
                    }
                }
            ),
            encoding="utf-8",
        )

    def _reporte(self, estado: str, intento: int = 1) -> dict:
        return {
            "id": "aaaa1111",
            "estado": estado,
            "resumen": "texto",
            "intento": intento,
            "reportante": "chat",
        }

    def test_b1_rescata_cualquier_estado_en_orden_y_con_reportante_chat(self) -> None:
        for estado in ("trabajando", "espera_ok", "listo", "fallido"):
            with self.subTest(estado=estado):
                self._limpiar_archivos()
                self._poner_espacio("aaaa1111", intento=2)
                cliente = ClientePlan()
                self._estado_en(cliente, "trabajando", 2)
                cliente.plan = [
                    puente.ReporteRechazado(409, "intento_anterior"),
                    None,
                ]
                puente.encolar_reporte(self.state_dir, self._reporte(estado, 1))
                p = self._puente(cliente)
                p._entregar_pendientes()
                self.assertEqual(
                    [(l["estado"], l["intento"]) for l in cliente.llamadas],
                    [(estado, 1), (estado, 2)],
                )
                self.assertEqual(
                    {l["reportante"] for l in cliente.llamadas}, {"chat"}
                )
                self.assertEqual(puente.leer_reportes(self.state_dir), [])
                self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
                self.assertEqual(cliente.estados["aaaa1111"]["estado"], estado)
                self.assertEqual(cliente.estados["aaaa1111"]["intento"], 2)

    def test_b1_conserva_el_orden_de_varios_reportes_rescatados(self) -> None:
        self._poner_espacio("aaaa1111", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(
            [(l["estado"], l["intento"]) for l in cliente.llamadas],
            [("espera_ok", 1), ("espera_ok", 2), ("listo", 1), ("listo", 2)],
        )
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(cliente.estados["aaaa1111"]["estado"], "listo")

    def test_b2_con_espacio_viejo_y_core_tomado_o_en_espera_conserva_el_reporte(self) -> None:
        for estado in ("tomado", "en_espera"):
            with self.subTest(estado=estado):
                self._limpiar_archivos()
                self._poner_espacio("aaaa1111", intento=1)
                self._poner_abiertos(1)
                cliente = ClientePlan()
                self._estado_en(cliente, estado, 2)
                cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
                puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
                p = self._puente(cliente)
                p._entregar_pendientes()
                self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
                self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
                self.assertEqual(len(cliente.llamadas), 1)

    def test_sin_poder_confirmar_el_intento_conserva_el_reporte(self) -> None:
        self._poner_espacio("aaaa1111", intento=1)
        cliente = ClientePlan()
        cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
        cliente.estados["aaaa1111"] = puente.ErrorPuente("consulta caída")
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
        self.assertEqual(len(cliente.llamadas), 1)

    def test_no_rescata_sin_registro_del_intento_vigente(self) -> None:
        self._poner_espacio("aaaa1111", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 3)
        cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 1)
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(len(estado_mod.leer_rechazados(self.state_dir)), 1)

    def test_segunda_entrega_rechazada_se_archiva(self) -> None:
        self._poner_espacio("aaaa1111", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.ReporteRechazado(409, "conflict"),
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 2)
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(len(estado_mod.leer_rechazados(self.state_dir)), 1)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir)[0]["codigo"], 409)

    def test_segunda_entrega_con_core_caido_conserva_el_reporte(self) -> None:
        self._poner_espacio("aaaa1111", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.CoreNoDisponible("se cayó"),
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])

    def test_segunda_entrega_con_503_conserva_y_bloquea_el_mismo_encargo(self) -> None:
        self._poner_espacio("aaaa1111", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.ErrorPuente("Core respondió 503 al reportar"),
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 2)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
        self.assertEqual(len(cliente.llamadas), 2)

    def test_m3_sin_espacio_abiertos_confirma_el_mismo_chat(self) -> None:
        self._poner_abiertos(2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(
            [(l["estado"], l["intento"]) for l in cliente.llamadas],
            [("espera_ok", 1), ("espera_ok", 2)],
        )
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(cliente.estados["aaaa1111"]["estado"], "espera_ok")

    def test_espacio_viejo_con_core_terminado_rescata_si_el_chat_sigue_abierto(self) -> None:
        self._poner_espacio("aaaa1111", intento=1)
        self._poner_abiertos(1)
        cliente = ClientePlan()
        self._estado_en(cliente, "fallido", 3)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(
            [(l["estado"], l["intento"]) for l in cliente.llamadas],
            [("listo", 1), ("listo", 3)],
        )
        self.assertEqual(cliente.estados["aaaa1111"]["estado"], "listo")

    def test_b2_no_cierra_espacio_de_intento_anterior_con_core_activo(self) -> None:
        for estado in ("tomado", "en_espera", "trabajando"):
            with self.subTest(estado=estado):
                self._limpiar_archivos()
                self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
                self._poner_espacio("aaaa1111", intento=1)
                self._poner_estado("aaaa1111", estado, intento=2)
                p = self._puente()
                self._cerrar(p, 600)
                self.assertEqual(self._cierres(), [])
                self.assertIn("aaaa1111", self._espacios())

    def test_no_cierra_chat_con_reporte_suyo_en_la_cola(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_espacio("aaaa1111", intento=1)
        self._poner_estado("aaaa1111", "listo", intento=1)
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_fallo_o_lista_truncada_de_agentes_no_cierra_ni_reinicia_el_plazo(self) -> None:
        for modo in ("error", "truncated"):
            with self.subTest(modo=modo):
                self._limpiar_archivos()
                self._poner_espacio("aaaa1111", intento=1)
                self._poner_estado("aaaa1111", "listo", intento=1)
                actualizado = self.wall.ahora - 3600
                self._poner_agentes([_agente("s1", "done", actualizado)])
                p = self._puente()
                p.una_vez()
                self.wall.avanza(300)
                self.mono.avanza(300)
                if modo == "error":
                    (self.base / "agents.json").write_text(
                        json.dumps({"ok": False}), encoding="utf-8"
                    )
                else:
                    self._poner_agentes(
                        [_agente("s1", "done", actualizado)], truncated=True
                    )
                with self.assertLogs("puente", level="WARNING"):
                    p.una_vez()
                self.assertEqual(self._cierres(), [])
                self._poner_agentes([_agente("s1", "done", actualizado)])
                self.wall.avanza(300)
                self.mono.avanza(300)
                p.una_vez()
                self.assertEqual(len(self._cierres()), 1)

    def test_vio_agente_se_marca_con_agente_no_done_y_solo_en_su_espacio(self) -> None:
        self._poner_estado("aaaa1111", "listo", intento=1)
        self._poner_espacio("aaaa1111", worktree_id=WID, sesion="s1")
        self._poner_espacio("aaaa1111", worktree_id=WID2, sesion="s2")
        self._poner_agentes([_agente("s1", "working", self.wall.ahora - 1000, WID)])
        p = self._puente()
        p.cierre._revisar_espacio("aaaa1111", self._espacios()["aaaa1111"][0])
        registros = self._espacios()["aaaa1111"]
        self.assertTrue(registros[0].get("vio_agente"))
        self.assertFalse(registros[1].get("vio_agente"))

    def test_fijar_intento_espacio_solo_el_de_la_sesion(self) -> None:
        self._poner_espacio("aaaa1111", worktree_id=WID, sesion="s1", intento=1)
        self._poner_espacio("aaaa1111", worktree_id=WID2, sesion="s2", intento=1)
        puente.fijar_intento_espacio(self.state_dir, "aaaa1111", 5, "s2")
        registros = self._espacios()["aaaa1111"]
        self.assertEqual([r["intento"] for r in registros], [1, 5])

    def test_fijar_intento_espacio_no_toca_el_ultimo_si_la_sesion_no_calza(self) -> None:
        self._poner_espacio("aaaa1111", worktree_id=WID, sesion="s1", intento=1)
        self._poner_espacio("aaaa1111", worktree_id=WID2, sesion="s2", intento=1)
        puente.fijar_intento_espacio(self.state_dir, "aaaa1111", 5, "s3")
        registros = self._espacios()["aaaa1111"]
        self.assertEqual([r["intento"] for r in registros], [1, 1])

    def test_a_reporte_con_espacio_intermedio_llega_con_vigente_y_no_cierra(self) -> None:
        self._poner_espacio("aaaa1111", sesion="s1", intento=1)
        self._poner_abiertos(1)
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        cliente = ClientePlan()
        self._estado_en(cliente, "tomado", 1)
        puente.encolar_reporte(self.state_dir, self._reporte("trabajando", 1))
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        p = self._puente(cliente)
        cliente.plan = [puente.ErrorPuente("Core respondió 503 al reportar")]
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 2)
        self._estado_en(cliente, "trabajando", 2)
        puente.fijar_intento_espacio(self.state_dir, "aaaa1111", 2, "s1")
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.ErrorPuente("Core respondió 503 al reportar"),
        ]
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 2)
        self._estado_en(cliente, "fallido", 3)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
        ]
        p._entregar_pendientes()
        self.assertEqual(
            [(l["estado"], l["intento"]) for l in cliente.llamadas],
            [
                ("trabajando", 1),
                ("trabajando", 1),
                ("trabajando", 2),
                ("trabajando", 1),
                ("trabajando", 3),
                ("espera_ok", 1),
                ("espera_ok", 3),
            ],
        )
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
        self.assertEqual(cliente.estados["aaaa1111"]["estado"], "espera_ok")
        self.assertEqual(cliente.estados["aaaa1111"]["intento"], 3)
        registro = self._espacios()["aaaa1111"][0]
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_b_reporte_sin_espacio_ni_chat_abierto_con_core_terminado_se_archiva(self) -> None:
        for estado in ("listo", "fallido", "cancelado"):
            with self.subTest(estado=estado):
                self._limpiar_archivos()
                cliente = ClientePlan()
                self._estado_en(cliente, estado, 2)
                cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
                puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
                p = self._puente(cliente)
                with self.assertLogs("puente", level="WARNING"):
                    p._entregar_pendientes()
                self.assertEqual(len(cliente.llamadas), 1)
                self.assertEqual(puente.leer_reportes(self.state_dir), [])
                self.assertEqual(len(estado_mod.leer_rechazados(self.state_dir)), 1)

    def test_sin_espacio_ni_constancia_con_core_activo_conserva(self) -> None:
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 1)
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])

    def test_sin_espacio_abierto_con_core_tomado_o_en_espera_conserva(self) -> None:
        for estado in ("tomado", "en_espera"):
            with self.subTest(estado=estado):
                self._limpiar_archivos()
                self._poner_abiertos(2)
                cliente = ClientePlan()
                self._estado_en(cliente, estado, 2)
                cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
                puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
                p = self._puente(cliente)
                p._entregar_pendientes()
                self.assertEqual(len(cliente.llamadas), 1)
                self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
                self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])

    def test_abiertos_no_abierto_no_rescata_sin_registros_del_vigente(self) -> None:
        self._poner_espacio("aaaa1111", sesion="s1", intento=1)
        self._poner_abiertos(1, estado="cerrado")
        cliente = ClientePlan()
        self._estado_en(cliente, "fallido", 3)
        cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 1)
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(len(estado_mod.leer_rechazados(self.state_dir)), 1)

    def test_abiertos_solo_rescata_si_el_vigente_es_mayor(self) -> None:
        self._poner_abiertos(2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        p = self._puente(cliente)
        self.assertEqual(p._intento_mismo_chat("aaaa1111", 2), (None, False))

    def test_abiertos_ilegible_conserva_el_reporte(self) -> None:
        (self.state_dir / puente.HISTORIAL).write_text("{no es json", encoding="utf-8")
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [puente.ReporteRechazado(409, "intento_anterior")]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 1)
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 1)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])

    def test_segundo_intento_anterior_conserva_bloquea_y_reintenta(self) -> None:
        self._poner_espacio("aaaa1111", sesion="s1", intento=2)
        cliente = ClientePlan()
        self._estado_en(cliente, "trabajando", 2)
        cliente.plan = [
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.ReporteRechazado(409, "intento_anterior"),
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
            puente.ReporteRechazado(409, "intento_anterior"),
            None,
        ]
        puente.encolar_reporte(self.state_dir, self._reporte("espera_ok", 1))
        puente.encolar_reporte(self.state_dir, self._reporte("listo", 1))
        p = self._puente(cliente)
        with self.assertLogs("puente", level="WARNING"):
            p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 2)
        self.assertEqual(len(puente.leer_reportes(self.state_dir)), 2)
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
        p._entregar_pendientes()
        self.assertEqual(
            [(l["estado"], l["intento"]) for l in cliente.llamadas[-4:]],
            [
                ("espera_ok", 1),
                ("espera_ok", 2),
                ("listo", 1),
                ("listo", 2),
            ],
        )
        self.assertEqual(puente.leer_reportes(self.state_dir), [])
        self.assertEqual(estado_mod.leer_rechazados(self.state_dir), [])
        self.assertEqual(cliente.estados["aaaa1111"]["estado"], "listo")
        self.assertEqual(cliente.estados["aaaa1111"]["intento"], 2)

    def test_reporte_pendiente_conserva_dudoso_al_entregar(self) -> None:
        self._poner_espacio("aaaa1111", sesion="s1", intento=1)
        cliente = ClientePlan()
        self._estado_en(cliente, "tomado", 1)
        item = self._reporte("fallido", 1)
        item["dudoso"] = True
        puente.encolar_reporte(self.state_dir, item)
        p = self._puente(cliente)
        p._entregar_pendientes()
        self.assertEqual(len(cliente.llamadas), 1)
        self.assertIs(cliente.llamadas[0]["dudoso"], True)

    def test_quitar_reportes_quita_los_repetidos_entregados(self) -> None:
        primero = self._reporte("espera_ok", 1)
        segundo = self._reporte("listo", 1)
        puente.encolar_reporte(self.state_dir, primero)
        puente.encolar_reporte(self.state_dir, primero)
        puente.encolar_reporte(self.state_dir, segundo)
        puente.quitar_reportes(self.state_dir, [primero, primero])
        self.assertEqual(puente.leer_reportes(self.state_dir), [segundo])

    def test_quitar_reportes_no_quita_mas_de_lo_entregado(self) -> None:
        primero = self._reporte("espera_ok", 1)
        puente.encolar_reporte(self.state_dir, primero)
        puente.encolar_reporte(self.state_dir, primero)
        puente.quitar_reportes(self.state_dir, [primero])
        self.assertEqual(puente.leer_reportes(self.state_dir), [primero])

    def test_cola_ilegible_no_cierra_el_chat(self) -> None:
        self._poner_estado("aaaa1111", "listo", intento=1)
        self._poner_espacio("aaaa1111", intento=1)
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        (self.state_dir / estado_mod.REPORTES).mkdir()
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]
        with self.assertLogs("puente", level="WARNING"):
            p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_reporte_de_otro_encargo_en_cola_no_impide_cerrar(self) -> None:
        self._poner_agentes([_agente("s1", "done", self.wall.ahora - 1000)])
        self._poner_espacio("aaaa1111", intento=1)
        self._poner_estado("aaaa1111", "listo", intento=1)
        otro = self._reporte("listo", 1)
        otro["id"] = "bbbb2222"
        puente.encolar_reporte(self.state_dir, otro)
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.wall.avanza(600)
        self.mono.avanza(600)
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(len(self._cierres()), 1)

    def test_dos_listas_vacias_seguidas_olvidan_el_espacio(self) -> None:
        p = self._puente()
        self._poner_agentes([])
        self._poner_worktrees([])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "error")
        self._poner_agentes([_agente("s1", "working", self.wall.ahora - 1000, WID)])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "no")
        self._poner_agentes([])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "error")
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "inexistente")

    def test_espacio_que_reaparece_en_worktrees_limpia_la_lista_vacia(self) -> None:
        p = self._puente()
        self._poner_agentes([])
        self._poner_worktrees([])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "error")
        self._poner_worktrees([WID])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "sin_agentes")
        self._poner_worktrees([])
        self.assertEqual(p.cierre._agentes_del_espacio(WID)[0], "error")

    def test_reporte_entregado_no_deja_cerrar_con_estado_cacheado(self) -> None:
        actualizado = self.wall.ahora - 3600
        self._poner_agentes([_agente("s1", "done", actualizado)])
        self._poner_espacio("aaaa1111", intento=1)
        self._poner_estado(
            "aaaa1111", "fallido", intento=1, estado_desde=self.wall.ahora - 90000
        )
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.wall.avanza(90000)
        self.mono.avanza(90000)
        puente.encolar_reporte(self.state_dir, self._reporte("trabajando", 1))
        p.cierre._estado_core("aaaa1111", WID, p.cierre._monotono())
        p._entregar_pendientes()
        self.assertEqual(self.cliente.estados["aaaa1111"]["estado"], "trabajando")
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(self._cierres(), [])
        self.assertIn("aaaa1111", self._espacios())

    def test_brief_no_habla_de_intento_anterior(self) -> None:
        texto = puente.BRIEF.read_text(encoding="utf-8")
        self.assertNotIn("intento_anterior", texto)


class TestTablaDeDecision(BaseCierre):
    """Dos revisiones separadas por `espera` segundos; se cierra o se conserva."""

    DONE = [("done", 1000)]
    # (caso, estado, intento del espacio, intento vigente, agentes, vio, edad del estado,
    #  espera, cierra). Cada agente es (estado, segundos desde que se actualizó).
    TABLA = [
        ("listo cumplido", "listo", 1, 1, DONE, False, 1000, 600, True),
        ("listo antes del plazo", "listo", 1, 1, DONE, False, 1000, 599, False),
        ("cancelado cumplido", "cancelado", 1, 1, DONE, False, 1000, 600, True),
        ("agente reciente cumple", "listo", 1, 1, [("done", 0)], False, 1000, 600, True),
        ("agente reciente no cumple", "listo", 1, 1, [("done", 0)], False, 1000, 599, False),
        ("trabajando", "trabajando", 1, 1, DONE, True, 1000, 90000, False),
        ("espera_ok", "espera_ok", 1, 1, DONE, True, 1000, 90000, False),
        ("tomado", "tomado", 1, 1, DONE, True, 1000, 90000, False),
        ("en_espera", "en_espera", 1, 1, DONE, True, 1000, 90000, False),
        ("fallido antes de 24 h", "fallido", 1, 1, DONE, False, 0, 86399, False),
        ("fallido a las 24 h", "fallido", 1, 1, DONE, False, 0, 86400, True),
        ("fallido viejo sin observar", "fallido", 1, 1, DONE, False, 90000, 600, False),
        ("fallido con estado reciente", "fallido", 1, 1, DONE, False, -10, 86400, False),
        ("anterior listo", "listo", 1, 2, DONE, False, 0, 600, True),
        ("anterior cancelado", "cancelado", 1, 2, DONE, False, 0, 600, True),
        ("anterior fallido", "fallido", 1, 2, DONE, False, 0, 600, True),
        ("anterior trabajando", "trabajando", 1, 2, DONE, True, 0, 90000, False),
        ("anterior espera_ok", "espera_ok", 1, 2, DONE, True, 0, 90000, False),
        ("anterior tomado", "tomado", 1, 2, DONE, True, 0, 90000, False),
        ("anterior en_espera", "en_espera", 1, 2, DONE, True, 0, 90000, False),
        ("espacio de un intento futuro", "listo", 2, 1, DONE, True, 1000, 90000, False),
        ("estado desconocido", "otro", 1, 1, DONE, True, 1000, 90000, False),
        ("intento no entero", "listo", 1, True, DONE, True, 1000, 90000, False),
        ("intento del espacio no entero", "listo", True, 1, DONE, True, 1000, 90000, False),
        ("estado sin fecha", "listo", 1, 1, DONE, True, None, 90000, False),
        ("agente trabajando", "listo", 1, 1, [("working", 1000)], False, 1000, 90000, False),
        ("un agente sin terminar", "listo", 1, 1, DONE + [("working", 0)], False, 0, 90000, False),
        ("sin agentes antes de 24 h", "listo", 1, 1, [], True, 1000, 86399, False),
        ("sin agentes a las 24 h", "listo", 1, 1, [], True, 1000, 86400, True),
        ("sin agentes cancelado", "cancelado", 1, 1, [], True, 1000, 86400, True),
        ("sin agentes fallido", "fallido", 1, 1, [], True, 0, 86400, True),
        ("sin agentes anterior", "listo", 1, 2, [], True, 0, 86400, True),
        ("sin agentes nunca vistos", "listo", 1, 1, [], False, 1000, 90000, False),
    ]

    def _preparar(self, estado, intento, vigente, agentes, vio, edad) -> None:
        self._poner_espacio("aaaa1111", intento=intento, vio_agente=vio)
        self._poner_estado("aaaa1111", estado, intento=vigente)
        self.cliente.estados["aaaa1111"]["estado_desde"] = (
            None if edad is None else self.wall.ahora - edad
        )
        self._poner_worktrees([WID])
        self._poner_agentes(
            [_agente("s1", como, self.wall.ahora - hace) for como, hace in agentes]
        )

    def _dos_revisiones(self, espera: float, entre=lambda: None) -> None:
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]
        p.cierre._revisar_espacio("aaaa1111", registro)
        self.assertEqual(self._cierres(), [])
        entre()
        self.wall.avanza(espera)
        self.mono.avanza(espera)
        p.cierre._revisar_espacio("aaaa1111", registro)

    def test_tabla(self) -> None:
        for caso, *entrada, espera, cierra in self.TABLA:
            with self.subTest(caso):
                self.tearDown()
                self.setUp()
                self._preparar(*entrada)
                self._dos_revisiones(espera)
                self.assertEqual(len(self._cierres()), int(cierra))
                self.assertEqual("aaaa1111" in self._espacios(), not cierra)

    def _revisor(self):
        """Revisa el mismo espacio tras avanzar los relojes, con un solo puente."""
        p = self._puente()
        registro = self._espacios()["aaaa1111"][0]

        def revisar(espera: float, **cambios) -> None:
            self.wall.avanza(espera)
            self.mono.avanza(espera)
            p.cierre._revisar_espacio("aaaa1111", {**registro, **cambios})

        return revisar

    def test_pasar_por_sin_agentes_olvida_lo_observado_con_agentes(self) -> None:
        self._preparar("listo", 1, 1, self.DONE, True, 1000)
        filas = [_agente("s1", "done", self.wall.ahora - 1000)]
        self._poner_agentes(filas)
        revisar = self._revisor()
        revisar(0)
        self._poner_agentes([])
        revisar(10)
        self._poner_agentes(filas)
        revisar(600)
        self.assertEqual(self._cierres(), [])
        revisar(600)
        self.assertEqual(len(self._cierres()), 1)

    def test_sin_haber_visto_agentes_olvida_la_observacion_sin_agentes(self) -> None:
        self._preparar("listo", 1, 1, [], True, 1000)
        revisar = self._revisor()
        revisar(0)
        revisar(10, vio_agente=False)
        revisar(86400)
        self.assertEqual(self._cierres(), [])
        revisar(86400)
        self.assertEqual(len(self._cierres()), 1)

    def test_un_cambio_entre_revisiones_reinicia_el_plazo(self) -> None:
        cambios = {
            "estado": lambda: self._poner_estado("aaaa1111", "cancelado"),
            "actividad": lambda: self._poner_agentes(
                [_agente("s1", "done", self.wall.ahora - 900)]
            ),
        }
        for caso, cambio in cambios.items():
            with self.subTest(caso):
                self.tearDown()
                self.setUp()
                self._preparar("listo", 1, 1, self.DONE, False, 1000)
                self._dos_revisiones(600, cambio)
                self.assertEqual(self._cierres(), [])


if __name__ == "__main__":
    unittest.main()
