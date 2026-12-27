"""El tipo `clima` no deja nada en español con otro idioma.

Las frases en español, byte a byte, las fija `test_idioma_dorado.py`.
"""

from __future__ import annotations

from dataclasses import fields

from nucleo.dispositivos import CONTROL_ENTITY, Dispositivo, ejecutar
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_dispositivos import FakeLink, state

ENTIDAD = "climate.ejemplo"
MODOS = ["off", "cool", "heat"]
# Lo que interpreta lo oído no sale dicho.
NO_DICHOS = {"modos_oidos", "relleno"}


async def decir(accion, valor=None, antes="cool", despues=None, *, acepta=True, solo_envio=False, **atributos):
    comunes = {"hvac_modes": MODOS, "fan_modes": ["high"], "min_temp": 16, "max_temp": 30, **atributos}
    link = FakeLink()
    link.data[ENTIDAD] = state(antes, **comunes)
    link.service_ok = acepta
    if despues is not None:
        estado, cambios = despues
        link.mutate = lambda casa, *_: casa.data.__setitem__(ENTIDAD, state(estado, **comunes, **cambios))
    result = await ejecutar(
        link,
        "mi_aparato",
        accion,
        valor,
        devices={"mi_aparato": Dispositivo("mi_aparato", "clima", ENTIDAD, opciones={"solo_envio": solo_envio})},
        control_entity=CONTROL_ENTITY,
        confirm_seconds=0.05,
    )
    assert result is not None
    return result.spoken


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    clima = juguete.tipos["clima"]
    frio = next(iter(clima.modos_oidos["cool"]))
    relleno = next(iter(clima.relleno))
    envio = {"solo_envio": True}
    dicho = [
        await decir("encender"),
        await decir("encender", antes="off", despues=("cool", {})),
        await decir("apagar", despues=("off", {})),
        await decir("modo", "turbo"),
        await decir("modo", "heat", despues=("heat", {})),
        await decir("temperatura"),
        await decir("temperatura", "50"),
        await decir("temperatura", "22", despues=("cool", {"temperature": 22})),
        await decir("ventilador", "turbo"),
        await decir("ventilador", "high", despues=("cool", {"fan_mode": "high"})),
        await decir("estado", antes="off"),
        await decir("estado"),
        await decir("estado", temperature=22),
        await decir("estado", antes="off", **envio),
        await decir("estado", **envio),
        await decir("estado", temperature=22, **envio),
        await decir("encender", "turbo", **envio),
        await decir("encender", "21", antes="off", **envio),
        await decir("encender", acepta=False, **envio),
        await decir("encender", **envio),
        await decir("apagar", **envio),
        await decir("encender", f"{frio} {relleno}", **envio),
        await decir("encender", f"{frio} 21", **envio),
        await decir("modo", frio, **envio),
        await decir("modo", f"{frio} 21", **envio),
        await decir("temperatura", "21", **envio),
        await decir("ventilador", "high", **envio),
    ]
    comunes = [frase for frase in dicho if "⟦tipos.comun." in frase]
    propias = [frase for frase in dicho if frase not in comunes]
    datos = ("mi aparato", "cool", "heat", "high")
    campos_dichos(comunes, "tipos.comun", datos)
    assert campos_dichos(propias, "tipos.clima", datos) == {c.name for c in fields(clima)} - NO_DICHOS
