"""La tele, en español."""

from __future__ import annotations

from types import MappingProxyType

from ....tipos.tele import Frases

TEXTOS = Frases(
    no_responde="La tele no responde.",
    apagada="La tele está apagada.",
    encendida="La tele está encendida.",
    listo=MappingProxyType(
        {
            "encender": "Listo, encendí la tele.",
            "apagar": "Listo, apagué la tele.",
            "play": "Listo, puse play en la tele.",
            "pausa": "Listo, la puse en pausa.",
            "detener": "Listo, detuve la tele.",
            "siguiente": "Listo, pasé al siguiente.",
            "anterior": "Listo, volví al anterior.",
            "silenciar": "Listo, silencié la tele.",
            "activar_sonido": "Listo, le quité el silencio.",
            "canal_arriba": "Listo, subí el canal.",
            "canal_abajo": "Listo, bajé el canal.",
        }
    ),
    fallo=MappingProxyType(
        {
            "encender": "No pude encender la tele.",
            "apagar": "No pude apagar la tele.",
            "play": "No pude poner play en la tele.",
            "pausa": "No pude pausar la tele.",
            "detener": "No pude detener la tele.",
            "siguiente": "No pude pasar al siguiente.",
            "anterior": "No pude volver al anterior.",
            "silenciar": "No pude silenciar la tele.",
            "activar_sonido": "No pude activar el sonido.",
            "canal_arriba": "No pude subir el canal.",
            "canal_abajo": "No pude bajar el canal.",
        }
    ),
    abrir_listo="Listo, abrí {texto} en la tele.",
    abrir_fallo="No pude abrir eso en la tele.",
    youtube_listo="Listo, busqué {texto} en YouTube.",
    youtube_fallo="No pude buscar eso en YouTube.",
    sonido_listo="Listo, devolví el sonido a la tele.",
    sonido_fallo="No pude devolver el sonido a la tele.",
    sonido_conectado="Listo, conecté el sonido de la tele al {nombre}.",
    sonido_conectar_fallo="No pude conectar el sonido de la tele al {nombre}.",
    sonido_desconocido="No conozco el parlante {nombre}; los disponibles son: {disponibles}.",
    boton_listo="Listo, pulsé {texto} en la tele.",
    boton_fallo="No pude pulsar ese botón.",
    pantalla_usa="Para la pantalla usa apagar o encender.",
    pantalla_listo=MappingProxyType(
        {"apagar": "Listo, apagué la pantalla.", "encender": "Listo, encendí la pantalla."}
    ),
    pantalla_fallo="No pude cambiar la pantalla.",
    volumen_rango="El volumen va de 0 a 100.",
    volumen_puesto="Listo, puse el volumen en {nivel}.",
    volumen_subido="Listo, subí el volumen.",
    volumen_bajado="Listo, bajé el volumen.",
    volumen_fallo="No pude cambiar el volumen.",
    falta_valor="Falta el valor para {nombre}.",
    no_puedo_accion="No puedo hacer esa acción con la tele.",
)
