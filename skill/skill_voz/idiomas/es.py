"""Frases en español."""

from __future__ import annotations

from .contrato import Textos, TextosYoutube

TEXTOS = Textos(
    bienvenida="Hola, dime en qué te puedo ayudar.",
    bienvenida_repregunta="¿En qué te puedo ayudar?",
    despedida="Hasta luego.",
    ayuda="Puedes preguntarme cualquier cosa o pedirme acciones de la casa.",
    no_entendido="No te entendí bien. ¿Me lo puedes repetir de otra forma?",
    tiempo_agotado_chat="No alcancé a responder, pregúntame de nuevo.",
    tiempo_agotado_control="No pude confirmar si se hizo. Revisa antes de repetir.",
    error_ha="No pude comunicarme con Home Assistant en este momento.",
    en_segundo_plano="Lo dejé en marcha. Te aviso al teléfono cómo terminó.",
    ocupado_mismo_echo=(
        "Todavía está corriendo tu pedido anterior; espera el aviso al teléfono antes de repetir."
    ),
    ocupado_otros_pedidos="Ahora estoy con otros pedidos. Inténtalo en un momento.",
    progresiva="<speak>Un momento, estoy en eso.</speak>",
)

TEXTOS_YOUTUBE = TextosYoutube(
    no_query=(
        "No escuché qué video. Dime, por ejemplo: "
        "pon un video de Dragon Ball en la tele."
    ),
    no_key="Puedo abrir YouTube en la tele, pero me falta la clave para buscar un video.",
    no_result="No encontré eso en YouTube.",
    search_fail="No alcancé a buscarlo en YouTube. Pregúntame de nuevo.",
    launch_fail="No pude pedirle a Home Assistant que abra YouTube en la tele.",
    abriendo="Listo. Abriendo {title} en la tele.",
    abriendo_video="Listo. Abriendo ese video en la tele.",
    sonido_listo="Listo. Devolví el sonido a la tele.",
    sonido_fallo="No pude pedirle a Home Assistant que devuelva el sonido a la tele.",
    altavoz_desconocido=(
        "No tengo configurado el parlante «{nombre}». Los que sí están son: {disponibles}."
    ),
    conectar_listo="Listo. Conecté el sonido de la tele al {nombre}.",
    conectar_fallo=(
        "No pude pedirle a Home Assistant que conecte el sonido de la tele al {nombre}."
    ),
    ayuda="También puedes pedir un video de YouTube en la tele o devolver el sonido a la tele.",
)
