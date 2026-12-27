"""Recordatorios, alarmas y temporizadores por voz: hora, repetición y avisos."""

from __future__ import annotations

import asyncio
import json
import logging
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

import pytest

from nucleo.recordatorios import (
    FechaInvalida,
    HoraInvalida,
    LimiteActivos,
    NecesitaPrecision,
    NoExiste,
    OcurrenciaNoExiste,
    Pasado,
    Recordatorios,
    TextoInvalido,
    TipoInvalido,
    YaCancelado,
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


def _store(tmp_path: Path, reloj: Reloj, **kwargs) -> Recordatorios:
    return Recordatorios(tmp_path, clock=reloj, timezone="America/Santiago", **kwargs)


def _local(epoch: float) -> str:
    return datetime.fromtimestamp(epoch, TZ).strftime("%Y-%m-%d %H:%M")


def test_recordatorio_a_una_hora_absoluta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, creado = store.crear("recordatorio", texto="reunión", hora="16:55")
    assert creado is True
    assert item["tipo"] == "recordatorio"
    assert item["texto"] == "reunión"
    assert _local(item["proxima"]) == "2026-12-22 16:55"
    assert "hoy" in item["proxima_texto"]
    assert "16:55" in item["proxima_texto"]


def test_temporizador_en_minutos(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("temporizador", en_minutos=10)
    assert item["tipo"] == "temporizador"
    assert _local(item["proxima"]) == "2026-12-22 13:10"


def test_alarma_sin_hora_ambigua_que_ya_paso_es_manana(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", hora="07:00")
    assert _local(item["proxima"]) == "2026-12-23 07:00"
    assert "mañana" in item["proxima_texto"]


@pytest.mark.parametrize(
    ("ahora", "hora", "esperado"),
    [
        ("2026-12-22T13:00:00", "4:55", "2026-12-22 16:55"),
        ("2026-12-22T03:00:00", "4:55", "2026-12-22 04:55"),
        ("2026-12-22T17:00:00", "4:55", "2026-12-23 04:55"),
    ],
)
def test_hora_ambigua_elige_la_proxima_lectura_futura(
    tmp_path: Path, ahora: str, hora: str, esperado: str
) -> None:
    reloj = Reloj(ahora)
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="reunión", hora=hora, ambigua=True)
    assert _local(item["proxima"]) == esperado


def test_hora_explicita_no_se_reinterpreta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", hora="04:55")
    assert _local(item["proxima"]) == "2026-12-23 04:55"


def test_repeticion_ambigua_guarda_la_lectura_elegida(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "recordatorio", hora="4:55", ambigua=True, repeticion="diaria"
    )
    assert _local(item["proxima"]) == "2026-12-22 16:55"
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:05").replace(tzinfo=TZ).timestamp()
    store.confirmar(store.avisos()[0]["ocurrencia"])
    assert _local(store.consultar()[0]["proxima"]) == "2026-12-23 16:55"


@pytest.mark.parametrize(
    ("kwargs", "error"),
    [
        ({"hora": "25:00"}, HoraInvalida),
        ({"hora": "12:60"}, HoraInvalida),
        ({"hora": "no"}, HoraInvalida),
        ({"en_minutos": 0}, HoraInvalida),
        ({"en_minutos": 600000}, HoraInvalida),
        ({"hora": "10:00", "en_minutos": 5}, HoraInvalida),
        ({}, HoraInvalida),
    ],
)
def test_horas_invalidas(tmp_path: Path, kwargs, error) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(error):
        store.crear("recordatorio", **kwargs)


def test_tipo_desconocido(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(TipoInvalido):
        store.crear("nota", hora="10:00")


def test_un_pasado_explicito_se_rechaza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(Pasado):
        store.crear("recordatorio", hora="10:00", fecha="2026-12-22")
    with pytest.raises(Pasado):
        store.crear("recordatorio", hora="10:00", fecha="2026-12-20")


def test_una_fecha_invalida_o_muy_lejana_se_rechaza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", hora="10:00", fecha="2026-02-31")
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", hora="10:00", fecha="22-12-2026")
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", hora="10:00", fecha="2028-01-01")


def test_el_fin_de_mes_pasa_al_dia_primero(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-04-30T13:00:00"))
    sin_fecha, _ = store.crear("recordatorio", texto="a", hora="10:00")
    assert _local(sin_fecha["proxima"]) == "2026-05-01 10:00"
    manana, _ = store.crear("recordatorio", texto="b", hora="11:00", dia="mañana")
    assert _local(manana["proxima"]) == "2026-05-01 11:00"
    diaria, _ = store.crear("recordatorio", texto="c", hora="12:00", repeticion="diaria")
    assert _local(diaria["proxima"]) == "2026-05-01 12:00"
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", texto="d", hora="09:00", fecha="04-31")


def test_el_mismo_pedido_en_120_s_no_crea_dos(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    primero, creado = store.crear("recordatorio", texto="reunión", hora="16:55")
    reloj.avanza(60)
    segundo, otra_vez = store.crear("recordatorio", texto="  reunión ", hora="16:55")
    assert creado is True
    assert otra_vez is False
    assert segundo["id"] == primero["id"]
    reloj.avanza(61)
    tercero, creado = store.crear("recordatorio", texto="reunión", hora="16:55")
    assert creado is True
    assert tercero["id"] != primero["id"]


def test_repetir_diario_no_duplica_el_dia(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", hora="07:00", repeticion="diaria")
    assert _local(item["proxima"]) == "2026-12-22 07:00"
    reloj.ahora = datetime.fromisoformat("2026-12-22T07:00:30").replace(tzinfo=TZ).timestamp()
    avisos = store.avisos()
    assert len(avisos) == 1
    assert avisos[0]["ocurrencia"] == f"{item['id']}:{int(item['proxima'])}"
    store.confirmar(avisos[0]["ocurrencia"])
    reloj.ahora = datetime.fromisoformat("2026-12-23T06:59:00").replace(tzinfo=TZ).timestamp()
    assert store.avisos() == []
    reloj.ahora = datetime.fromisoformat("2026-12-23T07:00:01").replace(tzinfo=TZ).timestamp()
    avisos = store.avisos()
    assert len(avisos) == 1
    assert _local(avisos[0]["vencimiento"]) == "2026-12-23 07:00"


def test_laborables_salta_el_fin_de_semana(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-25T06:00:00")  # viernes
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", hora="07:00", repeticion="laborables")
    assert _local(item["proxima"]) == "2026-12-25 07:00"
    reloj.ahora = datetime.fromisoformat("2026-12-25T07:00:05").replace(tzinfo=TZ).timestamp()
    store.confirmar(store.avisos()[0]["ocurrencia"])
    assert store.avisos() == []
    proxima = store.consultar()[0]["proxima"]
    assert _local(proxima) == "2026-12-28 07:00"
    assert all(
        r["vencimiento"] == int(datetime.fromisoformat("2026-12-25T07:00").replace(tzinfo=TZ).timestamp())
        for r in store.proximas()["recordatorios"]
        if r["ocurrencia"].startswith(item["id"])
    )


def test_dias_de_la_semana(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")  # martes
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", hora="09:00", repeticion="dias", dias=[1, 3])
    assert _local(item["proxima"]) == "2026-12-24 09:00"  # jueves
    assert item["dias"] == [1, 3]


def test_hora_inexistente_por_el_cambio_de_horario(tmp_path: Path) -> None:
    # En Chile, el 2026-09-06 a las 00:00 los relojes saltan a las 01:00.
    reloj = Reloj("2026-09-05T12:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", hora="00:30", fecha="2026-09-06")
    assert _local(item["proxima"]) == "2026-09-06 01:00"
    assert item["proxima"] == datetime.fromisoformat("2026-09-06T01:00:00").replace(tzinfo=TZ).timestamp()


def test_hora_repetida_del_cambio_de_horario_suena_una_vez(tmp_path: Path) -> None:
    # En Chile, el 2026-04-05 a las 00:00 los relojes vuelven a las 23:00 del día 4:
    # las 23:30 del 4 de abril existen dos veces.
    reloj = Reloj("2026-04-04T20:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", hora="23:30", repeticion="diaria")
    primera = item["proxima"]
    assert _local(primera) == "2026-04-04 23:30"
    assert datetime.fromtimestamp(primera, TZ).utcoffset() == timedelta(hours=-3)
    reloj.ahora = primera + 5
    store.confirmar(store.avisos()[0]["ocurrencia"])
    assert store.avisos() == []
    # La segunda lectura de las 23:30 (misma hora de pared) no vuelve a sonar.
    reloj.ahora = primera + 3600
    assert store.avisos() == []
    assert _local(store.proximas()["recordatorios"][0]["vencimiento"]) == "2026-04-05 23:30"


def test_sobrevive_reinicios_antes_y_despues_de_la_hora(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="reunión", hora="16:55")
    del store
    reabierto = _store(tmp_path, reloj)
    assert reabierto.consultar()[0]["id"] == item["id"]
    assert reabierto.avisos() == []
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:00").replace(tzinfo=TZ).timestamp()
    avisos = reabierto.avisos()
    assert len(avisos) == 1 and avisos[0]["atrasado"] is False
    reabierto.confirmar(avisos[0]["ocurrencia"])
    del reabierto
    otra_vez = _store(tmp_path, reloj)
    assert otra_vez.avisos() == []


def test_un_envio_a_medias_se_reintenta_al_volver(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", hora="16:55")
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:00").replace(tzinfo=TZ).timestamp()
    aviso = store.avisos()[0]
    del store
    reabierto = _store(tmp_path, reloj)
    assert reabierto.avisos()[0]["ocurrencia"] == aviso["ocurrencia"]


def test_ha_caido_reintenta_con_espera_creciente_hasta_60_min(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", hora="16:55")
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:00").replace(tzinfo=TZ).timestamp()
    aviso = store.avisos()[0]
    ocurrencia_id = aviso["ocurrencia"]
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    assert store.avisos() == []
    reloj.avanza(10)
    aviso = store.avisos()[0]
    assert aviso["ocurrencia"] == ocurrencia_id
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(19)
    assert store.avisos() == []
    reloj.avanza(1)
    aviso = store.avisos()[0]
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    # Pasados los 15 minutos de insistencia se sigue reintentando, más lento.
    reloj.avanza(16 * 60)
    avisos = store.avisos()
    assert [entrada["ocurrencia"] for entrada in avisos] == [ocurrencia_id]
    assert avisos[0]["atrasado"] is True
    store.fallar(avisos[0]["ocurrencia"], envio=avisos[0]["envio"])
    # A la hora del vencimiento ya no se insiste: queda el aviso de perdido.
    reloj.avanza(45 * 60)
    perdidos = [entrada for entrada in store.avisos() if entrada.get("perdido")]
    assert len(perdidos) == 1
    assert store.proximas()["recordatorios"] == []


def test_dos_avisos_a_la_misma_hora(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="uno", hora="16:55")
    store.crear("recordatorio", texto="dos", hora="16:55")
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:00").replace(tzinfo=TZ).timestamp()
    avisos = store.avisos()
    assert sorted(aviso["texto"] for aviso in avisos) == ["dos", "uno"]


def test_cancelar_mientras_se_envia_no_reintenta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", hora="16:55")
    reloj.ahora = datetime.fromisoformat("2026-12-22T16:55:00").replace(tzinfo=TZ).timestamp()
    aviso = store.avisos()[0]
    store.cancelar(id=item["id"])
    store.confirmar(aviso["ocurrencia"])
    assert store.avisos() == []
    assert store.consultar() == []
    ocurrencia = store.visto(aviso["ocurrencia"])
    assert ocurrencia["estado"] == "cancelado"


def test_core_apagado_avisa_atrasado_hasta_60_min(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T12:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", hora="13:00")
    reloj.ahora = datetime.fromisoformat("2026-12-22T13:40:00").replace(tzinfo=TZ).timestamp()
    avisos = store.avisos()
    assert len(avisos) == 1
    assert avisos[0]["atrasado"] is True


def test_core_apagado_mucho_tiempo_manda_un_solo_aviso_de_perdido(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", hora="07:00", repeticion="diaria")
    reloj.ahora = datetime.fromisoformat("2026-12-24T09:00:00").replace(tzinfo=TZ).timestamp()
    avisos = store.avisos()
    perdidos = [aviso for aviso in avisos if aviso["perdido"]]
    assert len(perdidos) == 1
    assert perdidos[0]["cuantos"] >= 2
    store.confirmar(perdido_id=perdidos[0]["perdido_id"])
    assert store.avisos() == []


def test_consultar_y_cancelar_por_texto_u_hora(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    uno, _ = store.crear("recordatorio", texto="comprar pan", hora="16:55")
    store.crear("recordatorio", texto="llamar al médico", hora="17:30")
    assert len(store.consultar()) == 2
    cancelado = store.cancelar(texto="pan")
    assert cancelado["id"] == uno["id"]
    assert [item["texto"] for item in store.consultar()] == ["llamar al médico"]
    with pytest.raises(NoExiste):
        store.cancelar(texto="no existe")


def test_cancelar_ambiguo_no_cancela_ninguno(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="16:55")
    store.crear("recordatorio", texto="reunión", hora="17:55")
    with pytest.raises(NecesitaPrecision) as caught:
        store.cancelar(texto="reunión")
    assert len(caught.value.candidatos) == 2
    assert len(store.consultar()) == 2


def test_limite_de_50_activos(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    for indice in range(50):
        store.crear("recordatorio", texto=f"cosa {indice}", hora="16:55")
    with pytest.raises(LimiteActivos):
        store.crear("recordatorio", texto="una más", hora="16:55")


@pytest.mark.parametrize("texto", ["", "   ", "x" * 201, 123])
def test_texto_acotado(tmp_path: Path, texto) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(TextoInvalido):
        store.crear("recordatorio", texto=texto, hora="16:55")


def test_archivo_corrupto_se_respalda_y_core_sigue(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.WARNING)
    ruta = buscar_archivo(tmp_path)
    ruta.parent.mkdir(parents=True, exist_ok=True)
    ruta.write_text("{no es json", encoding="utf-8")
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    assert store.consultar() == []
    respaldos = list(tmp_path.glob("recordatorios.corrupto-*"))
    assert len(respaldos) == 1
    assert respaldos[0].read_text(encoding="utf-8") == "{no es json"
    item, _ = store.crear("recordatorio", hora="16:55")
    assert item["id"]


def test_el_texto_es_un_dato_y_no_va_al_log(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.DEBUG)
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    raro = '{{ plantilla }}\n"comillas" \\ y salto'
    item, _ = store.crear("recordatorio", texto=raro, hora="16:55")
    assert item["texto"] == raro
    guardado = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    assert guardado["items"][0]["texto"] == raro
    assert "plantilla" not in caplog.text
    assert "comillas" not in caplog.text


def test_proximas_24_horas_y_sonando(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="lejos", hora="16:55")
    store.crear("recordatorio", texto="otro día", hora="10:00", fecha="2026-12-24")
    store.crear("temporizador", texto="diez", en_minutos=10)
    reloj.avanza(10 * 60)
    datos = store.proximas()
    assert isinstance(datos["servidor"], int)
    textos = {item["texto"] for item in datos["recordatorios"]}
    assert "lejos" in textos and "diez" in textos
    assert "otro día" not in textos
    sonando = [item for item in datos["recordatorios"] if item["texto"] == "diez"][0]
    assert sonando["estado"] == "sonando"
    visto = store.visto(sonando["ocurrencia"])
    assert visto["estado"] == "visto"
    assert store.visto(sonando["ocurrencia"])["estado"] == "visto"


def test_un_recordatorio_no_sigue_sonando(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(300)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"])
    reloj.avanza(60)
    assert store.proximas()["recordatorios"][0]["estado"] == "vencido"
    reloj.avanza(120)
    assert store.proximas()["recordatorios"] == []


def test_una_alarma_deja_de_sonar_a_los_10_min(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", en_minutos=1)
    reloj.avanza(60)
    store.confirmar(store.avisos()[0]["ocurrencia"])
    assert store.proximas()["recordatorios"][0]["estado"] == "sonando"
    reloj.avanza(601)
    assert store.proximas()["recordatorios"] == []


def test_posponer_una_alarma_que_suena(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", en_minutos=1)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"])
    pospuesta = store.posponer(aviso["ocurrencia"], 5)
    assert pospuesta["estado"] == "pendiente"
    assert _local(pospuesta["vencimiento"]) == "2026-12-22 13:06"
    with pytest.raises(OcurrenciaNoExiste):
        store.posponer("no-existe", 5)


def test_limite_de_posponer(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    for minutos in (0, 61):
        with pytest.raises(HoraInvalida):
            store.posponer("x", minutos)


def test_fixture_de_hora_local_estable() -> None:
    # Guarda contra cambios de zona horaria en la máquina de pruebas.
    assert datetime.fromisoformat("2026-12-22T13:00:00").replace(tzinfo=TZ).timestamp() == 1797955200.0


async def test_endpoints_de_la_tablet(tmp_path: Path) -> None:
    import time

    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        store.crear("temporizador", texto="agua", en_minutos=10, now=time.time() - 60)
        tablet = enroll(server.config.data_dir, "tablet")
        puente = enroll(server.config.data_dir, "puente", role="puente")

        estado, _cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=None
        )
        assert estado == 401
        estado, _cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=puente
        )
        assert estado == 403
        estado, cuerpo, _headers = await core_request(
            server, "GET", "/v1/recordatorios", token=tablet
        )
        assert estado == 200
        datos = json.loads(cuerpo)
        assert isinstance(datos["servidor"], int)
        assert len(datos["recordatorios"]) == 1
        ocurrencia = datos["recordatorios"][0]["ocurrencia"]
        assert datos["recordatorios"][0]["estado"] == "pendiente"

        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{ocurrencia}/visto",
            token=tablet,
        )
        assert estado == 200
        assert json.loads(cuerpo)["estado"] == "visto"
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{ocurrencia}/visto",
            token=tablet,
        )
        assert estado == 200
        assert json.loads(cuerpo)["estado"] == "visto"

        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{ocurrencia}/posponer",
            token=tablet,
            json_body={"minutos": 5},
        )
        assert estado == 200
        assert json.loads(cuerpo)["estado"] == "pendiente"
        estado, _cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{ocurrencia}/posponer",
            token=tablet,
            json_body={"minutos": 0},
        )
        assert estado == 400
        estado, _cuerpo, _headers = await core_request(
            server,
            "POST",
            "/v1/recordatorios/no-existe/visto",
            token=tablet,
        )
        assert estado == 404
    finally:
        await server.stop()


async def test_un_pedido_de_sesion_no_frena_la_consulta(tmp_path: Path) -> None:
    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        tablet = enroll(server.config.data_dir, "tablet")
        for _ in range(20):
            estado, _cuerpo, _headers = await core_request(
                server, "GET", "/v1/recordatorios", token=tablet
            )
            assert estado == 200
        estado, _cuerpo, _headers = await core_request(
            server,
            "POST",
            "/v1/live/session",
            token=tablet,
            json_body={"mode": "station", "offer_sdp": "v=0\r\n"},
        )
        assert estado == 400
    finally:
        await server.stop()


async def test_core_llama_al_script_de_ha_y_reintenta_si_falla(tmp_path: Path) -> None:
    import time

    from aiohttp import web
    from test_core import start_core

    recibidas: list[dict] = []
    estado = {"status": 200}

    async def _aviso(request: web.Request) -> web.Response:
        recibidas.append(await request.json())
        if estado["status"] != 200:
            return web.Response(status=estado["status"])
        return web.json_response({"service_response": {"entregado": True}})

    app = web.Application()
    app.router.add_post("/api/services/script/asistente_recordatorio_aviso", _aviso)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    url = f"http://127.0.0.1:{runner.addresses[0][1]}"
    server, _path = await start_core(tmp_path, ha_url=url)
    try:
        if server._avisos.tarea is not None:
            server._avisos.tarea.cancel()
            await asyncio.gather(server._avisos.tarea, return_exceptions=True)
            server._avisos.tarea = None
        store = server._recordatorios
        assert store is not None
        texto = '{{ plantilla }}\n"comillas"'
        store.crear(
            "recordatorio", texto=texto, en_minutos=1, now=time.time() - 120
        )
        aviso = store.avisos()[0]
        await server._avisos.enviar(aviso)
        hora = datetime.fromtimestamp(aviso["vencimiento"], TZ).strftime("%H:%M")
        assert recibidas[0]["mensaje"].endswith(f"«{texto}» de las {hora}.")
        assert store.consultar() == []

        estado["status"] = 500
        store.crear("recordatorio", texto="otra", en_minutos=1, now=time.time() - 120)
        aviso = store.avisos()[0]
        await server._avisos.enviar(aviso)
        assert len(recibidas) == 2
        assert store.consultar()[0]["id"]

        estado["status"] = 200
        recuperado = store.avisos(now=time.time() + 11)[0]
        await server._avisos.enviar(recuperado)
        assert len(recibidas) == 3
        assert store.consultar() == []
    finally:
        await server.stop()
        await runner.cleanup()


def _ocurrencias(tmp_path: Path) -> dict[str, dict]:
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    return {
        ocurrencia["id"]: ocurrencia
        for item in datos["items"]
        for ocurrencia in item["ocurrencias"]
    }


def _ocurrencia(tmp_path: Path, ocurrencia_id: str) -> dict:
    return _ocurrencias(tmp_path)[ocurrencia_id]


def _item_de(tmp_path: Path, ocurrencia_id: str) -> dict:
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    for item in datos["items"]:
        if any(ocurrencia["id"] == ocurrencia_id for ocurrencia in item["ocurrencias"]):
            return item
    raise AssertionError(f"no está {ocurrencia_id}")


def _alarma_enviando(tmp_path: Path, reloj: Reloj, tipo: str = "alarma") -> tuple[Recordatorios, dict]:
    store = _store(tmp_path, reloj)
    store.crear(tipo, texto="despertar", en_minutos=1)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    return store, aviso


def test_posponer_un_recordatorio_ya_enviado_lo_vuelve_a_avisar(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(300)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    assert _item_de(tmp_path, aviso["ocurrencia"])["terminado"] is True
    assert store.consultar() == []
    pospuesta = store.posponer(aviso["ocurrencia"], 5, now=reloj.ahora)
    assert pospuesta["estado"] == "pendiente"
    assert _local(pospuesta["vencimiento"]) == "2026-12-22 13:10"
    assert _item_de(tmp_path, aviso["ocurrencia"])["terminado"] is False
    assert [activo["id"] for activo in store.consultar()] == [item["id"]]
    reloj.ahora = datetime.fromisoformat("2026-12-22T13:10:00").replace(tzinfo=TZ).timestamp()
    assert [aviso["ocurrencia"] for aviso in store.avisos()] == [aviso["ocurrencia"]]


def test_posponer_algo_visto_lo_vuelve_a_avisar(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(300)
    aviso = store.avisos()[0]
    store.visto(aviso["ocurrencia"])
    assert store.consultar() == []
    pospuesta = store.posponer(aviso["ocurrencia"], 5, now=reloj.ahora)
    assert pospuesta["estado"] == "pendiente"
    assert len(store.consultar()) == 1


def test_posponer_un_cancelado_es_error_claro(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", hora="13:05")
    ocurrencia_id = f"{item['id']}:{int(item['proxima'])}"
    store.cancelar(id=item["id"])
    with pytest.raises(YaCancelado):
        store.posponer(ocurrencia_id, 5)


def test_confirmar_tardio_no_pisa_lo_que_vio_la_persona(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj)
    store.visto(aviso["ocurrencia"])
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    assert _ocurrencia(tmp_path, aviso["ocurrencia"])["estado"] == "visto"
    assert store.proximas()["recordatorios"] == []


def test_confirmar_tardio_no_borra_lo_pospuesto(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj)
    pospuesta = store.posponer(aviso["ocurrencia"], 5)
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    guardada = _ocurrencia(tmp_path, aviso["ocurrencia"])
    assert guardada["estado"] == "pendiente"
    assert guardada["due"] == pospuesta["vencimiento"]
    assert store.proximas()["recordatorios"][0]["estado"] == "pendiente"


def test_fallar_tardio_no_pisa_lo_que_vio_la_persona(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj)
    store.visto(aviso["ocurrencia"])
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    assert _ocurrencia(tmp_path, aviso["ocurrencia"])["estado"] == "visto"


def test_fallar_tardio_no_borra_lo_pospuesto(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj)
    pospuesta = store.posponer(aviso["ocurrencia"], 5)
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    guardada = _ocurrencia(tmp_path, aviso["ocurrencia"])
    assert guardada["estado"] == "pendiente"
    assert guardada["due"] == pospuesta["vencimiento"]
    assert guardada["proximo"] == pospuesta["vencimiento"]


@pytest.mark.parametrize("tipo", ["recordatorio", "alarma", "temporizador"])
@pytest.mark.parametrize("operacion", ["visto", "posponer", "cancelar"])
@pytest.mark.parametrize("respuesta", ["confirmar", "fallar"])
def test_respuesta_tardia_de_ha_no_pisa_la_operacion_de_la_persona(
    tmp_path: Path, tipo: str, operacion: str, respuesta: str
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, tipo)
    if operacion == "visto":
        store.visto(aviso["ocurrencia"])
        esperado = "visto"
    elif operacion == "posponer":
        store.posponer(aviso["ocurrencia"], 5)
        esperado = "pendiente"
    else:
        store.cancelar(id=_item_de(tmp_path, aviso["ocurrencia"])["id"])
        esperado = "cancelado"
    getattr(store, respuesta)(aviso["ocurrencia"], envio=aviso["envio"])
    assert _ocurrencia(tmp_path, aviso["ocurrencia"])["estado"] == esperado
    if esperado != "cancelado" and tipo != "recordatorio":
        assert all(
            entrada["estado"] != "sonando" for entrada in store.proximas()["recordatorios"]
        )


def test_cancelar_por_hora_encuentra_la_hora_real_del_vencimiento(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="reunión", hora="4:55", ambigua=True)
    assert _local(item["proxima"]) == "2026-12-22 16:55"
    cancelado = store.cancelar(hora="16:55")
    assert cancelado["id"] == item["id"]
    assert store.consultar() == []


def test_cancelar_por_hora_ambigua_sin_aclarar_encuentra_la_de_la_tarde(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="reunión", hora="4:55", ambigua=True)
    cancelado = store.cancelar(hora="4:55", ambigua=True)
    assert cancelado["id"] == item["id"]


def test_cancelar_por_la_hora_original_tras_posponer(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:05")
    reloj.avanza(300)
    aviso = store.avisos()[0]
    store.posponer(aviso["ocurrencia"], 5)
    cancelado = store.cancelar(hora="13:05")
    assert cancelado["texto"] == "despertar"


def test_cancelar_por_la_hora_nueva_tras_posponer(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:05")
    reloj.avanza(300)
    aviso = store.avisos()[0]
    store.posponer(aviso["ocurrencia"], 5)
    cancelado = store.cancelar(hora="13:10")
    assert cancelado["texto"] == "despertar"


def test_core_vuelve_tras_un_envio_a_medias_y_avisa_atrasado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, "recordatorio")
    del store
    reloj.avanza(20 * 60)
    reabierto = _store(tmp_path, reloj)
    avisos = reabierto.avisos()
    assert len(avisos) == 1
    assert avisos[0]["ocurrencia"] == aviso["ocurrencia"]
    assert avisos[0]["atrasado"] is True
    assert avisos[0].get("perdido") is not True


def test_ha_caido_20_min_sigue_reintentando_y_avisa_atrasado(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(20 * 60)
    avisos = store.avisos()
    assert len(avisos) == 1
    assert avisos[0]["atrasado"] is True
    assert avisos[0].get("perdido") is not True


def test_ha_caido_mas_de_60_min_deja_el_perdido_pendiente(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(61 * 60)
    avisos = store.avisos()
    perdidos = [entrada for entrada in avisos if entrada.get("perdido")]
    assert len(perdidos) == 1
    assert perdidos[0]["texto"] == "despertar"


def test_el_aviso_de_perdido_usa_el_texto_y_se_repite_hasta_aceptarlo(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="07:00")
    reloj.ahora = datetime.fromisoformat("2026-12-22T08:01:00").replace(tzinfo=TZ).timestamp()
    perdido = [entrada for entrada in store.avisos() if entrada.get("perdido")][0]
    assert perdido["texto"] == "despertar"
    assert perdido["cuantos"] == 1
    store.fallar(perdido_id=perdido["perdido_id"], now=reloj.ahora)
    assert store.avisos() == []
    reloj.avanza(11)
    otra_vez = [entrada for entrada in store.avisos() if entrada.get("perdido")][0]
    assert otra_vez["perdido_id"] == perdido["perdido_id"]
    assert otra_vez["texto"] == "despertar"
    store.confirmar(perdido_id=perdido["perdido_id"], now=reloj.ahora)
    assert store.avisos() == []


def test_segundos_hasta_proximo_no_queda_en_cero_mientras_suena(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    segundos = store.segundos_hasta_proximo()
    assert segundos > 60


def test_un_envio_sin_guardar_no_reintenta_cada_medio_segundo(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, _aviso = _alarma_enviando(tmp_path, reloj, "alarma")
    assert store.segundos_hasta_proximo() >= 9
    assert store.avisos() == []


def test_materializar_no_reescribe_si_nada_cambia(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="07:00", repeticion="diaria")
    reloj.avanza(30)
    store.consultar()
    inodo = buscar_archivo(tmp_path).stat().st_ino
    for _ in range(4):
        reloj.avanza(30)
        assert store.consultar()
        assert store.segundos_hasta_proximo() > 0
    assert buscar_archivo(tmp_path).stat().st_ino == inodo


def test_dias_sin_repeticion_es_repeticion_por_dias(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="clase", hora="09:00", dias=[1, 3])
    assert item["repeticion"] == "dias"
    assert _local(item["proxima"]) == "2026-12-24 09:00"
    reloj.ahora = datetime.fromisoformat("2026-12-24T09:00:05").replace(tzinfo=TZ).timestamp()
    store.confirmar(store.avisos()[0]["ocurrencia"])
    assert _local(store.consultar()[0]["proxima"]) == "2026-12-29 09:00"


def test_fecha_con_repeticion_se_rechaza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(FechaInvalida):
        store.crear(
            "alarma", hora="07:00", fecha="2026-12-23", repeticion="diaria"
        )


ESTADOS = ["pendiente", "enviando", "sonando", "enviado", "visto", "perdido", "cancelado"]
OPERACIONES = ["visto", "posponer", "cancelar", "confirmar_tardio", "fallar_tardio"]


def _montar_estado(tmp_path: Path, estado: str) -> tuple[Recordatorios, Reloj, str, dict | None]:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    aviso = None
    if estado == "pendiente":
        item, _ = store.crear("alarma", texto="despertar", hora="13:05")
        ocurrencia_id = f"{item['id']}:{int(item['proxima'])}"
    elif estado in ("enviando", "sonando"):
        store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
        ocurrencia_id = aviso["ocurrencia"]
        if estado == "sonando":
            store.confirmar(ocurrencia_id, envio=aviso["envio"])
    elif estado == "enviado":
        item, _ = store.crear("recordatorio", texto="reunión", hora="13:05")
        reloj.avanza(300)
        aviso = store.avisos()[0]
        store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
        ocurrencia_id = aviso["ocurrencia"]
    elif estado == "visto":
        store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
        ocurrencia_id = aviso["ocurrencia"]
        store.visto(ocurrencia_id)
    elif estado == "perdido":
        store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
        ocurrencia_id = aviso["ocurrencia"]
        reloj.avanza(61 * 60)
        store.avisos()
    else:
        item, _ = store.crear("alarma", texto="despertar", hora="13:05")
        ocurrencia_id = f"{item['id']}:{int(item['proxima'])}"
        store.cancelar(id=item["id"])
    return store, reloj, ocurrencia_id, aviso


@pytest.mark.parametrize("estado", ESTADOS)
@pytest.mark.parametrize("operacion", OPERACIONES)
def test_matriz_de_estados_y_operaciones(
    tmp_path: Path, estado: str, operacion: str
) -> None:
    store, reloj, ocurrencia_id, aviso = _montar_estado(tmp_path, estado)
    antes = _ocurrencia(tmp_path, ocurrencia_id)
    if operacion == "visto":
        store.visto(ocurrencia_id)
        if estado in ("cancelado", "perdido"):
            esperado = estado
        else:
            esperado = "visto"
    elif operacion == "posponer":
        if estado == "cancelado":
            with pytest.raises(YaCancelado):
                store.posponer(ocurrencia_id, 5)
            assert _ocurrencia(tmp_path, ocurrencia_id)["estado"] == "cancelado"
            return
        store.posponer(ocurrencia_id, 5, now=reloj.ahora)
        esperado = "pendiente"
        assert _item_de(tmp_path, ocurrencia_id)["terminado"] is False
    elif operacion == "cancelar":
        if estado in ("enviado", "visto", "cancelado"):
            with pytest.raises(NoExiste):
                store.cancelar(id=_item_de(tmp_path, ocurrencia_id)["id"])
            assert _ocurrencia(tmp_path, ocurrencia_id)["estado"] == estado
            return
        try:
            store.cancelar(id=_item_de(tmp_path, ocurrencia_id)["id"])
        except NoExiste:
            assert _ocurrencia(tmp_path, ocurrencia_id)["estado"] == estado
            return
        esperado = "perdido" if estado == "perdido" else "cancelado"
    else:
        accion = store.confirmar if operacion == "confirmar_tardio" else store.fallar
        accion(ocurrencia_id, envio=999999)
        esperado = antes["estado"]
    assert _ocurrencia(tmp_path, ocurrencia_id)["estado"] == esperado


async def test_posponer_un_cancelado_por_la_tablet_da_409(tmp_path: Path) -> None:
    from nucleo.devices import enroll
    from test_core import request as core_request, start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        item, _ = store.crear("alarma", texto="despertar", hora="13:05")
        ocurrencia_id = f"{item['id']}:{int(item['proxima'])}"
        store.cancelar(id=item["id"])
        tablet = enroll(server.config.data_dir, "tablet")
        estado, cuerpo, _headers = await core_request(
            server,
            "POST",
            f"/v1/recordatorios/{ocurrencia_id}/posponer",
            token=tablet,
            json_body={"minutos": 5},
        )
        assert estado == 409
        assert json.loads(cuerpo)["error"] == "cancelado"
    finally:
        await server.stop()


async def test_el_estado_del_aviso_se_guarda_fuera_del_hilo_de_eventos(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import threading
    import time

    from test_core import start_core

    server, _path = await start_core(tmp_path)
    try:
        if server._avisos.tarea is not None:
            server._avisos.tarea.cancel()
            await asyncio.gather(server._avisos.tarea, return_exceptions=True)
            server._avisos.tarea = None
        store = server._recordatorios
        assert store is not None
        hilos: list[str] = []

        def _confirmar_trazado(ocurrencia_id=None, **kwargs):
            hilos.append(threading.current_thread().name)
            return _confirmar_original(ocurrencia_id, **kwargs)

        def _fallar_trazado(ocurrencia_id=None, **kwargs):
            hilos.append(threading.current_thread().name)
            return _fallar_original(ocurrencia_id, **kwargs)

        _confirmar_original = store.confirmar
        _fallar_original = store.fallar
        monkeypatch.setattr(store, "confirmar", _confirmar_trazado)
        monkeypatch.setattr(store, "fallar", _fallar_trazado)
        store.crear("recordatorio", texto="agua", en_minutos=1, now=time.time() - 120)
        aviso = store.avisos()[0]
        await server._avisos.enviar(aviso)
        assert hilos
        assert hilos[0] != threading.main_thread().name
    finally:
        await server.stop()


def test_cancelar_por_hora_explicita_no_usa_la_lectura_alternativa(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", hora="07:00")
    with pytest.raises(NoExiste):
        store.cancelar(hora="19:00")
    assert [activo["id"] for activo in store.consultar()] == [item["id"]]
    cancelado = store.cancelar(hora="19:00", ambigua=True)
    assert cancelado["id"] == item["id"]


def test_cancelar_por_hora_explicita_prefiere_la_exacta(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="mañana", hora="07:00")
    store.crear("recordatorio", texto="tarde", hora="19:00")
    cancelado = store.cancelar(hora="19:00")
    assert cancelado["texto"] == "tarde"
    assert [activo["texto"] for activo in store.consultar()] == ["mañana"]


def test_cancelar_ambigua_con_exacta_y_alternativa_pide_precisar(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="mañana", hora="07:00")
    store.crear("recordatorio", texto="tarde", hora="19:00")
    with pytest.raises(NecesitaPrecision):
        store.cancelar(hora="7:00", ambigua=True)
    assert len(store.consultar()) == 2


def test_cancelar_dice_tipo_texto_y_hora(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", hora="07:00")
    cancelado = store.cancelar(id=item["id"])
    assert cancelado["tipo"] == "alarma"
    assert cancelado["texto"] == "despertar"
    assert cancelado["hora"] == "07:00"


def test_ambigua_con_repeticion_elige_la_primera_dentro_de_los_dias(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-26T13:00:00")  # sábado
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="7:00", ambigua=True, repeticion="laborables"
    )
    assert _local(item["proxima"]) == "2026-12-28 07:00"
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    assert datos["items"][0]["hora"] == [7, 0]


def test_dia_manana_y_pasado_manana(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="a", hora="09:00", dia="mañana")
    assert _local(item["proxima"]) == "2026-12-23 09:00"
    otro, _ = store.crear(
        "recordatorio", texto="b", hora="09:00", dia="pasado_mañana"
    )
    assert _local(otro["proxima"]) == "2026-12-24 09:00"


def test_dia_de_la_semana_es_la_proxima_vez(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")  # martes
    store = _store(tmp_path, reloj)
    pasado, _ = store.crear("recordatorio", texto="a", hora="09:00", dia="martes")
    assert _local(pasado["proxima"]) == "2026-12-29 09:00"
    futuro, _ = store.crear("recordatorio", texto="b", hora="18:00", dia="martes")
    assert _local(futuro["proxima"]) == "2026-12-22 18:00"


def test_dia_hoy_con_hora_pasada_se_rechaza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(Pasado):
        store.crear("recordatorio", hora="10:00", dia="hoy")


@pytest.mark.parametrize(
    "kwargs",
    [
        {"dia": "hoy", "fecha": "2026-12-23"},
        {"dia": "hoy", "en_minutos": 5},
        {"dia": "hoy", "repeticion": "diaria"},
        {"dia": "hoy", "dias": [1]},
        {"dia": "ayer"},
    ],
)
def test_dia_invalido_o_mezclado_se_rechaza(tmp_path: Path, kwargs) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises((HoraInvalida, FechaInvalida)):
        store.crear("recordatorio", hora="09:00", **kwargs)


def test_dia_con_en_minutos_solo_se_rechaza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(HoraInvalida):
        store.crear("temporizador", en_minutos=5, dia="hoy")


def test_fecha_sin_anio_elige_el_proximo_que_calza(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    proximo, _ = store.crear("recordatorio", texto="a", hora="09:00", fecha="01-15")
    assert _local(proximo["proxima"]) == "2027-01-15 09:00"
    este, _ = store.crear("recordatorio", texto="b", hora="09:00", fecha="12-24")
    assert _local(este["proxima"]) == "2026-12-24 09:00"


def test_fecha_sin_anio_encuentra_el_proximo_29_de_febrero(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2027-12-22T13:00:00"))
    bisiesto, _ = store.crear("recordatorio", texto="a", hora="09:00", fecha="02-29")
    assert _local(bisiesto["proxima"]) == "2028-02-29 09:00"
    with pytest.raises(FechaInvalida):
        store.crear("recordatorio", texto="b", hora="09:00", fecha="02-30")


def test_fallar_pasados_60_min_deja_el_aviso_de_perdido(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store, aviso = _alarma_enviando(tmp_path, reloj, "alarma")
    reloj.avanza(61 * 60)
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    perdidos = [entrada for entrada in store.avisos() if entrada.get("perdido")]
    assert len(perdidos) == 1
    assert perdidos[0]["texto"] == "despertar"
    store.confirmar(perdido_id=perdidos[0]["perdido_id"])
    assert store.avisos() == []


def test_alarma_repetida_vencida_sigue_en_el_get_y_admite_visto(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="07:00", repeticion="diaria"
    )
    ocurrencia = f"{item['id']}:{int(item['proxima'])}"
    reloj.avanza(3600 + 5)
    entradas = {e["ocurrencia"]: e for e in store.proximas()["recordatorios"]}
    assert ocurrencia in entradas
    assert entradas[ocurrencia]["estado"] == "sonando"
    assert store.visto(ocurrencia)["estado"] == "visto"


def test_alarma_repetida_vencida_admite_posponer_en_el_hueco(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="07:00", repeticion="diaria"
    )
    ocurrencia = f"{item['id']}:{int(item['proxima'])}"
    reloj.avanza(3600 + 5)
    pospuesta = store.posponer(ocurrencia, 5)
    assert pospuesta["estado"] == "pendiente"
    assert _local(pospuesta["vencimiento"]) == "2026-12-22 07:05"


def test_recordatorio_vencido_no_visto_aparece_dos_minutos(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(305)
    datos = store.proximas()["recordatorios"]
    assert len(datos) == 1
    assert datos[0]["estado"] == "vencido"
    reloj.avanza(120)
    assert store.proximas()["recordatorios"] == []


def test_recordatorio_enviado_pero_no_visto_aparece_vencido(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(305)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    datos = store.proximas()["recordatorios"]
    assert len(datos) == 1
    assert datos[0]["estado"] == "vencido"
    store.visto(datos[0]["ocurrencia"])
    assert store.proximas()["recordatorios"] == []


def test_alarma_atrasada_suena_diez_minutos_desde_que_se_registra(
    tmp_path: Path,
) -> None:
    reloj = Reloj("2026-12-22T12:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:00")
    reloj.ahora = datetime.fromisoformat("2026-12-22T13:40:00").replace(tzinfo=TZ).timestamp()
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    assert store.proximas()["recordatorios"][0]["estado"] == "sonando"
    reloj.avanza(9 * 60)
    assert store.proximas()["recordatorios"][0]["estado"] == "sonando"
    reloj.avanza(2 * 60)
    assert store.proximas()["recordatorios"] == []


def test_un_error_de_lectura_no_se_trata_como_corrupto(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("recordatorio", texto="uno", hora="16:55")
    ruta = buscar_archivo(tmp_path)
    original = Path.read_text

    def _falla(self, *args, **kwargs):
        if self == ruta:
            raise OSError(24, "too many open files")
        return original(self, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", _falla)
    with pytest.raises(OSError):
        store.consultar()
    monkeypatch.undo()
    assert ruta.exists()
    assert list(tmp_path.glob("recordatorios.corrupto-*")) == []
    assert [activo["id"] for activo in store.consultar()] == [item["id"]]


def test_tras_un_error_de_lectura_una_escritura_no_borra_lo_que_habia(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="uno", hora="16:55")
    ruta = buscar_archivo(tmp_path)
    original = Path.read_text

    def _falla(self, *args, **kwargs):
        if self == ruta:
            raise PermissionError(13, "denied")
        return original(self, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", _falla)
    with pytest.raises(OSError):
        store.crear("recordatorio", texto="otra", hora="17:00")
    monkeypatch.undo()
    datos = json.loads(ruta.read_text(encoding="utf-8"))
    assert [item["texto"] for item in datos["items"]] == ["uno"]


def test_con_disco_lleno_avisa_igual_y_no_repite(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.recordatorios as modulo

    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", hora="13:05")
    reloj.avanza(300)

    def _lleno(ruta, payload):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(modulo, "write_private", _lleno)
    avisos = store.avisos()
    assert len(avisos) == 1
    with pytest.raises(OSError):
        store.confirmar(avisos[0]["ocurrencia"], envio=avisos[0]["envio"])
    assert store.avisos() == []
    monkeypatch.undo()
    store.consultar()
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    assert datos["items"][0]["ocurrencias"][0]["estado"] == "enviado"


async def test_no_envia_si_lo_cancelaron_mientras_esperaba(tmp_path: Path) -> None:
    import time

    from aiohttp import web
    from test_core import start_core

    recibidas: list[dict] = []

    async def _aviso(request: web.Request) -> web.Response:
        recibidas.append(await request.json())
        return web.json_response({"service_response": {"entregado": True}})

    app = web.Application()
    app.router.add_post("/api/services/script/asistente_recordatorio_aviso", _aviso)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    url = f"http://127.0.0.1:{runner.addresses[0][1]}"
    server, _path = await start_core(tmp_path, ha_url=url)
    try:
        if server._avisos.tarea is not None:
            server._avisos.tarea.cancel()
            await asyncio.gather(server._avisos.tarea, return_exceptions=True)
            server._avisos.tarea = None
        store = server._recordatorios
        assert store is not None
        item, _ = store.crear(
            "recordatorio", texto="reunión", en_minutos=1, now=time.time() - 120
        )
        aviso = store.avisos()[0]
        store.cancelar(id=item["id"])
        await server._avisos.enviar(aviso)
        assert recibidas == []
    finally:
        await server.stop()
        await runner.cleanup()


async def test_core_exige_una_confirmacion_explicita_de_entrega(
    tmp_path: Path,
) -> None:
    import time

    from aiohttp import web
    from test_core import start_core

    respuesta: dict = {"cuerpo": None, "status": 200}
    consultas: list[dict] = []

    async def _aviso(request: web.Request) -> web.Response:
        consultas.append(dict(request.query))
        cuerpo = respuesta["cuerpo"]
        if cuerpo is None:
            return web.Response(status=respuesta["status"])
        return web.json_response(cuerpo, status=respuesta["status"])

    app = web.Application()
    app.router.add_post("/api/services/script/asistente_recordatorio_aviso", _aviso)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    url = f"http://127.0.0.1:{runner.addresses[0][1]}"
    server, _path = await start_core(tmp_path, ha_url=url)
    try:
        if server._avisos.tarea is not None:
            server._avisos.tarea.cancel()
            await asyncio.gather(server._avisos.tarea, return_exceptions=True)
            server._avisos.tarea = None
        store = server._recordatorios
        assert store is not None
        casos = [
            None,
            {},
            {"service_response": {}},
            {"service_response": {"entregado": False}},
            {"service_response": {"entregado": "sí"}},
        ]
        for caso in casos:
            respuesta["cuerpo"] = caso
            respuesta["status"] = 200
            texto = f"caso {len(consultas)}"
            store.crear(
                "recordatorio",
                texto=texto,
                en_minutos=1,
                now=time.time() - 120,
            )
            aviso = store.avisos()[0]
            await server._avisos.enviar(aviso)
            activos = [activo["texto"] for activo in store.consultar()]
            assert texto in activos, f"no debía darlo por entregado: {caso!r}"
        respuesta["cuerpo"] = {"service_response": {"entregado": True}}
        respuesta["status"] = 200
        store.crear(
            "recordatorio", texto="bueno", en_minutos=1, now=time.time() - 120
        )
        aviso = store.avisos()[0]
        await server._avisos.enviar(aviso)
        assert "return_response" in consultas[-1]
        # solo el último deja de estar activo
        assert all(activo["texto"] != "bueno" for activo in store.consultar())
    finally:
        await server.stop()
        await runner.cleanup()


def test_el_aviso_de_perdido_no_culpa_a_jarvis_ni_a_ha() -> None:
    from nucleo.avisos import Avisos

    mensaje = Avisos._mensaje_perdido(
        {"cuantos": 1, "texto": "despertar"}
    )
    assert "Jarvis no estaba funcionando" not in mensaje
    assert "despertar" in mensaje


async def test_consultar_dice_cuantos_mas_hay(tmp_path: Path) -> None:
    from test_core import start_core

    server, _path = await start_core(tmp_path)
    try:
        store = server._recordatorios
        assert store is not None
        for indice in range(12):
            store.crear("recordatorio", texto=f"cosa {indice}", hora="16:55")
        salida = server._herramientas._run_recordatorio_tool("consultar_recordatorios", {})
        assert "2 más" in salida["result"]
    finally:
        await server.stop()


async def test_el_bucle_sigue_vivo_tras_una_excepcion(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from test_core import start_core

    dormir_real = asyncio.sleep

    async def _dormir_corto(_segundos):
        await dormir_real(0.001)

    monkeypatch.setattr(asyncio, "sleep", _dormir_corto)
    server, _path = await start_core(tmp_path)
    try:
        if server._avisos.tarea is not None:
            server._avisos.tarea.cancel()
            await asyncio.gather(server._avisos.tarea, return_exceptions=True)
            server._avisos.tarea = None
        store = server._recordatorios
        assert store is not None
        llamadas: list[int] = []
        original = store.avisos

        def _avisos_que_falla(now=None):
            llamadas.append(1)
            if len(llamadas) == 1:
                raise RuntimeError("fallo pasajero")
            return original(now)

        store.avisos = _avisos_que_falla  # type: ignore[method-assign]
        tarea = asyncio.create_task(server._avisos.correr())
        try:
            for _ in range(500):
                await dormir_real(0.01)
                if len(llamadas) >= 2:
                    break
            assert not tarea.done()
            assert len(llamadas) >= 2
        finally:
            tarea.cancel()
            await asyncio.gather(tarea, return_exceptions=True)
    finally:
        await server.stop()


def test_el_mismo_texto_y_hora_con_otro_dia_crea_otro(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")  # martes
    store = _store(tmp_path, reloj)
    lunes, creado_lunes = store.crear(
        "alarma", texto="despertar", hora="07:00", dia="lunes"
    )
    martes, creado_martes = store.crear(
        "alarma", texto="despertar", hora="07:00", dia="martes"
    )
    assert creado_lunes is True
    assert creado_martes is True
    assert lunes["id"] != martes["id"]
    assert _local(lunes["proxima"]) == "2026-12-28 07:00"
    assert _local(martes["proxima"]) == "2026-12-29 07:00"
    reloj.avanza(30)
    repetido, otra_vez = store.crear(
        "alarma", texto="despertar", hora="07:00", dia="martes"
    )
    assert otra_vez is False
    assert repetido["id"] == martes["id"]
    manana, creado_manana = store.crear(
        "alarma", texto="otra", hora="07:00", dia="mañana"
    )
    pasado, creado_pasado = store.crear(
        "alarma", texto="otra", hora="07:00", dia="pasado_mañana"
    )
    assert creado_manana is True and creado_pasado is True
    assert manana["id"] != pasado["id"]


def test_un_temporizador_vencido_no_absorbe_otro_igual(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    primero, _ = store.crear("temporizador", texto="agua", en_minutos=1)
    reloj.avanza(90)
    store.avisos()
    segundo, creado = store.crear("temporizador", texto="agua", en_minutos=1)
    assert creado is True
    assert segundo["id"] != primero["id"]


def test_el_mismo_temporizador_pendiente_no_se_duplica(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    primero, _ = store.crear("temporizador", texto="agua", en_minutos=5)
    reloj.avanza(10)
    segundo, creado = store.crear("temporizador", texto="agua", en_minutos=5)
    assert creado is False
    assert segundo["id"] == primero["id"]


def test_cancelar_dice_tambien_el_dia(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")  # martes
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="07:00", dia="lunes"
    )
    cancelado = store.cancelar(id=item["id"])
    assert cancelado["hora"] == "07:00"
    assert "lunes" in cancelado["cuando"]
    assert "07:00" in cancelado["cuando"]


def test_avisos_persiste_la_alarma_que_ya_termino_de_sonar(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="hoy", hora="07:00")
    reloj.avanza(3600)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    store.crear("alarma", texto="mañana", hora="07:00")
    reloj.avanza(601)
    assert store.avisos() == []
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    hoy = next(item for item in datos["items"] if item["texto"] == "hoy")
    assert hoy["terminado"] is True
    cancelado = store.cancelar(hora="07:00")
    assert cancelado["texto"] == "mañana"


def test_crear_tambien_persiste_la_alarma_que_termino(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="hoy", hora="07:00")
    reloj.avanza(3600)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    reloj.avanza(601)
    store.crear("recordatorio", texto="nuevo", hora="09:00")
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    hoy = next(item for item in datos["items"] if item["texto"] == "hoy")
    assert hoy["terminado"] is True
    reloj.avanza(601)
    with pytest.raises(NoExiste):
        store.cancelar(hora="07:00")


def test_cancelar_tambien_persiste_la_alarma_que_termino(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="hoy", hora="07:00")
    reloj.avanza(3600)
    aviso = store.avisos()[0]
    store.confirmar(aviso["ocurrencia"], envio=aviso["envio"])
    otro, _ = store.crear("recordatorio", texto="otro", hora="09:00")
    reloj.avanza(601)
    store.cancelar(id=otro["id"])
    datos = json.loads(buscar_archivo(tmp_path).read_text(encoding="utf-8"))
    hoy = next(item for item in datos["items"] if item["texto"] == "hoy")
    assert hoy["terminado"] is True


def test_con_disco_lleno_crear_no_deja_la_alarma_viva(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.recordatorios as modulo

    def _lleno(ruta, payload):
        raise OSError(28, "No space left on device")

    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    monkeypatch.setattr(modulo, "write_private", _lleno)
    with pytest.raises(OSError):
        store.crear("alarma", texto="despertar", hora="07:00")
    assert store.consultar() == []
    assert store.avisos() == []
    monkeypatch.undo()
    assert store.consultar() == []


def test_con_disco_lleno_cancelar_no_cancela(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    import nucleo.recordatorios as modulo

    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear("alarma", texto="despertar", hora="07:00")

    def _lleno(ruta, payload):
        raise OSError(28, "No space left on device")

    monkeypatch.setattr(modulo, "write_private", _lleno)
    with pytest.raises(OSError):
        store.cancelar(id=item["id"])
    monkeypatch.undo()
    assert [activo["id"] for activo in store.consultar()] == [item["id"]]


def test_alarma_vencida_sin_confirmacion_suena_en_la_tablet(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T12:00:00")
    store = _store(tmp_path, reloj)
    store.crear("alarma", texto="despertar", hora="13:00")
    reloj.avanza(90 * 60)
    aviso = store.avisos()[0]
    assert aviso["estado"] == "enviando"
    datos = store.proximas()["recordatorios"]
    assert len(datos) == 1
    assert datos[0]["estado"] == "sonando"
    reloj.avanza(15 * 60)
    datos = store.proximas()["recordatorios"]
    assert len(datos) == 1
    assert datos[0]["estado"] == "sonando"


def test_visto_registra_el_vencimiento_de_una_repetida(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T06:00:00")
    store = _store(tmp_path, reloj)
    item, _ = store.crear(
        "alarma", texto="despertar", hora="07:00", repeticion="diaria"
    )
    ocurrencia = f"{item['id']}:{int(item['proxima'])}"
    reloj.avanza(3600 + 5)
    assert store.visto(ocurrencia)["estado"] == "visto"


def test_vigente_ignora_un_aviso_de_un_envio_viejo(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    store.crear("recordatorio", texto="reunión", en_minutos=1)
    reloj.avanza(60)
    aviso = store.avisos()[0]
    assert store.vigente(aviso) is True
    store.fallar(aviso["ocurrencia"], envio=aviso["envio"])
    assert store.vigente(aviso) is False


async def test_el_servidor_pasa_dia_al_crear_y_ambigua_al_cancelar(
    tmp_path: Path,
) -> None:
    from test_core import start_core

    server, _path = await start_core(tmp_path)
    server._recordatorios = _store(
        server.config.data_dir, Reloj("2026-12-22T13:00:00")
    )
    try:
        creado = server._herramientas._run_recordatorio_tool(
            "crear_recordatorio",
            {"tipo": "alarma", "texto": "despertar", "hora": "07:00", "dia": "lunes"},
        )
        assert creado["is_error"] is False
        assert "lunes" in creado["result"]
        server._herramientas._run_recordatorio_tool(
            "crear_recordatorio",
            {"tipo": "recordatorio", "texto": "tarde", "hora": "19:00"},
        )
        cancelado = server._herramientas._run_recordatorio_tool(
            "cancelar_recordatorio",
            {"texto": "tarde", "hora": "07:00", "ambigua": True},
        )
        assert cancelado["is_error"] is False
        assert " a las 19:00" in cancelado["result"]
        assert server._herramientas._tool_call_valid(
            "crear_recordatorio", {"tipo": "alarma", "hora": "07:00", "dia": "lunes"}
        )
        assert server._herramientas._tool_call_valid(
            "cancelar_recordatorio", {"hora": "07:00", "ambigua": True}
        )
        assert not server._herramientas._tool_call_valid(
            "cancelar_recordatorio", {"hora": "07:00", "ambigua": "sí"}
        )
    finally:
        await server.stop()


def test_en_minutos_acepta_el_tope_exacto(tmp_path: Path) -> None:
    reloj = Reloj("2026-12-22T13:00:00")
    store = _store(tmp_path, reloj)
    item, creado = store.crear("temporizador", en_minutos=525600)
    assert creado is True
    assert item["proxima"] == int(reloj.ahora) + 525600 * 60


def test_en_minutos_rechaza_uno_sobre_el_tope(tmp_path: Path) -> None:
    store = _store(tmp_path, Reloj("2026-12-22T13:00:00"))
    with pytest.raises(HoraInvalida):
        store.crear("temporizador", en_minutos=525601)
    assert store.consultar() == []


def test_las_instrucciones_dicen_calcules() -> None:
    from nucleo.recordatorios import instrucciones

    assert "nunca calcules tú la hora absoluta" in instrucciones()
