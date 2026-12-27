"""Secuencias al azar de reentrega contra Core real, Orca falso y reloj falso."""

from __future__ import annotations

import asyncio
import json
import os
from pathlib import Path
import random
import shutil
import sys
import threading
import time

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.encargos import Encargos
from nucleo.server import CoreServer
from test_core import sin_bucle_de_avisos_de_encargos, write_config

import puente
import estado as estado_puente
import encargo_cli

WID = "repo::/tmp/encargos-secuencia::workspace:w1"


class Reloj:
    def __init__(self, inicio: float = 1_700_000_000.0) -> None:
        self.ahora = inicio

    def __call__(self) -> float:
        return self.ahora

    def avanza(self, segundos: float) -> None:
        self.ahora += segundos


class ClienteFalla(puente.Cliente):
    def __init__(self, config, sim) -> None:
        super().__init__(config)
        self.sim = sim

    def tomar(self):
        fallo = self.sim.consumir_fallo("tomar")
        if fallo == "antes":
            raise puente.CoreNoDisponible("corte antes de tomar")
        if fallo == "503":
            raise puente.ErrorPuente("Core respondió 503 al tomar")
        datos = super().tomar()
        if fallo == "perdida":
            raise puente.CoreNoDisponible("respuesta perdida al tomar")
        return datos

    def reportar(self, encargo_id, estado, **kwargs):
        fallo = self.sim.consumir_fallo("reporte")
        if fallo == "antes":
            raise puente.CoreNoDisponible("corte antes del reporte")
        if fallo == "503":
            raise puente.ErrorPuente("Core respondió 503 al reportar")
        resultado = super().reportar(encargo_id, estado, **kwargs)
        if fallo == "perdida":
            raise puente.CoreNoDisponible("respuesta perdida al reportar")
        if fallo == "503_despues":
            raise puente.ErrorPuente("Core respondió 503 al reportar")
        return resultado

    def estado(self, encargo_id):
        fallo = self.sim.consumir_fallo("estado")
        if fallo == "antes":
            raise puente.CoreNoDisponible("corte antes de consultar")
        if fallo == "503":
            raise puente.ErrorPuente("Core respondió 503 al consultar")
        datos = super().estado(encargo_id)
        if fallo == "perdida":
            raise puente.CoreNoDisponible("respuesta perdida al consultar")
        return datos


_ORCA = """#!/usr/bin/env python3
import json, sys
from pathlib import Path
base = Path({base!r})
argv = sys.argv[1:]
with (base / "calls.jsonl").open("a", encoding="utf-8") as archivo:
    archivo.write(json.dumps(argv) + "\\n")
if argv[:1] == ["status"]:
    print(json.dumps({{"ok": True, "result": {{"runtime": {{"reachable": True}}}}}}))
elif argv[:2] == ["agent", "list"]:
    print((base / "agents.json").read_text(encoding="utf-8"))
elif argv[:2] == ["worktree", "list"]:
    print((base / "worktrees.json").read_text(encoding="utf-8"))
elif argv[:2] == ["worktree", "create"]:
    with (base / "chats.txt").open("a", encoding="utf-8") as archivo:
        archivo.write("chat\\n")
    print(json.dumps({{"ok": True, "result": {{
        "worktree": {{"id": {wid!r}, "isMainWorktree": False, "path": {ruta!r}}},
        "launch": {{
            "outcome": {{"kind": "structured", "sessionId": "orca_e2e"}},
            "worktreeId": {wid!r},
            "operationId": "op-secuencia",
        }},
    }}}}))
elif argv[:2] == ["worktree", "rm"]:
    with (base / "rm.txt").open("a", encoding="utf-8") as archivo:
        archivo.write("rm\\n")
    print(json.dumps({{"ok": True, "result": {{"removed": True}}}}))
else:
    print(json.dumps({{"ok": False, "error": {{"code": "runtime_error"}}}}))
"""


class Servidor:
    def __init__(self, tmp_path: Path) -> None:
        self.tmp = tmp_path
        path = write_config(tmp_path)
        path.write_text(
            path.read_text(encoding="utf-8") + "\n[encargos]\nenabled = true\n",
            encoding="utf-8",
        )
        self.server = CoreServer(load_config(path))
        sin_bucle_de_avisos_de_encargos(self.server)
        self.loop = asyncio.new_event_loop()
        self.thread = threading.Thread(target=self._correr, daemon=True)
        self.thread.start()
        asyncio.run_coroutine_threadsafe(self.server.start(), self.loop).result(20)
        self.reloj = Reloj()
        self.server._encargos = Encargos(
            self.server.config.data_dir, clock=self.reloj, espera_s=0.0
        )
        token = enroll(self.server.config.data_dir, "puente", role="puente")
        self.token_file = tmp_path / "puente-token"
        self.token_file.write_text(token + "\n", encoding="utf-8")
        self.token_file.chmod(0o600)

    def _correr(self) -> None:
        asyncio.set_event_loop(self.loop)
        self.loop.run_forever()

    def reiniciar(self, encargo_id: str) -> None:
        ruta = self.server.config.data_dir / "encargos.json"
        if ruta.exists():
            ruta.unlink()
        self.server._encargos = Encargos(
            self.server.config.data_dir,
            clock=self.reloj,
            espera_s=0.0,
            id_factory=lambda: encargo_id,
        )

    def cerrar(self) -> None:
        asyncio.run_coroutine_threadsafe(self.server.stop(), self.loop).result(20)
        self.loop.call_soon_threadsafe(self.loop.stop)
        self.thread.join(10)
        self.loop.close()


class PuenteObservado(puente.Puente):
    def __init__(self, *args, sim, **kwargs) -> None:
        super().__init__(*args, **kwargs)
        self.sim = sim
        original = self.cierre._quitar_espacio

        def quitar(worktree_id: str) -> tuple[bool, str]:
            self.sim.registrar_cierre(worktree_id)
            return original(worktree_id)

        self.cierre._quitar_espacio = quitar


class Simulacion:
    def __init__(self, tmp_path: Path, servidor: Servidor, *, orca_real: bool = True) -> None:
        self.tmp = tmp_path
        self.servidor = servidor
        self.reloj = servidor.reloj
        self.orca_dir = tmp_path / "orca-fake"
        self.orca_dir.mkdir(exist_ok=True)
        self.raiz = tmp_path / "raiz"
        self.raiz.mkdir(exist_ok=True)
        self.state_dir = tmp_path / "estado-puente"
        self.orca = tmp_path / "orca"
        self.orca.write_text(
            _ORCA.format(base=str(self.orca_dir), wid=WID, ruta=str(self.raiz)),
            encoding="utf-8",
        )
        self.orca.chmod(0o755)
        self.config = puente.Config(
            core_url=servidor.server.url,
            pin=servidor.server.pin,
            token_file=servidor.token_file,
            worktree=str(self.raiz),
            state_dir=self.state_dir,
            orca_bin=str(self.orca),
            close_idle=600.0,
            close_timeout=10.0,
            launch_timeout=10.0,
        )
        self.cliente = ClienteFalla(self.config, self)
        self.fallos_activos = {"tomar": None, "reporte": None, "estado": None}
        self.forzar_fallo = False
        self.puente = None
        self.modo_agente = "done"
        self.ultima_actividad: float | None = None
        self.id = "aaaa0001"

    def consumir_fallo(self, tipo: str):
        fallo = self.fallos_activos.get(tipo)
        if fallo is None:
            return None
        if self.forzar_fallo:
            self.fallos_activos[tipo] = None
            return fallo
        return fallo

    def activar_fallo_unico(self, tipo: str, fallo) -> None:
        self.fallos_activos = {"tomar": None, "reporte": None, "estado": None}
        self.forzar_fallo = False
        if fallo is not None:
            self.fallos_activos[tipo] = fallo
            self.forzar_fallo = True

    def preparar_secuencia(self,numero: int) -> None:
        self.id = f"a{numero:07x}"
        self.reloj.ahora = 1_700_000_000.0
        self.servidor.reiniciar(self.id)
        for ruta in (self.state_dir, self.orca_dir):
            if ruta.exists():
                shutil.rmtree(ruta)
            ruta.mkdir(parents=True)
        self.activar_fallo_unico("reporte", None)
        self.cierre_muestras = []
        self.violaciones = []
        self.historial = []
        self.chat_final = False
        self.cancelado = False
        self.ultimo_aceptado = None
        self.ultimo_resumen = None
        self.pregunta_espera = False
        self.modo_agente = "done"
        self._escribir_agentes("done")
        self._escribir_worktrees()
        self.puente = self._nuevo_puente()
        self.servidor.server._encargos.encargar(
            "ordena los respaldos", call_id="c1", session_id="s1"
        )

    def _escribir_agentes(self, modo: str) -> None:
        self.modo_agente = modo
        base = self.orca_dir
        if modo == "error":
            datos = {"ok": False, "error": {"code": "runtime_error"}}
        elif modo == "truncated":
            datos = {
                "ok": True,
                "result": {
                    "agents": [
                        {
                            "orcaSessionId": "orca_e2e",
                            "worktreeId": WID,
                            "state": "done",
                            "updatedAt": int((self.reloj.ahora - 10) * 1000),
                        }
                    ],
                    "truncated": True,
                },
            }
        else:
            if modo == "working":
                estado, edad = "working", 10
            elif modo == "reciente":
                estado, edad = "done", 10
            else:
                estado, edad = "done", 10000
            self.ultima_actividad = self.reloj.ahora - edad
            datos = {
                "ok": True,
                "result": {
                    "agents": [
                        {
                            "orcaSessionId": "orca_e2e",
                            "worktreeId": WID,
                            "state": estado,
                            "updatedAt": int((self.reloj.ahora - edad) * 1000),
                        }
                    ],
                    "truncated": False,
                },
            }
        (base / "agents.json").write_text(json.dumps(datos), encoding="utf-8")

    def _escribir_worktrees(self) -> None:
        datos = {
            "ok": True,
            "result": {"worktrees": [{"id": WID}], "truncated": False},
        }
        (self.orca_dir / "worktrees.json").write_text(json.dumps(datos), encoding="utf-8")

    def _nuevo_puente(self) -> PuenteObservado:
        return PuenteObservado(
            self.config,
            cliente=self.cliente,
            clock=self.reloj,
            monotonic=self.reloj,
            sim=self,
        )

    def estado_core(self) -> dict:
        return self.servidor.server._encargos.estado_puente(self.id)

    def chats(self) -> int:
        ruta = self.orca_dir / "chats.txt"
        if not ruta.exists():
            return 0
        return len(ruta.read_text(encoding="utf-8").split())

    def cierres(self) -> int:
        ruta = self.orca_dir / "rm.txt"
        if not ruta.exists():
            return 0
        return len(ruta.read_text(encoding="utf-8").split())

    def registrar_cierre(self, worktree_id: str) -> None:
        try:
            estado = self.estado_core()
        except Exception:
            estado = None
        cola = puente.leer_reportes(self.state_dir)
        muestra = {
            "estado": estado,
            "cola": [item for item in cola if item.get("id") == self.id],
            "modo": self.modo_agente,
            "wid": worktree_id,
        }
        self.cierre_muestras.append(muestra)
        if worktree_id != WID:
            return
        if estado is None or estado.get("estado") not in ("listo", "fallido", "cancelado"):
            self.violaciones.append(
                f"cerró chat con Core en {estado.get('estado') if estado else None}"
            )
        if muestra["cola"]:
            self.violaciones.append("cerró chat con un reporte suyo en la cola")
        if self.modo_agente not in ("done", "reciente"):
            self.violaciones.append(f"cerró chat con agente en {self.modo_agente}")
        if (
            self.ultima_actividad is not None
            and self.reloj.ahora - self.ultima_actividad < self.config.close_idle
        ):
            self.violaciones.append("cerró chat con actividad reciente del agente")

    def vuelta(self, *, fallo_reporte=None, fallo_tomar=None, fallo_estado=None) -> None:
        self.fallos_activos = {
            "tomar": fallo_tomar,
            "reporte": fallo_reporte,
            "estado": fallo_estado,
        }
        self.forzar_fallo = False
        self.puente.una_vez()
        self.activar_fallo_unico("reporte", None)
        if self.chats() > 1:
            self.violaciones.append(f"abrió {self.chats()} chats para el encargo")
        if len(self.cierre_muestras) != self.cierres():
            self.violaciones.append(
                f"{self.cierres()} cierres por Orca y {len(self.cierre_muestras)} observados"
            )
        if self.violaciones:
            raise AssertionError("; ".join(self.violaciones))

    def reportar_chat(self, estado: str, *, via_cola: bool, fallo=None) -> int:
        intento = self.puente.intento_de(self.id)
        if intento is None:
            return 2
        resumen = {
            "trabajando": "",
            "espera_ok": "¿lo hago?",
            "listo": "quedó listo",
            "fallido": "no pude",
        }[estado]
        reporte = {
            "id": self.id,
            "estado": estado,
            "resumen": resumen,
            "intento": intento,
            "reportante": "chat",
        }
        if puente.encolar_reporte(self.state_dir, reporte, si_ya_hay=True):
            codigo = 0
        else:
            self.activar_fallo_unico("reporte", "503" if via_cola else fallo)
            codigo = encargo_cli._enviar_o_guardar(
                self.cliente, self.config, reporte, intento
            )
            self.activar_fallo_unico("reporte", None)
        self.historial.append(f"chat {estado} intento={intento} cola={via_cola} fallo={fallo} -> {codigo}")
        if codigo == 0:
            self.ultimo_aceptado = estado
            self.ultimo_resumen = resumen
            if estado in ("listo", "fallido"):
                self.chat_final = True
            if estado == "espera_ok":
                self.pregunta_espera = True
            elif estado == "trabajando":
                self.pregunta_espera = False
        elif codigo == 3:
            self.chat_final = True
        return codigo

    def ejecutar_secuencia(self, rng: random.Random) -> None:
        self.vuelta(
            fallo_reporte="503" if rng.random() < 0.55 else None,
            fallo_tomar=None,
        )
        pasos = rng.randint(5, 12)
        for _ in range(pasos):
            opciones = ["vuelta", "tiempo", "reentrega", "agente", "muerte"]
            pesos = [3, 2, 3, 1, 1]
            if self.chats() > 0 and not self.chat_final and not self.cancelado:
                opciones.append("reporte")
                pesos.append(4)
                if self.ultimo_aceptado == "espera_ok":
                    opciones.append("respuesta")
                    pesos.append(2)
            if not self.cancelado and not self.chat_final:
                opciones.append("cancelar")
                pesos.append(1)
            accion = rng.choices(opciones, weights=pesos)[0]
            if accion == "vuelta":
                self.historial.append("vuelta")
                self.vuelta(
                    fallo_reporte=rng.choices(
                        [None, "503", "antes", "perdida", "503_despues"],
                        [0.55, 0.2, 0.05, 0.15, 0.05],
                    )[0],
                    fallo_tomar=rng.choices(
                        [None, "perdida", "antes", "503"], [0.65, 0.2, 0.08, 0.07]
                    )[0],
                    fallo_estado=rng.choices(
                        [None, "antes", "503", "perdida"],
                        [0.7, 0.1, 0.1, 0.1],
                    )[0],
                )
            elif accion == "tiempo":
                salto = rng.choice([1, 65, 301, 610, 3700, 90000])
                self.historial.append(f"tiempo +{salto}")
                self.reloj.avanza(salto)
            elif accion == "reentrega":
                self.historial.append("reentrega")
                self.reloj.avanza(305)
                self.vuelta(
                    fallo_reporte=rng.choices(
                        [None, "503", "antes", "perdida"], [0.25, 0.55, 0.1, 0.1]
                    )[0],
                    fallo_tomar=rng.choices(
                        [None, "perdida"], [0.55, 0.45]
                    )[0],
                    fallo_estado=rng.choices(
                        [None, "antes", "503", "perdida"],
                        [0.7, 0.1, 0.1, 0.1],
                    )[0],
                )
            elif accion == "agente":
                modo = rng.choice(["done", "working", "reciente", "error", "truncated"])
                self.historial.append(f"agente {modo}")
                self._escribir_agentes(modo)
            elif accion == "muerte":
                self.historial.append("muerte")
                self.puente = self._nuevo_puente()
            elif accion == "cancelar":
                self.historial.append("cancelar")
                try:
                    self.servidor.server._encargos.cancelar(self.id)
                    self.cancelado = True
                    self.chat_final = True
                except Exception:
                    pass
            elif accion == "reporte":
                estado = rng.choices(
                    ["trabajando", "espera_ok", "listo", "fallido"],
                    [0.3, 0.3, 0.25, 0.15],
                )[0]
                self.reportar_chat(
                    estado,
                    via_cola=rng.random() < 0.5,
                    fallo=rng.choices(
                        [None, "503", "antes", "perdida"], [0.4, 0.3, 0.15, 0.15]
                    )[0],
                )
            elif accion == "respuesta":
                self.historial.append("respuesta del dueño")
                self.reportar_chat(
                    "trabajando",
                    via_cola=rng.random() < 0.45,
                    fallo=rng.choices(
                        [None, "503", "antes", "perdida"], [0.4, 0.3, 0.15, 0.15]
                    )[0],
                )

    def encargo_core(self) -> dict:
        encargos = self.servidor.server._encargos
        with encargos._lock:
            datos = encargos._leer()
            for item in datos["encargos"]:
                if item["id"] == self.id:
                    return dict(item)
        return {}

    def recuperar_y_verificar(self) -> None:
        self.activar_fallo_unico("reporte", None)
        self._escribir_agentes("done")
        self._escribir_worktrees()
        for indice in range(7):
            if indice > 0:
                self.reloj.avanza(90000)
            self.vuelta()
        encargo = self.encargo_core()
        estado_final = encargo.get("estado")
        if self.chats() > 1:
            raise AssertionError(f"abrió {self.chats()} chats")
        if self.cancelado and estado_final != "cancelado":
            raise AssertionError(f"cancelado pero Core quedó en {estado_final}")
        elif not self.cancelado and self.ultimo_aceptado is not None:
            if estado_final != self.ultimo_aceptado:
                raise AssertionError(
                    f"el último reporte aceptado fue {self.ultimo_aceptado} "
                    f"y Core quedó en {estado_final}"
                )
            if encargo.get("resumen") != self.ultimo_resumen:
                raise AssertionError(
                    f"el resumen final fue {encargo.get('resumen')!r} "
                    f"y el esperado {self.ultimo_resumen!r}"
                )
        if not self.cancelado and estado_final != "cancelado":
            for item in estado_puente.leer_rechazados(self.state_dir):
                if item.get("id") != self.id:
                    continue
                if item.get("estado") == "trabajando":
                    continue
                raise AssertionError(
                    f"se archivó un reporte de chat vigente: {item.get('estado')} "
                    f"intento={item.get('intento')} codigo={item.get('codigo')}"
                )
        if estado_final in ("listo", "fallido", "cancelado") and self.chats() == 1:
            espacios = self.espacios()
            if self.id in espacios:
                raise AssertionError("encargo terminado con chat y agente limpio no se cerró a tiempo")
            if self.cierres() < 1:
                raise AssertionError("el chat no se cerró por Orca")

    def espacios(self) -> dict:
        ruta = self.state_dir / estado_puente.ESPACIOS
        if not ruta.exists():
            return {}
        return json.loads(ruta.read_text(encoding="utf-8")).get("espacios", {})

    def correr(self, semilla: int, secuencias: int) -> list[str]:
        fallos: list[str] = []
        for numero in range(secuencias):
            rng = random.Random(semilla * 1_000_003 + numero)
            self.preparar_secuencia(numero + 1)
            try:
                self.ejecutar_secuencia(rng)
                self.recuperar_y_verificar()
            except AssertionError as exc:
                fallos.append(
                    f"semilla={semilla} secuencia={numero} ({semilla * 1_000_003 + numero}): "
                    f"{exc}; historial={' | '.join(self.historial)}"
                )
        return fallos


def _correr_en_tmp(
    tmp_path: Path, casos: list[tuple[int, int]]
) -> list[str]:
    servidor = Servidor(tmp_path / "core")
    try:
        sim = Simulacion(tmp_path, servidor)
        fallos: list[str] = []
        for semilla, secuencias in casos:
            fallos.extend(sim.correr(semilla, secuencias))
        return fallos
    finally:
        servidor.cerrar()


def _casos_de_prueba() -> list[tuple[int, int]]:
    if "PUENTE_SECUENCIAS" in os.environ:
        semilla = int(os.environ.get("PUENTE_SECUENCIA_SEMILLA", "20261223"))
        return [(semilla, int(os.environ["PUENTE_SECUENCIAS"]))]
    return [(1, 8), (11, 8), (18, 15), (146, 7)]


def test_secuencias_al_azar_de_reentrega(tmp_path: Path) -> None:
    fallos = _correr_en_tmp(tmp_path, _casos_de_prueba())
    assert not fallos, "\n".join(fallos[:5])
