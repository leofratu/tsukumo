"""Clima, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.clima import Frases

TEXTOS = Frases(
    etiquetas=MappingProxyType(
        {
            "cool": "frío",
            "heat": "calor",
            "dry": "seco",
            "fan_only": "ventilador",
            "auto": "automático",
            "heat_cool": "frío y calor",
        }
    ),
    modos_oidos=MappingProxyType(
        {
            "cool": frozenset({"frio"}),
            "heat": frozenset({"calor", "calefaccion"}),
            "dry": frozenset({"seco"}),
            "fan_only": frozenset({"ventilador"}),
            "auto": frozenset({"automatico"}),
            "heat_cool": frozenset({"frio y calor", "calor y frio"}),
        }
    ),
    relleno=frozenset({"modo", "en", "a", "de", "grados", "grado"}),
    ya_encendido="{nombre} ya estaba encendido.",
    encendido="Listo, encendí {nombre}.",
    apagado="Listo, apagué {nombre}.",
    sin_modo="{nombre} no tiene ese modo.",
    sin_modo_conocido="No sé si {nombre} está en frío o calor; dime cuál para mandar la orden.",
    modo_puesto="Listo, puse {nombre} en modo {modo}.",
    falta_temperatura="Falta la temperatura de {nombre}.",
    temperatura_rango="La temperatura de {nombre} tiene que estar entre {minimo} y {maximo}.",
    temperatura_puesta="Listo, puse {nombre} en {grados} grados.",
    sin_ventilador="{nombre} no tiene ese ventilador.",
    ventilador_puesto="Listo, puse el ventilador de {nombre} en {ventilador}.",
    no_entendi="No entendí lo que pediste para {nombre}.",
    esta_apagado="{nombre} está apagado.",
    esta_en_modo="{nombre} está en modo {modo}.",
    esta_en_modo_grados="{nombre} está en modo {modo} a {grados} grados.",
    fue_apagar="Lo último que le mandé a {nombre} fue apagar; no puedo confirmar que siga así.",
    fue_modo="Lo último que le mandé a {nombre} fue modo {modo}; no puedo confirmarlo.",
    fue_modo_grados="Lo último que le mandé a {nombre} fue modo {modo} a {grados} grados; no puedo confirmarlo.",
    no_pude_mandar="No pude mandar la orden a {nombre}.",
    mande_encender="Le mandé a {nombre} la orden de encender.",
    mande_apagar="Le mandé a {nombre} la orden de apagar.",
    mande_encender_modo="Le mandé a {nombre} la orden de encender en {modo}.",
    mande_encender_modo_grados="Le mandé a {nombre} la orden de encender en {modo} a {grados} grados.",
    mande_modo="Le mandé a {nombre} la orden de modo {modo}.",
    mande_modo_grados="Le mandé a {nombre} la orden de modo {modo} a {grados} grados.",
    mande_grados="Le mandé a {nombre} la orden de {grados} grados.",
    mande_ventilador="Le mandé a {nombre} la orden de ventilador {ventilador}.",
)
