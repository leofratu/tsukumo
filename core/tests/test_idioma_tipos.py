"""Área `tipos`: las frases byte a byte y cada camino que las produce."""

from __future__ import annotations

import asyncio
from dataclasses import dataclass, fields, replace
from types import MappingProxyType

import pytest

from nucleo import idiomas
from nucleo.dispositivos import CONTROL_ENTITY, Dispositivo, ejecutar
from nucleo.tipos import TIPOS
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)
from test_dispositivos import FakeLink, state

SIN_CONFIRMAR = "Lo mandé, pero no pude confirmarlo."


@dataclass(frozen=True)
class Caso:
    tipo: str
    dominio: str
    accion: str
    antes: dict
    dicho: str
    valor: str | None = None
    despues: dict | None = None
    acepta: bool = True


def _riego() -> list[Caso]:
    def caso(accion, antes, dicho, despues=None, **mas):
        return Caso("riego", "valve", accion, state(antes), dicho, despues=despues and state(despues), **mas)

    return [
        caso("estado", "unavailable", "mi aparato no responde."),
        caso("estado", "open", "mi aparato está abierto."),
        caso("estado", "closed", "mi aparato está cerrado."),
        caso("estado", "opening", "mi aparato está abriéndose."),
        caso("estado", "closing", "mi aparato está cerrándose."),
        caso("estado", "raro", "No sé en qué estado está mi aparato."),
        caso("abrir", "open", "mi aparato ya estaba abierto."),
        caso("cerrar", "closed", "mi aparato ya estaba cerrado."),
        caso("abrir", "closed", "No pude cambiar mi aparato.", acepta=False),
        caso("abrir", "closed", "Listo, abrí mi aparato.", "open"),
        caso("cerrar", "open", "Listo, cerré mi aparato.", "closed"),
        caso("abrir", "closed", SIN_CONFIRMAR),
    ]


def _interruptor() -> list[Caso]:
    def caso(accion, antes, dicho, despues=None, **mas):
        return Caso("interruptor", "switch", accion, state(antes), dicho, despues=despues and state(despues), **mas)

    return [
        caso("estado", "on", "mi aparato está encendido."),
        caso("estado", "off", "mi aparato está apagado."),
        caso("encender", "on", "mi aparato ya estaba encendido."),
        caso("apagar", "off", "mi aparato ya estaba apagado."),
        caso("encender", "off", "No pude cambiar mi aparato.", acepta=False),
        caso("encender", "off", "Listo, encendí mi aparato.", "on"),
        caso("apagar", "on", "Listo, apagué mi aparato.", "off"),
        caso("encender", "off", "mi aparato no responde.", "unavailable"),
        caso("encender", "off", SIN_CONFIRMAR),
    ]


def _opcion() -> list[Caso]:
    def caso(accion, dicho, valor=None, despues=None, **mas):
        antes = state("uno", options=["uno", "dos"])
        final = despues and state(despues, options=["uno", "dos"])
        return Caso("opcion", "select", accion, antes, dicho, valor=valor, despues=final, **mas)

    return [
        caso("estado", "mi aparato está en uno."),
        caso("elegir", "mi aparato no tiene esa opción.", "tres"),
        caso("elegir", "No pude cambiar mi aparato.", "dos", acepta=False),
        caso("elegir", "Listo, elegí dos en mi aparato.", "dos", "dos"),
        caso("elegir", SIN_CONFIRMAR, "dos"),
    ]


def _boton() -> list[Caso]:
    def caso(antes, dicho, **mas):
        return Caso("boton", "button", "pulsar", state(antes), dicho, **mas)

    return [
        caso("unavailable", "mi aparato no responde."),
        caso("unknown", "No pude pulsar mi aparato.", acepta=False),
        caso("unknown", "Pulsé mi aparato."),
    ]


def _sensor() -> list[Caso]:
    def caso(dominio, antes, dicho):
        return Caso("sensor", dominio, "estado", antes, dicho)

    return [
        caso("binary_sensor", state("on"), "mi aparato está activo."),
        caso("binary_sensor", state("off"), "mi aparato está inactivo."),
        caso("sensor", state("21", unit_of_measurement="°C"), "mi aparato marca 21 °C."),
        caso("sensor", state("21"), "mi aparato marca 21."),
    ]


def _parlante() -> list[Caso]:
    def caso(accion, antes, dicho, despues=None, valor=None, **mas):
        final = despues and state(*despues[:1], **despues[1])
        return Caso("parlante", "media_player", accion, state(antes), dicho, valor=valor, despues=final, **mas)

    return [
        caso("estado", "playing", "mi aparato está reproduciendo."),
        caso("estado", "paused", "mi aparato está en pausa."),
        caso("estado", "idle", "mi aparato está detenido."),
        caso("estado", "off", "mi aparato está apagado."),
        caso("estado", "on", "mi aparato está encendido."),
        caso("estado", "raro", "mi aparato está raro."),
        caso("volumen", "idle", "El volumen va de 0 a 100.", valor="200"),
        caso("volumen", "idle", "No pude cambiar mi aparato.", valor="30", acepta=False),
        caso("volumen", "idle", "Listo, puse el volumen de mi aparato en 30.", ("idle", {"volume_level": 0.3}), "30"),
        caso("volumen", "idle", SIN_CONFIRMAR, valor="30"),
        caso("pausa", "paused", "mi aparato ya estaba en pausa."),
        caso("pausa", "playing", "No pude cambiar mi aparato.", acepta=False),
        caso("pausa", "playing", "Listo, pausé mi aparato.", ("paused", {})),
        caso("play", "playing", "mi aparato ya estaba reproduciendo."),
        caso("play", "paused", "Listo, puse play en mi aparato.", ("playing", {})),
        caso("play", "paused", SIN_CONFIRMAR),
    ]


def _automatizacion() -> list[Caso]:
    def caso(accion, antes, dicho, despues=None, **mas):
        return Caso("automatizacion", "automation", accion, state(antes), dicho, despues=despues and state(despues), **mas)

    return [
        caso("estado", "on", "mi aparato está activada."),
        caso("estado", "off", "mi aparato está desactivada."),
        caso("activar", "on", "mi aparato ya estaba activada."),
        caso("desactivar", "off", "mi aparato ya estaba desactivada."),
        caso("activar", "off", "No pude activar mi aparato.", acepta=False),
        caso("desactivar", "on", "No pude desactivar mi aparato.", acepta=False),
        caso("activar", "off", "Listo, activé mi aparato.", "on"),
        caso("desactivar", "on", "Listo, desactivé mi aparato.", "off"),
        caso("activar", "off", "mi aparato no responde.", "unavailable"),
        caso("activar", "off", SIN_CONFIRMAR),
    ]


CASOS = [
    *_riego(),
    *_interruptor(),
    *_opcion(),
    *_boton(),
    *_sensor(),
    *_parlante(),
    *_automatizacion(),
]


async def decir(caso: Caso) -> str:
    entidad = f"{caso.dominio}.ejemplo"
    link = FakeLink()
    link.data[entidad] = caso.antes
    link.service_ok = caso.acepta
    if caso.despues is not None:
        link.mutate = lambda casa, *_: casa.data.__setitem__(entidad, caso.despues)
    result = await ejecutar(
        link,
        "mi_aparato",
        caso.accion,
        caso.valor,
        devices={"mi_aparato": Dispositivo("mi_aparato", caso.tipo, entidad)},
        control_entity=CONTROL_ENTITY,
        confirm_seconds=0.05,
    )
    assert result is not None
    return result.spoken


@pytest.mark.parametrize("caso", CASOS, ids=lambda c: f"{c.tipo}-{c.accion}-{c.dicho}")
async def test_cada_camino_dice_su_frase_exacta(caso: Caso) -> None:
    assert await decir(caso) == caso.dicho


async def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho: dict[str, list[str]] = {}
    for caso in CASOS:
        dicho.setdefault(caso.tipo, []).append(await decir(caso))

    nucleo = await frases_del_nucleo()
    comunes = campos_dichos(nucleo, "tipos.comun", ("mi aparato", "dos"))
    assert "⟦tipos.comun.acciones.activar⟧" in nucleo[-1]
    assert "activar" not in nucleo[-1].replace("acciones.activar", "")
    for tipo, frases_dichas in dicho.items():
        datos = ("mi aparato", "raro", "uno", "dos", "21", "°C")
        propias = [frase for frase in frases_dichas if "⟦tipos.comun." not in frase]
        de_todos = [frase for frase in frases_dichas if "⟦tipos.comun." in frase]
        comunes |= campos_dichos(de_todos, "tipos.comun", datos)
        campos = {campo.name for campo in fields(juguete.tipos[tipo])}
        # Los mapas salen como `⟦tipos.<tipo>.<campo>.<clave>⟧`.
        assert campos_dichos(propias, f"tipos.{tipo}", datos) == campos
    assert comunes == {campo.name for campo in fields(juguete.tipos["comun"])}


def test_cada_accion_tiene_su_nombre_dicho() -> None:
    declaradas = {accion for tipo in TIPOS.values() for accion in tipo.acciones}
    assert set(idiomas.textos().tipos["comun"].acciones) == declaradas


async def test_una_accion_sin_nombre_dicho_se_dice_por_su_identificador(monkeypatch) -> None:
    es = idiomas.buscar("es")()
    comun = replace(es.tipos["comun"], acciones=MappingProxyType({}))
    zz = replace(es, tipos=MappingProxyType({**es.tipos, "comun": comun}))
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", lambda: zz)
    idiomas.usar("zz")
    try:
        dicho = await decir_nucleo(
            "mi_aparato", "canal_arriba", tipo="tele", confirmar=frozenset({"canal_arriba"})
        )
    finally:
        idiomas.usar("es")
    assert dicho == "En mi aparato falta confirmar: canal arriba. ¿Lo hago?"


async def decir_nucleo(
    nombre: str,
    accion: str,
    valor: str | None = None,
    *,
    control: str = "on",
    plazo_vencido: bool = False,
    **disp,
) -> str:
    """Lo que contesta el núcleo antes de llegar al tipo."""
    link = FakeLink()
    link.data[CONTROL_ENTITY] = state(control)
    aparato = Dispositivo("mi_aparato", disp.pop("tipo", "automatizacion"), "automation.ejemplo", **disp)
    deadline = asyncio.get_running_loop().time() - 1 if plazo_vencido else None
    result = await ejecutar(
        link, nombre, accion, valor, devices={"mi_aparato": aparato}, deadline=deadline
    )
    assert result is not None
    return result.spoken


async def frases_del_nucleo() -> list[str]:
    confirmar = frozenset({"activar"})
    return [
        await decir_nucleo("otro", "activar"),
        await decir_nucleo("mi_aparato", "volar"),
        await decir_nucleo("mi_aparato", "activar", opciones={"solo_estado": True}),
        await decir_nucleo("mi_aparato", "activar", control="off"),
        await decir_nucleo("mi_aparato", "activar", plazo_vencido=True),
        await decir_nucleo("mi_aparato", "activar", confirmar=confirmar),
        await decir_nucleo("mi_aparato", "activar", "dos", confirmar=confirmar),
    ]


async def test_el_nucleo_dice_su_frase_exacta() -> None:
    assert await frases_del_nucleo() == [
        "Ese dispositivo no está en la lista.",
        "No puedo hacer esa acción con mi aparato.",
        "mi aparato solo se consulta; no se puede activar ni desactivar.",
        "El control de la casa está desactivado.",
        "No pude terminar esa orden a tiempo.",
        "En mi aparato falta confirmar: activar. ¿Lo hago?",
        "En mi aparato falta confirmar: activar dos. ¿Lo hago?",
    ]
