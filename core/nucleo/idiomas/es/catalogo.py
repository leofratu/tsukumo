"""Descripciones de las herramientas de la casa, en español."""

from __future__ import annotations

from ...catalogo import Frases

TEXTOS = Frases(
    luz="Enciende o apaga una luz de la casa.",
    luz_area="Pieza de la casa.",
    luz_estado="on enciende, off apaga.",
    dispositivo="Controla un dispositivo de la casa. Dispositivos y acciones disponibles: ",
    dispositivo_solo_estado=" (solo consulta)",
    dispositivo_solo_envio=" (solo envío: la orden se manda, no se confirma el resultado)",
    dispositivo_automatizaciones=" Una automatización se activa o desactiva; no se puede ejecutar a mano.",
    dispositivo_altavoces=" (parlantes: {lista})",
    dispositivo_nota_confirmado=(
        " Manda confirmado=true únicamente después de que el usuario responda que sí de viva voz "
        "a la confirmación, nunca por iniciativa propia."
    ),
    dispositivo_nombre="Nombre del dispositivo tal como aparece en la lista.",
    dispositivo_accion="Acción a realizar; depende del tipo de dispositivo.",
    dispositivo_valor="Modo, temperatura, opción, búsqueda o valor según la acción.",
    dispositivo_confirmado=(
        "Solo se manda true después de que el usuario responda que sí de viva voz a la "
        "confirmación que pidió {nombre}, nunca por iniciativa propia."
    ),
    encargar=(
        "Anota un encargo de trabajo para el computador. Úsala solo cuando el usuario pida "
        "explícitamente que le encargues trabajo, nunca para {ajeno} Pasa el pedido completo con "
        "las palabras del usuario."
    ),
    encargar_ajeno_sin_casa="preguntas.",
    encargar_ajeno_con_luces="luces, tele, preguntas ni cosas de la casa.",
    encargar_ajeno_sin_luces="tele, preguntas ni cosas de la casa.",
    encargar_texto="El pedido completo, tal como lo dijo el usuario.",
    consultar_encargos="Muestra los encargos activos y los terminados en las últimas 24 horas.",
    cancelar_encargo=(
        "Cancela un encargo que no haya terminado, esté en espera, en curso o esperando una "
        "respuesta, por su id."
    ),
    cancelar_encargo_id="Id corto del encargo.",
    crear_recordatorio=(
        "Crea un recordatorio, una alarma o un temporizador. La hora la calcula Core: pasa "
        "en_minutos o una hora HH:MM. Para el día usa el campo dia cerrado (hoy, mañana, "
        "pasado_mañana o un día de la semana); solo si la persona dice una fecha de calendario, "
        "manda fecha AAAA-MM-DD o MM-DD. Si la persona no dijo mañana, tarde ni usó 24 horas, "
        "manda ambigua=true con la hora tal como se dijo en el reloj de 12 horas. No inventes ni "
        "calcules la fecha."
    ),
    crear_recordatorio_texto="Para qué es, con las palabras del usuario. Opcional.",
    crear_recordatorio_en_minutos="Minutos desde ahora, de 1 a {maximo}. O usa hora.",
    crear_recordatorio_hora="Hora de pared como HH:MM.",
    crear_recordatorio_dia=(
        "Día relativo o de la semana. Core elige la próxima vez que ocurra en su zona horaria. "
        "No se mezcla con fecha, en_minutos ni repetición."
    ),
    crear_recordatorio_fecha=(
        "Solo para una fecha de calendario dicha por la persona: AAAA-MM-DD, o MM-DD para el "
        "próximo año en que calce."
    ),
    crear_recordatorio_ambigua="true si la hora se dijo sin mañana, tarde ni 24 horas.",
    crear_recordatorio_dias="Días de la semana del 0 (lunes) al 6 (domingo) con repetición 'dias'.",
    consultar_recordatorios=(
        "Muestra los recordatorios, alarmas y temporizadores activos con su próximo vencimiento."
    ),
    cancelar_recordatorio=(
        "Cancela un recordatorio, alarma o temporizador por su id, o por texto u hora. Si la "
        "hora se dijo sin mañana, tarde ni 24 horas, manda ambigua=true para que también calce "
        "la otra lectura de 12 horas. Si más de uno calza, no cancela ninguno y pide precisar."
    ),
    cancelar_recordatorio_id="Id corto del recordatorio.",
    cancelar_recordatorio_texto="Palabras del recordatorio.",
    cancelar_recordatorio_hora="Hora como HH:MM.",
    cancelar_recordatorio_ambigua="true si la hora se dijo sin mañana, tarde ni 24 horas.",
    terminar_conversacion="Cierra la conversación cuando el usuario se despide o ya no necesita nada.",
    no_es_para_mi=(
        "Se llama cuando lo oído no va dirigido al asistente (teléfono, televisión, otras "
        "personas conversando), en vez de responder."
    ),
    recordar_casa="Guarda una nota breve y duradera sobre la casa o sus personas.",
    recordar_sin_casa="Guarda una nota breve y duradera sobre el usuario o sus personas.",
    recordar_texto="Nota breve en tercera persona, máximo 200 caracteres.",
    olvidar="Borra una nota guardada que contenga el texto indicado.",
    olvidar_texto="Texto que debe contener la nota que se quiere borrar.",
)
