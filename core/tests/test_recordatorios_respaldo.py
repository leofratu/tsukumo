"""Un archivo ilegible que no se puede apartar no se sobrescribe."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from nucleo.devices import enroll
from nucleo.recordatorios import buscar_archivo
from test_core import request, start_core

ROTO = b"{ no es json"


def _impedir(monkeypatch: pytest.MonkeyPatch, ruta: Path, como: str) -> None:
    if como == "no_se_mueve":
        original = Path.replace

        def _falla(self, destino):
            if self == ruta:
                raise OSError(13, "denied")
            return original(self, destino)

        monkeypatch.setattr(Path, "replace", _falla)
        return
    existe = Path.exists
    monkeypatch.setattr(
        Path, "exists", lambda self: ".corrupto-" in self.name or existe(self)
    )


@pytest.mark.parametrize("como", ["no_se_mueve", "sin_nombre_libre"])
async def test_sin_respaldo_nadie_ve_una_lista_vacia_ni_pisa_el_archivo(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, como: str
) -> None:
    server, _path = await start_core(tmp_path)
    try:
        # El bucle de avisos se prueba llamando al almacén, sin competir con él.
        await server._avisos.parar()
        store = server._recordatorios
        assert store is not None
        ruta = buscar_archivo(server.config.data_dir)
        ruta.write_bytes(ROTO)
        tablet = enroll(server.config.data_dir, "tablet")
        _impedir(monkeypatch, ruta, como)

        estado, cuerpo, _ = await request(server, "GET", "/v1/recordatorios", token=tablet)
        assert (estado, json.loads(cuerpo)) == (503, {"error": "recordatorios_ilegibles"})

        voz = server._herramientas._run_recordatorio_tool
        assert voz("consultar_recordatorios", {}) == {
            "result": "No pude leer los recordatorios.",
            "is_error": True,
        }
        assert voz("crear_recordatorio", {"tipo": "temporizador", "en_minutos": 5}) == {
            "result": "No pude guardarlo. No quedó puesto.",
            "is_error": True,
        }

        for programado in (store.avisos, store.segundos_hasta_proximo):
            with pytest.raises(OSError):
                programado()

        assert ruta.read_bytes() == ROTO

        # Sin reiniciar: la siguiente llamada vuelve a intentar apartarlo.
        monkeypatch.undo()
        estado, cuerpo, _ = await request(server, "GET", "/v1/recordatorios", token=tablet)
        assert (estado, json.loads(cuerpo)["recordatorios"]) == (200, [])
        respaldos = list(server.config.data_dir.glob("recordatorios.corrupto-*"))
        assert [respaldo.read_bytes() for respaldo in respaldos] == [ROTO]
    finally:
        await server.stop()
