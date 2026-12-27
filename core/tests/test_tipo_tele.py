"""El tipo `tele`: qué script sale por cada acción, con qué datos y qué se dice."""

from __future__ import annotations

from dataclasses import fields

import pytest

from nucleo.catalogo import dispositivo
from nucleo.dispositivos import (
    Dispositivo,
    SessionState,
    acciones,
    acciones_de,
    dominios,
    ejecutar,
    presupuesto,
    scripts,
    servicios,
)
from nucleo.tipos import TIPOS
from nucleo.tipos.tele import TIPO, tipo_tele
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_casa_errores import FakeHA, state

TELE = "media_player.ejemplo_tele"
DEVICES = {"tele": Dispositivo("tele", "tele", TELE)}

# (acción, valor, script, datos sin la entidad, frase si queda lista)
ORDENES = [
    ("encender", None, "asistente_tele_reproductor", {"accion": "encender"}, "Listo, encendí la tele."),
    ("apagar", None, "asistente_tele_reproductor", {"accion": "apagar"}, "Listo, apagué la tele."),
    ("play", None, "asistente_tele_reproductor", {"accion": "play"}, "Listo, puse play en la tele."),
    ("pausa", None, "asistente_tele_reproductor", {"accion": "pausa"}, "Listo, la puse en pausa."),
    ("detener", None, "asistente_tele_reproductor", {"accion": "detener"}, "Listo, detuve la tele."),
    ("siguiente", None, "asistente_tele_reproductor", {"accion": "siguiente"}, "Listo, pasé al siguiente."),
    ("anterior", None, "asistente_tele_reproductor", {"accion": "anterior"}, "Listo, volví al anterior."),
    ("silenciar", None, "asistente_tele_reproductor", {"accion": "silenciar"}, "Listo, silencié la tele."),
    (
        "activar_sonido",
        None,
        "asistente_tele_reproductor",
        {"accion": "activar_sonido"},
        "Listo, le quité el silencio.",
    ),
    ("canal_arriba", None, "asistente_tele_reproductor", {"accion": "canal_arriba"}, "Listo, subí el canal."),
    ("canal_abajo", None, "asistente_tele_reproductor", {"accion": "canal_abajo"}, "Listo, bajé el canal."),
    ("abrir", " una app ", "asistente_tele_abrir", {"nombre": "una app"}, "Listo, abrí una app en la tele."),
    (
        "youtube",
        " música ",
        "asistente_tele_youtube",
        {"busqueda": "música", "video": ""},
        "Listo, busqué música en YouTube.",
    ),
    ("boton", " inicio ", "asistente_tele_boton", {"boton": "inicio"}, "Listo, pulsé inicio en la tele."),
    ("pantalla", "Apagar", "asistente_tele_pantalla", {"estado": "apagar"}, "Listo, apagué la pantalla."),
    ("pantalla", "encender", "asistente_tele_pantalla", {"estado": "encender"}, "Listo, encendí la pantalla."),
    ("volumen", "30.7", "asistente_volumen", {"nivel": 30}, "Listo, puse el volumen en 30."),
    ("subir_volumen", None, "asistente_volumen", {"cambio": 10}, "Listo, subí el volumen."),
    ("bajar_volumen", None, "asistente_volumen", {"cambio": -10}, "Listo, bajé el volumen."),
]

# La misma orden dentro de 2 s se manda una sola vez; las demás, dos.
REPETIBLES = {
    "abrir",
    "youtube",
    "boton",
    "siguiente",
    "anterior",
    "canal_arriba",
    "canal_abajo",
    "subir_volumen",
    "bajar_volumen",
}


class _Listo(FakeHA):
    async def script(self, name, data, timeout_s=None, envio=None):
        await super().script(name, data, timeout_s=timeout_s, envio=envio)
        return {"resultado": "listo"}


def _enviados(ha: FakeHA) -> list[tuple]:
    return [call for call in ha.calls if call[0] != "read"]


def test_los_ejemplos_cubren_todas_las_acciones() -> None:
    assert {fila[0] for fila in ORDENES} | {"estado"} == set(acciones("tele"))


@pytest.mark.parametrize(("accion", "valor", "script", "datos", "frase"), ORDENES)
async def test_cada_accion_llama_su_script_y_dice_su_frase(accion, valor, script, datos, frase) -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", accion, valor, devices=DEVICES)
    assert result is not None and (result.ok, result.spoken, result.enviada) == (True, frase, True)
    assert _enviados(ha) == [("script", script, {"entidad": TELE, **datos})]


@pytest.mark.parametrize(("accion", "valor", "script", "datos", "frase"), ORDENES)
async def test_solo_las_repetibles_se_mandan_una_vez(accion, valor, script, datos, frase) -> None:
    ha = _Listo({TELE: state("on")})
    sesion = SessionState()
    for _ in range(2):
        await ejecutar(ha, "tele", accion, valor, devices=DEVICES, state=sesion, now=lambda: 100.0)
    assert len(_enviados(ha)) == (1 if accion in REPETIBLES else 2)


@pytest.mark.parametrize(
    ("accion", "valor", "frase"),
    [
        ("encender", None, "No pude encender la tele."),
        ("apagar", None, "No pude apagar la tele."),
        ("play", None, "No pude poner play en la tele."),
        ("pausa", None, "No pude pausar la tele."),
        ("detener", None, "No pude detener la tele."),
        ("siguiente", None, "No pude pasar al siguiente."),
        ("anterior", None, "No pude volver al anterior."),
        ("silenciar", None, "No pude silenciar la tele."),
        ("activar_sonido", None, "No pude activar el sonido."),
        ("canal_arriba", None, "No pude subir el canal."),
        ("canal_abajo", None, "No pude bajar el canal."),
        ("abrir", "una app", "No pude abrir eso en la tele."),
        ("youtube", "música", "No pude buscar eso en YouTube."),
        ("boton", "inicio", "No pude pulsar ese botón."),
        ("pantalla", "apagar", "No pude cambiar la pantalla."),
        ("pantalla", "gris", "Para la pantalla usa apagar o encender."),
        ("volumen", "30", "No pude cambiar el volumen."),
        ("subir_volumen", None, "No pude cambiar el volumen."),
    ],
)
async def test_cada_orden_que_no_queda_dice_su_frase(accion, valor, frase) -> None:
    ha = FakeHA({TELE: state("on")}, script_ok=False)
    result = await ejecutar(ha, "tele", accion, valor, devices=DEVICES)
    assert result is not None and (result.ok, result.spoken) == (False, frase)


@pytest.mark.parametrize(
    ("estado", "ok", "frase"),
    [
        ("on", True, "La tele está encendida."),
        ("playing", True, "La tele está encendida."),
        ("off", True, "La tele está apagada."),
        ("standby", True, "La tele está apagada."),
        ("unknown", False, "La tele no responde."),
        ("unavailable", False, "La tele no responde."),
    ],
)
async def test_estado(estado: str, ok: bool, frase: str) -> None:
    ha = _Listo({TELE: state(estado)})
    result = await ejecutar(ha, "tele", "estado", None, devices=DEVICES)
    assert result is not None and (result.ok, result.spoken) == (ok, frase)
    assert _enviados(ha) == []


@pytest.mark.parametrize(
    ("accion", "valor", "frase"),
    [
        ("youtube", None, "Falta el valor para tele."),
        ("boton", " ", "Falta el valor para tele."),
        ("volumen", "101", "El volumen va de 0 a 100."),
        ("volumen", None, "El volumen va de 0 a 100."),
    ],
)
async def test_un_valor_malo_se_dice_antes_de_pedir_confirmacion(accion, valor, frase) -> None:
    ha = _Listo({TELE: state("on")})
    devices = {"tele": Dispositivo("tele", "tele", TELE, confirmar=frozenset({accion}))}
    result = await ejecutar(ha, "tele", accion, valor, devices=devices)
    assert result is not None and (result.ok, result.spoken) == (False, frase)
    assert _enviados(ha) == []


def test_lo_que_declara_la_tele() -> None:
    assert dominios("tele") == {"media_player"}
    assert presupuesto("tele") == 45.0
    assert servicios("tele") == frozenset()
    assert scripts("tele") == {
        "asistente_tele_reproductor",
        "asistente_tele_abrir",
        "asistente_tele_youtube",
        "asistente_tele_boton",
        "asistente_tele_pantalla",
        "asistente_volumen",
    }


MARCA = {
    "reproductor": "asistente_tele_marca_reproductor",
    "volumen": "asistente_tele_marca_volumen",
}


class _Aparato:
    """La `Casa` que ve un tipo: solo anota los scripts."""

    nombre = "otra_tele"

    def __init__(self) -> None:
        self.enviados: list[tuple] = []

    async def script(self, nombre: str, /, **datos) -> dict:
        self.enviados.append((nombre, datos))
        return {"resultado": "listo"}


def test_otra_marca_solo_ofrece_las_acciones_que_tienen_script() -> None:
    otra = tipo_tele("otra", MARCA)
    assert tuple(otra.acciones) == tuple(
        accion for accion in acciones("tele") if accion not in ("abrir", "youtube", "boton", "pantalla")
    )
    assert dict(otra.scripts) == {
        "asistente_tele_marca_reproductor": frozenset({"accion"}),
        "asistente_tele_marca_volumen": frozenset({"nivel", "cambio"}),
    }
    assert (otra.nombre, otra.dominios, otra.presupuesto_s) == ("otra", dominios("tele"), presupuesto("tele"))


async def test_otra_marca_llama_sus_scripts() -> None:
    otra, aparato = tipo_tele("otra", MARCA), _Aparato()
    assert (await otra.ejecutar(aparato, "play", None)).spoken == "Listo, puse play en la tele."
    assert (await otra.ejecutar(aparato, "volumen", "30")).spoken == "Listo, puse el volumen en 30."
    assert (await otra.ejecutar(aparato, "abrir", "una app")).spoken == "No puedo hacer esa acción con la tele."
    assert aparato.enviados == [
        ("asistente_tele_marca_reproductor", {"accion": "play"}),
        ("asistente_tele_marca_volumen", {"nivel": 30}),
    ]


def test_un_grupo_mal_escrito_no_pasa_callado() -> None:
    with pytest.raises(ValueError, match="reprodutor"):
        tipo_tele("otra", {"reprodutor": "asistente_tele_marca_reproductor"})


def test_un_script_en_dos_grupos_no_se_construye() -> None:
    with pytest.raises(ValueError, match="asistente_marca"):
        tipo_tele("otra", {"reproductor": "asistente_marca", "volumen": "asistente_marca"})


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho = []
    for script_ok in (True, False):
        for accion, valor, *_ in ORDENES:
            ha = FakeHA({TELE: state("on")}, script_ok=script_ok)
            dicho.append((await ejecutar(ha, "tele", accion, valor, devices=DEVICES)).spoken)
    for estado in ("on", "off", "unavailable"):
        ha = FakeHA({TELE: state(estado)})
        dicho.append((await ejecutar(ha, "tele", "estado", None, devices=DEVICES)).spoken)
    for accion, valor in (("youtube", None), ("volumen", "101"), ("pantalla", "gris")):
        dicho.append((await ejecutar(FakeHA(), "tele", accion, valor, devices=DEVICES)).spoken)
    for script_ok in (True, False):
        ha = FakeHA({TELE: state("on")}, script_ok=script_ok)
        devices = {"tele": Dispositivo("tele", "tele", TELE, opciones={"altavoz": "media_player.parlante"})}
        dicho.append((await ejecutar(ha, "tele", "sonido", None, devices=devices)).spoken)
    for script_ok in (True, False):
        ha = _Listo({TELE: state("on")}) if script_ok else FakeHA({TELE: state("on")}, script_ok=False)
        dicho.append(
            (
                await ejecutar(
                    ha, "tele", "sonido", "living", devices=_con_altavoces()
                )
            ).spoken
        )
    dicho.append(
        (
            await ejecutar(
                FakeHA({TELE: state("on")}),
                "tele",
                "sonido",
                "patio",
                devices=_con_altavoces(),
            )
        ).spoken
    )
    dicho.append((await TIPO.ejecutar(_Aparato(), "rebobinar", None)).spoken)
    datos = ("una app", "música", "inicio", "tele", "living", "terraza", "patio")
    assert campos_dichos(dicho, "tipos.tele", datos) == {campo.name for campo in fields(juguete.tipos["tele"])}


@pytest.mark.parametrize("espera", [None, 0, 5, 20])
async def test_youtube_manda_la_espera_del_perfil_solo_si_esta_configurada(espera) -> None:
    ha = _Listo({TELE: state("on")})
    devices = {"tele": Dispositivo("tele", "tele", TELE, opciones={"espera_perfil": espera})}
    result = await ejecutar(ha, "tele", "youtube", "música", devices=devices)
    assert result is not None and result.ok is True
    extra = {} if espera is None else {"espera_perfil": espera}
    assert _enviados(ha) == [
        ("script", "asistente_tele_youtube", {"entidad": TELE, "busqueda": "música", "video": "", **extra})
    ]


async def test_la_espera_del_perfil_no_sale_en_otras_acciones() -> None:
    ha = _Listo({TELE: state("on")})
    devices = {"tele": Dispositivo("tele", "tele", TELE, opciones={"espera_perfil": 5})}
    await ejecutar(ha, "tele", "boton", "inicio", devices=devices)
    assert _enviados(ha) == [("script", "asistente_tele_boton", {"entidad": TELE, "boton": "inicio"})]


# Otra marca, con scripts que no esperan a la tele.

SIN_ESPERA = tipo_tele("otra", {grupo: f"asistente_marca_{grupo}" for grupo in ("reproductor", "abrir", "volumen")})
# Sin la tele en `FakeHA` el estado no se pudo leer; que no exista llega como `unavailable` desde `HAClient`.
ESTADOS = {"unavailable": {TELE: state("unavailable")}, "unknown": {TELE: state("unknown")}, "sin estado": {}}
ORDENES_SIN_ESPERA = [("apagar", None), ("abrir", "una app"), ("volumen", "30")]


@pytest.fixture
def otra_marca(monkeypatch):
    monkeypatch.setitem(TIPOS, "tele", SIN_ESPERA)


@pytest.mark.parametrize("confirma", [False, True])
@pytest.mark.parametrize(("accion", "valor"), ORDENES_SIN_ESPERA)
async def test_otra_marca_unavailable_no_responde_ni_pregunta(otra_marca, accion, valor, confirma) -> None:
    ha = _Listo(ESTADOS["unavailable"])
    session = SessionState()
    confirmar = frozenset({accion}) if confirma else frozenset()
    devices = {"tele": Dispositivo("tele", "tele", TELE, confirmar=confirmar)}
    result = await ejecutar(ha, "tele", accion, valor, devices=devices, state=session)
    assert result is not None and (result.ok, result.spoken) == (False, "tele no responde.")
    assert _enviados(ha) == []
    assert session.pending == {}


@pytest.mark.parametrize("confirma", [False, True])
@pytest.mark.parametrize("estado", ["unknown", "sin estado"])
@pytest.mark.parametrize(("accion", "valor"), ORDENES_SIN_ESPERA)
async def test_otra_marca_sin_saber_que_este_caida_sigue(otra_marca, accion, valor, estado, confirma) -> None:
    ha = _Listo(ESTADOS[estado])
    confirmar = frozenset({accion}) if confirma else frozenset()
    devices = {"tele": Dispositivo("tele", "tele", TELE, confirmar=confirmar)}
    result = await ejecutar(ha, "tele", accion, valor, devices=devices)
    assert result is not None and result.ok is True
    assert ("falta confirmar" in result.spoken) is confirma
    assert len(_enviados(ha)) == (0 if confirma else 1)


PARLANTE = "media_player.parlante_ejemplo"
_ALTAVOCES = {
    "living": {"entidad": "media_player.echo_living", "fuente": "TV Sala[Audio]"},
    "terraza": {"entidad": "media_player.echo_terraza", "fuente": "TV Sala[Audio]"},
}


def _con_altavoces(**opciones) -> dict[str, Dispositivo]:
    return {
        "tele": Dispositivo(
            "tele", "tele", TELE, opciones={"altavoces": _ALTAVOCES, **opciones}
        )
    }


def _con_sonido(**opciones) -> dict[str, Dispositivo]:
    return {
        "tele": Dispositivo(
            "tele", "tele", TELE, opciones={"altavoz": PARLANTE, **opciones}
        )
    }


def test_sin_altavoz_configurado_la_tele_no_ofrece_sonido() -> None:
    sin_altavoz = Dispositivo("tele", "tele", TELE)
    con_altavoz = _con_sonido()["tele"]
    assert "sonido" not in acciones("tele")
    assert acciones_de(sin_altavoz) == acciones("tele")
    assert "sonido" in acciones_de(con_altavoz)

    herramienta_sin = dispositivo({"tele": sin_altavoz})
    herramienta_con = dispositivo({"tele": con_altavoz})
    assert "sonido" not in herramienta_sin.parametros["properties"]["accion"]["enum"]
    assert "bajar_volumen, sonido" not in herramienta_sin.descripcion
    assert "sonido" in herramienta_con.parametros["properties"]["accion"]["enum"]
    assert "pantalla, volumen, subir_volumen, bajar_volumen, sonido, estado" in herramienta_con.descripcion


async def test_sonido_devuelve_el_sonido_y_desconecta_el_altavoz_configurado() -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", "sonido", None, devices=_con_sonido())

    assert result is not None and (result.ok, result.spoken) == (
        True,
        "Listo, devolví el sonido a la tele.",
    )
    assert _enviados(ha) == [
        ("script", "asistente_tele_sonido", {"entidad": TELE, "altavoz": PARLANTE})
    ]


async def test_sonido_no_dice_listo_si_el_script_falla() -> None:
    ha = FakeHA({TELE: state("on")}, script_ok=False)
    result = await ejecutar(ha, "tele", "sonido", None, devices=_con_sonido())

    assert result is not None and (result.ok, result.spoken) == (
        False,
        "No pude devolver el sonido a la tele.",
    )


async def test_sonido_sin_altavoz_configurado_no_se_hace() -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", "sonido", None, devices=DEVICES)

    assert result is not None and result.ok is False
    assert result.spoken == "No puedo hacer esa acción con tele."
    assert _enviados(ha) == []


async def test_confirmar_sonido_solo_si_esta_configurado() -> None:
    ha = _Listo({TELE: state("on")})
    devices = {
        "tele": Dispositivo(
            "tele", "tele", TELE, confirmar=frozenset({"sonido"}), opciones={"altavoz": PARLANTE}
        )
    }
    result = await ejecutar(ha, "tele", "sonido", None, devices=devices)

    assert result is not None and "falta confirmar" in result.spoken
    assert _enviados(ha) == []


def test_con_altavoces_con_nombre_la_tele_ofrece_sonido_y_dice_cuales() -> None:
    sin = dispositivo({"tele": Dispositivo("tele", "tele", TELE)})
    con = dispositivo(_con_altavoces())
    assert "sonido" not in sin.parametros["properties"]["accion"]["enum"]
    assert "sonido" in con.parametros["properties"]["accion"]["enum"]
    assert "living" in con.descripcion and "terraza" in con.descripcion
    assert "living" not in sin.descripcion


async def test_sonido_con_nombre_conecta_ese_altavoz_sin_abrir_youtube() -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", "sonido", "living", devices=_con_altavoces())

    assert result is not None and (result.ok, result.spoken) == (
        True,
        "Listo, conecté el sonido de la tele al living.",
    )
    assert _enviados(ha) == [
        (
            "script",
            "asistente_tele_conectar",
            {
                "entidad": TELE,
                "altavoz": "media_player.echo_living",
                "altavoz_fuente": "TV Sala[Audio]",
            },
        )
    ]


async def test_sonido_con_nombre_normaliza_mayusculas_y_acentos() -> None:
    ha = _Listo({TELE: state("on")})
    devices = {
        "tele": Dispositivo(
            "tele",
            "tele",
            TELE,
            opciones={
                "altavoces": {
                    "terraza": {"entidad": "media_player.echo_terraza", "fuente": "TV[Audio]"}
                }
            },
        )
    }
    result = await ejecutar(ha, "tele", "sonido", "TERRAZA", devices=devices)
    assert result is not None and result.ok is True


async def test_sonido_con_nombre_que_falla_dice_que_no_pudo() -> None:
    ha = FakeHA({TELE: state("on")}, script_ok=False)
    result = await ejecutar(ha, "tele", "sonido", "terraza", devices=_con_altavoces())
    assert result is not None and (result.ok, result.spoken) == (
        False,
        "No pude conectar el sonido de la tele al terraza.",
    )


async def test_sonido_rechaza_un_altavoz_desconocido_y_dice_los_disponibles() -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", "sonido", "patio", devices=_con_altavoces())

    assert result is not None and result.ok is False
    assert result.spoken == (
        "No conozco el parlante patio; los disponibles son: living, terraza."
    )
    assert _enviados(ha) == []


async def test_sonido_desconocido_se_rechaza_antes_de_pedir_confirmacion() -> None:
    ha = _Listo({TELE: state("on")})
    devices = {
        "tele": Dispositivo(
            "tele",
            "tele",
            TELE,
            confirmar=frozenset({"sonido"}),
            opciones={"altavoces": _ALTAVOCES},
        )
    }
    result = await ejecutar(ha, "tele", "sonido", "patio", devices=devices)
    assert result is not None and result.ok is False
    assert "No conozco el parlante patio" in result.spoken
    assert _enviados(ha) == []


async def test_sonido_sin_valor_con_altavoces_vuelve_a_la_tele_sin_altavoz_fijo() -> None:
    ha = _Listo({TELE: state("on")})
    result = await ejecutar(ha, "tele", "sonido", None, devices=_con_altavoces())
    assert result is not None and (result.ok, result.spoken) == (
        True,
        "Listo, devolví el sonido a la tele.",
    )
    assert _enviados(ha) == [("script", "asistente_tele_sonido", {"entidad": TELE})]


async def test_sonido_con_altavoz_y_altavoces_mantiene_el_altavoz_de_vuelta() -> None:
    ha = _Listo({TELE: state("on")})
    devices = _con_altavoces(altavoz=PARLANTE)
    result = await ejecutar(ha, "tele", "sonido", "tele", devices=devices)
    assert result is not None and result.ok is True
    assert _enviados(ha) == [
        ("script", "asistente_tele_sonido", {"entidad": TELE, "altavoz": PARLANTE})
    ]


@pytest.mark.parametrize("confirma", [False, True])
@pytest.mark.parametrize("estado", list(ESTADOS))
async def test_otra_marca_siempre_puede_encender(otra_marca, estado, confirma) -> None:
    ha = _Listo(ESTADOS[estado])
    session = SessionState()
    now = [100.0]
    confirmar = frozenset({"encender"}) if confirma else frozenset()
    devices = {"tele": Dispositivo("tele", "tele", TELE, confirmar=confirmar)}
    kwargs = {"devices": devices, "state": session, "now": lambda: now[0]}
    result = await ejecutar(ha, "tele", "encender", None, **kwargs)
    if confirma:
        assert result is not None and "falta confirmar" in result.spoken
        now[0] += 3
        result = await ejecutar(ha, "tele", "encender", None, confirmado=True, **kwargs)
    assert result is not None and (result.ok, result.spoken) == (True, "Listo, encendí la tele.")
    assert len(_enviados(ha)) == 1
