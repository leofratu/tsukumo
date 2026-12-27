"""Ronda 3 del contrato de recordatorios: entradas corruptas, cierres de persona y rollback."""

from __future__ import annotations

import importlib
import json
from pathlib import Path
import random
import shutil
import sys
import time

import pytest

import nucleo.recordatorios as modulo
from nucleo.recordatorios import (
    CIERRE_PUBLICO_S,
    Desactualizado,
    HoraInvalida,
    NecesitaPrecision,
    NoExiste,
    OcurrenciaNoExiste,
    Recordatorios,
    YaCancelado,
    buscar_archivo,
)
from test_recordatorios_contrato import (
    Reloj,
    _alarma_sonando,
    _cerrado,
    _datos,
    _post_raw,
    _store,
)

TZ = "America/Santiago"


def _inyectar_cerrados(tmp_path: Path, cerrados: list) -> None:
    ruta = buscar_archivo(tmp_path)
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    datos["cerrados"] = cerrados
    ruta.write_text(json.dumps(datos), encoding="utf-8")


def _sin_corruptos(tmp_path: Path) -> bool:
    return not list(tmp_path.glob("recordatorios.corrupto-*.json"))


@pytest.fixture(scope="module")
def core_viejo(tmp_path_factory: pytest.TempPathFactory):
    codigo = (Path(__file__).parent / "datos" / "recordatorios_f484da0.py.txt").read_text(
        encoding="utf-8"
    )
    paquete = tmp_path_factory.mktemp("rollback") / "viejo_ronda3_pkg"
    paquete.mkdir()
    (paquete / "__init__.py").write_text("", encoding="utf-8")
    (paquete / "recordatorios.py").write_text(codigo, encoding="utf-8")
    shutil.copy(
        Path(modulo.__file__).with_name("fsutil.py"), paquete / "fsutil.py"
    )
    sys.path.insert(0, str(paquete.parent))
    try:
        yield importlib.import_module("viejo_ronda3_pkg.recordatorios")
    finally:
        sys.path.remove(str(paquete.parent))


# R1 -------------------------------------------------------------------------


@pytest.mark.parametrize(
    "malo",
    [
        {"motivo": "visto", "cerrado_at": 1797955200},
        {
            "ocurrencia": "x:1",
            "vencimiento": 1,
            "revision": 1,
            "motivo": "visto",
            "cerrado_at": "no-int",
        },
        {
            "ocurrencia": "x:1",
            "vencimiento": "bad",
            "revision": 1,
            "motivo": "visto",
            "cerrado_at": 1797955200,
        },
        {
            "ocurrencia": "x:1",
            "vencimiento": 1,
            "revision": True,
            "motivo": "visto",
            "cerrado_at": 1797955200,
        },
        {
            "ocurrencia": "x:1",
            "vencimiento": 1,
            "revision": 1,
            "motivo": "inventado",
            "cerrado_at": 1797955200,
        },
        {
            "ocurrencia": "   ",
            "vencimiento": 1,
            "revision": 1,
            "motivo": "visto",
            "cerrado_at": 1797955200,
        },
        {
            "ocurrencia": 123,
            "vencimiento": 1,
            "revision": 1,
            "motivo": "visto",
            "cerrado_at": 1797955200,
        },
        "basura",
        None,
    ],
)
def test_r1_cerrado_malo_se_descarta_sin_tumbar_get_ni_escrituras(
    tmp_path: Path, malo: object
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    _inyectar_cerrados(tmp_path, [malo])
    assert store.proximas()["cerrados"] == []
    assert store.avisos() == []
    otro, _ = store.crear("alarma", texto="otro", en_minutos=10)
    assert store.visto(oc)["revision"] == 1
    assert otro["id"]
    assert _sin_corruptos(tmp_path)


def test_r1_cerrado_no_dict_con_tope_no_rompe_guardar(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    validos = [
        {
            "ocurrencia": f"x:{indice}",
            "vencimiento": indice,
            "revision": 1,
            "motivo": "visto",
            "cerrado_at": int(reloj.ahora),
        }
        for indice in range(205)
    ]
    _inyectar_cerrados(tmp_path, ["basura"] + validos)
    assert store.proximas() is not None
    assert store.visto(oc)["revision"] == 1
    cerrados = _datos(tmp_path)["cerrados"]
    assert len(cerrados) <= modulo.MAX_CERRADOS
    assert all(isinstance(entrada, dict) for entrada in cerrados)
    assert _sin_corruptos(tmp_path)


def test_r1_log_de_descarte_no_trae_contenido_personal(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="secreto personal", en_minutos=5)
    _inyectar_cerrados(
        tmp_path,
        [{"ocurrencia": "x:1", "vencimiento": 1, "motivo": "visto"}],
    )
    caplog.clear()
    with caplog.at_level("WARNING", logger="nucleo.recordatorios"):
        store.proximas()
    assert any("descart" in registro.message for registro in caplog.records)
    assert "secreto personal" not in caplog.text
    assert "x:1" not in caplog.text


@pytest.mark.parametrize(
    "revision,motivo",
    [
        (True, ["raro"]),
        ("texto", 3),
        (-5, {"no": "es-texto"}),
        (2.5, None),
    ],
)
def test_r1_revision_y_motivo_raros_en_ocurrencia_se_normalizan(
    tmp_path: Path, revision: object, motivo: object
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    ruta = buscar_archivo(tmp_path)
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    ocurrencia = datos["items"][0]["ocurrencias"][0]
    ocurrencia["revision"] = revision
    if motivo is not None:
        ocurrencia["motivo_cierre"] = motivo
    ruta.write_text(json.dumps(datos), encoding="utf-8")
    otro = _store(tmp_path, reloj)
    vista = otro.proximas()["recordatorios"][0]
    assert vista["revision"] == 0
    assert isinstance(vista["revision"], int) and not isinstance(vista["revision"], bool)
    assert otro.visto(oc)["revision"] == 1
    assert _sin_corruptos(tmp_path)


# R2 -------------------------------------------------------------------------


def test_r2_visto_sobre_agotado_registra_cierre_de_persona(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, _item, oc = _alarma_sonando(tmp_path, reloj, "despertar")
    reloj.avanza(601)
    assert _cerrado(store.proximas(), oc)["motivo"] == "agotado"
    visto = store.visto(oc)
    assert visto["estado"] == "visto"
    assert visto["revision"] == 2
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert guardada["motivo_cierre"] == "visto"
    assert guardada["revision"] == 2
    vista = store.proximas()
    cerrado = _cerrado(vista, oc)
    assert cerrado["motivo"] == "visto"
    assert cerrado["revision"] == 2
    with pytest.raises(NoExiste):
        store.cancelar(texto="despertar")
    with pytest.raises(Desactualizado):
        store.posponer(oc, vencimiento=int(guardada["due"]), hasta=int(guardada["due"]) + 120)
    antes = _datos(tmp_path)
    reloj.avanza(5)
    repetido = store.visto(oc)
    assert repetido["revision"] == 2
    assert _datos(tmp_path)["cerrados"] == antes["cerrados"]


def test_r2_visto_sobre_perdido_registra_cierre_y_conserva_estado(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="perdida", en_minutos=1)
    oc = f"{item['id']}:{int(item['proxima'])}"
    reloj.avanza(61 * 60 + 1)
    store.avisos()
    assert _cerrado(store.proximas(), oc)["motivo"] == "agotado"
    visto = store.visto(oc)
    assert visto["estado"] == "perdido"
    assert visto["revision"] == 2
    cerrado = _cerrado(store.proximas(), oc)
    assert cerrado["motivo"] == "visto"
    assert cerrado["revision"] == 2
    with pytest.raises(Desactualizado):
        store.posponer(oc, vencimiento=int(item["proxima"]), hasta=int(item["proxima"]) + 120)


# R3 -------------------------------------------------------------------------


def test_r3_posponer_ordenado_no_se_bloquea_por_motivo_visto_en_activa(
    tmp_path: Path, core_viejo
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    store.visto(oc)
    viejo = core_viejo.Recordatorios(tmp_path, clock=reloj, timezone=TZ)
    viejo.posponer(oc, 10)
    nuevo = _store(tmp_path, reloj)
    actual = nuevo.proximas()["recordatorios"][0]["vencimiento"]
    assert actual != due
    resultado = nuevo.posponer(oc, vencimiento=actual, hasta=actual + 300)
    assert resultado["estado"] == "pendiente"
    assert resultado["vencimiento"] == actual + 300
    assert resultado["revision"] == 2
    vista = nuevo.proximas()
    assert oc in {r["ocurrencia"] for r in vista["recordatorios"]}
    assert oc not in {c["ocurrencia"] for c in vista["cerrados"]}


def test_r3_visto_sobre_perdido_cancelado_por_voz_no_cambia_cierre(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="perdida", hora="07:00", repeticion="diaria"
    )
    oc = f"{item['id']}:{int(item['proxima'])}"
    reloj.avanza(130 * 60)
    store.avisos()
    store.cancelar(id=item["id"])
    antes = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert antes["motivo_cierre"] == "cancelado"
    assert antes["estado"] == "perdido"
    visto = store.visto(oc)
    despues = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert visto["revision"] == antes["revision"]
    assert despues["motivo_cierre"] == "cancelado"
    assert despues["estado"] == "perdido"


@pytest.mark.parametrize("operacion", ["posponer", "visto", "cancelar"])
def test_r3_rollback_operacion_en_core_viejo_con_cerrados_viejos(
    tmp_path: Path, core_viejo, operacion: str
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    vista_item, _ = store.crear("alarma", texto="ya vista", en_minutos=5)
    oc_vista = f"{vista_item['id']}:{int(vista_item['proxima'])}"
    store.visto(oc_vista)
    item, _ = store.crear("alarma", texto="otra", en_minutos=10)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    viejo = core_viejo.Recordatorios(tmp_path, clock=reloj, timezone=TZ)
    if operacion == "posponer":
        viejo.posponer(oc, 10)
        nuevo = _store(tmp_path, reloj)
        vista = nuevo.proximas()
        actual = next(
            r["vencimiento"] for r in vista["recordatorios"] if r["ocurrencia"] == oc
        )
        assert oc not in {c["ocurrencia"] for c in vista["cerrados"]}
        assert oc_vista in {c["ocurrencia"] for c in vista["cerrados"]}
        resultado = nuevo.posponer(oc, vencimiento=actual, hasta=actual + 120)
        assert resultado["estado"] == "pendiente"
        assert resultado["revision"] == 1
    elif operacion == "visto":
        viejo.visto(oc)
        nuevo = _store(tmp_path, reloj)
        vista = nuevo.proximas()
        assert oc not in {r["ocurrencia"] for r in vista["recordatorios"]}
        assert oc_vista in {c["ocurrencia"] for c in vista["cerrados"]}
        resultado = nuevo.posponer(oc, vencimiento=due, hasta=due + 120)
        assert resultado["estado"] == "pendiente"
        assert resultado["revision"] == 1
    else:
        viejo.cancelar(id=item["id"])
        nuevo = _store(tmp_path, reloj)
        vista = nuevo.proximas()
        assert oc not in {r["ocurrencia"] for r in vista["recordatorios"]}
        assert oc_vista in {c["ocurrencia"] for c in vista["cerrados"]}
        with pytest.raises(YaCancelado):
            nuevo.posponer(oc, 5)
        with pytest.raises(NoExiste):
            nuevo.cancelar(id=item["id"])
    assert _sin_corruptos(tmp_path)


# R4 -------------------------------------------------------------------------


def test_r4_cancelar_registra_vencidos_y_responde_hora_correcta(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(3610)
    cancelado = store.cancelar(texto="diaria")
    assert cancelado["id"] == item["id"]
    assert cancelado["hora"] == "07:00"
    assert "07:00" in cancelado["cuando"]
    guardada = _datos(tmp_path)
    ocurrencias = guardada["items"][0]["ocurrencias"]
    hoy = next(o for o in ocurrencias if o["due"] == int(item["proxima"]))
    assert hoy["estado"] == "cancelado"
    assert hoy["motivo_cierre"] == "cancelado"
    cerrados = store.proximas()["cerrados"]
    ids = {c["ocurrencia"] for c in cerrados}
    assert f"{item['id']}:{int(item['proxima'])}" in ids
    assert any(c["vencimiento"] > int(item["proxima"]) for c in cerrados)


def test_r4_cancelar_no_guarda_cancelacion_si_falla(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(3610)
    with pytest.raises(NoExiste):
        store.cancelar(texto="no existe")
    guardada = _datos(tmp_path)
    assert not guardada["items"][0].get("cancelado")
    assert any(
        o["due"] == int(item["proxima"])
        for o in guardada["items"][0]["ocurrencias"]
    )

    reloj2 = Reloj("2026-12-22T13:00:00")
    otro = tmp_path / "precision"
    store2 = _store(otro, reloj2)
    store2.crear("recordatorio", texto="reunión", hora="16:55")
    store2.crear("recordatorio", texto="reunión", hora="17:55")
    ruta = buscar_archivo(otro)
    antes = ruta.read_bytes()
    with pytest.raises(NecesitaPrecision):
        store2.cancelar(texto="reunión")
    assert ruta.read_bytes() == antes


# R5 -------------------------------------------------------------------------


def test_r5_cancelar_agotada_por_hora_cierra_virtuales(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(3600)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    assert _cerrado(store.proximas(), aviso["ocurrencia"])["motivo"] == "agotado"
    cancelado = store.cancelar(hora="07:00")
    assert cancelado["id"] == item["id"]
    vista = store.proximas()
    assert vista["recordatorios"] == []
    cerrados = {c["ocurrencia"]: c for c in vista["cerrados"]}
    assert cerrados[aviso["ocurrencia"]]["motivo"] == "cancelado"
    assert cerrados[aviso["ocurrencia"]]["revision"] == 2
    assert len(cerrados) >= 2
    assert any(c["motivo"] == "cancelado" for c in cerrados.values())
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert guardada["estado"] == "cancelado"


def test_r5_cancelar_agotada_pospuesta_cierra_virtual_de_manana(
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
    store.posponer(oc, 15)
    reloj.avanza(900)
    aviso2 = store.avisos()[0]
    store.confirmar(aviso2["ocurrencia"], envio=aviso2["envio"])
    reloj.avanza(601)
    prom = store.proximas()
    assert _cerrado(prom, oc)["motivo"] == "agotado"
    reloj.avanza(59)
    cancelado = store.cancelar(hora="07:15")
    assert cancelado["id"] == item["id"]
    vista = store.proximas()
    cerrados = {c["ocurrencia"]: c for c in vista["cerrados"]}
    assert cerrados[oc]["motivo"] == "cancelado"
    assert len(cerrados) >= 2
    assert any(
        c["vencimiento"] > int(reloj.ahora) and c["motivo"] == "cancelado"
        for c in cerrados.values()
    )


def test_r5_cancelar_activa_repetida_cierra_materializada_y_virtuales(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(3610)
    store.proximas()
    store.cancelar(id=item["id"])
    vista = store.proximas()
    assert vista["recordatorios"] == []
    cerrados = vista["cerrados"]
    assert len(cerrados) >= 2
    assert all(c["motivo"] == "cancelado" for c in cerrados)


def test_r7_m12_cancelar_repetida_no_repubica_agotado_mayor_a_70_min(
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
    reloj.avanza(71 * 60)
    store.cancelar(id=item["id"])
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert guardada["motivo_cierre"] == "agotado"
    assert guardada["revision"] == 1
    ids = {c["ocurrencia"] for c in store.proximas()["cerrados"]}
    assert oc not in ids


# R6 -------------------------------------------------------------------------


def test_r6_voz_avisa_agotada_y_nombra_otras_activas(tmp_path: Path) -> None:
    from test_server_rutas_y_herramientas import _servidor

    server, _token = _servidor(tmp_path)
    reloj = Reloj("2026-12-22T13:00:00")
    store = Recordatorios(
        server.config.data_dir, clock=reloj, timezone=TZ
    )
    server._recordatorios = store
    agotada, _ = store.crear("alarma", en_minutos=1)
    activa, _ = store.crear("alarma", texto="despertar", en_minutos=30)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    store.proximas()
    reloj.avanza(60)
    salida = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "alarma"}
    )
    assert salida["is_error"] is False
    assert "ya había sonado" in salida["result"]
    assert "apagada" in salida["result"]
    assert "despertar" in salida["result"]
    restantes = store.proximas()["recordatorios"]
    assert any(r["texto"] == "despertar" for r in restantes)
    normal = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"id": activa["id"]}
    )
    assert normal["is_error"] is False
    assert normal["result"].startswith("Cancelé la alarma «despertar» para ")


def test_r6_otras_activas_lista_cinco_y_resume_el_resto(tmp_path: Path) -> None:
    from test_server_rutas_y_herramientas import _servidor

    server, _token = _servidor(tmp_path)
    reloj = Reloj("2026-12-22T13:00:00")
    store = Recordatorios(server.config.data_dir, clock=reloj, timezone=TZ)
    server._recordatorios = store
    store.crear("alarma", en_minutos=1)
    for i in range(6):
        store.crear("alarma", texto=f"despertar {i}", en_minutos=10 + i)
    store.crear("temporizador", texto="horno", en_minutos=30)
    store.crear("recordatorio", texto="recado", en_minutos=45)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    store.proximas()
    reloj.avanza(60)
    salida = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "alarma"}
    )
    assert salida["is_error"] is False
    assert "ya había sonado" in salida["result"]
    assert "despertar 4" in salida["result"]
    assert "despertar 5" not in salida["result"]
    assert "Y 2 más." in salida["result"]
    assert "recado" not in salida["result"]


def test_r6_otras_activas_ignora_recordatorios_activos(tmp_path: Path) -> None:
    from test_server_rutas_y_herramientas import _servidor

    server, _token = _servidor(tmp_path)
    reloj = Reloj("2026-12-22T13:00:00")
    store = Recordatorios(server.config.data_dir, clock=reloj, timezone=TZ)
    server._recordatorios = store
    store.crear("alarma", en_minutos=1)
    store.crear("recordatorio", texto="recado", en_minutos=30)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    store.proximas()
    reloj.avanza(60)
    salida = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "alarma"}
    )
    assert salida["is_error"] is False
    assert "ya había sonado" in salida["result"]
    assert "Además tienes" not in salida["result"]
    assert "recado" not in salida["result"]


def test_o1_cierre_con_revision_negativa_se_descarta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=10)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    datos = _datos(tmp_path)
    bueno = datos["cerrados"][0]
    datos["cerrados"].append(dict(bueno, ocurrencia="x:1", revision=-5))
    ruta = buscar_archivo(tmp_path)
    ruta.write_text(json.dumps(datos), encoding="utf-8")
    vista = Recordatorios(tmp_path, clock=reloj, timezone=TZ).proximas()
    ids = {c["ocurrencia"] for c in vista["cerrados"]}
    assert oc in ids
    assert "x:1" not in ids
    assert _sin_corruptos(tmp_path)


def test_o3_voz_concuerda_con_temporizador_agotado(tmp_path: Path) -> None:
    from test_server_rutas_y_herramientas import _servidor

    server, _token = _servidor(tmp_path)
    reloj = Reloj("2026-12-22T13:00:00")
    store = Recordatorios(server.config.data_dir, clock=reloj, timezone=TZ)
    server._recordatorios = store
    store.crear("temporizador", texto="horno", en_minutos=1)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    store.proximas()
    reloj.avanza(60)
    salida = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "horno"}
    )
    assert salida["is_error"] is False
    assert "Ese temporizador «horno» ya había sonado y quedó apagado; lo cancelé." in salida["result"]


def test_r6_necesita_precision_agotadas_trae_hora(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar uno", en_minutos=1)
    store.crear("alarma", texto="despertar dos", en_minutos=2)
    reloj.avanza(60)
    primero = store.avisos()[0]
    store.confirmar(primero["ocurrencia"], envio=primero["envio"])
    reloj.avanza(60)
    segundo = store.avisos()[0]
    store.confirmar(segundo["ocurrencia"], envio=segundo["envio"])
    reloj.avanza(600)
    store.proximas()
    with pytest.raises(NecesitaPrecision) as error:
        store.cancelar(texto="despertar")
    candidatos = error.value.candidatos
    assert len(candidatos) == 2
    horas = {c["proxima_texto"].split(" a las ")[-1] for c in candidatos}
    assert horas == {"13:01", "13:02"}
    assert all(c["proxima"] is not None for c in candidatos)

    from test_server_rutas_y_herramientas import _servidor

    server, _token = _servidor(tmp_path / "srv")
    reloj_srv = Reloj("2026-12-22T13:00:00")
    store_srv = Recordatorios(
        server.config.data_dir, clock=reloj_srv, timezone=TZ
    )
    server._recordatorios = store_srv
    store_srv.crear("alarma", texto="despertar uno", en_minutos=1)
    store_srv.crear("alarma", texto="despertar dos", en_minutos=2)
    reloj_srv.avanza(60)
    primero = store_srv.avisos()[0]
    store_srv.confirmar(primero["ocurrencia"], envio=primero["envio"])
    reloj_srv.avanza(60)
    segundo = store_srv.avisos()[0]
    store_srv.confirmar(segundo["ocurrencia"], envio=segundo["envio"])
    reloj_srv.avanza(600)
    store_srv.proximas()
    salida = server._herramientas._run_recordatorio_tool(
        "cancelar_recordatorio", {"texto": "despertar"}
    )
    assert salida["is_error"] is False
    assert "13:01" in salida["result"]
    assert "13:02" in salida["result"]


# R7 -------------------------------------------------------------------------


def test_r7_m1_cierre_publico_minimo_setenta_minutos(tmp_path: Path) -> None:
    assert modulo.CIERRE_PUBLICO_S >= 70 * 60
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=1)
    oc = f"{item['id']}:{int(item['proxima'])}"
    store.visto(oc)
    reloj.avanza(70 * 60)
    assert oc in {c["ocurrencia"] for c in store.proximas()["cerrados"]}


def test_r7_m2_margen_reloj_acepta_30_segundos_sobre_60_min(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    due = int(item["proxima"])
    hasta = int(reloj.ahora) + 3600 + 30
    resultado = store.posponer(oc, vencimiento=due, hasta=hasta)
    assert resultado["vencimiento"] == hasta
    assert resultado["revision"] == 1


def test_r7_m5_reloj_hacia_atras_no_hace_agotado_reciente(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, _item, oc = _alarma_sonando(tmp_path, reloj, "despertar")
    reloj.avanza(601)
    store.proximas()
    reloj.ahora -= 3600
    with pytest.raises(NoExiste):
        store.cancelar(texto="despertar")
    assert _cerrado(store.proximas(), oc)["motivo"] == "agotado"


def test_r7_m6_posponer_agotado_quita_motivo_cierre_guardado(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, item, oc = _alarma_sonando(tmp_path, reloj, "despertar")
    due = int(item["proxima"])
    reloj.avanza(601)
    store.proximas()
    store.posponer(oc, vencimiento=due, hasta=int(reloj.ahora) + 120)
    guardada = _datos(tmp_path)["items"][0]["ocurrencias"][0]
    assert "motivo_cierre" not in guardada


def test_r7_m7_cerrados_viejo_no_duplica_activa_en_get(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", en_minutos=5)
    oc = f"{item['id']}:{int(item['proxima'])}"
    _inyectar_cerrados(
        tmp_path,
        [
            {
                "ocurrencia": oc,
                "vencimiento": int(item["proxima"]),
                "revision": 0,
                "motivo": "cancelado",
                "cerrado_at": int(reloj.ahora) - 30,
            }
        ],
    )
    vista = store.proximas()
    assert oc in {r["ocurrencia"] for r in vista["recordatorios"]}
    assert oc not in {c["ocurrencia"] for c in vista["cerrados"]}


def test_r7_m10_cancelar_repetida_no_pisa_cierre_de_ocurrencia_materializada(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="diaria", hora="07:00", repeticion="diaria"
    )
    reloj.avanza(25 * 3600)
    store.proximas()
    reloj.ahora -= 3600
    vista = store.proximas()["recordatorios"]
    futura = max(
        (r for r in vista if r["ocurrencia"].startswith(item["id"] + ":")),
        key=lambda r: r["vencimiento"],
    )
    oc_futura = futura["ocurrencia"]
    store.visto(oc_futura)
    store.cancelar(id=item["id"])
    vista2 = store.proximas()
    cerrado = _cerrado(vista2, oc_futura)
    assert cerrado["motivo"] == "visto"
    assert cerrado["revision"] == 1


async def test_r7_m11_http_visto_rechaza_vencimiento_booleano_sin_tocar_store(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from nucleo.devices import enroll
    from test_core import start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        ahora = int(time.time())
        item, _ = store.crear("alarma", texto="cuerpo", en_minutos=20, now=ahora)
        oc = f"{item['id']}:{int(item['proxima'])}"
        tablet = enroll(server.config.data_dir, "tablet")
        llamadas: list[object] = []

        def falso_visto(*args, **kwargs):
            llamadas.append(kwargs.get("vencimiento"))
            return {
                "ocurrencia": oc,
                "estado": "visto",
                "revision": 1,
            }

        monkeypatch.setattr(store, "visto", falso_visto)
        estado, cuerpo = await _post_raw(
            server,
            f"/v1/recordatorios/{oc}/visto",
            tablet,
            json.dumps({"vencimiento": True}),
        )
        assert estado == 400
        assert json.loads(cuerpo) == {"error": "bad_request"}
        assert llamadas == []
    finally:
        await server.stop()


def test_r3_aleatorio_revision_simultaneidad_y_listo_gana(tmp_path: Path) -> None:
    rng = random.Random(20261224)
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    max_rev: dict[str, int] = {}
    historial: dict[str, set[int]] = {}
    dues: dict[str, int] = {}
    person_visto: dict[str, int] = {}
    creados = 0

    def revisar(vista: dict, resultado: object = None) -> None:
        if isinstance(resultado, dict):
            oc = resultado.get("ocurrencia")
            rev = resultado.get("revision")
            if isinstance(oc, str) and isinstance(rev, int) and not isinstance(rev, bool):
                max_rev[oc] = max(max_rev.get(oc, 0), rev)
                assert rev >= max_rev.get(oc, 0)
                if oc in dues:
                    historial.setdefault(oc, set()).add(dues[oc])
        ids_activos = {r["ocurrencia"] for r in vista["recordatorios"]}
        ids_cerrados = {c["ocurrencia"] for c in vista["cerrados"]}
        assert ids_activos.isdisjoint(ids_cerrados)
        for r in vista["recordatorios"]:
            oc = r["ocurrencia"]
            rev = r["revision"]
            assert rev >= max_rev.get(oc, 0)
            max_rev[oc] = rev
            dues[oc] = int(r["vencimiento"])
            historial.setdefault(oc, set()).add(int(r["vencimiento"]))
        for c in vista["cerrados"]:
            oc = c["ocurrencia"]
            rev = c["revision"]
            assert rev >= max_rev.get(oc, 0)
            max_rev[oc] = rev

    def activos() -> list[dict]:
        return store.proximas()["recordatorios"]

    for _ in range(140):
        reloj.avanza(rng.choice([0, 1, 5, 30, 60, 120, 400]))
        operacion = rng.choice(
            [
                "crear",
                "get",
                "avisos",
                "visto_old",
                "visto_new",
                "posponer_old",
                "posponer_new",
                "cancelar",
                "restart",
            ]
        )
        resultado = None
        lista = activos()
        try:
            if operacion == "crear" and len(lista) < 12:
                creados += 1
                tipo = rng.choice(["alarma", "recordatorio", "temporizador"])
                store.crear(
                    tipo,
                    texto=f"cosa {creados}",
                    en_minutos=rng.choice([1, 2]),
                )
            elif operacion == "avisos":
                for aviso in store.avisos():
                    if aviso.get("perdido"):
                        continue
                    if rng.random() < 0.5:
                        resultado = store.confirmar(
                            aviso["ocurrencia"], envio=aviso["envio"]
                        )
            elif operacion in ("visto_old", "visto_new") and lista:
                elegido = rng.choice(lista)
                oc = elegido["ocurrencia"]
                if operacion == "visto_old":
                    resultado = store.visto(oc)
                else:
                    opciones = historial.get(oc, {int(elegido["vencimiento"])})
                    vencimiento = rng.choice(sorted(opciones))
                    resultado = store.visto(oc, vencimiento=vencimiento)
                if isinstance(resultado, dict) and resultado.get("estado") != "cancelado":
                    if oc not in person_visto:
                        person_visto[oc] = dues.get(
                            oc, int(elegido["vencimiento"])
                        )
            elif operacion in ("posponer_old", "posponer_new") and lista:
                candidatos = [
                    r for r in lista if r["ocurrencia"] not in person_visto
                ]
                if operacion == "posponer_old":
                    if candidatos:
                        elegido = rng.choice(candidatos)
                        resultado = store.posponer(
                            elegido["ocurrencia"], rng.randint(1, 5)
                        )
                else:
                    if person_visto and rng.random() < 0.4:
                        oc = rng.choice(sorted(person_visto))
                        viejo = min(historial.get(oc, {person_visto[oc]}))
                        hasta = viejo + 300
                        with pytest.raises(
                            (Desactualizado, YaCancelado, OcurrenciaNoExiste)
                        ):
                            store.posponer(
                                oc, vencimiento=viejo, hasta=hasta
                            )
                        assert oc not in {
                            r["ocurrencia"] for r in store.proximas()["recordatorios"]
                        }
                    elif candidatos:
                        elegido = rng.choice(candidatos)
                        oc = elegido["ocurrencia"]
                        actual = int(elegido["vencimiento"])
                        hasta = max(
                            actual + 60,
                            int(reloj.ahora) + rng.choice([60, 120, 300]),
                        )
                        if hasta > int(reloj.ahora) + 3600:
                            hasta = actual + 60 if actual + 60 <= int(reloj.ahora) + 3600 else None
                        if hasta is not None:
                            resultado = store.posponer(
                                oc, vencimiento=actual, hasta=hasta
                            )
            elif operacion == "cancelar" and lista:
                elegido = rng.choice(lista)
                item_id = elegido["ocurrencia"].split(":", 1)[0]
                resultado = store.cancelar(id=item_id)
            elif operacion == "restart":
                store = _store(tmp_path, reloj)
        except (
            NoExiste,
            NecesitaPrecision,
            Desactualizado,
            YaCancelado,
            OcurrenciaNoExiste,
            HoraInvalida,
            modulo.RecordatoriosError,
        ):
            pass
        revisar(store.proximas(), resultado)
