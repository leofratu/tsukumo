# Límite de ~8 s en Alexa: investigación y diseño para `skill-voz`

Estado: **diseño aprobado por el dueño (2026-12-10) e implementado en `skill/` y `ha/`.** Responde qué hacer cuando una solicitud
por voz en modo explícito («Alexa, abre Jarvis») supera el plazo de respuesta de Alexa, especialmente
en pedidos compuestos como *«prende el aire a 16, dame el pronóstico y cántame una canción»*.

Etiquetas: **[V]** verificado en este repositorio · **[D]** documentado en fuente oficial leída (con URL) ·
**[H]** hipótesis por validar en pruebas en vivo.

El «plan V2» que se cita no está en este repo; los §2 #8, §8.2, §8.4–§8.6, §9, §12 y §15 son secciones suyas, aunque
aquí haya apartados con esos números. Los demás § son de este documento.

---

## 1. Plazo oficial de Alexa para una custom skill con endpoint HTTPS

- **Límite duro: ~8 segundos [D].** Desde que el usuario invoca la skill (`LaunchRequest` o `IntentRequest`),
  el endpoint tiene aproximadamente **8 segundos** para devolver la respuesta JSON completa. El plazo no es
  configurable ni ampliable por el desarrollador.
  Fuente: [Send the User a Progressive Response](https://developer.amazon.com/en-US/docs/alexa/custom-skills/send-the-user-a-progressive-response.html).
- **Qué hace Alexa si se vence el plazo [D].** Alexa corta la espera, reproduce su mensaje genérico de error
  al usuario (p. ej. que hubo un problema con la respuesta de la skill), cierra la sesión y envía al endpoint
  un `SessionEndedRequest` con `reason: "ERROR"` y `error.type: "ENDPOINT_TIMEOUT"`. Cualquier respuesta JSON
  que el endpoint devuelva al `SessionEndedRequest` es ignorada por Alexa.
  Fuentes: [Request Types Reference](https://developer.amazon.com/en-US/docs/alexa/custom-skills/request-types-reference.html),
  [Request and Response JSON Reference](https://developer.amazon.com/en-US/docs/alexa/custom-skills/request-and-response-json-reference.html).
- **¿Cambia por etapa o por idioma/locale? No [D].** La documentación oficial de Alexa Skills Kit no establece
  diferencias de timeout entre etapa `development` y `live`, ni entre locales (`es-US`, `es-MX`, `es-ES`).
  Fuente: [Host a Custom Skill as a Web Service](https://developer.amazon.com/en-US/docs/alexa/custom-skills/host-a-custom-skill-as-a-web-service.html).
- **Margen real desde Chile [V][H].** Hoy `skill-voz` fija `deadline_seconds = 6.5` con un margen mínimo
  `min_ha_timeout_seconds = 1.0` antes de llamar a Home Assistant [V] (`skill/config.example.toml`,
  `skill/skill_voz/server.py`). Ese corte de 6,5 s deja ~1,5 s para el ida y vuelta de red desde Chile hasta
  Alexa a través del túnel HTTPS [H]; el presupuesto real disponible queda por medir en F4.

---

## 2. Respuestas progresivas (`VoicePlayer.Speak` vía Directive API)

- **¿Extienden el plazo de 8 s? No [D].** La documentación oficial es explícita: las respuestas progresivas
  **no modifican ni extienden** el tiempo total permitido. Todas las respuestas progresivas y la respuesta final
  deben completarse dentro de la misma ventana de ~8 s. Sirven únicamente para rellenar el silencio mientras
  el backend trabaja y bajar la latencia percibida.
  Fuente: [Send the User a Progressive Response](https://developer.amazon.com/en-US/docs/alexa/custom-skills/send-the-user-a-progressive-response.html).
- **Cómo se envían y límites [D]:**
  - `POST {context.System.apiEndpoint}/v1/directives` con cabecera
    `Authorization: Bearer {context.System.apiAccessToken}`, `header.requestId` igual al de la solicitud
    entrante y `directive: {"type": "VoicePlayer.Speak", "speech": "<speak>...</speak>"}`.
  - Solo permitidas dentro de un `LaunchRequest` o `IntentRequest` (no en `AudioPlayer` ni `SessionEndedRequest`).
  - Máximo **5 respuestas progresivas** por solicitud (superarlo devuelve HTTP `401 Unauthorized`). No pueden
    enviarse después de devolver la respuesta final, y Alexa solo las reproduce si llegan antes de que reciba la
    respuesta final.
  - Contenido en SSML válido; tope máximo de **600 caracteres** por directiva y, si incluye `<audio>`, duración
    máxima de **30 segundos**.
  - Fuente: [Progressive Response API Reference](https://developer.amazon.com/en-US/docs/alexa/custom-skills/progressive-response-api-reference.html).
- **Etapa `development` y español [D][H].** No requieren permisos extra en el manifiesto ni certificación:
  usan el `apiEndpoint` y `apiAccessToken` que llegan en cada solicitud [D]. Se espera que funcionen sin
  restricciones en etapa `development` y en `es-US`/`es-MX`/`es-ES` [H, por confirmar en F4].
- **Precaución operativa [H].** La llamada a `/v1/directives` debe lanzarse en paralelo (*fire-and-forget* con
  timeout corto, p. ej. 1,5 s) y solo si Home Assistant lleva ~2,5–3 s sin responder, para no gastar cuota ni
  bloquear las solicitudes rápidas.

---

## 3. Formas oficiales de responder más tarde

### 3.1 Proactive Events API (notificaciones)

- **Etapa `development` y español [D].** Tiene endpoint de desarrollo (`/v1/proactiveEvents/stages/development`)
  y la API soporta `es-US`, `es-MX` y `es-ES`. Exige declarar el permiso `alexa::devices:all:notifications:write`
  y los eventos en el manifiesto, habilitar notificaciones manualmente en la app de Alexa y autenticarse con
  Login with Amazon (`client_credentials`).
  Fuentes: [Proactive Events API](https://developer.amazon.com/en-US/docs/alexa/smapi/proactive-events-api.html),
  [Proactive Events API Reference](https://developer.amazon.com/en-US/docs/alexa/smapi/proactive-events-api-reference.html).
- **Qué escucha el usuario y por qué no sirve [D].** Solo admite **esquemas fijos predefinidos por Amazon**
  (`AMAZON.OrderStatus.Updated`, `AMAZON.MessageAlert.Activated`, `AMAZON.WeatherAlert.Activated` —este último
  restringido además solo a `en-US`—, etc.); **no permite texto libre**. Además, Alexa no lee el resultado de
  forma espontánea: enciende el anillo amarillo con un tono y espera a que el usuario pregunte
  *«Alexa, ¿qué notificaciones tengo?»*.
  Fuente: [Schemas for Proactive Events](https://developer.amazon.com/en-US/docs/alexa/smapi/schemas-for-proactive-events.html).

### 3.2 Alexa Reminders API (recordatorios)

- **Permisos, restricción en sesión e idioma [D][H].** Permite texto libre en `alertInfo.spokenInfo.content` y
  disparo relativo (`SCHEDULED_RELATIVE` con `offsetInSeconds`), exigiendo permiso explícito del usuario
  (`alexa::alerts:reminders:skill:readwrite`) [D]. **Restricción clave [D]:** los recordatorios solo pueden
  **crearse (o actualizarse) desde la skill dentro de una sesión usando el `apiAccessToken` de la solicitud**;
  la documentación prohíbe explícitamente usar un token fuera de sesión (*«You can create reminders from your
  skill with the `apiAccessToken`. Don't use an out-of-session token»*; el token LWA fuera de sesión solo sirve
  para editar o borrar). Por tanto, no es posible crear un recordatorio desde una tarea en segundo plano después
  de haber devuelto la respuesta de los 6,5 s. El soporte de `es-US`/`es-MX`/`es-ES` (no hay tabla oficial de
  locales en estas páginas), el uso en etapa `development` y el mínimo práctico de `offsetInSeconds` quedan como
  hipótesis por comprobar en vivo [H].
  Fuentes: [Alexa Reminders Overview](https://developer.amazon.com/en-US/docs/alexa/smapi/alexa-reminders-overview.html),
  [Alexa Reminders API Reference](https://developer.amazon.com/en-US/docs/alexa/smapi/alexa-reminders-api-reference.html).
- **Qué escucha el usuario [D].** Suena un tono de recordatorio y Alexa anuncia *«Aquí tienes tu recordatorio:
  \<texto\>»* **dos veces seguidas** (salvo que digas «para»), además de enviar notificación push y dejar el
  recordatorio guardado en la app. Es intrusivo y poco natural para una conversación.

### 3.3 Dividir respuestas largas en varios turnos

- **Etapa `development` y español [D][V].** Alexa acepta hasta 8 000 caracteres en `outputSpeech` (`skill-voz`
  recorta a 7 500 [V]), pero generar respuestas largas (como una canción entera) dispara la latencia del LLM.
  Manteniendo `shouldEndSession: false` y el `conversation_id` de HA por sesión [V], el agente puede responder
  en 1–2 frases (o un fragmento breve) y preguntar *«¿Quieres que siga?»*, entregando el resto en el turno
  siguiente sin acercarse a los 8 s.

---

## 4. Salida fuera de banda vía `alexa_devices`

- **Idea:** A los ~6,5 s, `skill-voz` responde *«Lo estoy haciendo, te aviso en un momento»*, deja que HA
  termine la ejecución y hace que HA hable el resultado en el mismo Echo usando `notify.send_message` de la
  integración `alexa_devices` (el mismo mecanismo que usa el modo pasivo).
  Fuente: [Home Assistant — Alexa Devices](https://www.home-assistant.io/integrations/alexa_devices/).
- **Riesgos y qué dice ya el plan [V][D]:**
  - **Rompe la independencia del modo explícito:** el plan V2 (fuera de este repo) (§12 y §15 R3) plantea el
    modo explícito precisamente como respaldo que **no depende** de `alexa_devices`; si el modo pasivo falla en
    F3, `alexa_devices` ni siquiera se instala.
  - **Hereda todos los riesgos del canal no oficial (§9, §15 R3):** API privada de Amazon, contraseña de Amazon
    guardada en HA, riesgo (bajo, no nulo) frente a las condiciones de uso y episodios de fallos de login y
    errores `429`/`503` reportados en 2026.
  - **Amplía permisos y acoplamiento:** Hoy `skill-voz` solo llama a `GET /api/states/<flag>`,
    `POST /api/conversation/process` y `POST /api/services/script/turn_on` (solo para la entidad fija
    `script.asistente_aviso`) [V] (§8.2). Exigiría además mapear cada `deviceId` de Alexa a su entidad
    `notify.*_speak` en HA y cuidar que el anuncio no llegue tarde cuando el usuario ya hizo otra cosa (el plan
    ya impone un tope de 12 s en el modo pasivo por esto, §9).
- **Veredicto:** No usar como mecanismo base. Solo tendría sentido considerarlo como opción secundaria más
  adelante si el modo pasivo pasa F3 y queda activo en producción.

---

## 5. Cómo hacer más rápida la cadena completa

1. **Intents locales antes del LLM (`Prefer handling commands locally`) [D][V]:**
   - Home Assistant ofrece la opción **Prefer handling commands locally** (`prefer_local_intents`, activa por
     defecto en pipelines de Assist con LLM): evalúa primero el comando con el agente integrado de HA (sin LLM,
     en milisegundos) y solo pasa al LLM si no hay coincidencia.
     Fuente: [Home Assistant — Assist with LLM](https://www.home-assistant.io/voice_control/assist_create_open_ai_personality/).
   - **Matiz importante en nuestra arquitectura [D][V]:** `prefer_local_intents` opera en el **pipeline de
     Assist**, no cuando se llama directamente a `POST /api/conversation/process` con un `agent_id` específico
     (`conversation.asistente_control`). Hoy `skill-voz` llama directo a `/api/conversation/process` [V].
     Fuente: [Home Assistant Developer Docs — Conversation API](https://developers.home-assistant.io/docs/intent_conversation_api/).
   - **Cómo aplicarlo y riesgos [V][D][H]:** En Control, antes de llamar al LLM, `skill-voz` podría intentar
     una llamada rápida con `agent_id: conversation.home_assistant` (local, <50 ms [H]) cuando no hay una sesión
     activa con contexto abierto en el LLM; comandos simples (*«apaga la luz del living»*) bajarían de ~2–4 s a
     <0,5 s [H] sin costo de API, y pedidos compuestos (como aire + pronóstico + canción) pasarían al LLM con un
     sobrecosto mínimo (~20–50 ms [H]). Sin embargo, hoy `process_conversation()` en
     `skill/skill_voz/ha_client.py` solo lee `response.speech.plain.speech`: **no** lee `response.response_type`
     ni `response.data.code` (donde HA distingue `no_intent_match` de `no_valid_targets` y `failed_to_handle` [D])
     y tampoco envía `device_id` (área del Echo) [V]. Reintentar sobre el LLM tras un fallo ambiguo violaría la
     prohibición de doble ejecución de §8.4 [V], y un intent nativo de Assist (como `HassClimateSetTemperature`)
     sortearía reglas de seguridad que hoy vivan solo en el prompt de Tsukumo Control (p. ej. manejo de equipos IR
     con `assumed_state`).
   - **Requisitos obligatorios del pre-chequeo local:**
     - (a) caer a `conversation.asistente_control` **solo** si `response_type == "error"` y
       `data.code == "no_intent_match"` (nunca ante `failed_to_handle`, timeout o error de red/HTTP);
     - (b) no habilitar el desvío local mientras existan entidades expuestas cuya seguridad o comportamiento
       dependa del prompt de Tsukumo Control (o mover esa lógica a la entidad/script en HA); y
     - (c) evaluar si se requiere enviar `device_id` para órdenes sin área explícita.
2. **Modelo pequeño, *thinking* desactivado y `max_tokens` acotado [D]:**
   - En la integración oficial `anthropic` de HA, desactivar *Recommended settings* permite fijar el modelo
     pequeño (Haiku), dejar **Thinking type** en `Disabled` (evita tokens de razonamiento antes de hablar) y
     acotar **Maximum tokens to return in response** (p. ej. 200–300 tokens) para limitar el tiempo de salida.
     Fuente: [Home Assistant — Anthropic](https://www.home-assistant.io/integrations/anthropic/).
3. **Prompt caching (`Caching strategy`) [D]:**
   - La integración `anthropic` de HA incluye **Caching strategy** (`Disabled`, `System prompt`, `Full`), con
     duración de 5 minutos (escritura 1,25×, lectura 0,1× del precio base). La documentación oficial señala
     explícitamente que **llamar a herramientas de HA cuenta como conversación multiturno**: activar
     `System prompt` (en Chat/Control) o `Full` (en Control si hay varios turnos o varias rondas de
     herramientas) acelera la 2.ª y 3.ª llamada de herramientas dentro del mismo pedido compuesto.
     Fuente: [Home Assistant — Anthropic](https://www.home-assistant.io/integrations/anthropic/).
4. **Menos entidades expuestas y menos herramientas [D][V]:**
   - Cada entidad expuesta a Assist se inyecta en el contexto de Control. Mantener la lista expuesta mínima
     (ya requerido por §8.2 y §15 R10) reduce tokens de entrada y latencia. Chat no lleva herramientas ni
     entidades [V].
     Fuente: [Home Assistant — Exposing entities to Assist](https://www.home-assistant.io/voice_control/voice_remote_expose_devices/).
5. **Respuestas cortas por diseño [V][H]:**
   - El prompt del sistema ya pide 1–2 frases en español chileno (§8.6). Conviene reforzar explícitamente:
     *«Si te piden varias cosas o algo largo (como una canción o una lista), responde lo esencial en 1–2 frases
     y ofrece continuar en el siguiente turno»*.
6. **Qué medir (p50 y p95 por etapa):**
   - `skill-voz` ya loguea `elapsed_ms` y `ha_ms` sin texto [V] (`skill/skill_voz/server.py`). En F4
     conviene desglosar p50 y p95 por etapa:
     1. **Red externa:** tiempo extremo a extremo desde el fin del enunciado en el Echo hasta el inicio del TTS.
     2. **Verificación (`verify_ms`):** lectura del cuerpo + verificación de firma (separando hit vs miss de
        caché del certificado).
     3. **Flag de control (`flag_ms`):** `GET /api/states/input_boolean.asistente_control` por loopback.
     4. **Intento local (`local_ms`):** si se añade pre-chequeo con `conversation.home_assistant`.
     5. **Agente LLM (`ha_ms`):** desglosado en HA entre tiempo al primer token, número de rondas de
        herramientas, duración de cada herramienta y generación de salida.

---

## 6. Interacción con seguridad (§8.4) y envío del aviso push

Las reglas del plan V2 (§8.4) son innegociables [V]:

- Cancelar el HTTP hacia HA **no cancela** lo ya iniciado; el ciclo de herramientas de HA (hasta 10 iteraciones,
  `MAX_TOOL_ITERATIONS = 10` en [`homeassistant/components/anthropic/entity.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/anthropic/entity.py) [D])
  no se puede interrumpir [V][D].
- **Ejecutada** exige estado final comprobado; un timeout tras llamar al agente o un fallo entre ejecutar y
  registrar es **Resultado desconocido**: *«No pude confirmar si se hizo. Revisa antes de repetir.»* [V]
- **Nunca** se reintenta sola una acción. **Nunca** se afirma *«no se hizo»* sin comprobarlo [V].

**Por qué el silencio nunca puede significar «hecho» ni `response_type == "action_done"` confirma éxito [D][V]:**

- En HA Core ([`homeassistant/components/conversation/util.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/conversation/util.py),
  `async_get_result_from_chat_log` [D]), los agentes LLM devuelven solo `tool_results[-1].original` (el resultado
  de la **última** herramienta ejecutada) o un `IntentResponse` nuevo.
- En [`homeassistant/helpers/intent.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/helpers/intent.py)
  (`IntentResponse.__init__` [D]), `response_type` nace por defecto en `IntentResponseType.ACTION_DONE`
  (`"action_done"`), incluso si no se ejecutó ninguna herramienta o si una herramienta previa falló dentro de un
  pedido compuesto. Además, `skill/skill_voz/ha_client.py` hoy solo lee `response.speech.plain.speech` y no
  comprueba el estado final [V].
- Si el diseño guardara silencio al «confirmar» (modelo *fail-open*), cualquier reinicio de `skill-voz`, fallo
  del push o resultado parcial de una herramienta previa se confundiría con «hecho», y en un pedido compuesto
  (como aire + pronóstico + canción) el usuario jamás recibiría el pronóstico.

Cómo se preservan estas reglas bajo la regla de respaldo adoptada:

1. **Progressive response (`VoicePlayer.Speak`):** Inocua para §8.4; no duplica llamadas ni altera el estado,
   solo avisa *«Un momento…»* mientras la única llamada a HA sigue en curso.
2. **Control aún corriendo a los ~6,5 s — dejarlo terminar y avisar siempre el desenlace real:**
   - `skill-voz` **no cancela** la llamada a HA para reintentarla; responde dentro del plazo
     **«Lo dejé en marcha. Te aviso al teléfono cómo terminó.»** y cierra la sesión (`shouldEndSession: true`).
     *(Frase que reemplaza la redacción previa que prometía aviso solo si algo no
     resultaba, eliminando el modo fail-open donde el silencio sugería éxito y entregando el texto de
     consultas/pedidos compuestos.)*
   - La única llamada a HA sigue corriendo en segundo plano con un timeout interno acotado (~25 s) y **cero
     reintentos**.
   - **Al concluir, la tarea en segundo plano siempre termina con exactamente un aviso push al iPhone** que lleva
     el desenlace real. **El aviso en segundo plano nunca afirma «Hecho.»**, porque `POST /api/conversation/process`
     en HA solo devuelve `tool_results[-1]` (la última herramienta) y nunca el estado pedido, por lo que el script
     no puede probar que todas las acciones hayan quedado en el estado solicitado (el camino en primer plano, cuando
     HA responde dentro del plazo, no cambia):
     - **Sin entidades devueltas ni modificadas durante la llamada (`desenlace: listo`):** si hay respuesta de texto,
       el push envía solo el texto acotado con prefijo **`Respuesta: `** (p. ej. el pronóstico); si no hay texto,
       envía **«No pude confirmar si se hizo; revisa antes de repetir.»**.
     - **Con al menos una entidad relevante (fallidos, objetivos devueltos o entidades modificadas en el escaneo;
       `desenlace: listo`):** encabezado **«Lo mandé, pero no pude confirmarlo; revisa antes de repetir.»**, seguido
       de **`Estado ahora: …`** con el estado actual releído de cada entidad y, si hay texto,
       **`\nRespuesta: …`**.
     - **Timeout (~25 s) o error (HA/HTTP/red), con o sin entidades:** encabezado **«No pude confirmar si se hizo;
       revisa antes de repetir.»** (solo el encabezado si no hay entidades ni texto), añadiendo **`Estado ahora: …`**
       solo si hay entidades relevantes y **`\nRespuesta: …`** solo si hay texto.
   - **Dónde hacer la relectura de estado y el push:** tanto la relectura del estado actual como el envío del push
     se ejecutan **dentro de Home Assistant** mediante un script fijo (`script.asistente_aviso`) que recibe los
     objetivos, fallidos, desenlace, texto e inicio, relee el estado actual con plantillas de HA y dispara el
     servicio `notify` de la app móvil. De este modo `skill-voz` **no gana** `GET /api/states/<cualquier_entidad>`.
   - **Riesgo residual (explícito):** si `skill-voz` muere o se reinicia entre los 6,5 s y el fin de la tarea en
     segundo plano (o si falla el envío del push), **no se envía ningún push**, aunque la acción puede completarse
     igual en Home Assistant. Al haber prometido por voz *«Te aviso al teléfono cómo terminó»*, la ausencia de push
     indica que el aviso no llegó (nunca que «salió bien») y el usuario sabe que debe revisar antes de repetir.
3. **Chat (sin acciones) a los ~6,5 s:**
   - Chat no tiene herramientas ni ejecuta acciones [V]. Si aun con respuestas breves y *«¿Quieres que siga?»*
     alcanza los 6,5 s, `skill-voz` responde *«No alcancé a responder, pregúntame de nuevo.»* (frase `tiempo_agotado_chat` en
     `skill/skill_voz/idiomas/es.py`).
     Repetir es seguro porque no hay efectos secundarios.

### 6.1 Cómo dispara `skill-voz` el push, cambio a §8.2 y modelo de amenaza del token

Originalmente el plan V2 (fuera de este repo) (§2 #8 y §8.2) y `skill/skill_voz/ha_client.py` limitaban `skill-voz` a
usar un token de **usuario propio no administrador** (guardado en modo 600 en el equipo) llamando únicamente a
`GET /api/states/input_boolean.asistente_control` y `POST /api/conversation/process` [V].

> **Cambio a la lista blanca de rutas de §8.2 (aprobado por el dueño el 2026-12-10):** se aprobó agregar
> exactamente una ruta extra en `ha_client.py`: `POST /api/services/script/turn_on` únicamente para la entidad
> fija `script.asistente_aviso`. La lista blanca de `skill-voz` queda así en **tres rutas**:
> `GET /api/states/input_boolean.asistente_control`, `POST /api/conversation/process` y
> `POST /api/services/script/turn_on` (`script.asistente_aviso`).

Se compararon los mecanismos disponibles revisando el código oficial de la API REST, permisos y webhooks de Home
Assistant:

| Mecanismo | Endpoint extra | ¿Exige admin en HA? | Ventajas y límites |
|---|---|---|---|
| **Script fijo en HA (`script.asistente_aviso`)** | `POST /api/services/script/turn_on` (`entity_id: "script.asistente_aviso"` fijo + `variables` con objetivos y desenlace/texto) | **No [D]** (`APIDomainServicesView.post` no usa `@require_admin`) | Funciona con el token no administrador actual sin añadir secretos; ejecuta dentro de HA la relectura del estado actual con plantillas (sin dar `GET /api/states/<cualquiera>` a `skill-voz`), fija en HA el destinatario (`notify` de la app móvil) y las frases exactas de seguridad para acciones, y permite pasar texto acotado para respuestas de consultas/pedidos compuestos |
| **Webhook local (`local_only: true`)** | `POST /api/webhook/<id>` (cuerpo JSON con objetivos y desenlace/texto) | **No usa token [D]** (`WebhookView` tiene `requires_auth = False`; el trigger `webhook` aplica `local_only: true` por defecto y acepta solo loopback/LAN) | Mantiene `ha_client.py` sin ninguna ruta `/api/services/*` y también permite hacer la relectura de estados + push dentro de HA; pero agrega un segundo secreto (`webhook_id`, modo 600) que rotar sin eliminar el token no administrador que `skill-voz` ya necesita para `/api/conversation/process` |
| **Evento fijo (`asistente_aviso`)** | `POST /api/events/<tipo>` | **Sí [D]** (`APIEventView.post` lleva `@require_admin`) | **Descartado:** obliga a usar un token administrador, lo que contradice §8.2 («nunca un token administrador como respaldo») |
| **Llamada directa al servicio móvil** | `POST /api/services/notify/<mobile_app>` | **No [D]** (mismo `APIDomainServicesView`) | **Descartado:** acopla `skill-voz` al nombre del servicio del teléfono y no permite releer estados en HA sin abrir además `GET /api/states/<cualquiera>` en `skill-voz` |

Fuentes oficiales leídas:
- Código REST API de Home Assistant: [`homeassistant/components/api/__init__.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/api/__init__.py) (`APIDomainServicesView`, `APIConfigView`, `APIStatesView` y `APIEntityStateView` sin `@require_admin`; `APIEventView`, `APITemplateView` y `APIErrorLog` con `@require_admin`).
- Políticas de permisos del sistema: [`homeassistant/auth/permissions/system_policies.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/auth/permissions/system_policies.py) (`USER_POLICY = {CAT_ENTITIES: True}`).
- Documentación REST API y scripts: [Home Assistant — REST API](https://contributors.home-assistant.io/core/internals/rest-api/), [Home Assistant — Scripts](https://www.home-assistant.io/integrations/script/) (`script.turn_on` con `variables`, `fields` y `mode`).
- Código y documentación de webhooks: [`homeassistant/components/webhook/__init__.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/webhook/__init__.py), [`homeassistant/components/webhook/trigger.py`](https://github.com/home-assistant/core/blob/dev/homeassistant/components/webhook/trigger.py), [Home Assistant — Automation Trigger (Webhook)](https://www.home-assistant.io/docs/automation/trigger/).
- Notificaciones de la app móvil: [Home Assistant Companion — Basic Notifications](https://companion.home-assistant.io/docs/notifications/notifications-basic/).

**Opción aprobada por el dueño (2026-12-10):** usar
**`POST /api/services/script/turn_on`** invocando únicamente `script.asistente_aviso` (con `mode: queued` y `max`
acotado a 4, para no perder avisos si dos Echo terminan casi a la vez).

- **Por qué `script/turn_on` (script fijo) antes que webhook `local_only: true`:**
  1. **Sin segundo secreto:** reutiliza el token no administrador que `skill-voz` ya requiere para
     `/api/conversation/process`, evitando provisionar y rotar un `webhook_id` adicional.
  2. **Relectura encapsulada en HA:** recibe en `variables` el tipo de desenlace, los objetivos y el texto acotado de
     consulta, relee el estado actual con plantillas dentro de HA y dispara el `notify` móvil sin conceder a
     `skill-voz` acceso a `GET /api/states/<cualquiera>`.
  3. **Defensa en profundidad en `ha_client.py`:** la ruta `POST /api/services/script/turn_on` y el `entity_id`
     `script.asistente_aviso` quedan fijados como constantes en código (nunca construidos desde voz ni desde el LLM),
     impidiendo que un bug convierta al cliente en un invocador genérico de servicios.
  - **Cuándo preferir el webhook `local_only: true` (`allowed_methods: [POST]`):** solo si el dueño quiere mantener
    como invariante estricta que `ha_client.py` jamás contenga ninguna ruta `/api/services/*`, aceptando gestionar
    un segundo secreto local (`webhook_id`, modo 600) y una automatización disparada por webhook que ejecute la
    misma lógica de relectura y push dentro de HA.
- **Modelo de amenaza corregido del token no administrador (`USER_POLICY`):**
  - En HA Core (`USER_POLICY = {CAT_ENTITIES: True}` [D]), un usuario no administrador **ya** tiene permiso para
    llamar servicios no administrativos (`POST /api/services/<domain>/<service>`), leer estados (`GET /api/states`,
    `GET /api/states/<entity_id>`) y **leer `GET /api/config`** (`APIConfigView` no lleva `@require_admin` [D]).
  - Por lo tanto, si un atacante roba el token no administrador, **sí podría**:
    - Leer `GET /api/config` (ubicación, unidades, componentes, versión) y el estado de las entidades;
    - Llamar servicios no administrativos: accionar luces, enchufes o scripts, enviar notificaciones arbitrarias vía
      `notify.*`, y **modificar ayudantes `input_*`** (por ejemplo, encender `input_boolean.asistente_control` o subir
      `input_number.asistente_tope`).
  - Lo que **no podría** hacer con ese token (rutas protegidas con `@require_admin` [D]): disparar eventos
    (`POST /api/events/*`), evaluar plantillas (`POST /api/template`), leer `error_log` (`GET /api/error_log`) ni
    ejecutar cambios administrativos.
  - Agregar `POST /api/services/script/turn_on` **no amplía los permisos del token en HA**, pero sí amplía la lista
    blanca de rutas de `ha_client.py` definida en §8.2 a tres rutas (aprobado por el dueño el 2026-12-10), y la barrera real
    sigue siendo que el token nunca salga del equipo (archivo modo 600, acceso solo por loopback).

---

## 7. Tabla comparativa de opciones

| Opción | Qué escucha el usuario | Complejidad | Dependencias | Riesgo | `development` + español |
|---|---|---|---|---|---|
| **Optimizar cadena** (pre-chequeo local condicionado a §5.1, modelo pequeño, caché `System prompt`, *thinking* off, `max_tokens`, prompt breve) | Respuesta directa y rápida en 1 turno (sin relleno) | Baja (config de HA + ajuste en `skill-voz` si se cumplen los 3 requisitos de §5.1) | Ninguna nueva | Muy bajo; no resuelve pedidos compuestos que igual pasen de 6,5 s | Sí [D] |
| **Progressive response (`VoicePlayer.Speak`)** | *«Un momento…»* a los ~3 s y luego la respuesta final si llega antes de ~6,5 s | Baja (1 `POST` paralelo a `/v1/directives`, tope 600 caracteres) | API de directivas de Alexa (usa el token del request) | Bajo; **no extiende** los 8 s | Sí [D] ([H] confirmar en vivo) |
| **Segundo plano + push único con desenlace real (Control)** | A los ~6,5 s: *«Lo dejé en marcha. Te aviso al teléfono cómo terminó.»* (aprobada 2026-12-10) y cierra; siempre 1 push final (texto con prefijo «Respuesta:» si no hubo entidades; si las hubo, estado actual releído y advertencia sin afirmar «Hecho.») | Media (tarea en fondo ~25 s con límites de concurrencia/cierre en `skill-voz` + `script.asistente_aviso` con relectura en HA) | App móvil de HA + 3.ª ruta fija en `ha_client.py` (aprobada 2026-12-10) | Bajo; evita fail-open y conserva §8.4 sin abrir `GET /api/states/<cualquiera>` ni depender de `alexa_devices` (riesgo residual si cae el proceso) | Sí [D] |
| **Dividir respuestas largas en turnos + reintento seguro (Chat)** | Resumen/extracto breve + *«¿Quieres que siga?»*; si igual vence 6,5 s: *«No alcancé a responder, pregúntame de nuevo.»* (frase `tiempo_agotado_chat`) | Muy baja (prompt del sistema + `conversation_id` ya existente) | Ninguna nueva | Muy bajo; repetir en Chat es seguro porque no ejecuta acciones | Sí [D][V] |
| **Salida fuera de banda por `alexa_devices`** | *«Lo estoy haciendo»* y luego el Echo habla solo segundos después | Media-alta (acopla `skill-voz`/HA con `alexa_devices` y mapa de entidades) | `alexa_devices` (API privada de Amazon + contraseña en HA) | Alto para el explícito: rompe independencia (§12, §15 R3) y hereda fallos `429`/`503` | Sí, pero no oficial [D] |
| **Alexa Reminders API** | Tono + *«Aquí tienes tu recordatorio: …»* repetido **2 veces** + push en app | Media (permiso en manifiesto + consentimiento + manejo de zonas horarias) | Reminders API + permiso del usuario | Medio-alto: UX intrusiva, **no permite crear recordatorios fuera de sesión [D]** (inviable tras responder a los 6,5 s) | [H] (sin tabla oficial de locales `es-*`) |
| **Proactive Events API** | Tono + anillo amarillo; el usuario debe preguntar *«¿qué notificaciones tengo?»* | Alta (manifiesto + LWA + opt-in en app) | Proactive Events API + LWA | **Descartada:** no admite texto libre (solo esquemas fijos de Amazon, varios solo `en-US`) | Sí, pero no sirve [D] |

---

## 8. Diseño aprobado para `skill-voz`

**Combinación recomendada:** (1) **optimización de la cadena** (§5) como palanca principal (modelo pequeño,
*thinking* apagado, `Caching strategy = System prompt` o `Full`, `max_tokens` acotado, pre-chequeo local en
Control **solo cuando se cumplan los tres requisitos obligatorios de §5.1**, y prompt breve con *«¿Quieres que
siga?»* para contenido largo), más (2) **respuesta progresiva opcional a los ~3 s** para llenar el silencio, más
(3) **respaldo a los ~6,5 s sin silencio fail-open**: en Control se deja la llamada única corriendo en segundo
plano (~25 s, cero reintentos, con límites de concurrencia y cierre ordenado) y **siempre** concluye con un único
aviso push al iPhone vía `script.asistente_aviso` (releyendo estados dentro de HA); en Chat se invita a preguntar de
nuevo.

### 8.1 Pedido rápido (ej. *«apaga la luz del living»* o pregunta corta)

- **0,0 s:** Llega `IntentRequest` a `skill-voz`. Verifica firma, `requestId` y tope (~5–30 ms con caché
  de certificado). Resuelve el agente (`control` si el Echo está autorizado y `asistente_control = on`; si no,
  `chat`).
- **0,05 s:**
  - Si es **Control** sin contexto conversacional abierto en el LLM **y** se cumplen los tres requisitos
    obligatorios de §5.1, intenta primero `conversation.home_assistant` (local). Para *«apaga la luz del living»*,
    HA ejecuta y responde en **<0,2 s** [H]. Solo cae al LLM si `response_type == "error"` y
    `data.code == "no_intent_match"`.
  - Si es **Chat**, no aplica el desvío local o el intento local devolvió `no_intent_match`, llama a
    `POST /api/conversation/process` con el agente LLM (con caché de prompt activa y *thinking* apagado); una
    respuesta breve llega en ~1,5–3,0 s [H].
- **<3,0 s:** HA responde antes del umbral de respuesta progresiva. **No** se llama a `VoicePlayer.Speak`.
  `skill-voz` devuelve el JSON a Alexa con `shouldEndSession: false` y guarda el `conversation_id`.
- **Resultado:** El usuario escucha la respuesta directa en un solo turno, sin mensajes intermedios.

### 8.2 Pedido lento o compuesto (ej. *«prende el aire a 16, dame el pronóstico y cántame una canción»*)

- **0,0 s:** Llega `IntentRequest`. Verifica firma y decide agente (`control` o `chat`). En Control, comprueba
  primero que ese Echo no tenga ya una tarea de fondo activa y que exista cupo de fondo (ver límites abajo). Si el
  pre-chequeo local está habilitado (§5.1), devuelve `response_type == "error"` con `data.code == "no_intent_match"`
  en <50 ms y pasa al agente LLM (nunca ante `failed_to_handle`, timeout ni error de red/HTTP). `skill-voz`
  inicia la llamada única a `POST /api/conversation/process` (en Control, desacoplada para poder continuar en
  segundo plano hasta ~25 s con **cero reintentos**).
- **~3,0 s:** La llamada a HA aún no termina. `skill-voz` dispara en paralelo (*fire-and-forget*, timeout
  1,5 s) un único `VoicePlayer.Speak` a `{apiEndpoint}/v1/directives` (≤600 caracteres [D]):
  *«Un momento, estoy en eso…»*.
  - Si HA termina entre 3,0 s y 6,5 s (gracias al prompt caching en las rondas de herramientas y a que el prompt
    pide respuestas breves): `skill-voz` devuelve la respuesta completa a Alexa dentro del plazo y, si queda
    contenido largo, pregunta *«¿Quieres que siga?»* (`shouldEndSession: false`).
- **~6,5 s (si HA aún no termina):**
  - **En Chat (sin acciones):** `skill-voz` devuelve *«No alcancé a responder, pregúntame de nuevo.»* (frase
    `tiempo_agotado_chat` en `skill/skill_voz/idiomas/es.py`; es seguro repetir porque Chat no ejecuta acciones).
  - **En Control (§8.4):** `skill-voz` **no cancela** la llamada a HA ni la reintenta. Devuelve
    **«Lo dejé en marcha. Te aviso al teléfono cómo terminó.»** *(aprobada por el dueño el 2026-12-10)* y cierra la
    sesión (`shouldEndSession: true`). En un pedido compuesto que supera 6,5 s, la parte de consulta (ej. el
    pronóstico) no se oye por Alexa, sino que llega en el aviso push al concluir.
- **Después de 6,5 s (solo Control):**
  - La única llamada a HA sigue corriendo en segundo plano hasta completar o vencer los ~25 s. No hay almacén
    de resultados por sesión ni ventana de seguimiento en Alexa.
  - **Al terminar, siempre se envía exactamente un push al iPhone** disparando `POST /api/services/script/turn_on`
    para `script.asistente_aviso` (ruta aprobada por el dueño el 2026-12-10), con el desenlace, `inicio`, los objetivos,
    los fallidos y el texto para que HA relea el estado actual con plantillas (sin abrir
    `GET /api/states/<cualquiera>` en `skill-voz`). **El push en segundo plano nunca dice *«Hecho.»*** porque HA
    solo devuelve `tool_results[-1]` y no indica el estado pedido; el camino en primer plano (cuando HA responde
    dentro del plazo de ~6,5 s) no cambia:
    - **Sin entidades devueltas ni modificadas durante la llamada (`desenlace: listo`):** si hay texto, el push lleva
      solo la respuesta acotada con prefijo **`Respuesta: `** (p. ej. el pronóstico); si no hay texto, envía
      *«No pude confirmar si se hizo; revisa antes de repetir.»*.
    - **Con al menos una entidad relevante (fallidos, objetivos devueltos o entidades detectadas por el escaneo;
      `desenlace: listo`):** cuando `inicio` es una marca de tiempo válida con zona horaria, `script.asistente_aviso`
      escanea además `states` en los 12 dominios accionables (`light`, `switch`, `fan`, `cover`, `climate`,
      `media_player`, `lock`, `valve`, `humidifier`, `water_heater`, `vacuum`, `input_boolean`) buscando entidades con
      `last_changed >= inicio` que HA no haya devuelto (p. ej. de herramientas previas en un pedido compuesto). Las
      entidades se listan en orden **fallidos** (primero, sin truncar por objetivos/extras), **objetivos devueltos** y
      **extras** hasta un tope total de 10 (mostrando `unavailable` como *no disponible* y `unknown` como
      *desconocido*). El push siempre usa el encabezado **«Lo mandé, pero no pude confirmarlo; revisa antes de
      repetir.»**, seguido de **`Estado ahora: …`** y, si hay texto, **`\nRespuesta: …`**.
    - **Timeout (~25 s) o error (HA/HTTP/red), con o sin entidades:** usa el encabezado **«No pude confirmar si se
      hizo; revisa antes de repetir.»** (solo el encabezado si no hay entidades ni texto), añadiendo
      **`Estado ahora: …`** solo si hay entidades relevantes (incluidas las detectadas por el escaneo) y
      **`\nRespuesta: …`** solo si hay texto.
    - **Límites residuales:** (a) un cambio no relacionado ocurrido dentro de la misma ventana en uno de los dominios
      accionables también aparece en «Estado ahora»; y (b) una herramienta anterior que falló sin cambiar `.state`,
      modificó solo atributos (p. ej. temperatura de un `climate` ya en `cool`) o tocó un dominio fuera de la lista no
      aparece en el escaneo, por lo que el push puede omitirla, pero **nunca** afirma éxito (*«Hecho.»*).
  - En todos los casos se registra el desenlace en el log sin texto (manteniendo la regla de privacidad de
    §8.5 [V]). **Riesgo residual:** si `skill-voz` muere o se reinicia entre los 6,5 s y el fin de la tarea
    (o si falla el push), no se envía ningún aviso aunque HA puede terminar igual la acción.
- **Límites de concurrencia, ciclo de vida y protección contra doble disparo en segundo plano:**
  En el código actual (`skill/skill_voz/server.py` [V]), `concurrency_sem` (`max_concurrent_requests`) se libera
  en cuanto retorna la respuesta HTTP (a los ~6,5 s), y `_on_cleanup` cierra `ha_session` de inmediato sin esperar
  tareas desacopladas. Para soportar la tarea de ~25 s de forma segura se requieren tres controles obligatorios:
  1. **Cupo máximo separado para tareas de fondo:** un límite propio (p. ej. `max_background_control_tasks = 2–4`,
     independiente de `concurrency_sem`) para que las llamadas desacopladas tras responder HTTP no crezcan sin
     cota. Si el cupo de fondo está lleno al llegar un nuevo pedido de Control, se rechaza **antes** de llamar a HA
     (estado *No ejecutada* de §8.4) sin abrir otra tarea.
  2. **Registro y drenado/cancelación ordenada en `_on_cleanup`:** guardar referencias fuertes a cada
     `asyncio.Task` de fondo en un conjunto (`bg_tasks`, con callback de limpieza al terminar). Al detener el
     servicio, `_on_cleanup` debe esperar una ventana breve y acotada (p. ej. 5–10 s) a que las tareas activas
     completen su push y luego cancelar las restantes esperando su cierre (`await asyncio.gather(...,
     return_exceptions=True)`) **antes** de cerrar `ha_session` (cancelar en el cliente no detiene a HA; si el
     proceso se detiene antes del push, aplica el riesgo residual indicado arriba).
  3. **Política frente a un segundo pedido de Control desde el mismo Echo:** registrar qué `device_id` tiene una
     tarea de fondo de Control activa. Mientras esa tarea siga corriendo (~25 s), cualquier segundo pedido de
     Control desde el mismo Echo se rechaza **antes** de llamar a HA (estado *No ejecutada* de §8.4, evitando
     doble disparo si el usuario repite por impaciencia) respondiendo *«Todavía está corriendo tu pedido anterior;
     espera el aviso al teléfono antes de repetir.»* (`shouldEndSession: true`). Pedidos desde otro Echo siguen
     permitidos dentro del cupo global de fondo, y Chat (sin acciones) no se bloquea.

---

## 9. Preguntas abiertas que requieren prueba en vivo (F4)

1. **Presupuesto real desde Chile:** Medir p50/p95 de extremo a extremo y de red para confirmar si
   `deadline_seconds = 6.5` deja margen suficiente antes del corte de ~8 s de Alexa o debe ajustarse a 6,0 s.
2. **`VoicePlayer.Speak` en etapa `development` y español:** Confirmar que `/v1/directives` acepta el
   `apiAccessToken` en desarrollo con `es-US`/`es-MX`, cuál es su latencia desde Chile y si el audio se corta
   limpiamente cuando la respuesta final llega justo después.
3. **Validación en vivo del aviso push en Control (`script.asistente_aviso`):**
   - *(Resuelto el 2026-12-10)* El dueño aprobó la frase hablada (*«Lo dejé en marcha. Te aviso al teléfono cómo
     terminó.»*) y la tercera ruta de la lista blanca de §8.2 (`POST /api/services/script/turn_on` exclusivamente
     para `script.asistente_aviso`).
   - Validar en vivo que `script.asistente_aviso` relee el estado actual con plantillas en HA (emitiendo solo
     `Respuesta: …` cuando no hay entidades ni cambios, o el encabezado conservador con `Estado ahora: …` y
     `Respuesta: …` cuando los hay, sin afirmar *«Hecho.»*), verificar el alcance real de los objetivos reportados
     considerando que `async_get_result_from_chat_log` solo devuelve `tool_results[-1]`, y medir el retraso real
     del push al iPhone.
4. **Pre-chequeo local y prompt caching:** Antes de habilitar el desvío local con `conversation.home_assistant`,
   verificar el cumplimiento de los tres requisitos obligatorios de §5.1 (inspección de `response_type`/`data.code`,
   ausencia de reglas de seguridad dependientes solo del prompt de Tsukumo Control, y necesidad de enviar
   `device_id` para órdenes sin área explícita), medir la reducción real de `ha_ms` y comparar
   `Caching strategy = System prompt` vs `Full` en pedidos compuestos con 2–3 llamadas a herramientas.
