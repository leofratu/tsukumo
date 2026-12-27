"""Cobertura de encargos, recordatorios, memoria y presupuesto."""

from __future__ import annotations

import asyncio
import json
from datetime import date, datetime, timedelta, timezone as dt_timezone
from decimal import Decimal
from pathlib import Path
from zoneinfo import ZoneInfo

import pytest

from nucleo.budget import Budget
from nucleo.encargos import (
    Corrupto,
    Encargos,
    EncargosError,
    EstadoInvalido,
    LimiteDiario,
    NoExiste,
    ResumenInvalido,
    buscar_archivo as buscar_encargos,
)
from nucleo.memoria import Memoria, coincide, contiene, notas_para_instruccion
from nucleo.calendario import _resolver_local
from nucleo.recordatorios import (
    FechaInvalida,
    HoraInvalida,
    NoExiste as RecordatorioNoExiste,
    OcurrenciaNoExiste,
    Pasado,
    Recordatorios,
    RecordatoriosError,
    TextoInvalido,
    buscar_archivo as buscar_recordatorios,
)

TZ = ZoneInfo("America/Santiago")


class Reloj:
    def __init__(self, inicio: float) -> None:
        self.ahora = inicio

    def __call__(self) -> float:
        return self.ahora

    def avanza(self, segundos: float) -> None:
        self.ahora += segundos


class _HALenta:
    async def memoria(self, timeout_s: float | None = None) -> list[str]:
        await asyncio.sleep(1)
        return ["tarde"]


class _HAQuebrada:
    async def memoria(self, timeout_s: float | None = None) -> list[str]:
        raise RuntimeError("sin memoria")


class _HAConTimeout:
    async def memoria(self, timeout_s: float | None = None) -> list[str]:
        raise asyncio.TimeoutError


def _encargos(tmp_path: Path, **kwargs) -> Encargos:
    return Encargos(tmp_path, **kwargs)


def _recordatorios(tmp_path: Path, reloj: Reloj, **kwargs) -> Recordatorios:
    return Recordatorios(tmp_path, clock=reloj, timezone="America/Santiago", **kwargs)


def _reloj(iso: str) -> Reloj:
    return Reloj(datetime.fromisoformat(iso).replace(tzinfo=TZ).timestamp())


def _item_recordatorio_valido() -> dict:
    return {
        "id": "a1",
        "tipo": "recordatorio",
        "texto": "reunión",
        "creado": 1_000_000,
        "repeticion": None,
        "dias": [],
        "hora": [10, 0],
        "due": 1_003_600,
        "cancelado": False,
        "terminado": False,
        "ultimo_procesado": 1_000_000,
        "clave": "clave",
        "saltar": [],
        "ocurrencias": [
            {
                "id": "a1:1003600",
                "base_due": 1_003_600,
                "due": 1_003_600,
                "estado": "pendiente",
                "actualizado": 1_000_000,
            }
        ],
    }


def test_zona_invalida_cae_a_utc(tmp_path: Path) -> None:
    store = _encargos(tmp_path, timezone="Zona/Inexistente", por_dia=1)
    primero, _ = store.encargar("primer pedido", now=1_700_000_000)
    assert primero["texto"] == "primer pedido"
    with pytest.raises(LimiteDiario):
        store.encargar("segundo pedido", now=1_700_000_100)
    tercero, creado = store.encargar("tercer pedido", now=1_700_000_000 + 86400)
    assert creado is True
    assert tercero["id"] != primero["id"]


def test_reportar_rechaza_parametros_invalidos(tmp_path: Path) -> None:
    store = _encargos(tmp_path, clock=lambda: 1000.0)
    encargo, _ = store.encargar("prepara el informe", now=1000.0)
    with pytest.raises(EstadoInvalido):
        store.reportar(encargo["id"], "trabajando", reportante="otro")
    with pytest.raises(EstadoInvalido):
        store.reportar(encargo["id"], "trabajando", dudoso="sí")  # type: ignore[arg-type]
    with pytest.raises(ResumenInvalido):
        store.reportar(encargo["id"], "listo", resumen=12)  # type: ignore[arg-type]
    with pytest.raises(ResumenInvalido):
        store.reportar(encargo["id"], "listo", resumen="x" * 501)
    with pytest.raises(ResumenInvalido):
        store.reportar(encargo["id"], "listo", orca_session_id=7)  # type: ignore[arg-type]


def test_obtener_vence_tomado_y_permite_reportar_trabajando(tmp_path: Path) -> None:
    reloj = Reloj(1000.0)
    store = _encargos(tmp_path, clock=reloj, monotonic=reloj, espera_s=0.0, tomar_timeout_s=10.0)
    encargo, _ = store.encargar("ordena los respaldos", now=1000.0)
    tomado = store.tomar(now=1000.0)
    assert tomado["intento"] == 1
    reloj.ahora = 1011.0
    vencido = store.obtener(encargo["id"], now=1011.0)
    assert vencido["estado"] == "en_espera"
    reporte = store.reportar(encargo["id"], "trabajando", intento=1, now=1011.0)
    assert reporte["estado"] == "trabajando"
    with pytest.raises(NoExiste):
        store.obtener("no-existe")
    with pytest.raises(NoExiste):
        store.reportar(123, "listo")  # type: ignore[arg-type]


def test_call_id_huerfano_y_pedido_sin_clave(tmp_path: Path) -> None:
    store = _encargos(tmp_path, clock=lambda: 1000.0)
    store.ruta.write_text(
        json.dumps(
            {
                "version": 1,
                "encargos": [],
                "call_ids": {"s1\u0000c1": "fantasma"},
            }
        ),
        encoding="utf-8",
    )
    encargo, creado = store.encargar("pedido nuevo", call_id="c1", session_id="s1", now=1000.0)
    assert creado is True
    assert encargo["id"] != "fantasma"
    sin_clave, creado = store.encargar("pedido sin clave", now=1001.0)
    assert creado is True
    assert sin_clave["id"] != encargo["id"]
    datos = json.loads(buscar_encargos(tmp_path).read_text(encoding="utf-8"))
    assert len(datos["call_ids"]) == 1


def test_ids_repetidos_reintenta_y_agota(tmp_path: Path) -> None:
    ids = iter(["a", "a", "b"])
    store = _encargos(tmp_path / "reintenta", id_factory=lambda: next(ids))
    primero, _ = store.encargar("pedido uno", now=1000.0)
    segundo, _ = store.encargar("pedido dos", now=1001.0)
    assert (primero["id"], segundo["id"]) == ("a", "b")
    atorado = _encargos(tmp_path / "atorado", id_factory=lambda: "x")
    atorado.encargar("pedido uno", now=1000.0)
    with pytest.raises(EncargosError):
        atorado.encargar("pedido dos", now=1001.0)


def test_leer_archivo_corrupto_y_normaliza_metadatos(tmp_path: Path) -> None:
    store = _encargos(tmp_path, clock=lambda: 1000.0)
    store.ruta.write_text("[]", encoding="utf-8")
    with pytest.raises(Corrupto):
        store.consultar(now=1000.0)
    store.ruta.write_text(
        json.dumps({"version": 1, "encargos": [{"id": 1}]}), encoding="utf-8"
    )
    with pytest.raises(Corrupto):
        store.consultar(now=1000.0)
    store.ruta.write_text(
        json.dumps({"version": 1, "encargos": [], "call_ids": []}), encoding="utf-8"
    )
    assert store.consultar(now=1000.0)["activos"] == []
    store.encargar("pedido válido", now=1000.0)
    datos = json.loads(store.ruta.read_text(encoding="utf-8"))
    assert isinstance(datos["call_ids"], dict)


def test_podar_conserva_solo_mil_terminados(tmp_path: Path) -> None:
    ahora = 2_000_000.0
    store = _encargos(tmp_path, clock=lambda: ahora, por_dia=2000)
    items = [
        {
            "id": f"t{numero}",
            "texto": "pedido terminado",
            "creado": ahora - numero - 10,
            "estado": "listo",
            "resumen": "",
            "actualizado": ahora - numero,
            "intento": 1,
        }
        for numero in range(1001)
    ]
    store.ruta.write_text(
        json.dumps(
            {
                "version": 1,
                "encargos": items,
                "call_ids": {},
            }
        ),
        encoding="utf-8",
    )
    store.encargar("pedido nuevo", now=ahora)
    datos = json.loads(store.ruta.read_text(encoding="utf-8"))
    ids = {item["id"] for item in datos["encargos"]}
    assert len(datos["encargos"]) == 1001
    assert "t0" in ids
    assert "t1000" not in ids


def test_presupuesto_topes_clamp(tmp_path: Path) -> None:
    async def recorrido() -> None:
        ruta = tmp_path / "budget.json"
        budget = Budget(ruta, Decimal("1"), Decimal("2"), "UTC")
        clave = await budget.reserve(Decimal("0.500000"))
        assert clave is not None
        await budget.release(Decimal("3.000000"), clave)
        assert await budget.remaining() == Decimal("1.000000")

        negativa = await Budget(
            tmp_path / "negativa.json", Decimal("-0.100000"), Decimal("1"), "UTC"
        ).remaining()
        assert negativa == Decimal("0.000000")

    asyncio.run(recorrido())


async def test_memoria_limites_y_fallos_de_ha() -> None:
    assert coincide("reunión a las 4", "") is False
    assert contiene("reunión a las 4", "") is False
    assert notas_para_instruccion(["", "  ", "nota"]) == ["nota"]
    assert await Memoria(lambda: None).leer_actual() is None
    assert await Memoria(lambda: _HALenta(), timeout_s=0.001).leer_actual() is None
    assert await Memoria(lambda: _HAConTimeout()).leer_actual() is None
    assert await Memoria(lambda: _HAQuebrada()).leer_actual() is None


def test_zona_invalida_en_recordatorios_usa_utc(tmp_path: Path) -> None:
    ahora = datetime(2026, 1, 1, 12, 0, tzinfo=dt_timezone.utc).timestamp()
    store = Recordatorios(tmp_path, clock=lambda: ahora, timezone="Zona/Inexistente")
    item, _ = store.crear("recordatorio", texto="revisar", hora="13:00", now=ahora)
    proxima = datetime.fromtimestamp(item["proxima"], dt_timezone.utc)
    assert proxima.strftime("%Y-%m-%d %H:%M") == "2026-01-01 13:00"


def test_dia_saltado_no_tiene_hora_local(tmp_path: Path) -> None:
    ahora = datetime(2011, 12, 28, 12, 0, tzinfo=dt_timezone.utc).timestamp()
    store = Recordatorios(tmp_path, clock=lambda: ahora, timezone="Pacific/Apia")
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="salto", hora="00:00", fecha="2011-12-30")


def test_hora_ambigua_con_fecha_toma_la_primera_lectura_futura(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    item, _ = store.crear(
        "recordatorio", texto="médico", hora="4:55", ambigua=True, fecha="2026-12-25"
    )
    assert datetime.fromtimestamp(item["proxima"], TZ).strftime("%Y-%m-%d %H:%M") == (
        "2026-12-25 04:55"
    )
    reloj.ahora = datetime.fromisoformat("2026-12-22T17:00:00").replace(tzinfo=TZ).timestamp()
    with pytest.raises(Pasado):
        store.crear(
            "recordatorio", texto="tarde", hora="4:55", ambigua=True, fecha="2026-12-22"
        )


def test_crear_rechaza_ambigua_no_booleana_y_fecha_muy_lejana(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T00:00:00")
    store = _recordatorios(tmp_path, reloj)
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="duda", hora="10:00", ambigua="sí")  # type: ignore[arg-type]
    hoy = datetime.fromtimestamp(reloj.ahora, TZ).date()
    with pytest.raises(FechaInvalida):
        store.crear(
            "recordatorio",
            texto="lejana",
            hora="23:00",
            fecha=(hoy + timedelta(days=367)).isoformat(),
        )


def test_duplicado_con_cambio_pendiente_avisa_si_no_puede_guardar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.recordatorios as modulo

    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    primero, _ = store.crear("recordatorio", texto="reunión", hora="16:55")
    monkeypatch.setattr(store, "_actualizar", lambda datos, ahora: True)

    def _lleno(ruta, payload) -> None:
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(modulo, "write_private", _lleno)
    with pytest.raises(OSError):
        store.crear("recordatorio", texto="reunión", hora="16:55")
    monkeypatch.undo()
    assert [item["id"] for item in store.consultar()] == [primero["id"]]


def test_cancelar_valida_ambigua_y_criterio(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    with pytest.raises(HoraInvalida):
        store.cancelar(id="x", ambigua="sí")  # type: ignore[arg-type]
    with pytest.raises(RecordatorioNoExiste):
        store.cancelar()
    with pytest.raises(RecordatorioNoExiste) as error:
        store.cancelar(hora="10:00")
    assert "no hay nada a las 10:00" in str(error.value)


def test_cancelar_repetido_por_hora_conserva_ocurrencia_final(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T06:00:00")
    store = _recordatorios(tmp_path, reloj)
    item, _ = store.crear(
        "recordatorio", texto="despertar", hora="07:00", repeticion="diaria"
    )
    reloj.ahora = datetime.fromisoformat("2026-12-22T07:00:05").replace(tzinfo=TZ).timestamp()
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    cancelado = store.cancelar(hora="07:00")
    assert cancelado["id"] == item["id"]
    assert cancelado["hora"] == "07:00"
    assert cancelado["estado"] == "cancelado"
    datos = json.loads(buscar_recordatorios(tmp_path).read_text(encoding="utf-8"))
    assert datos["items"][0]["ocurrencias"][0]["estado"] == "enviado"


def test_avisos_reintenta_cuando_vence_el_plazo(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    store.crear("recordatorio", texto="reintento", en_minutos=1)
    reloj.avanza(61)
    primero = store.avisos()
    reloj.avanza(10)
    segundo = store.avisos()
    assert primero[0]["ocurrencia"] == segundo[0]["ocurrencia"]
    assert segundo[0]["envio"] == primero[0]["envio"] + 1


def test_vigente_distingue_perdidos_finales_y_ausentes(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    store.crear("temporizador", texto="largo", en_minutos=1)
    reloj.avanza(3700)
    aviso = store.avisos()[0]
    assert aviso["perdido"] is True
    assert store.vigente(aviso) is True
    assert store.vigente({**aviso, "perdido_id": "otro"}) is False
    assert store.vigente({"perdido": True}) is False
    assert store.vigente({"ocurrencia": "no-existe"}) is False

    store.crear("recordatorio", texto="corto", en_minutos=1)
    reloj.avanza(61)
    corto = store.avisos()[0]
    assert store.vigente(corto) is True
    store.confirmar(corto["ocurrencia"], envio=corto["envio"])
    assert store.vigente({"ocurrencia": corto["ocurrencia"]}) is False


def test_confirmar_y_fallar_avisos_inexistentes(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    with pytest.raises(OcurrenciaNoExiste):
        store.confirmar(ocurrencia_id="nada")
    with pytest.raises(OcurrenciaNoExiste):
        store.confirmar(perdido_id="nada")
    with pytest.raises(OcurrenciaNoExiste):
        store.fallar(ocurrencia_id="nada")
    store.crear("temporizador", texto="perdido", en_minutos=1)
    reloj.avanza(3700)
    aviso = store.avisos()[0]
    with pytest.raises(OcurrenciaNoExiste):
        store.confirmar(perdido_id="otro")
    with pytest.raises(OcurrenciaNoExiste):
        store.fallar(perdido_id="otro")
    assert store.confirmar(perdido_id=aviso["perdido_id"])["perdido"] is True


def test_posponer_repite_base_y_recorta_la_lista_de_saltos(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path / "simple", reloj)
    store.crear("temporizador", texto="pausa", en_minutos=1)
    reloj.avanza(61)
    aviso = store.avisos()[0]
    store.posponer(aviso["ocurrencia"], 5)
    store.posponer(aviso["ocurrencia"], 5)
    datos = json.loads(buscar_recordatorios(tmp_path / "simple").read_text(encoding="utf-8"))
    assert len(datos["items"][0]["saltar"]) == 1

    reloj2 = _reloj("2026-12-22T13:00:00")
    store2 = _recordatorios(tmp_path / "muchos", reloj2)
    store2.crear("temporizador", texto="pausa", en_minutos=1)
    reloj2.avanza(61)
    aviso2 = store2.avisos()[0]
    ruta = buscar_recordatorios(tmp_path / "muchos")
    datos2 = json.loads(ruta.read_text(encoding="utf-8"))
    datos2["items"][0]["saltar"] = list(range(100))
    ruta.write_text(json.dumps(datos2), encoding="utf-8")
    store2.posponer(aviso2["ocurrencia"], 5)
    saltar = json.loads(ruta.read_text(encoding="utf-8"))["items"][0]["saltar"]
    assert len(saltar) == 100
    assert int(aviso2["vencimiento"]) in saltar
    assert 0 not in saltar


def test_proximas_avisa_si_falla_guardar_y_omite_cancelados(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.recordatorios as modulo

    reloj = _reloj("2026-12-22T06:00:00")
    store = _recordatorios(tmp_path / "lleno", reloj)
    store.crear("recordatorio", texto="diario", hora="07:00", repeticion="diaria")
    reloj.avanza(3605)

    def _lleno(ruta, payload) -> None:
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(modulo, "write_private", _lleno)
    assert store.proximas()["recordatorios"]
    monkeypatch.undo()

    reloj2 = _reloj("2026-12-22T13:00:00")
    store2 = _recordatorios(tmp_path / "cancelado", reloj2)
    item, _ = store2.crear("recordatorio", texto="cancelar", hora="16:55")
    store2.cancelar(id=item["id"])
    assert store2.proximas()["recordatorios"] == []


def test_segundos_hasta_proximo_considera_finales_y_perdidos(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T06:00:00")
    store = _recordatorios(tmp_path / "repeticion", reloj)
    store.crear("recordatorio", texto="diario", hora="07:00", repeticion="diaria")
    reloj.avanza(3605)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    assert store.segundos_hasta_proximo() > 0

    reloj2 = _reloj("2026-12-22T13:00:00")
    store2 = _recordatorios(tmp_path / "perdido", reloj2)
    store2.crear("temporizador", texto="perdido", en_minutos=1)
    reloj2.avanza(3700)
    store2.avisos()
    assert store2.segundos_hasta_proximo() == 10.0


def test_proximas_oculta_lo_lejano_y_el_atrasado_mayor_a_una_hora(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path / "lejano", reloj)
    hoy = datetime.fromtimestamp(reloj.ahora, TZ).date()
    store.crear(
        "alarma",
        texto="lejana",
        hora="10:00",
        fecha=(hoy + timedelta(days=3)).isoformat(),
    )
    assert store.proximas()["recordatorios"] == []

    reloj2 = _reloj("2026-12-22T13:00:00")
    store2 = _recordatorios(tmp_path / "atrasado", reloj2)
    store2.crear("alarma", texto="atrasada", en_minutos=1)
    reloj2.avanza(3700)
    assert store2.proximas()["recordatorios"] == []


def test_duplicado_de_repeticion_no_crea_otro(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    primero, _ = store.crear(
        "recordatorio", texto="diario", hora="16:00", repeticion="diaria"
    )
    reloj.avanza(30)
    segundo, creado = store.crear(
        "recordatorio", texto="diario", hora="16:00", repeticion="diaria"
    )
    assert creado is False
    assert segundo["id"] == primero["id"]


def test_repeticion_sin_proximas_no_aparece_ni_bloquea_cancelar(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T06:00:00")
    store = _recordatorios(tmp_path, reloj)
    item, _ = store.crear(
        "recordatorio", texto="diario", hora="07:00", repeticion="diaria"
    )
    ruta = buscar_recordatorios(tmp_path)
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    hoy = datetime.fromtimestamp(reloj.ahora, TZ).date()
    datos["items"][0]["saltar"] = [
        int(_resolver_local(hoy + timedelta(days=dia), 7, 0, TZ))
        for dia in range(-2, 372)
    ]
    ruta.write_text(json.dumps(datos), encoding="utf-8")
    assert store.segundos_hasta_proximo() == 3600.0
    with pytest.raises(RecordatorioNoExiste) as error:
        store.cancelar(hora="07:00")
    assert "no hay nada a las 07:00" in str(error.value)
    cancelado = store.cancelar(texto="diario")
    assert cancelado["id"] == item["id"]
    assert cancelado["hora"] == ""
    assert cancelado["cuando"] == ""


def test_crear_valida_dias_y_repeticion(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    casos = [
        {"repeticion": "dias"},
        {"repeticion": "dias", "dias": []},
        {"repeticion": "dias", "dias": "1"},
        {"repeticion": "dias", "dias": [7]},
        {"repeticion": "dias", "dias": [True]},
        {"repeticion": "diaria", "dias": [1]},
    ]
    for indice, caso in enumerate(casos):
        with pytest.raises(HoraInvalida):
            store.crear("recordatorio", texto=f"caso {indice}", hora="10:00", **caso)
    item, creado = store.crear(
        "recordatorio", texto="lunes", hora="10:00", repeticion="dias", dias=[1, 1]
    )
    assert creado is True
    assert item["repeticion"] == "dias"
    assert item["dias"] == [1]


def test_validaciones_sueltas_de_recordatorios(tmp_path: Path) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    with pytest.raises(TextoInvalido):
        store.crear("recordatorio", texto="\ud800", hora="10:00")
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="x", en_minutos=True)
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="x", hora=12)
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="x", hora="13:00", ambigua=True)
    with pytest.raises(HoraInvalida):
        store.crear("recordatorio", texto="x", hora="10:00", repeticion="semanal")
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", texto="x", hora="10:00", fecha=123)
    with pytest.raises(OcurrenciaNoExiste):
        store.confirmar(ocurrencia_id=123)
    atorado = _recordatorios(tmp_path / "ids", reloj, id_factory=lambda: "x")
    atorado.crear("recordatorio", texto="uno", hora="10:00")
    with pytest.raises(RecordatoriosError):
        atorado.crear("recordatorio", texto="dos", hora="11:00")


@pytest.mark.parametrize(
    "contenido",
    ["[]", json.dumps({"items": {}}), json.dumps({"items": [{"id": 1}]})],
)
def test_leer_recordatorios_corruptos_los_respalda(tmp_path: Path, contenido: str) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    buscar_recordatorios(tmp_path).write_text(contenido, encoding="utf-8")
    assert store.consultar() == []
    assert len(list(tmp_path.glob("recordatorios.corrupto-*"))) == 1


def test_respaldo_corrupto_con_nombre_ocupado_y_sin_permiso(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    (tmp_path / "ocupado").mkdir(parents=True, exist_ok=True)
    (tmp_path / "permiso").mkdir(parents=True, exist_ok=True)
    store = _recordatorios(tmp_path / "ocupado", reloj)
    marca = int(reloj.ahora)
    (tmp_path / "ocupado" / f"recordatorios.corrupto-{marca}.json").write_text(
        "{}", encoding="utf-8"
    )
    buscar_recordatorios(tmp_path / "ocupado").write_text("[", encoding="utf-8")
    assert store.consultar() == []
    respaldo = tmp_path / "ocupado" / f"recordatorios.corrupto-{marca}-1.json"
    assert respaldo.exists()
    assert not buscar_recordatorios(tmp_path / "ocupado").exists()

    store2 = _recordatorios(tmp_path / "permiso", reloj)

    def _falla(self, destino):
        raise OSError(13, "denied")

    monkeypatch.setattr(Path, "replace", _falla)
    buscar_recordatorios(tmp_path / "permiso").write_text("[", encoding="utf-8")
    with pytest.raises(OSError):
        store2.consultar()
    assert buscar_recordatorios(tmp_path / "permiso").exists()


@pytest.mark.parametrize(
    "cambio",
    [
        {"id": 5},
        {"tipo": 5},
        {"tipo": "nota"},
        {"texto": 5},
        {"creado": "ayer"},
        {"repeticion": "semanal"},
        {"ocurrencias": "x"},
        {"ocurrencias": [1]},
        {"ocurrencias": [{"id": 5, "due": 1, "estado": "pendiente"}]},
        {"ocurrencias": [{"id": "a", "due": "x", "estado": "pendiente"}]},
        {"ocurrencias": [{"id": "a", "due": 1, "estado": "raro"}]},
    ],
)
def test_item_corrupto_se_respalda(tmp_path: Path, cambio: dict) -> None:
    reloj = _reloj("2026-12-22T13:00:00")
    store = _recordatorios(tmp_path, reloj)
    item = _item_recordatorio_valido()
    item.update(cambio)
    buscar_recordatorios(tmp_path).write_text(
        json.dumps({"version": 1, "items": [item]}), encoding="utf-8"
    )
    assert store.consultar() == []
    assert len(list(tmp_path.glob("recordatorios.corrupto-*"))) == 1


def test_podar_recorta_ocorrencias_y_descarta_terminados_viejos(tmp_path: Path) -> None:
    ahora = int(datetime(2026, 12, 22, 13, 0, tzinfo=TZ).timestamp())
    store = Recordatorios(tmp_path, clock=lambda: ahora, timezone="America/Santiago")
    ocurrencias = []
    for numero in range(400):
        ocurrencias.append(
            {
                "id": f"a:pend-{numero}",
                "base_due": ahora,
                "due": ahora + numero,
                "estado": "pendiente",
                "actualizado": ahora,
            }
        )
        ocurrencias.append(
            {
                "id": f"a:fin-{numero}",
                "base_due": ahora,
                "due": ahora - numero,
                "estado": "visto",
                "actualizado": ahora,
            }
        )
    for numero in range(400, 602):
        ocurrencias.append(
            {
                "id": f"a:fin-{numero}",
                "base_due": ahora,
                "due": ahora - numero,
                "estado": "visto",
                "actualizado": ahora,
            }
        )
    activo = {
        "id": "a",
        "tipo": "recordatorio",
        "texto": "viejo",
        "creado": ahora - 10,
        "actualizado": ahora,
        "repeticion": None,
        "dias": [],
        "hora": None,
        "due": None,
        "cancelado": False,
        "terminado": False,
        "ultimo_procesado": ahora,
        "clave": "otra",
        "saltar": [],
        "ocurrencias": ocurrencias,
    }
    terminal_viejo = {
        "id": "b",
        "tipo": "recordatorio",
        "texto": "terminado",
        "creado": ahora - 40 * 86400,
        "actualizado": ahora - 40 * 86400,
        "repeticion": None,
        "dias": [],
        "hora": None,
        "due": None,
        "cancelado": True,
        "terminado": True,
        "ultimo_procesado": ahora - 40 * 86400,
        "clave": "terminada",
        "saltar": [],
        "ocurrencias": [],
    }
    buscar_recordatorios(tmp_path).write_text(
        json.dumps({"version": 1, "items": [activo, terminal_viejo]}),
        encoding="utf-8",
    )
    store.crear("recordatorio", texto="nuevo", hora="23:00", now=ahora)
    datos = json.loads(buscar_recordatorios(tmp_path).read_text(encoding="utf-8"))
    ids = {item["id"] for item in datos["items"]}
    assert "b" not in ids
    assert "a" in ids
    total = sum(len(item["ocurrencias"]) for item in datos["items"])
    assert total == 600
