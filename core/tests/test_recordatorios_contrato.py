"""Contrato nuevo de la tablet: revisiones, cierres publicados y pedidos ordenados."""

from __future__ import annotations

import asyncio
from datetime import datetime
import importlib
import json
from pathlib import Path
import shutil
import sys
import threading
import time
from zoneinfo import ZoneInfo

import aiohttp
import pytest

import nucleo.recordatorios as modulo
from nucleo.recordatorios import (
    CIERRE_PUBLICO_S,
    CONTRATO,
    Desactualizado,
    HoraInvalida,
    NoExiste,
    Recordatorios,
    buscar_archivo,
)

TZ = ZoneInfo("America/Santiago")


class Reloj:
    def __init__(self, iso: str) -> None:
        self.ahora = datetime.fromisoformat(iso).replace(tzinfo=TZ).timestamp()

    def __call__(self) -> float:
        return self.ahora

    def avanza(self, segundos: float) -> None:
        self.ahora += segundos

    def local(self) -> datetime:
        return datetime.fromtimestamp(self.ahora, TZ)


def _store(tmp_path: Path, reloj: Reloj) -> Recordatorios:
    return Recordatorios(tmp_path, clock=reloj, timezone="America/Santiago")


def _datos(tmp_path: Path) -> dict:
    return json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))


def _cerrado(vista: dict, ocurrencia: str) -> dict:
    return next(c for c in vista["cerrados"] if c["ocurrencia"] == ocurrencia)


def _alarma_sonando(tmp_path: Path, reloj: Reloj, texto: str = "despertar"):
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto=texto, en_minutos=1)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    return store, item, aviso["ocurrencia"]


def test_get_agrega_contrato_revision_y_cerrados(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=10)
    ocurrencia = f"{item['id']}:{int(item['proxima'])}"
    vista = store.proximas()
    assert vista["contrato"] == CONTRATO == 2
    assert vista["servidor"] == int(reloj.ahora)
    assert vista["cerrados"] == []
    entrada = vista["recordatorios"][0]
    assert entrada["ocurrencia"] == ocurrencia
    assert entrada["revision"] == 0


def test_la_revision_sube_con_cambios_de_persona_o_core(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    ocurrencia = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    primero = store.posponer(ocurrencia, 10)
    assert primero["revision"] == 1
    segundo = store.posponer(ocurrencia, 5)
    assert segundo["revision"] == 2
    visto = store.visto(ocurrencia)
    assert visto["revision"] == 3
    assert store.visto(ocurrencia)["revision"] == 3
    assert _cerrado(store.proximas(), ocurrencia)["revision"] == 3
    assert _datos(tmp_path)["items"][0]["ocurrencias"][0]["revision"] == 3
    assert due != primero["vencimiento"]


def test_virtual_lleva_revision_cero_y_materializar_no_la_baja(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="diaria", hora="07:00", repeticion="diaria")
    virtual = store.proximas()["recordatorios"][0]
    assert virtual["revision"] == 0
    reloj.avanza(3600 + 5)
    material = store.proximas()["recordatorios"][0]
    assert material["ocurrencia"] == virtual["ocurrencia"]
    assert material["revision"] == 0
    assert store.visto(material["ocurrencia"])["revision"] == 1


def test_motivos_de_cierre_visto_cancelado_y_agotado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="vista", en_minutos=1)
    oc_vista = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc_vista)
    item2, _ = store.crear("alarma", texto="cancelada", en_minutos=2)
    oc_cancel = f"{item2['id']}:{int(item2['proxima'])}"
    store.cancelar(id=item2["id"])
    vista = store.proximas()
    assert _cerrado(vista, oc_vista)["motivo"] == "visto"
    assert _cerrado(vista, oc_cancel)["motivo"] == "cancelado"


def test_agotado_a_los_diez_min_y_perdido_se_publican_agotado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, _item, oc = _alarma_sonando(tmp_path, reloj)
    reloj.avanza(601)
    vista = store.proximas()
    assert vista["recordatorios"] == []
    agotado = _cerrado(vista, oc)
    assert agotado["motivo"] == "agotado"
    assert agotado["revision"] == 1

    reloj2 = Reloj("2026-12-22T13:00:00")
    store2 = _store(tmp_path / "perdido", reloj2)
    item, _ = store2.crear("alarma", texto="perdida", en_minutos=1)
    oc2 = f"{item['id']}:{int(item['proxima'])}"
    reloj2.avanza(61 * 60 + 1)
    store2.avisos()
    vista2 = store2.proximas()
    assert _cerrado(vista2, oc2)["motivo"] == "agotado"


def test_una_ocurrencia_no_esta_en_recordatorios_y_cerrados_a_la_vez(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=10)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    store.posponer(oc, 5)
    vista = store.proximas()
    ids_activos = {r["ocurrencia"] for r in vista["recordatorios"]}
    ids_cerrados = {c["ocurrencia"] for c in vista["cerrados"]}
    assert oc in ids_activos
    assert not ids_activos & ids_cerrados
    store.visto(oc)
    vista = store.proximas()
    assert oc not in {r["ocurrencia"] for r in vista["recordatorios"]}
    assert oc in {c["ocurrencia"] for c in vista["cerrados"]}


def test_cierre_se_publica_setenta_minutos_y_poda_despues(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=1)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    reloj.avanza(CIERRE_PUBLICO_S)
    assert oc in {c["ocurrencia"] for c in store.proximas()["cerrados"]}
    store.crear("recordatorio", texto="otro", en_minutos=30)
    assert oc in {c["ocurrencia"] for c in _datos(tmp_path)["cerrados"]}
    reloj.avanza(1)
    assert oc not in {c["ocurrencia"] for c in store.proximas()["cerrados"]}
    store.crear("recordatorio", texto="tercero", en_minutos=30)
    assert oc not in {c["ocurrencia"] for c in _datos(tmp_path)["cerrados"]}


def test_tope_de_cerrados_conserva_los_mas_recientes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(modulo, "MAX_CERRADOS", 3)
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    ocurrencias = []
    for indice in range(5):
        item, _ = store.crear("alarma", texto=f"alarma {indice}", en_minutos=10)
        oc = f"{item['id']}:{int(item['proxima'])}"
        store.visto(oc)
        ocurrencias.append(oc)
        reloj.avanza(1)
    cerrados = [c["ocurrencia"] for c in store.proximas()["cerrados"]]
    assert cerrados == ocurrencias[-3:]


def test_posponer_ordenado_fija_hasta_exacto_y_retry_no_cambia(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    visto = int(item["proxima"])
    hasta = visto + 120
    primero = store.posponer(oc, vencimiento=visto, hasta=hasta)
    assert primero["vencimiento"] == hasta
    assert primero["revision"] == 1
    assert primero["estado"] == "pendiente"
    reloj.avanza(10)
    retry = store.posponer(oc, vencimiento=visto, hasta=hasta)
    assert retry["vencimiento"] == hasta
    assert retry["revision"] == 1
    assert store.posponer(oc, 100, vencimiento=visto, hasta=hasta)["revision"] == 1


@pytest.mark.parametrize("atraso", [30, 15 * 60])
def test_posponer_ordenado_llega_tarde_y_usa_hasta(
    tmp_path: Path, atraso: int
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=1)
    oc = f"{item['id']}:{int(item['proxima'])}"
    visto = int(item["proxima"])
    hasta = visto + 300
    reloj.avanza(60 + atraso)
    resultado = store.posponer(oc, vencimiento=visto, hasta=hasta)
    assert resultado["vencimiento"] == hasta
    assert resultado["estado"] == "pendiente"
    assert resultado["revision"] == 1


def test_posponer_ordenado_rechaza_vencimiento_actual_distinto(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    visto = int(item["proxima"])
    primero = visto + 120
    store.posponer(oc, vencimiento=visto, hasta=primero)
    with pytest.raises(Desactualizado) as error:
        store.posponer(oc, vencimiento=visto, hasta=primero + 300)
    assert error.value.vencimiento == primero
    assert error.value.revision == 1
    assert _datos(tmp_path)["items"][0]["ocurrencias"][0]["due"] == primero


def test_posponer_ordenado_valida_hasta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    visto = int(item["proxima"])
    with pytest.raises(HoraInvalida):
        store.posponer(oc, vencimiento=visto)
    with pytest.raises(HoraInvalida):
        store.posponer(oc, hasta=visto + 60)
    with pytest.raises(HoraInvalida):
        store.posponer(oc, vencimiento=visto, hasta=visto)
    with pytest.raises(HoraInvalida):
        store.posponer(oc, vencimiento=visto, hasta=int(reloj.ahora) + 3600 + 61)
    resultado = store.posponer(
        oc, 5, vencimiento=visto, hasta=int(reloj.ahora) + 1800
    )
    assert resultado["vencimiento"] == int(reloj.ahora) + 1800
    assert resultado["revision"] == 1


def test_posponer_sin_campos_nuevos_sigue_igual(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    resultado = store.posponer(oc, 7)
    assert resultado["vencimiento"] == int(reloj.ahora) + 7 * 60
    assert resultado["estado"] == "pendiente"
    assert resultado["revision"] == 1


def test_posponer_mas_corto_desde_otra_parte_sube_revision(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=1)
    oc = f"{item['id']}:{int(item['proxima'])}"
    visto = int(item["proxima"])
    reloj.avanza(120)
    hasta = int(reloj.ahora) + 60
    resultado = store.posponer(oc, vencimiento=visto, hasta=hasta)
    assert resultado["vencimiento"] == hasta
    assert resultado["vencimiento"] < int(reloj.ahora) + 600
    assert resultado["revision"] == 1
    assert store.proximas()["recordatorios"][0]["revision"] == 1


def test_visto_con_vencimiento_compara_y_409_si_es_viejo(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    viejo = int(item["proxima"])
    nuevo = viejo + 120
    store.posponer(oc, vencimiento=viejo, hasta=nuevo)
    with pytest.raises(Desactualizado) as error:
        store.visto(oc, vencimiento=viejo)
    assert error.value.vencimiento == nuevo
    assert error.value.revision == 1
    vista = store.proximas()["recordatorios"][0]
    assert vista["vencimiento"] == nuevo
    assert vista["estado"] == "pendiente"
    assert store.visto(oc, vencimiento=nuevo)["revision"] == 2


def test_visto_sin_vencimiento_funciona_como_hoy(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    resultado = store.visto(oc)
    assert resultado["estado"] == "visto"
    assert resultado["revision"] == 1


def test_cancelar_por_voz_encuentra_agotado_a_los_11_min_y_no_a_los_25(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, item, oc = _alarma_sonando(tmp_path, reloj, "despertar")
    reloj.avanza(11 * 60)
    cancelado = store.cancelar(texto="despertar")
    assert cancelado["id"] == item["id"]
    cerrado = _cerrado(store.proximas(), oc)
    assert cerrado["motivo"] == "cancelado"
    assert cerrado["revision"] == 2
    with pytest.raises(NoExiste):
        store.cancelar(texto="otra")

    reloj2 = Reloj("2026-12-22T13:00:00")
    store2, _item2, oc2 = _alarma_sonando(tmp_path / "tarde", reloj2, "despertar")
    reloj2.avanza(10 * 60 + 15 * 60)
    with pytest.raises(NoExiste):
        store2.cancelar(texto="despertar")
    assert _cerrado(store2.proximas(), oc2)["motivo"] == "agotado"


def test_cancelar_por_voz_con_varios_agotados_pide_precisar(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item1, _ = store.crear("alarma", texto="despertar uno", en_minutos=1)
    item2, _ = store.crear("alarma", texto="despertar dos", en_minutos=1)
    reloj.avanza(60)
    avisos = store.avisos()
    for aviso in avisos:
        store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(10 * 60 + 30)
    with pytest.raises(modulo.NecesitaPrecision) as error:
        store.cancelar(texto="despertar")
    assert len(error.value.candidatos) == 2
    assert item1["id"] and item2["id"]


def test_cancelar_repetida_con_ocurrencia_virtual_de_manana(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T08:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    store.cancelar(id=item["id"])
    manana = int(
        datetime.fromisoformat("2026-12-23T07:00:00").replace(tzinfo=TZ).timestamp()
    )
    oc = f"{item['id']}:{manana}"
    vista = store.proximas()
    assert vista["recordatorios"] == []
    cerrado = _cerrado(vista, oc)
    assert cerrado["vencimiento"] == manana
    assert cerrado["motivo"] == "cancelado"
    assert cerrado["revision"] == 1


def test_cancelar_repetida_marca_agotada_reciente_como_cancelado(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(3600)
    aviso = store.avisos()[0]
    oc = aviso["ocurrencia"]
    store.confirmar(oc, envio=aviso["envio"])
    reloj.avanza(601)
    store.proximas()
    assert _cerrado(store.proximas(), oc)["motivo"] == "agotado"
    cancelado = store.cancelar(texto="diaria")
    assert cancelado["id"] == item["id"]
    cerrado = _cerrado(store.proximas(), oc)
    assert cerrado["motivo"] == "cancelado"
    assert cerrado["revision"] == 2


def test_reinicio_entre_cierre_y_get_publica_cerrado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, _item, oc = _alarma_sonando(tmp_path, reloj)
    reloj.avanza(601)
    store.proximas()
    otro = _store(tmp_path, reloj)
    vista = otro.proximas()
    assert vista["recordatorios"] == []
    assert _cerrado(vista, oc)["motivo"] == "agotado"


def test_fallo_de_disco_no_da_por_hecho_visto_ni_posponer(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])

    def _lleno(ruta, payload):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(modulo, "write_private", _lleno)
    with pytest.raises(OSError):
        store.visto(oc)
    with pytest.raises(OSError):
        store.posponer(oc, vencimiento=due, hasta=due + 120)
    monkeypatch.undo()
    vista = store.proximas()["recordatorios"][0]
    assert vista["vencimiento"] == due
    assert vista["estado"] == "pendiente"
    assert vista["revision"] == 0
    assert store.proximas()["cerrados"] == []


def test_concurrencia_de_visto_y_posponer(tmp_path: Path) -> None:
    for intento in range(5):
        reloj = Reloj("2026-12-22T13:00:00")
        ruta = tmp_path / f"c{intento}"
        store = _store(ruta, reloj)
        item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
        oc = f"{item['id']}:{int(item['proxima'])}"
        due = int(item["proxima"])
        hasta = due + 120
        barrera = threading.Barrier(2)
        errores: list[BaseException] = []
        resultados: list[object] = []

        def visto() -> None:
            barrera.wait()
            try:
                resultados.append(store.visto(oc, vencimiento=due))
            except Desactualizado as exc:
                errores.append(exc)

        def posponer() -> None:
            barrera.wait()
            try:
                resultados.append(
                    store.posponer(oc, vencimiento=due, hasta=hasta, now=due)
                )
            except Desactualizado as exc:
                errores.append(exc)

        hilos = [threading.Thread(target=visto), threading.Thread(target=posponer)]
        for hilo in hilos:
            hilo.start()
        for hilo in hilos:
            hilo.join()
        assert len(resultados) >= 1
        datos = _datos(ruta)
        ocurrencia = datos["items"][0]["ocurrencias"][0]
        assert isinstance(ocurrencia["revision"], int)
        if any(r.get("vencimiento") == hasta for r in resultados if isinstance(r, dict)):
            assert ocurrencia["due"] == hasta
            assert int(ocurrencia["revision"]) >= 1


def test_posponer_ordenado_no_revive_un_visto_por_la_persona(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    store.visto(oc)
    with pytest.raises(Desactualizado) as error:
        store.posponer(oc, vencimiento=due, hasta=due + 120)
    assert error.value.vencimiento == due
    assert error.value.revision == 1
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert guardada["due"] == due
    assert guardada["estado"] == "visto"
    assert guardada["motivo_cierre"] == "visto"
    vista = store.proximas()
    assert oc not in {r["ocurrencia"] for r in vista["recordatorios"]}
    assert _cerrado(vista, oc)["motivo"] == "visto"


def test_posponer_ordenado_rechaza_visto_aunque_el_actual_sea_hasta(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    hasta = due + 120
    store.posponer(oc, vencimiento=due, hasta=hasta)
    store.visto(oc)
    with pytest.raises(Desactualizado) as error:
        store.posponer(oc, vencimiento=due, hasta=hasta)
    assert error.value.vencimiento == hasta
    assert error.value.revision == 2
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert guardada["due"] == hasta
    assert guardada["estado"] == "visto"
    assert guardada["revision"] == 2


def test_posponer_ordenado_se_aplica_sobre_agotado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, item, oc = _alarma_sonando(tmp_path, reloj, "despertar")
    due = int(item["proxima"])
    reloj.avanza(601)
    assert _cerrado(store.proximas(), oc)["motivo"] == "agotado"
    hasta = int(reloj.ahora) + 120
    resultado = store.posponer(oc, vencimiento=due, hasta=hasta)
    assert resultado["vencimiento"] == hasta
    assert resultado["estado"] == "pendiente"
    assert resultado["revision"] == 2
    vista = store.proximas()
    assert oc in {r["ocurrencia"] for r in vista["recordatorios"]}
    assert oc not in {c["ocurrencia"] for c in vista["cerrados"]}


def test_posponer_antiguo_con_minutos_sigue_reviviendo_un_visto(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    resultado = store.posponer(oc, 5)
    assert resultado["estado"] == "pendiente"
    assert resultado["vencimiento"] == int(reloj.ahora) + 300
    assert resultado["revision"] == 2


def test_archivo_antiguo_visto_sin_motivo_cierre_se_trata_como_cerrada_sola(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    store.visto(oc)
    ruta = buscar_archivo(tmp_path)
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    datos.pop("cerrados", None)
    guardada = datos["items"][0]["ocurrencias"][0]
    guardada.pop("motivo_cierre", None)
    guardada.pop("revision", None)
    ruta.write_text(json.dumps(datos), encoding="utf-8")
    otro = _store(tmp_path, reloj)
    hasta = due + 120
    resultado = otro.posponer(oc, vencimiento=due, hasta=hasta)
    assert resultado["vencimiento"] == hasta
    assert resultado["estado"] == "pendiente"
    assert resultado["revision"] == 1


def test_persistencia_compatible_con_el_core_anterior(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    codigo = (Path(__file__).parent / "datos" / "recordatorios_f484da0.py.txt").read_text(
        encoding="utf-8"
    )
    paquete = tmp_path / "viejo_pkg"
    paquete.mkdir()
    (paquete / "__init__.py").write_text("", encoding="utf-8")
    (paquete / "recordatorios.py").write_text(codigo, encoding="utf-8")
    shutil.copy(
        Path(modulo.__file__).with_name("fsutil.py"), paquete / "fsutil.py"
    )
    monkeypatch.syspath_prepend(str(tmp_path))
    viejo = importlib.import_module("viejo_pkg.recordatorios")

    reloj = Reloj("2026-12-22T13:00:00")

    ruta_nueva = tmp_path / "nueva"
    store = _store(ruta_nueva, reloj)
    store.crear("alarma", texto="activo", en_minutos=30)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    viejo_store = viejo.Recordatorios(
        ruta_nueva, clock=reloj, timezone="America/Santiago"
    )
    consulta = viejo_store.consultar()
    assert consulta[0]["texto"] == "activo"
    assert not list(ruta_nueva.glob("recordatorios.corrupto-*.json"))
    datos = _datos(ruta_nueva)
    assert datos["cerrados"][0]["motivo"] == "visto"

    ruta_vieja = tmp_path / "vieja"
    ruta_vieja.mkdir()
    viejo_store = viejo.Recordatorios(
        ruta_vieja, clock=reloj, timezone="America/Santiago"
    )
    viejo_item, _ = viejo_store.crear("alarma", texto="viejo", en_minutos=5)
    nuevo_store = _store(ruta_vieja, reloj)
    vista = nuevo_store.proximas()
    assert vista["contrato"] == 2
    assert vista["recordatorios"][0]["texto"] == "viejo"
    assert vista["recordatorios"][0]["revision"] == 0
    assert vista["cerrados"] == []
    assert not list(ruta_vieja.glob("recordatorios.corrupto-*.json"))
    assert viejo_item["texto"] == "viejo"


async def _post_raw(
    server, route: str, token: str, body: str | bytes | None
) -> tuple[int, str]:
    from test_core import ssl_context

    headers = {
        "Authorization": f"Bearer {token}",
        "Content-Type": "application/json; charset=utf-8",
    }
    timeout = aiohttp.ClientTimeout(total=5)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.post(
            f"{server.url}{route}",
            headers=headers,
            data=body,
            ssl=ssl_context(),
        ) as resp:
            texto = await resp.text()
            return resp.status, texto


async def test_http_contrato_completo_y_compatibilidad(tmp_path: Path) -> None:
    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        ahora = int(time.time())
        item, _ = store.crear("alarma", texto="despertar", en_minutos=20, now=ahora)
        oc = f"{item['id']}:{int(item['proxima'])}"
        due = int(item["proxima"])
        tablet = enroll(server.config.data_dir, "tablet")

        estado, cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=tablet
        )
        assert estado == 200
        datos = json.loads(cuerpo)
        assert datos["contrato"] == 2
        assert isinstance(datos["servidor"], int)
        assert datos["cerrados"] == []
        assert datos["recordatorios"][0]["revision"] == 0

        estado, cuerpo = await _post_raw(
            server,
            f"/v1/recordatorios/{oc}/visto",
            tablet,
            "",
        )
        assert estado == 200
        assert json.loads(cuerpo) == {
            "ocurrencia": oc,
            "estado": "visto",
            "revision": 1,
        }

        item2, _ = store.crear("alarma", texto="posponer", en_minutos=20, now=ahora)
        oc2 = f"{item2['id']}:{int(item2['proxima'])}"
        due2 = int(item2["proxima"])
        hasta2 = due2 + 60
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc2}/posponer",
            token=tablet,
            json_body={"minutos": 5},
        )
        assert estado == 200
        body = json.loads(cuerpo)
        assert set(body) == {"ocurrencia", "estado", "vencimiento", "revision"}
        assert body["revision"] == 1

        item3, _ = store.crear("alarma", texto="ordenado", en_minutos=20, now=ahora)
        oc3 = f"{item3['id']}:{int(item3['proxima'])}"
        due3 = int(item3["proxima"])
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc3}/posponer",
            token=tablet,
            json_body={"vencimiento": due3, "hasta": due3 + 60},
        )
        assert estado == 200
        assert json.loads(cuerpo)["vencimiento"] == due3 + 60
        assert json.loads(cuerpo)["revision"] == 1

        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc3}/posponer",
            token=tablet,
            json_body={"vencimiento": due3, "hasta": due3 + 60},
        )
        assert estado == 200
        assert json.loads(cuerpo)["revision"] == 1

        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc3}/posponer",
            token=tablet,
            json_body={"vencimiento": due3 + 60, "hasta": due3 + 180},
        )
        assert estado == 200
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc3}/posponer",
            token=tablet,
            json_body={"vencimiento": due3, "hasta": due3 + 300},
        )
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "desactualizado",
            "vencimiento": due3 + 180,
            "revision": 2,
        }

        for cuerpo_malo in (
            {"vencimiento": due3},
            {"hasta": due3 + 60},
            {"vencimiento": due3, "hasta": due3},
            {"vencimiento": due3, "hasta": due3 + 3600 + 61},
            {"vencimiento": True, "hasta": due3 + 60},
        ):
            estado, _cuerpo, _headers = await core_request(
                server,
                "POST",
                f"/v1/recordatorios/{oc3}/posponer",
                token=tablet,
                json_body=cuerpo_malo,
            )
            assert estado == 400

        estado, cuerpo = await _post_raw(
            server,
            f"/v1/recordatorios/{oc3}/visto",
            tablet,
            json.dumps({"vencimiento": due3}),
        )
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "desactualizado",
            "vencimiento": due3 + 180,
            "revision": 2,
        }
        estado, cuerpo = await _post_raw(
            server,
            f"/v1/recordatorios/{oc3}/visto",
            tablet,
            "{no-json",
        )
        assert estado == 400
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc3}/visto",
            token=tablet,
            json_body={"vencimiento": due3 + 180},
        )
        assert estado == 200
        assert json.loads(cuerpo)["revision"] == 3
    finally:
        await server.stop()


async def test_http_posponer_ordenado_no_revive_un_visto_en_ambos_ordenes(
    tmp_path: Path,
) -> None:
    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        ahora = int(time.time())
        tablet = enroll(server.config.data_dir, "tablet")

        item, _ = store.crear("alarma", texto="vista primero", en_minutos=20, now=ahora)
        oc = f"{item['id']}:{int(item['proxima'])}"
        due = int(item["proxima"])
        estado, cuerpo, _headers = await core_request(
            server, "POST", f"/v1/recordatorios/{oc}/visto", token=tablet
        )
        assert estado == 200
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc}/posponer",
            token=tablet,
            json_body={"vencimiento": due, "hasta": due + 120},
        )
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "desactualizado",
            "vencimiento": due,
            "revision": 1,
        }
        estado, cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=tablet
        )
        datos = json.loads(cuerpo)
        assert oc not in {r["ocurrencia"] for r in datos["recordatorios"]}
        assert _cerrado(datos, oc)["motivo"] == "visto"

        item2, _ = store.crear(
            "alarma", texto="posponer primero", en_minutos=20, now=ahora
        )
        oc2 = f"{item2['id']}:{int(item2['proxima'])}"
        due2 = int(item2["proxima"])
        hasta2 = due2 + 180
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc2}/posponer",
            token=tablet,
            json_body={"vencimiento": due2, "hasta": hasta2},
        )
        assert estado == 200
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc2}/visto",
            token=tablet,
            json_body={"vencimiento": due2},
        )
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "desactualizado",
            "vencimiento": hasta2,
            "revision": 1,
        }
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc2}/visto",
            token=tablet,
            json_body={"vencimiento": hasta2},
        )
        assert estado == 200
        assert json.loads(cuerpo)["revision"] == 2
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{oc2}/posponer",
            token=tablet,
            json_body={"vencimiento": due2, "hasta": hasta2},
        )
        assert estado == 409
        assert json.loads(cuerpo) == {
            "error": "desactualizado",
            "vencimiento": hasta2,
            "revision": 2,
        }
    finally:
        await server.stop()


async def test_http_visto_lee_el_cuerpo_como_texto_una_sola_vez(
    tmp_path: Path,
) -> None:
    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        ahora = int(time.time())
        item, _ = store.crear("alarma", texto="cuerpo", en_minutos=20, now=ahora)
        oc = f"{item['id']}:{int(item['proxima'])}"
        tablet = enroll(server.config.data_dir, "tablet")
        ruta = f"/v1/recordatorios/{oc}/visto"

        for cuerpo_malo in ("[]", "{no-json", b"\xff\xfe\x00"):
            estado, cuerpo = await _post_raw(server, ruta, tablet, cuerpo_malo)
            assert estado == 400
            assert json.loads(cuerpo) == {"error": "bad_request"}

        estado, cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=tablet
        )
        assert oc in {
            r["ocurrencia"] for r in json.loads(cuerpo)["recordatorios"]
        }

        for cuerpo in (
            None,
            "",
            "   \n\t ",
            json.dumps({"otro": 1}),
        ):
            estado, cuerpo = await _post_raw(server, ruta, tablet, cuerpo)
            assert estado == 200
            assert json.loads(cuerpo) == {
                "ocurrencia": oc,
                "estado": "visto",
                "revision": 1,
            }
    finally:
        await server.stop()
