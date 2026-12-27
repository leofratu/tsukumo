"""Punta a punta local: herramienta, puente con orca falso, reporte y consulta."""

from __future__ import annotations

import asyncio
import hashlib
import json
import sys
import time
from pathlib import Path

from nucleo.config import load_config
from nucleo.devices import enroll
from nucleo.encargos import Encargos
from nucleo.server import CoreServer, _Slot

from test_core import sin_bucle_de_avisos_de_encargos, write_config

import puente
import estado as estado_puente


class Reloj:
    def __init__(self, inicio: float = 1_000_000.0) -> None:
        self.ahora = inicio

    def __call__(self) -> float:
        return self.ahora

    def avanza(self, segundos: float) -> None:
        self.ahora += segundos


async def test_de_la_herramienta_al_reporte_en_localhost(tmp_path: Path) -> None:
    path = write_config(tmp_path)
    path.write_text(
        path.read_text(encoding="utf-8") + "\n[encargos]\nenabled = true\n",
        encoding="utf-8",
    )
    server = CoreServer(load_config(path))
    sin_bucle_de_avisos_de_encargos(server)
    await server.start()
    reloj = Reloj()
    server._encargos = Encargos(server.config.data_dir, clock=reloj)
    puente_token = enroll(server.config.data_dir, "puente", role="puente")
    token_file = tmp_path / "puente-token"
    token_file.write_text(puente_token + "\n", encoding="utf-8")
    token_file.chmod(0o600)

    orca = tmp_path / "orca"
    orca.write_text(
        "#!/usr/bin/env python3\n"
        "import json, sys\n"
        "argv = sys.argv[1:]\n"
        'if argv[:1] == ["status"]:\n'
        '    print(json.dumps({"ok": True, "result": {"runtime": {"reachable": True}}}))\n'
        "else:\n"
        '    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_e2e"}}))\n',
        encoding="utf-8",
    )
    orca.chmod(0o755)
    config = puente.Config(
        core_url=server.url,
        pin=server.pin,
        token_file=token_file,
        worktree=str(tmp_path),
        state_dir=tmp_path / "estado-puente",
        orca_bin=str(orca),
    )

    tablet = enroll(server.config.data_dir, "tablet", role="tablet")
    digest = hashlib.sha256(bytes.fromhex(tablet)).hexdigest()
    slot = _Slot(device="tablet", token_sha256=digest, started=time.monotonic())
    slot.session_id = "sesion_voz_1"
    try:
        resultado = await server._herramientas._run_tool_inner(
            slot,
            "encargar",
            {"texto": "prepara el informe de ventas"},
            asyncio.get_running_loop(),
            call_id="call_1",
        )
        assert resultado["is_error"] is False
        assert "anotado" in resultado["result"]
        encargo = server._encargos.consultar()["activos"][0]
        assert encargo["estado"] == "en_espera"

        reloj.avanza(21)
        assert await asyncio.to_thread(puente.Puente(config).una_vez) is True
        trabajando = server._encargos.obtener(encargo["id"])
        assert trabajando["estado"] == "trabajando"
        assert trabajando["orca_session_id"] == "orca_e2e"

        await asyncio.to_thread(
            puente.Cliente(config).reportar,
            encargo["id"],
            "listo",
            resumen="Quedó listo el informe.",
            intento=1,
        )
        consulta = await server._herramientas._run_tool_inner(
            slot,
            "consultar_encargos",
            {},
            asyncio.get_running_loop(),
            call_id="call_2",
        )
        assert consulta["is_error"] is False
        assert "listo" in consulta["result"]
        assert "«Quedó listo el informe»." in consulta["result"]
        cancelar = await server._herramientas._run_tool_inner(
            slot,
            "cancelar_encargo",
            {"id": encargo["id"]},
            asyncio.get_running_loop(),
            call_id="call_3",
        )
        assert cancelar["is_error"] is True
    finally:
        await server.stop()


import pytest


class ClienteGuion(puente.Cliente):
    """Cliente real con fallos inyectados en los reportes."""

    def __init__(self, config) -> None:
        super().__init__(config)
        self.perder_tras: set[str] = set()
        self.fallar_antes: set[str] = set()
        self.rechazar: dict[str, int] = {}
        self.antes_de_reportar = None
        self.perder_tomar = False

    def tomar(self):
        datos = super().tomar()
        if self.perder_tomar:
            raise puente.CoreNoDisponible("respuesta perdida al tomar")
        return datos

    def reportar(self, encargo_id, estado, **kwargs):
        if self.antes_de_reportar is not None:
            self.antes_de_reportar()
        if estado in self.fallar_antes:
            raise puente.CoreNoDisponible("corte antes del reporte")
        if estado in self.rechazar:
            codigo = self.rechazar[estado]
            if codigo == 409:
                raise puente.ReporteRechazado(409)
            raise puente.ErrorPuente(f"Core respondió {codigo}")
        super().reportar(encargo_id, estado, **kwargs)
        if estado in self.perder_tras:
            raise puente.CoreNoDisponible("respuesta perdida")


async def _montar(tmp_path: Path, *, orca_sleep: float | None = None):
    path = write_config(tmp_path)
    path.write_text(
        path.read_text(encoding="utf-8") + "\n[encargos]\nenabled = true\n",
        encoding="utf-8",
    )
    server = CoreServer(load_config(path))
    sin_bucle_de_avisos_de_encargos(server)
    await server.start()
    reloj = Reloj()
    server._encargos = Encargos(server.config.data_dir, clock=reloj, espera_s=0.0)
    token = enroll(server.config.data_dir, "puente", role="puente")
    token_file = tmp_path / "puente-token"
    token_file.write_text(token + "\n", encoding="utf-8")
    token_file.chmod(0o600)
    contador = tmp_path / "chats.txt"
    orca = tmp_path / "orca"
    agentes = tmp_path / "agents.json"
    worktrees = tmp_path / "worktrees.json"
    llamadas = tmp_path / "llamadas.jsonl"
    wid_e2e = "repo::/tmp/encargos-e2e::workspace:w1"
    ruta_e2e = str(tmp_path / "copia-e2e")
    cuerpo = (
        "import json, os, sys\n"
        "from pathlib import Path\n"
        "argv = sys.argv[1:]\n"
        f"with open({str(llamadas)!r}, \"a\") as historial:\n"
        '    historial.write(json.dumps(argv) + "\\n")\n'
        'if argv[:1] == ["status"]:\n'
        '    print(json.dumps({"ok": True, "result": {"runtime": {"reachable": True}}}))\n'
        'elif argv[:2] == ["agent", "list"]:\n'
        f"    ruta = Path({str(agentes)!r})\n"
        '    if ruta.exists():\n'
        "        print(ruta.read_text())\n"
        "    else:\n"
        '        print(json.dumps({"ok": True, "result": {"agents": [], "truncated": False}}))\n'
        'elif argv[:2] == ["worktree", "list"]:\n'
        f"    ruta = Path({str(worktrees)!r})\n"
        '    if ruta.exists():\n'
        "        print(ruta.read_text())\n"
        "    else:\n"
        '        print(json.dumps({"ok": True, "result": {"worktrees": [], "truncated": False}}))\n'
        'elif argv[:2] == ["worktree", "create"]:\n'
        f'    with open({str(contador)!r}, "a") as archivo:\n'
        '        archivo.write("chat\\n")\n'
    )
    if orca_sleep:
        cuerpo += f"    import time\n    time.sleep({orca_sleep})\n"
    else:
        cuerpo += (
            "    print(json.dumps({"
            '"ok": True, "result": {'
            f'"worktree": {{"id": {wid_e2e!r}, "path": {ruta_e2e!r}}}, '
            '"launch": {"outcome": {"kind": "structured", "sessionId": "orca_e2e"}, '
            f'"worktreeId": {wid_e2e!r}, "operationId": "op-e2e"'
            "}}"
            "}))\n"
        )
    cuerpo += (
        "else:\n"
        '    if argv[:2] == ["worktree", "rm"]:\n'
        '        print(json.dumps({"ok": True, "result": {"removed": True}}))\n'
        "    else:\n"
        f'        with open({str(contador)!r}, "a") as archivo:\n'
        '            archivo.write("chat\\n")\n'
        '        print(json.dumps({"outcome": {"kind": "structured", "sessionId": "orca_e2e"}}))\n'
    )
    orca.write_text("#!/usr/bin/env python3\n" + cuerpo, encoding="utf-8")
    orca.chmod(0o755)
    config = puente.Config(
        core_url=server.url,
        pin=server.pin,
        token_file=token_file,
        worktree=str(tmp_path),
        state_dir=tmp_path / "estado-puente",
        orca_bin=str(orca),
        launch_timeout=5.0 if orca_sleep else 10.0,
    )
    return server, reloj, config, contador


def _chats(contador: Path) -> int:
    if not contador.exists():
        return 0
    return len(contador.read_text(encoding="utf-8").split())


def _estado(server, encargo_id: str) -> str:
    return server._encargos.obtener(encargo_id)["estado"]


async def test_e2e_corte_antes_de_lanzar(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        config = puente.Config(**{**config.__dict__, "orca_bin": str(tmp_path / "no-existe")})
        cliente = ClienteGuion(config)
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        sano, motivo = puente.SaludOrca(config).comprobar()
        assert sano is False
        assert "FileNotFoundError" in motivo
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 0
        assert _estado(server, encargo["id"]) == "en_espera"
    finally:
        await server.stop()


async def test_e2e_orca_desaparece_despues_de_salud(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        efimero = tmp_path / "orca-efimero"
        efimero.write_text(
            "#!/usr/bin/env python3\n"
            "import json, os, sys\n"
            'if sys.argv[1:2] == ["status"]:\n'
            '    print(json.dumps({"ok": True, "result": {"runtime": {"reachable": True}}}))\n'
            "    os.unlink(__file__)\n"
            "else:\n"
            '    print(json.dumps({"outcome": {"kind": "structured", "sessionId": "x"}}))\n',
            encoding="utf-8",
        )
        efimero.chmod(0o755)
        config = puente.Config(**{**config.__dict__, "orca_bin": str(efimero)})
        cliente = ClienteGuion(config)
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 0
        assert _estado(server, encargo["id"]) == "fallido"
    finally:
        await server.stop()


async def test_e2e_corte_durante_el_lanzamiento(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path, orca_sleep=30)
    try:
        cliente = ClienteGuion(config)
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        datos = server._encargos.obtener(encargo["id"])
        assert datos["estado"] == "fallido"
        # R6: un fallido por duda acepta después el reporte real del chat.
        await asyncio.to_thread(
            cliente.reportar,
            encargo["id"],
            "trabajando",
            intento=1,
            reportante="chat",
        )
        assert _estado(server, encargo["id"]) == "trabajando"
        assert _chats(contador) == 1
    finally:
        await server.stop()


async def test_e2e_respuesta_perdida_al_reportar_trabajando(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.perder_tras = {"trabajando"}
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "trabajando"
        cliente.perder_tras = set()
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        assert not (config.state_dir / "lanzamiento.json").exists()
    finally:
        await server.stop()


async def test_e2e_respuesta_perdida_al_reportar_listo_desde_el_chat(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        real = puente.Puente(config, cliente=ClienteGuion(config))
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is True
        cliente = ClienteGuion(config)
        cliente.perder_tras = {"listo"}
        with pytest.raises(puente.CoreNoDisponible):
            await asyncio.to_thread(
                cliente.reportar,
                encargo["id"],
                "listo",
                resumen="quedó listo",
                intento=1,
                reportante="chat",
            )
        puente.encolar_reporte(
            config.state_dir,
            {"id": encargo["id"], "estado": "listo", "resumen": "quedó listo", "intento": 1},
        )
        cliente.perder_tras = set()
        real2 = puente.Puente(config, cliente=cliente)
        assert await asyncio.to_thread(real2.una_vez) is False
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "listo"
        assert puente.leer_reportes(config.state_dir) == []
    finally:
        await server.stop()


async def test_e2e_encargo_vencido_y_reentregado_no_abre_otro(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.fallar_antes = {"trabajando"}
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        cliente.fallar_antes = set()
        (config.state_dir / "lanzamiento.json").unlink()
        reloj.avanza(301)
        assert server._encargos.consultar()["activos"][0]["estado"] == "en_espera"
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is True
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "trabajando"
    finally:
        await server.stop()


async def test_e2e_estado_borrado_no_abre_otro(tmp_path: Path) -> None:
    import shutil

    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.fallar_antes = {"trabajando"}
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        shutil.rmtree(config.state_dir)
        cliente.fallar_antes = set()
        reloj.avanza(301)
        server._encargos.consultar()
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is True
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "fallido"
    finally:
        await server.stop()


async def test_e2e_estado_ilegible_no_toma(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        config.state_dir.mkdir(parents=True, exist_ok=True)
        (config.state_dir / "lanzamiento.json").write_text("{roto", encoding="utf-8")
        real = puente.Puente(config, cliente=ClienteGuion(config))
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 0
        assert _estado(server, encargo["id"]) == "en_espera"
    finally:
        await server.stop()


async def test_e2e_dos_puentes_solo_uno_toma(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        candado = puente.bloquear_estado(config.state_dir)
        try:
            with pytest.raises(puente.YaHayPuente):
                puente.bloquear_estado(config.state_dir)
        finally:
            import os

            os.close(candado)
        real = puente.Puente(config, cliente=ClienteGuion(config))
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is True
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "trabajando"
    finally:
        await server.stop()


@pytest.mark.parametrize("codigo", [400, 401, 404, 503])
async def test_e2e_reporte_rechazado_no_abre_otro(tmp_path: Path, codigo: int) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.rechazar = {"trabajando": codigo}
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        estado = _estado(server, encargo["id"])
        assert estado in ("tomado", "cancelado")
        cliente.rechazar = {}
        await asyncio.to_thread(real.una_vez)
        assert _chats(contador) == 1
    finally:
        await server.stop()


async def test_e2e_409_real_por_cancelacion_no_abre_otro(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        cliente.antes_de_reportar = lambda: server._encargos.cancelar(encargo["id"])
        real = puente.Puente(config, cliente=cliente)
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 1
        assert _estado(server, encargo["id"]) == "cancelado"
        cliente.antes_de_reportar = None
        await asyncio.to_thread(real.una_vez)
        assert _chats(contador) == 1
    finally:
        await server.stop()


async def test_e2e_respuesta_perdida_al_tomar_no_abre_dos_chats(tmp_path: Path) -> None:
    """Se acepta perder una toma (y esperar al vencimiento) antes que abrir dos chats."""
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.perder_tomar = True
        real = puente.Puente(config, cliente=cliente)
        encargo, _ = server._encargos.encargar("ordena los respaldos", call_id="c1", session_id="s1")
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 0
        # La respuesta se perdió pero Core ya lo marcó tomado: no se entrega dos veces.
        assert await asyncio.to_thread(real.una_vez) is False
        assert _chats(contador) == 0
        assert _estado(server, encargo["id"]) == "tomado"
        # Al vencer el plazo vuelve a la cola con un intento más. Como no hay
        # constancia de que el intento perdido abriera, se prefiere fallar a
        # abrir un chat que podría duplicar el trabajo.
        reloj.avanza(301)
        cliente.perder_tomar = False
        assert await asyncio.to_thread(real.una_vez) is True
        assert _chats(contador) == 0
        assert _estado(server, encargo["id"]) == "fallido"
    finally:
        await server.stop()


WID_E2E = "repo::/tmp/encargos-e2e::workspace:w1"


def _poner_agentes_e2e(tmp_path: Path, cuando: float) -> None:
    (tmp_path / "agents.json").write_text(
        json.dumps(
            {
                "ok": True,
                "result": {
                    "agents": [
                        {
                            "orcaSessionId": "orca_e2e",
                            "worktreeId": WID_E2E,
                            "state": "done",
                            "updatedAt": int(cuando * 1000),
                        }
                    ],
                    "truncated": False,
                },
            }
        ),
        encoding="utf-8",
    )


def _poner_worktrees_e2e(tmp_path: Path) -> None:
    (tmp_path / "worktrees.json").write_text(
        json.dumps(
            {
                "ok": True,
                "result": {"worktrees": [{"id": WID_E2E}], "truncated": False},
            }
        ),
        encoding="utf-8",
    )


def _cierres_e2e(tmp_path: Path) -> list[list[str]]:
    ruta = tmp_path / "llamadas.jsonl"
    if not ruta.exists():
        return []
    llamadas = [json.loads(linea) for linea in ruta.read_text(encoding="utf-8").splitlines()]
    return [
        llamada
        for llamada in llamadas
        if len(llamada) >= 2 and llamada[0] == "worktree" and llamada[1] == "rm"
    ]


def _espacios_e2e(config) -> dict:
    ruta = config.state_dir / estado_puente.ESPACIOS
    if not ruta.exists():
        return {}
    return json.loads(ruta.read_text(encoding="utf-8")).get("espacios", {})


async def _preparar_reentrega(tmp_path: Path, server, reloj, config, mono):
    cliente = ClienteGuion(config)
    cliente.rechazar = {"trabajando": 409}
    real = puente.Puente(config, cliente=cliente, clock=reloj, monotonic=mono)
    encargo, _ = server._encargos.encargar(
        "ordena los respaldos", call_id="c1", session_id="s1"
    )
    reloj.avanza(1)
    assert await asyncio.to_thread(real.una_vez) is False
    assert _chats(tmp_path / "chats.txt") == 1
    cliente.rechazar = {}
    reloj.avanza(301)
    mono.avanza(301)
    assert await asyncio.to_thread(real.una_vez) is True
    assert _chats(tmp_path / "chats.txt") == 1
    espacios = _espacios_e2e(config)
    assert espacios[encargo["id"]][0]["intento"] == 2
    _poner_agentes_e2e(tmp_path, reloj.ahora - 10000)
    _poner_worktrees_e2e(tmp_path)
    return real, encargo


async def test_e2e_un_trabajando_con_503_llega_en_la_vuelta_siguiente(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    try:
        cliente = ClienteGuion(config)
        cliente.rechazar = {"trabajando": 503}
        real = puente.Puente(config, cliente=cliente, clock=reloj)
        encargo, _ = server._encargos.encargar(
            "ordena los respaldos", call_id="c1", session_id="s1"
        )
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _estado(server, encargo["id"]) == "tomado"
        cliente.rechazar = {}
        reloj.avanza(301)
        assert await asyncio.to_thread(real.una_vez) is False
        assert _estado(server, encargo["id"]) == "trabajando"
        assert not real.state_file.exists()
        assert _chats(tmp_path / "chats.txt") == 1
    finally:
        await server.stop()


async def test_e2e_reentrega_con_core_trabajando_no_cierra(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    mono = Reloj()
    try:
        real, encargo = await _preparar_reentrega(tmp_path, server, reloj, config, mono)
        assert _estado(server, encargo["id"]) == "trabajando"
        await asyncio.to_thread(real.una_vez)
        reloj.avanza(3600)
        mono.avanza(3600)
        await asyncio.to_thread(real.una_vez)
        assert _cierres_e2e(tmp_path) == []
        assert encargo["id"] in _espacios_e2e(config)
    finally:
        await server.stop()


async def test_e2e_reentrega_con_core_fallido_cierra_a_las_24_horas(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    mono = Reloj()
    try:
        real, encargo = await _preparar_reentrega(tmp_path, server, reloj, config, mono)
        server._encargos.reportar(
            encargo["id"], "fallido", resumen="no pude", intento=2
        )
        await asyncio.to_thread(real.una_vez)
        reloj.avanza(660)
        mono.avanza(660)
        await asyncio.to_thread(real.una_vez)
        assert _cierres_e2e(tmp_path) == []
        assert encargo["id"] in _espacios_e2e(config)
        reloj.avanza(86400)
        mono.avanza(86400)
        await asyncio.to_thread(real.una_vez)
        assert len(_cierres_e2e(tmp_path)) == 1
        assert encargo["id"] not in _espacios_e2e(config)
    finally:
        await server.stop()


async def test_e2e_reentrega_con_core_espera_ok_no_cierra(tmp_path: Path) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    mono = Reloj()
    try:
        real, encargo = await _preparar_reentrega(tmp_path, server, reloj, config, mono)
        server._encargos.reportar(
            encargo["id"], "espera_ok", resumen="¿lo hago?", intento=2
        )
        await asyncio.to_thread(real.una_vez)
        for _ in range(3):
            reloj.avanza(86400)
            mono.avanza(86400)
            await asyncio.to_thread(real.una_vez)
        assert _cierres_e2e(tmp_path) == []
        assert encargo["id"] in _espacios_e2e(config)
    finally:
        await server.stop()


async def test_e2e_espera_ok_viejo_en_cola_se_reporta_con_intento_vigente(
    tmp_path: Path,
) -> None:
    server, reloj, config, contador = await _montar(tmp_path)
    mono = Reloj()
    try:
        cliente = ClienteGuion(config)
        cliente.rechazar = {"trabajando": 409}
        real = puente.Puente(config, cliente=cliente, clock=reloj, monotonic=mono)
        encargo, _ = server._encargos.encargar(
            "ordena los respaldos", call_id="c1", session_id="s1"
        )
        reloj.avanza(1)
        assert await asyncio.to_thread(real.una_vez) is False
        puente.encolar_reporte(
            config.state_dir,
            {
                "id": encargo["id"],
                "estado": "espera_ok",
                "resumen": "¿lo hago?",
                "intento": 1,
            },
        )
        reloj.avanza(301)
        mono.avanza(301)
        cliente.rechazar = {"espera_ok": 503}
        assert await asyncio.to_thread(real.una_vez) is True
        assert _estado(server, encargo["id"]) == "trabajando"
        assert len(puente.leer_reportes(config.state_dir)) == 1
        _poner_agentes_e2e(tmp_path, reloj.ahora - 10000)
        _poner_worktrees_e2e(tmp_path)
        cliente.rechazar = {}
        await asyncio.to_thread(real.una_vez)
        assert _estado(server, encargo["id"]) == "espera_ok"
        assert puente.leer_reportes(config.state_dir) == []
        for _ in range(3):
            reloj.avanza(86400)
            mono.avanza(86400)
            await asyncio.to_thread(real.una_vez)
        assert _cierres_e2e(tmp_path) == []
        assert encargo["id"] in _espacios_e2e(config)
    finally:
        await server.stop()
