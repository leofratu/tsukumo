"""Lo que dicen varios tipos de aparato, en español."""

from __future__ import annotations

from ....tipos.contrato import Frases

TEXTOS = Frases(
    no_responde="{nombre} no responde.",
    sin_confirmar="Lo mandé, pero no pude confirmarlo.",
    no_pude_cambiar="No pude cambiar {nombre}.",
    no_puedo_accion="No puedo hacer esa acción con {nombre}.",
    no_en_lista="Ese dispositivo no está en la lista.",
    solo_consulta="{nombre} solo se consulta; no se puede activar ni desactivar.",
    control_apagado="El control de la casa está desactivado.",
    sin_tiempo="No pude terminar esa orden a tiempo.",
    falta_confirmar="En {nombre} falta confirmar: {accion}{extra}. ¿Lo hago?",
    acciones={
        "abrir": "abrir",
        "activar": "activar",
        "activar_sonido": "activar sonido",
        "anterior": "anterior",
        "apagar": "apagar",
        "bajar_volumen": "bajar volumen",
        "boton": "boton",
        "canal_abajo": "canal abajo",
        "canal_arriba": "canal arriba",
        "cerrar": "cerrar",
        "desactivar": "desactivar",
        "detener": "detener",
        "elegir": "elegir",
        "encender": "encender",
        "estado": "estado",
        "modo": "modo",
        "pantalla": "pantalla",
        "pausa": "pausa",
        "play": "play",
        "pulsar": "pulsar",
        "siguiente": "siguiente",
        "silenciar": "silenciar",
        "subir_volumen": "subir volumen",
        "temperatura": "temperatura",
        "ventilador": "ventilador",
        "volumen": "volumen",
        "youtube": "youtube",
    },
)
