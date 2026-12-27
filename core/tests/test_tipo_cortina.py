"""El tipo `cortina`: dominio `cover`, solo las clases que no dan acceso a la casa.

`EJEMPLOS` lo recorre además el contrato común de `test_contrato_tipos.py`.
"""

from __future__ import annotations

from dataclasses import fields

import pytest

from nucleo.dispositivos import CONTROL_ENTITY, Dispositivo, SessionState, ejecutar
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_dispositivos import FakeLink, state

ENTIDAD = "cover.ejemplo"
SIN_CONFIRMAR = "Lo mandé, pero no pude confirmarlo."

# (acción, estado antes, valor, estado después)
EJEMPLOS = [
    ("abrir", state("closed"), None, state("opening")),
    ("cerrar", state("open"), None, state("closed")),
    ("detener", state("opening"), None, state("open")),
    ("estado", state("closed"), None, None),
]


def _en(valor: str, posicion: int | None = None, **atributos) -> dict:
    if posicion is not None:
        atributos["current_position"] = posicion
    return state(valor, **atributos)


# (acción, antes, después de la orden, HA la acepta, lo dicho, servicio mandado)
CASOS = [
    ("estado", _en("unavailable"), None, True, "mi cortina no responde.", None),
    ("estado", _en("unknown"), None, True, "mi cortina no responde.", None),
    ("estado", _en("open"), None, True, "mi cortina está abierta.", None),
    ("estado", _en("closed"), None, True, "mi cortina está cerrada.", None),
    ("estado", _en("opening"), None, True, "mi cortina está abriéndose.", None),
    ("estado", _en("closing"), None, True, "mi cortina está cerrándose.", None),
    ("estado", _en("raro"), None, True, "No sé en qué estado está mi cortina.", None),
    ("abrir", _en("open"), None, True, "mi cortina ya estaba abierta.", None),
    ("abrir", _en("open", 100), None, True, "mi cortina ya estaba abierta.", None),
    ("cerrar", _en("closed", 0), None, True, "mi cortina ya estaba cerrada.", None),
    ("abrir", _en("closed"), None, False, "No pude cambiar mi cortina.", "open_cover"),
    ("abrir", _en("closed"), _en("opening"), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("closed"), _en("open"), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("open", 30), _en("open", 100), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("open", 30), _en("open", 60), True, "Listo, abro mi cortina.", "open_cover"),
    # A medio abrir y sin moverse: «open» no prueba que la orden hizo algo.
    ("abrir", _en("open", 30), None, True, SIN_CONFIRMAR, "open_cover"),
    ("abrir", _en("closed"), _en("unavailable"), True, "mi cortina no responde.", "open_cover"),
    # Cerrándose y aún en 100: la orden contraria sí se manda, y seguir cerrándose no la confirma.
    ("abrir", _en("closing", 100), _en("opening", 100), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("closing", 100), _en("open", 100), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("closing", 100), None, True, SIN_CONFIRMAR, "open_cover"),
    ("abrir", _en("closing"), _en("opening"), True, "Listo, abro mi cortina.", "open_cover"),
    ("abrir", _en("closing"), None, True, SIN_CONFIRMAR, "open_cover"),
    ("cerrar", _en("opening", 0), _en("closing", 0), True, "Listo, cierro mi cortina.", "close_cover"),
    ("cerrar", _en("opening", 0), None, True, SIN_CONFIRMAR, "close_cover"),
    ("cerrar", _en("opening", 80), _en("opening", 40), True, SIN_CONFIRMAR, "close_cover"),
    ("detener", _en("closing", 100), _en("open", 100), True, "Listo, detuve mi cortina.", "stop_cover"),
    ("cerrar", _en("open"), _en("closing"), True, "Listo, cierro mi cortina.", "close_cover"),
    ("cerrar", _en("open", 80), _en("open", 40), True, "Listo, cierro mi cortina.", "close_cover"),
    ("cerrar", _en("open", 80), _en("closed", 0), True, "Listo, cierro mi cortina.", "close_cover"),
    ("cerrar", _en("open", 80), None, True, SIN_CONFIRMAR, "close_cover"),
    ("detener", _en("opening"), _en("open", 50), True, "Listo, detuve mi cortina.", "stop_cover"),
    ("detener", _en("closing"), _en("closed"), True, "Listo, detuve mi cortina.", "stop_cover"),
    ("detener", _en("opening"), None, True, SIN_CONFIRMAR, "stop_cover"),
    # Sin aviso de movimiento antes, lo leído después no prueba que se detuvo.
    ("detener", _en("open", 50), None, True, SIN_CONFIRMAR, "stop_cover"),
    ("detener", _en("opening"), None, False, "No pude cambiar mi cortina.", "stop_cover"),
]

# Las demás clases de `cover` de Home Assistant y una inventada, por las que agregue después.
PROHIBIDAS = ("", "damper", "door", "garage", "gate", "window", "clase_inventada")
NO_MANEJO = "No manejo puertas, ventanas ni cosas que no reconozco: mi cortina."
NO_GRUPOS = "No manejo grupos, porque pueden incluir un portón o un garaje. Configura cada cortina por separado: mi cortina."


async def decir(accion: str, antes: dict, despues: dict | None = None, acepta: bool = True, **campos):
    link = FakeLink()
    link.data[ENTIDAD] = antes
    link.service_ok = acepta
    if despues is not None:
        link.mutate = lambda casa, *_: casa.data.__setitem__(ENTIDAD, despues)
    estado = campos.pop("sesion", None)
    result = await ejecutar(
        link,
        "mi_cortina",
        accion,
        devices={"mi_cortina": Dispositivo("mi_cortina", "cortina", ENTIDAD, **campos)},
        state=estado,
        control_entity=CONTROL_ENTITY,
        confirm_seconds=0.05,
    )
    assert result is not None
    return result, [call for call in link.calls if call[0] != "read"]


@pytest.mark.parametrize(
    ("accion", "antes", "despues", "acepta", "dicho", "servicio"),
    CASOS,
    ids=[f"{c[0]}-{n}" for n, c in enumerate(CASOS)],
)
async def test_cada_camino_dice_y_manda_lo_suyo(accion, antes, despues, acepta, dicho, servicio) -> None:
    result, mandado = await decir(accion, antes, despues, acepta)
    assert result.spoken == dicho
    assert mandado == ([] if servicio is None else [("service", "cover", servicio, {"entity_id": ENTIDAD})])


@pytest.mark.parametrize("clase", PROHIBIDAS)
@pytest.mark.parametrize("accion", ["abrir", "cerrar", "detener", "estado"])
async def test_una_clase_no_permitida_se_rechaza(accion: str, clase: str) -> None:
    for confirmar in (frozenset(), frozenset({accion})):
        result, mandado = await decir(accion, _en("closed", device_class=clase), confirmar=confirmar)
        assert (result.ok, result.spoken, mandado) == (False, NO_MANEJO, [])


@pytest.mark.parametrize("clase", ["curtain", "garage", None])
@pytest.mark.parametrize("accion", ["abrir", "cerrar", "detener", "estado"])
async def test_un_grupo_se_rechaza(accion: str, clase: str | None) -> None:
    atributos = {"entity_id": ["cover.miembro"]} | ({} if clase is None else {"device_class": clase})
    for confirmar in (frozenset(), frozenset({accion})):
        result, mandado = await decir(accion, _en("closed", 50, **atributos), confirmar=confirmar)
        assert (result.ok, result.spoken, mandado) == (False, NO_GRUPOS, [])


@pytest.mark.parametrize("clase", ["curtain", "blind", "shutter", "awning", "shade", None])
async def test_las_demas_clases_se_manejan(clase: str | None) -> None:
    atributos = {} if clase is None else {"device_class": clase}
    result, mandado = await decir("abrir", _en("closed", **atributos), _en("opening", **atributos))
    assert result.ok is True and len(mandado) == 1


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dichas = [(await decir(c[0], c[1], c[2], c[3]))[0].spoken for c in CASOS]
    dichas.append((await decir("abrir", _en("closed", device_class="gate")))[0].spoken)
    dichas.append((await decir("abrir", _en("closed", entity_id=[])))[0].spoken)
    propias = [frase for frase in dichas if "⟦tipos.comun." not in frase]
    campos = {campo.name for campo in fields(juguete.tipos["cortina"])}
    assert campos_dichos(propias, "tipos.cortina", ("mi cortina", "raro")) == campos


@pytest.mark.parametrize(
    ("accion", "antes"),
    [("abrir", "closed"), ("cerrar", "open"), ("detener", "opening")],
)
async def test_una_cortina_con_confirmar_pregunta_antes_de_moverse(accion: str, antes: str) -> None:
    result, mandado = await decir(accion, _en(antes), confirmar=frozenset({accion}))

    assert (result.spoken, mandado) == (f"En mi cortina falta confirmar: {accion}. ¿Lo hago?", [])
