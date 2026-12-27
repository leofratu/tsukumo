"""`Casa`: lo que un manejador puede hacer con su aparato y lo que se le niega."""

from __future__ import annotations

import asyncio

import pytest

from nucleo import dispositivos
from nucleo.dispositivos import Casa, Dispositivo, ejecutar
from nucleo.ha import HomeAssistant
from nucleo.tipos import TIPOS
from test_dispositivos import CONTROL, FakeLink, state

from cuerpo_ha import CuerpoEnPartes

DESTINOS = ("entity_id", "area_id", "device_id", "floor_id", "label_id", "entidad")


def _casa(link: FakeLink, tipo: str, entidad: str, accion: str, **kwargs) -> Casa:
    kwargs.setdefault("deadline", asyncio.get_running_loop().time() + 5.0)
    return Casa(link, Dispositivo("aparato", tipo, entidad), accion, **kwargs)


def _riego(link: FakeLink, accion: str = "abrir", **kwargs) -> Casa:
    return _casa(link, "riego", "valve.propia", accion, **kwargs)


def _tele(link: FakeLink, accion: str = "abrir", **kwargs) -> Casa:
    return _casa(link, "tele", "media_player.propia", accion, **kwargs)


class Permiso:
    def __init__(self, respuesta: bool = True) -> None:
        self.respuesta = respuesta
        self.preguntas = 0

    async def __call__(self) -> bool:
        self.preguntas += 1
        return self.respuesta


async def test_el_servicio_va_a_la_entidad_propia() -> None:
    link = FakeLink()
    casa = _casa(link, "clima", "climate.propia", "temperatura")
    assert await casa.servicio("climate", "set_temperature", temperature=22) is True
    assert link.calls == [("service", "climate", "set_temperature", {"entity_id": "climate.propia", "temperature": 22})]


async def test_el_script_va_a_la_entidad_propia_y_admite_el_dato_nombre() -> None:
    link = FakeLink()
    link.script_results["asistente_tele_abrir"] = {"resultado": "listo"}
    assert await _tele(link).script("asistente_tele_abrir", nombre="ejemplo") == {"resultado": "listo"}
    assert [call[:3] for call in link.calls] == [
        ("script", "asistente_tele_abrir", {"entidad": "media_player.propia", "nombre": "ejemplo"})
    ]


@pytest.mark.parametrize("destino", DESTINOS)
async def test_un_servicio_con_otro_destino_no_sale(destino: str) -> None:
    link, permiso = FakeLink(), Permiso()
    casa = _riego(link, before_command=permiso)
    assert await casa.servicio("valve", "open_valve", **{destino: "valve.ajena"}) is False
    assert link.calls == [] and permiso.preguntas == 0


@pytest.mark.parametrize("destino", DESTINOS)
async def test_un_script_con_otro_destino_no_sale(destino: str) -> None:
    link, permiso = FakeLink(), Permiso()
    casa = _tele(link, before_command=permiso)
    assert await casa.script("asistente_tele_abrir", **{destino: "media_player.ajena"}) is None
    assert link.calls == [] and permiso.preguntas == 0


@pytest.mark.parametrize(
    "servicio", [("switch", "turn_on"), ("button", "press"), ("valve", "toggle"), ("script", "turn_on")]
)
async def test_un_servicio_de_otro_tipo_no_sale(servicio: tuple[str, str]) -> None:
    link, permiso = FakeLink(), Permiso()
    assert await _riego(link, before_command=permiso).servicio(*servicio) is False
    assert link.calls == [] and permiso.preguntas == 0


@pytest.mark.parametrize("nombre", ["asistente_tele_abrir", "asistente_volumen", "otro"])
async def test_un_script_de_otro_tipo_no_sale(nombre: str) -> None:
    link, permiso = FakeLink(), Permiso()
    assert await _riego(link, before_command=permiso).script(nombre) is None
    assert link.calls == [] and permiso.preguntas == 0


@pytest.mark.parametrize(
    ("servicio", "datos"),
    [
        (("valve", "open_valve"), {"target": {"entity_id": "valve.ajena"}}),
        (("valve", "open_valve"), {"position": 3}),
        (("climate", "set_fan_mode"), {"temperature": 22}),
    ],
)
async def test_un_servicio_con_una_clave_no_declarada_no_sale(servicio: tuple[str, str], datos: dict) -> None:
    link, permiso = FakeLink(), Permiso()
    tipo = "clima" if servicio[0] == "climate" else "riego"
    casa = _casa(link, tipo, f"{servicio[0]}.propia", "abrir", before_command=permiso)
    assert await casa.servicio(*servicio, **datos) is False
    assert link.calls == [] and permiso.preguntas == 0


@pytest.mark.parametrize(
    ("script", "datos"),
    [
        ("asistente_tele_youtube", {"altavoz": "media_player.ajena"}),
        ("asistente_tele_youtube", {"altavoz_fuente": "fuente"}),
        ("asistente_tele_youtube", {"target": {"entity_id": "media_player.ajena"}}),
        ("asistente_tele_abrir", {"busqueda": "a"}),
    ],
)
async def test_un_script_con_una_clave_no_declarada_no_sale(script: str, datos: dict) -> None:
    link, permiso = FakeLink(), Permiso()
    assert await _tele(link, before_command=permiso).script(script, **datos) is None
    assert link.calls == [] and permiso.preguntas == 0


def test_ninguna_clave_declarada_es_un_destino() -> None:
    destinos = {*DESTINOS, "altavoz", "target"}
    declaraciones = [
        (tipo, nombre, claves)
        for tipo, modulo in TIPOS.items()
        for mapa in (modulo.servicios, modulo.scripts)
        for nombre, claves in mapa.items()
    ]
    assert declaraciones
    assert [(tipo, nombre, claves & destinos) for tipo, nombre, claves in declaraciones if claves & destinos] == []


class _Respuesta(CuerpoEnPartes):
    status = 200

    async def json(self) -> dict:
        return {"service_response": {"resultado": "listo"}}

    async def __aenter__(self) -> _Respuesta:
        return self

    async def __aexit__(self, *_exc: object) -> bool:
        return False


class _Sesion:
    def __init__(self) -> None:
        self.posts: list[tuple[str, dict]] = []

    def post(self, url: str, *, json: dict, **_kwargs) -> _Respuesta:
        self.posts.append((url.split("/api/", 1)[1], json))
        return _Respuesta()


async def test_el_cliente_real_no_recibe_un_segundo_aparato() -> None:
    sesion = _Sesion()
    ha = HomeAssistant(
        sesion,
        "http://ha.invalid",
        "ficha",
        CONTROL,
        5.0,
        ["media_player.propia", "valve.propia"],
        services=[("valve", "open_valve")],
        scripts=["asistente_tele_youtube"],
    )
    deadline = asyncio.get_running_loop().time() + 5.0
    tele = Casa(ha, Dispositivo("tele", "tele", "media_player.propia"), "youtube", deadline=deadline)
    llave = Casa(ha, Dispositivo("llave", "riego", "valve.propia"), "abrir", deadline=deadline)

    respuesta = await tele.script(
        "asistente_tele_youtube",
        busqueda="a",
        video="",
        altavoz="media_player.ajena",
        altavoz_fuente="fuente",
    )
    ok = await llave.servicio("valve", "open_valve", target={"entity_id": "valve.ajena"})

    assert sesion.posts == []
    assert respuesta is None and ok is False


async def test_la_revision_previa_a_confirmar_no_puede_mandar(monkeypatch) -> None:
    intentos = []

    async def revision_que_intenta_mandar(_tipo, casa, _accion, _valor):
        intentos.append(await casa.servicio("valve", "open_valve"))

    monkeypatch.setattr(dispositivos, "_validar", revision_que_intenta_mandar)
    link = FakeLink()
    devices = {"llave": Dispositivo("llave", "riego", "valve.propia", confirmar=frozenset({"abrir"}))}

    await ejecutar(link, "llave", "abrir", devices=devices)

    assert intentos == [False]
    assert [call[:2] for call in link.calls] == [("read", CONTROL), ("read", "valve.propia")]


async def test_una_lectura_no_puede_mandar() -> None:
    link = FakeLink()
    assert await _riego(link, "estado").servicio("valve", "open_valve") is False
    assert await _tele(link, "estado").script("asistente_tele_abrir") is None
    assert link.calls == []


async def test_la_casa_de_solo_lectura_lee_pero_no_manda() -> None:
    link = FakeLink()
    link.data["valve.propia"] = state("closed")
    casa = _riego(link, puede_enviar=False)
    assert await casa.leer() == state("closed")
    assert await casa.servicio("valve", "open_valve") is False
    assert [call[:2] for call in link.calls] == [("read", "valve.propia")]


async def test_sin_permiso_no_sale() -> None:
    link, permiso = FakeLink(), Permiso(False)
    # `ejecutar` convierte este corte en «sin resultado».
    with pytest.raises(Exception):
        await _riego(link, before_command=permiso).servicio("valve", "open_valve")
    assert link.calls == [] and permiso.preguntas == 1


async def test_con_el_plazo_vencido_no_sale_ni_lee() -> None:
    link = FakeLink()
    pasado = asyncio.get_running_loop().time() - 1.0
    assert await _riego(link, deadline=pasado).servicio("valve", "open_valve") is False
    assert await _tele(link, deadline=pasado).script("asistente_tele_abrir") is None
    assert await _riego(link, deadline=pasado).leer() is None
    assert link.calls == []


async def test_solo_expone_datos_del_aparato() -> None:
    casa = Casa(
        FakeLink(),
        Dispositivo("aire_sala", "clima", "climate.propia", opciones={"solo_envio": True}),
        "modo",
        deadline=0.0,
    )
    assert (casa.nombre, casa.dominio, casa.opciones) == ("aire_sala", "climate", {"solo_envio": True})
    assert [nombre for nombre in dir(casa) if not nombre.startswith("_")] == [
        "dominio",
        "esperar",
        "leer",
        "nombre",
        "opciones",
        "script",
        "servicio",
    ]
