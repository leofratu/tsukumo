"""Cobertura residual de recordatorios: ramas defensivas y de borde."""

from __future__ import annotations

import json
from datetime import datetime
from pathlib import Path
from zoneinfo import ZoneInfo

import pytest

from nucleo.calendario import _fecha, _siguiente
from nucleo.recordatorios import (
    describir,
    FechaInvalida,
    Recordatorios,
    buscar_archivo,
)

TZ = ZoneInfo("America/Santiago")


class Reloj:
    def __init__(self, iso: str) -> None:
        self.ahora = datetime.fromisoformat(iso).replace(tzinfo=TZ).timestamp()

    def __call__(self) -> float:
        return self.ahora

    def ir_a(self, iso: str) -> None:
        self.ahora = datetime.fromisoformat(iso).replace(tzinfo=TZ).timestamp()


def _store(tmp_path: Path, reloj: Reloj) -> Recordatorios:
    return Recordatorios(tmp_path, clock=reloj, timezone="America/Santiago")


def test_ocurrencia_futura_materializada_se_publica_una_sola_vez(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="13:05", repeticion="diaria"
    )

    reloj.ir_a("2026-12-23T13:05:00")
    store.proximas()

    reloj.ir_a("2026-12-22T14:00:00")
    vista = store.proximas()

    ocurrencias = [aviso["ocurrencia"] for aviso in vista["recordatorios"]]
    due = datetime.fromisoformat("2026-12-23T13:05:00").replace(tzinfo=TZ)
    futura = f"{item['id']}:{int(due.timestamp())}"
    assert futura in ocurrencias
    assert len(ocurrencias) == len(set(ocurrencias)) == 2


def test_ocurrencia_futura_ya_vista_no_se_publica_como_virtual(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="13:05", repeticion="diaria"
    )

    reloj.ir_a("2026-12-23T13:05:00")
    store.proximas()
    due = datetime.fromisoformat("2026-12-23T13:05:00").replace(tzinfo=TZ)
    store.visto(f"{item['id']}:{int(due.timestamp())}")

    reloj.ir_a("2026-12-22T14:00:00")
    vista = store.proximas()

    ocurrencias = [aviso["ocurrencia"] for aviso in vista["recordatorios"]]
    assert f"{item['id']}:{int(due.timestamp())}" not in ocurrencias
    assert ocurrencias == [f"{item['id']}:{item['proxima']}"]


def test_siguiente_sin_repeticion_devuelve_none(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="uno", hora="16:00")

    datos = store._leer()
    assert _siguiente(datos["items"][0], int(reloj.ahora), TZ) is None


def test_fecha_corta_de_bisiesto_que_queda_a_mas_de_un_anio(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)

    with pytest.raises(FechaInvalida, match="más de un año"):
        store.crear("recordatorio", texto="bisiesto", hora="09:00", fecha="02-29")


@pytest.mark.parametrize("hoy", ["2028-03-01", "2029-06-15", "2097-01-10"])
def test_29_de_febrero_sin_bisiesto_en_tres_anios_queda_a_mas_de_un_anio(
    hoy: str,
) -> None:
    ahora = int(Reloj(f"{hoy}T13:00:00").ahora)

    with pytest.raises(FechaInvalida, match="^esa fecha queda a más de un año$"):
        _fecha("02-29", ahora, TZ)


@pytest.mark.parametrize("valor", ["02-30", "13-01", "00-10", "04-31"])
def test_fecha_corta_imposible_no_existe(valor: str) -> None:
    ahora = int(Reloj("2028-03-01T13:00:00").ahora)

    with pytest.raises(FechaInvalida, match="^esa fecha no existe$"):
        _fecha(valor, ahora, TZ)


# Una fecha corta solo llega al tope de 366 días con el 29 de febrero.
@pytest.mark.parametrize(
    ("hoy", "valor", "esperada"),
    [
        ("2027-02-28", "02-29", "2028-02-29"),
        ("2026-12-22", "2027-12-23", "2027-12-23"),
    ],
)
def test_fecha_justo_en_el_tope_se_acepta(
    hoy: str, valor: str, esperada: str
) -> None:
    ahora = int(Reloj(f"{hoy}T13:00:00").ahora)

    assert str(_fecha(valor, ahora, TZ)) == esperada


@pytest.mark.parametrize(
    ("hoy", "valor"),
    [("2027-02-27", "02-29"), ("2026-12-22", "2027-12-24")],
)
def test_fecha_un_dia_despues_del_tope_se_rechaza(hoy: str, valor: str) -> None:
    ahora = int(Reloj(f"{hoy}T13:00:00").ahora)

    with pytest.raises(FechaInvalida, match="^esa fecha queda a más de un año$"):
        _fecha(valor, ahora, TZ)


def test_corrupto_sin_nombre_libre_no_pierde_el_archivo(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    base = f"recordatorios.corrupto-{int(reloj.ahora)}"
    for intento in range(100):
        sufijo = "" if intento == 0 else f"-{intento}"
        (tmp_path / f"{base}{sufijo}.json").write_text("ocupado", encoding="utf-8")
    ruta = buscar_archivo(tmp_path)
    ruta.write_text("{ no es json", encoding="utf-8")

    store = _store(tmp_path, reloj)
    with pytest.raises(OSError):
        store.consultar()
    assert ruta.read_text(encoding="utf-8") == "{ no es json"


def test_podar_recorre_un_segundo_item_cuando_el_primero_no_alcanza(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    ahora = int(reloj.ahora)
    pendiente = {"estado": "pendiente", "due": ahora}
    terminal = {"estado": "cancelado", "due": ahora, "actualizado": ahora}
    primero = {"id": "uno", "creado": 0, "ocurrencias": [pendiente]}
    segundo = {
        "id": "dos",
        "creado": 1,
        "ocurrencias": [dict(terminal) for _ in range(600)],
    }
    datos = {"items": [primero, segundo]}

    store._podar(datos)

    assert len(datos["items"][0]["ocurrencias"]) == 1
    assert len(datos["items"][1]["ocurrencias"]) == 599
    assert sum(len(item["ocurrencias"]) for item in datos["items"]) == 600


def _datos(tmp_path: Path) -> dict:
    return json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))


def _guardar_datos(tmp_path: Path, datos: dict) -> None:
    buscar_archivo(tmp_path).write_text(json.dumps(datos), encoding="utf-8")


def test_alarma_enviado_suena_dentro_de_la_ventana_y_luego_se_omite(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:05")

    datos = _datos(tmp_path)
    datos["items"][0]["ocurrencias"][0]["estado"] = "enviado"
    _guardar_datos(tmp_path, datos)

    reloj.ir_a("2026-12-22T13:05:00")
    dentro = store.proximas()["recordatorios"]
    assert [aviso["estado"] for aviso in dentro] == ["sonando"]

    reloj.ir_a("2026-12-22T13:16:00")
    fuera = store.proximas()["recordatorios"]
    assert fuera == []


def test_materializar_se_detiene_en_mil_ocurrencias(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:05", repeticion="diaria")

    reloj.ir_a("2030-12-05T13:05:00")
    salida = store.avisos()

    perdidos = [aviso for aviso in salida if aviso.get("perdido")]
    assert [perdido["cuantos"] for perdido in perdidos] == [1000]


def test_ultimo_procesado_reenviado_no_duplica_la_ocurrencia_existente(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:05", repeticion="diaria")

    reloj.ir_a("2026-12-23T13:05:00")
    store.proximas()
    antes = len(_datos(tmp_path)["items"][0]["ocurrencias"])
    assert antes == 2

    datos = _datos(tmp_path)
    datos["items"][0]["ultimo_procesado"] = datos["items"][0]["creado"]
    _guardar_datos(tmp_path, datos)

    reloj.ir_a("2026-12-23T13:06:00")
    store.proximas()

    despues = _datos(tmp_path)["items"][0]["ocurrencias"]
    assert len(despues) == antes
    assert len({ocurrencia["id"] for ocurrencia in despues}) == antes


@pytest.mark.parametrize(
    ("iso", "fecha", "vence"),
    [
        ("2026-12-22T10:00:00", "2027-12-23", "2027-12-23"),
        ("2027-02-28T10:00:00", "02-29", "2028-02-29"),
    ],
)
@pytest.mark.parametrize(
    ("hora", "ambigua", "esperada"),
    [("00:00", False, "00:00"), ("23:59", False, "23:59"), ("11:00", True, "11:00")],
)
def test_una_fecha_en_el_tope_se_acepta_a_cualquier_hora(
    tmp_path: Path,
    iso: str,
    fecha: str,
    vence: str,
    hora: str,
    ambigua: bool,
    esperada: str,
) -> None:
    store = _store(tmp_path, Reloj(iso))

    item, creado = store.crear(
        "recordatorio", texto="x", hora=hora, fecha=fecha, ambigua=ambigua
    )

    due = datetime.fromisoformat(f"{vence}T{esperada}:00").replace(tzinfo=TZ)
    assert creado
    assert item["proxima"] == int(due.timestamp())
    assert [i["id"] for i in _store(tmp_path, Reloj(iso)).consultar()] == [item["id"]]


def test_una_fecha_pasado_el_tope_se_rechaza_aun_a_primera_hora(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T10:00:00"))

    with pytest.raises(FechaInvalida, match="^esa fecha queda a más de un año$"):
        store.crear("recordatorio", texto="x", hora="00:00", fecha="2027-12-24")

    assert store.consultar() == []


def test_un_29_de_febrero_que_no_es_el_proximo_dice_el_anio() -> None:
    ahora = Reloj("2027-03-01T13:00:00").ahora
    lejano = datetime(2032, 2, 29, 9, 0, tzinfo=TZ).timestamp()

    assert "2032" in describir(lejano, ahora, TZ)
