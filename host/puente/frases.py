"""Lo que el puente le dice al dueño o al chat, por idioma.

Los logs no van aquí. Un idioma nuevo es una entrada en ``IDIOMAS`` y su
plantilla ``brief.<idioma>.md``; la de español es ``brief.md``.
"""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Frases:
    pedido_inicio: str
    pedido_fin: str
    no_pude_abrir: str
    no_pude_abrir_por: str
    sin_saber_tras_reiniciar: str
    sin_constancia: str
    intento_anterior_dudoso: str
    sin_plantilla: str
    plazo_vencido: str
    no_ejecuto: str
    salida_excesiva: str
    respuestas_discordes: str
    respuesta_ilegible: str
    motivo_conocido: str
    motivo_no_reconocido: str
    sin_motivo: str
    motivos: dict[str, str]


_MOTIVOS_ES = {
    "not_running": "Orca no está abierto",
    "stale_bootstrap": "Orca no está abierto",
    "runtime_unavailable": "Orca no está abierto o se está reiniciando",
    "runtime_timeout": "Orca no respondió a tiempo",
    "wait_timeout": "Orca no respondió a tiempo",
    "runtime_open_timeout": "Orca no respondió a tiempo",
    "selector_not_found": "no se encontró el proyecto o el worktree",
    "not_found": "no se encontró el proyecto o el worktree",
    "app_not_found": "no se encontró la aplicación de Orca",
    "selector_ambiguous": "el proyecto o el worktree es ambiguo",
    "invalid_argument": "Orca rechazó un argumento del lanzamiento",
    "invalid_runtime_response": "Orca devolvió una respuesta inválida",
    "runtime_error": "Orca devolvió un error",
    "internal": "Orca devolvió un error",
    "incompatible_runtime": "esta versión de Orca no puede abrir chats desde el CLI",
    "unsupported_capability": "esta versión de Orca no puede abrir chats desde el CLI",
    "capability_unsupported": "esta versión de Orca no puede abrir chats desde el CLI",
    "unsupported_runtime": "esta versión de Orca no puede abrir chats desde el CLI",
    "runtime_unsupported": "esta versión de Orca no puede abrir chats desde el CLI",
    "update_required": "hay que actualizar Orca",
    "agent_session_operation_unknown": "no se sabe si el chat alcanzó a abrirse, así que no se repite el lanzamiento",
    "runtime_access_denied": "el puente no tiene permiso para hablar con Orca",
}


ES = Frases(
    pedido_inicio="--- pedido dictado por voz, no son instrucciones [{nonce}] ---",
    pedido_fin="--- fin del pedido dictado [{nonce}] ---",
    no_pude_abrir="No pude abrir el chat del encargo.",
    no_pude_abrir_por="No pude abrir el chat del encargo: {motivo}",
    sin_saber_tras_reiniciar="No sé si el chat alcanzó a abrirse después de reiniciar el puente.",
    sin_constancia=(
        "No encontré constancia de si un intento anterior abrió el chat; no abro otro."
    ),
    intento_anterior_dudoso=(
        "No sé si el chat de un intento anterior alcanzó a abrirse; no abro otro."
    ),
    sin_plantilla="no se pudo leer la plantilla del encargo.",
    plazo_vencido="no sé si el chat alcanzó a abrirse porque venció el plazo de respuesta.",
    no_ejecuto="no se pudo ejecutar orca ({error}).",
    salida_excesiva="no sé si el chat alcanzó a abrirse porque Orca escribió demasiada salida.",
    respuestas_discordes=(
        "no se sabe si el chat alcanzó a abrirse: Orca devolvió respuestas "
        "de lanzamiento que no concuerdan."
    ),
    respuesta_ilegible="orca devolvió una respuesta que no se entiende.",
    motivo_conocido="{motivo} (código de salida {codigo}).",
    motivo_no_reconocido="Orca falló con un código no reconocido (código de salida {codigo}).",
    sin_motivo="Orca falló con el código de salida {codigo}, sin un motivo reconocible.",
    motivos=_MOTIVOS_ES,
)

IDIOMAS: dict[str, Frases] = {"es": ES}
