# `skill-voz`

Servicio HTTP minimalista en Python para el modo explícito de Tsukumo («Alexa, abre Tsukumo»). Recibe las
solicitudes firmadas de una skill privada de Alexa (detrás de Tailscale Funnel en una sola ruta) y responde usando
los agentes de conversación de Home Assistant por loopback.

Solo usa dependencias presentes en la imagen oficial de Home Assistant: biblioteca estándar de Python (`tomllib`,
`asyncio`, etc.), `aiohttp` y `cryptography`.

## Qué hace

1. Escucha únicamente en `127.0.0.1:<port>` (con `keepalive_timeout=15 s`) y acepta una única ruta `POST` configurada
   cuyo último segmento debe ser un token no adivinable de al menos 22 caracteres de `[A-Za-z0-9_-]` (por ejemplo
   `/alexa/<token-aleatorio>`). Cualquier otra ruta o método HTTP recibe `404` antes de tocar el semáforo, la lectura
   del cuerpo o el verificador. Las solicitudes en vuelo están acotadas por un semáforo (`max_concurrent_requests`, 16
   por defecto; excedente responde `503` vacío). La lectura del cuerpo HTTP está acotada en tamaño (64 KiB por defecto
   → `413`) y en tiempo (máximo `2 s` o el plazo restante → `408`).
2. Antes de parsear el JSON, verifica cada solicitud según los requisitos de Amazon para skills alojadas como
   servicio web:
   - Rechazos baratos primero: presencia sin duplicados de `SignatureCertChainUrl` y `Signature-256`, validación y
     canonicalización de `SignatureCertChainUrl` (esquema `https`, host `s3.amazonaws.com`, puerto `443` si aparece,
     ruta ASCII normalizada bajo `/echo.api/`, sin query/fragment/params ni redirecciones), `Signature-256` en base64
     válido con longitud RSA plausible y cuerpo no vacío.
   - Descarga la cadena PEM usando una sesión HTTP separada de Home Assistant (`TCPConnector(limit=4, limit_per_host=4)`
     y `DummyCookieJar`), con timeout, límite de tamaño, caché en memoria con expiración, singleflight por URL, caché
     negativa de 60 s para fallos y tope estricto solo para descargas no cacheadas (`cert_fetch_rate_limit_per_minute`,
     10/min por defecto). Mantiene además un conjunto acotado (8) de URLs canónicas que ya validaron correctamente: al
     vencer su caché, esas URLs conocidas omiten el tope de descarga y nunca entran en caché negativa. Valida vigencia
     del certificado hoja, `KeyUsage.digital_signature` si está presente, SAN exacto `echo-api.amazon.com` y cadena
     completa hasta una CA raíz de confianza usando `cryptography.x509.verification`.
   - Verifica la cabecera `Signature-256` (RSA PKCS#1 v1.5 con SHA-256) sobre los **bytes crudos exactos** del
     cuerpo HTTP.
   - Verifica marca de tiempo dentro de `±150 s`, `applicationId` igual al `skill_id` configurado, `requestId` no
     repetido en los últimos 10 minutos (caché acotada en memoria) y el tope por minuto aplicado únicamente a solicitudes
     ya verificadas (`rate_limit_per_minute`, 30/min por defecto).
   - Cualquier fallo de verificación responde `400` con cuerpo vacío y registra únicamente el código de motivo.
3. Despacha la solicitud a Home Assistant:
   - `LaunchRequest`: saludo breve en español manteniendo la sesión abierta.
   - `AskIntent` (slot `query` de tipo catch-all `TEXTO`): elige el agente de forma determinista fuera
     del modelo. Durante la migración del modelo de Alexa también se acepta el nombre anterior `AskJarvisIntent`
     (ver «Migrar una instalación existente»). Usa `control_agent_id` **solo** si el `deviceId` del Echo está en la tabla `[devices]` y
     `GET /api/states/input_boolean.asistente_control` devuelve `on`; en cualquier otro caso (dispositivo desconocido,
     interruptor apagado o fallo de consulta) usa `chat_agent_id`.
   - Llama una sola vez a `POST {url}/api/conversation/process` con `text`, `language`, `agent_id` y
     `conversation_id`. La clave es el **Echo** (`deviceId` de Alexa) junto con el `agent_id`: así dos sesiones de
     Alexa distintas del mismo parlante, separadas por unos minutos, siguen la misma conversación. Si la solicitud no
     trae `deviceId`, la clave es el `sessionId` de Alexa. El `conversation_id` se descarta al vencer
     `context_ttl_seconds` (`300 s` por defecto, igual que el chat log interno de Home Assistant), al vencer
     `session_ttl_seconds` en el caso sin `deviceId`, al desacoplar una respuesta de Control
     (`shouldEndSession: true`) y al pedir Stop/Cancel. `SessionEndedRequest` no lo borra: el punto es que sobreviva
     al cierre de la sesión de Alexa.
   - Plazo total de `6,5 s` desde la recepción (Alexa corta cerca de `8 s`), con margen mínimo configurable antes de
     llamar a HA (`min_ha_timeout_seconds`, `1,0 s` por defecto). Si queda menos que ese margen antes de llamar a HA,
     omite la llamada en ambos caminos y responde *«No alcancé a responder, pregúntame de nuevo.»* (`deadline_before_ha`).
     Las respuestas `PlainText` se recortan por debajo de 8 000 caracteres. Nunca reintenta automáticamente:
     - **Chat:** en timeout responde *«No alcancé a responder, pregúntame de nuevo.»* (`shouldEndSession: false`); en
       otros fallos de HA responde un error cortés. Chat nunca queda bloqueado por tareas de fondo de Control.
     - **Control (respaldo de 8 s en `docs/alexa-8s.md` §8):** la llamada única a `/api/conversation/process`
       corre con timeout interno `background_timeout_seconds` (`25 s` por defecto) y cero reintentos:
       - Si responde antes del plazo de `6,5 s`, responde normalmente por voz (sin aviso push). Ante fallos antes del
         plazo en que HA pudo actuar (HTTP 5xx, respuesta inválida o corte tras conectar) responde *«No pude confirmar
         si se hizo. Revisa antes de repetir.»*; solo ante `401`/`403` o error de conexión responde el error genérico.
       - Si supera el plazo de `6,5 s` (o si el handler HTTP se cancela/falla tras iniciar la llamada a HA), la tarea
         queda desacoplada en segundo plano, responde *«Lo dejé en marcha. Te aviso al teléfono cómo terminó.»* con
         `shouldEndSession: true` (sin guardar `conversation_id`), y al concluir envía exactamente un aviso vía
         `POST /api/services/script/turn_on` para la entidad fija `script.asistente_aviso` (tercera ruta de la lista blanca
         de HA aprobada el 2026-12-10; `allow_redirects=False`, timeout `aviso_timeout_seconds`, cero reintentos) con el
         desenlace (`listo`, `error` o `timeout`), los objetivos/fallidos saneados (máximo 10 cada uno), el texto
         recortado a 500 caracteres (vacío en `error`/`timeout`) y la hora UTC de inicio. **Limitación conocida de HA:**
         en agentes LLM, HA solo devuelve los objetivos de la última herramienta de intent ejecutada
         (`tool_results[-1].original`).
       - **Guardia por objetivos fallidos:** si `response.data.failed` trae al menos una entidad, la skill no repite
         el texto de éxito del agente aunque su discurso diga «listo»: responde *«No pude confirmar si se hizo. Revisa
         antes de repetir.»*. En segundo plano el aviso ya es conservador: `script.asistente_aviso` nunca afirma éxito
         cuando recibe objetivos o fallidos. Es la única señal de fallo de servicio que HA expone en esta respuesta;
         el resultado interno de un script (por ejemplo `asistente_volumen` devolviendo `fallo`) no viaja en
         `data.failed`.
       - **Protección contra doble disparo y cupo:** mientras un Echo tiene una llamada de Control en vuelo (primer plano
         o segundo plano), un segundo pedido de Control desde el mismo Echo se rechaza antes de llamar a HA con
         *«Todavía está corriendo tu pedido anterior; espera el aviso al teléfono antes de repetir.»* (`shouldEndSession: true`).
         Si se alcanza `max_background_control_tasks` (1..4, independiente de `max_concurrent_requests`), un pedido de
         Control adicional se rechaza antes de llamar a HA con *«Ahora estoy con otros pedidos. Inténtalo en un momento.»*
         (`shouldEndSession: true`).
       - **Apagado y riesgo residual:** al detenerse el servicio, `_on_cleanup` drena hasta `background_drain_seconds`
         (`8 s` por defecto), luego cancela y espera las tareas restantes antes de cerrar las sesiones HTTP. Una tarea
         cancelada al apagar (o cuyo aviso push falla) no envía aviso al teléfono; la ausencia de aviso nunca significa
         «hecho».
     - **Pre-chequeo local opcional (`local_precheck`, `false` por defecto):** solo en Control y cuando la sesión no
       tiene `conversation_id` guardado, intenta primero `conversation.home_assistant` con timeout
       `local_precheck_timeout_seconds` (`1,0 s`). Solo cae al agente LLM cuando `response_type == "error"` y
       `data.code == "no_intent_match"`; ante cualquier otro error o timeout responde *«No pude confirmar si se hizo.
       Revisa antes de repetir.»* sin caer al LLM. Requisitos de `docs/alexa-8s.md` §5.1 que no se pueden verificar en
       código: **(b)** no activar `local_precheck` mientras existan entidades expuestas cuya seguridad o comportamiento
       dependa únicamente del prompt de Tsukumo Control (mover esa lógica a entidades/scripts en HA primero), y **(c)**
       `skill-voz` no envía `device_id` de HA a `/api/conversation/process` (solo conoce el `deviceId` de Alexa y el
       nombre de área en `[devices]`, no el UUID del registro de dispositivos de HA), por lo que órdenes locales sin área
       explícita pueden requerir nombrar la habitación.
     - **Respuesta progresiva opcional (`progressive_response`, `false` por defecto):** aplica a Chat y Control. Si la
       llamada a HA sigue corriendo a los `progressive_after_seconds` (`3,0 s`), dispara una sola vez (timeout `1,5 s`,
       sin bloquear HA, en una sesión HTTP separada sin cookies ni redirecciones) `VoicePlayer.Speak` (*«Un momento,
       estoy en eso.»*) a `{apiEndpoint}/v1/directives` únicamente cuando `apiEndpoint` coincide exactamente con uno de
       los tres endpoints oficiales de Amazon (`https://api.amazonalexa.com`, `https://api.eu.amazonalexa.com`,
       `https://api.fe.amazonalexa.com`). Los fallos se ignoran y el `apiAccessToken` nunca se registra en logs.
   - `AMAZON.StopIntent` / `AMAZON.CancelIntent`: despedida breve y cierra la sesión. `SessionEndedRequest` y
     cualquier tipo de solicitud no manejada: `200` con `{"version": "1.0", "response": {}}` y
     `Content-Type: application/json`, sin `outputSpeech` (un cuerpo vacío hace que el Echo diga «Hubo un problema con
     la respuesta de la skill»). `AMAZON.HelpIntent`: ayuda en una frase. `AMAZON.FallbackIntent`: pide reformular.
4. Privacidad y secretos:
   - El token de Home Assistant se lee desde un archivo externo y el servicio **se niega a iniciar** si el archivo
     tiene permisos para grupo u otros (`chmod 600` o `400`).
   - Los logs registran únicamente `request_id`, códigos de resultado, agente (`chat`/`control`/`none`), código HTTP
     y tiempos; **nunca** el texto del usuario, la respuesta ni el token. La excepción son los pedidos de YouTube en
     la tele, que registran `query`, `video`, `title` y `corrected_from` para poder revisar qué se abrió; la clave
     de API nunca se registra.
   - **Privacidad de la conversación por Echo:** durante `context_ttl_seconds` (`300 s` por defecto) cualquier persona
     que hable con el mismo Echo continúa la conversación anterior, aunque haya sido otra sesión de Alexa. Es el mismo
     lapso que Home Assistant conserva su chat log interno (constante `CONVERSATION_TIMEOUT` en
     `homeassistant/helpers/chat_session.py`, 5 minutos). Bajar el valor acorta esa ventana; subirlo no sirve de mucho
     porque HA descarta antes su propio historial.

## Crear la skill en Alexa

Necesitas una cuenta de Amazon Developer. Todo se hace en la consola de
[Alexa Developer](https://developer.amazon.com/alexa/console/ask).

El Echo tiene que estar registrado con el mismo correo de tu cuenta de Amazon Developer, y en uno de los idiomas de
la skill ([probar en un aparato](https://developer.amazon.com/en-US/docs/alexa/test/test-your-skill-overview.html)).

1. Crea la skill. La consola pide el nombre y el idioma principal, el tipo de experiencia (**Other** si ninguno
   calza), el modelo **Custom**, el alojamiento **Provision your own** y una plantilla: elige la que parta de cero
   ([crear una skill](https://developer.amazon.com/en-US/docs/alexa/devconsole/create-a-skill-and-choose-the-interaction-model.html)).
2. Usa los idiomas `es-MX` y `es-US`: uno como principal y el otro agregado.
3. Copia el ID de la skill desde la lista de skills (**Copy Skill ID**). Va en `[alexa] skill_id`.
4. Completa la [configuración](#configuración), arranca el servicio y publica su ruta por HTTPS.
5. En la página **Build**, sección **Endpoint**, elige HTTPS y pega la URL completa, con la ruta secreta.
6. Ahí mismo elige el tipo de certificado. Con Tailscale Funnel es
   **My development endpoint has a certificate from a trusted certificate authority**
   ([servicio web propio](https://developer.amazon.com/en-US/docs/alexa/custom-skills/host-a-custom-skill-as-a-web-service.html)).
7. Carga el [modelo de interacción](#modelo-de-interacción-catch-all) en los dos idiomas y constrúyelo.
8. En la página **Test**, activa la prueba en la etapa **Development**
   ([probar la skill](https://developer.amazon.com/en-US/docs/alexa/devconsole/test-your-skill.html)).
   No hace falta publicarla.

## Configuración

Copia `config.example.toml`, genera un segmento aleatorio para `server.path` y reemplaza el placeholder
`/alexa/<PEGAR_TOKEN_GENERADO>` (el servicio se niega a iniciar si el placeholder no fue reemplazado o si el último
segmento tiene menos de 22 caracteres de `[A-Za-z0-9_-]`):

```sh
cp skill/config.example.toml /ruta/privada/config.toml
python3 -c 'import secrets; print(secrets.token_urlsafe(24))'
printf '%s\n' 'TOKEN_NO_ADMIN_DE_HA' > /ruta/privada/ha_token
chmod 600 /ruta/privada/ha_token
```

En la copia, cambia además `token_file` a la ruta de ese archivo (`"/ruta/privada/ha_token"`). El valor
de ejemplo, `/run/secrets/ha_token`, es para el contenedor de más abajo.

La misma ruta se configura en Tailscale Funnel y en el endpoint de la consola de Amazon Developer, y **no debe
compartirse** (actúa como secreto de ruta para descartar tráfico no autorizado con `404`).

La ruta del archivo TOML se puede pasar por argumento `--config` o mediante la variable de entorno
`SKILL_CONFIG`. Durante una versión se sigue aceptando `JARVIS_SKILL_CONFIG`; si las dos están definidas con
valores distintos, el servicio no arranca y pide quitar la vieja.

Campos principales:

- `[server]`: `port`, `path`, `max_body_bytes`.
- `[alexa]`: `skill_id`, `intent_name`, `slot_name`, `timestamp_tolerance_seconds`.
- `[home_assistant]`: `url`, `token_file`, `chat_agent_id`, `control_agent_id`, `control_flag_entity`, `language`.
- `[limits]`: `deadline_seconds`, `min_ha_timeout_seconds`, `max_concurrent_requests`, `rate_limit_per_minute`,
  `cert_fetch_rate_limit_per_minute`, `cert_negative_cache_ttl_seconds`, `dedup_ttl_seconds`, `dedup_max_entries`,
  `session_ttl_seconds`, `session_max_entries`, `context_ttl_seconds`, `cert_fetch_timeout_seconds`,
  `cert_max_bytes`, `cert_cache_ttl_seconds`, `background_timeout_seconds`, `max_background_control_tasks`,
  `background_drain_seconds`, `aviso_timeout_seconds`, `local_precheck`, `local_precheck_timeout_seconds`,
  `progressive_response`, `progressive_after_seconds`.
- `[devices]`: tabla `deviceId = "area"` con los Echo autorizados para Control.
- `[youtube_tv]`: `enabled`, `tv_entity_id`, `sound_output`, `api_key_file`, y opcionalmente
  `speaker_entity_id`, `speaker_bt_source`, `min_volume`, `favorites`, `profile_wait` y la tabla
  `[youtube_tv.speakers.<área>]`. Apagado por defecto; ver «Cómo activar YouTube en la tele».

`home_assistant.language` elige también las frases de la skill (`skill_voz/idiomas/`): `es` si falta, y `es-CL` o
parecidos usan `es`. Un idioma sin textos no arranca. Para sumar uno: su archivo en `idiomas/`, una línea en
`IDIOMAS` y las frases de YouTube en `IDIOMAS_YOUTUBE`.

### Cómo activar YouTube en la tele

Con `enabled = true`, una orden de Control que nombre YouTube o un video («pon norte estelar en youtube»,
«pon en la tele un video de trivun», «busca X en youtube») busca el video en la YouTube Data API (solo id y
título) y le pide a Home Assistant que ejecute `script.asistente_tele_youtube` con el televisor, el id y, si
está configurado, el altavoz. El script enciende el televisor, abre la app oficial de YouTube, conecta el
Echo por Bluetooth y cambia la salida de sonido. Solo se abre la app oficial: la skill no descarga ni extrae
audio. Hace falta la integración `webostv` y, si un Echo va a recibir el sonido, la integración **Alexa
Media Player** en Home Assistant (publica el Echo como `media_player` y sus fuentes Bluetooth en
`source_list`). No hay afiliación con YouTube ni con LG; cada persona acepta sus términos.

Con la misma sección activa, las frases «vuelve el sonido a la tele», «que suene en la tele» y «desconecta
el parlante» se resuelven sin pasar por el modelo, como YouTube: la skill llama a
`script.asistente_tele_sonido` con el televisor y el parlante del área del Echo que habló (o el respaldo
`speaker_entity_id`). El script devuelve la salida a `tv_speaker` y desconecta ese parlante del Bluetooth;
no enciende una tele apagada.

También se resuelven sin el modelo las órdenes de conectar un parlante con nombre, usando las áreas y los
`names` opcionales de `[youtube_tv.speakers.<área>]`:

- «conecta la tele al alexa del terraza»: solo conecta; llama a `script.asistente_tele_conectar` sin abrir YouTube.
- «conecta la tele al alexa del living y reproduce norte estelar en youtube» y
  «reproduce norte estelar en youtube en el alexa del living»: reproduce en ese parlante, no en el Echo que habló.
- «conecta la tele al alexa del living y pon despacito en youtube»: tras conectar, «y reproduce/toca» se entiende
  como pedido de YouTube aunque no diga «en youtube»; «y pon/pone» solo si dice «en youtube» o nombra un video, para
  no quedarse con órdenes de aire, volumen o luces como «y pon el aire en 22».
- «quiero que conectes la tele al alexa del quincho», con o sin continuación de reproducción; «conecta la tele al
  echo del quincho», «conecta la tele con el alexa del living», «conecta el alexa del quincho a la tele» y «conecta
  el alexa del quincho a la tele (y reproduce X en youtube)»: las mismas variantes con o sin reproducción.
  «conecta la tele al quincho», sin la palabra alexa/echo/parlante, solo se resuelve si «quincho» calza con un
  parlante configurado; si no calza, la frase sigue como antes, para el modelo.
- «reproduce norte estelar en youtube»: sin nombrar parlante, suena en el Echo del área que habló, como antes.

Se aceptan variantes de lo que transcribe Alexa (`tele`, `tv`, `televisor`; `alexa`, `echo`, `eco`, `parlante`;
`del`, `de la`, `en`, `con`). El nombre del parlante solo se separa cuando la frase lo pide con claridad, así que un
título que incluya esas palabras sigue siendo título, y un nombre configurado que contenga « y » se conserva
completo. Si el parlante nombrado no está configurado, la skill lo dice, menciona los disponibles y no reproduce en
otro. La llamada a HA es la de `script.turn_on`, que vuelve en cuanto el script arranca: la conexión no bloquea la
respuesta de Alexa (tope de 8 s). Si la frase no es una de
estas órdenes, sigue el camino de Control o Chat de siempre.

Pasos manuales, una sola vez:

1. **Crear la clave de YouTube Data API:** en Google Cloud Console, habilita «YouTube Data API v3» y genera
   una clave de API restringida a esa API. La skill solo usa `search.list`; no hace falta OAuth.
2. **Guardar la clave:** déjala en un archivo fuera del repositorio, por ejemplo `/run/secrets/youtube_api_key`,
   con `chmod 600`. La skill rechaza archivos accesibles por grupo u otros y nunca escribe la clave en el log.
3. **Emparejar cada Echo con la tele por Bluetooth:** en el menú de sonido del televisor, activa la salida
   Bluetooth y empareja el Echo que va a recibir el audio. Se hace una vez por Echo (por ejemplo, el del
   living y el del dormitorio se emparejan cada uno); después el televisor le manda el audio a ese Echo.
4. **Completar `config.toml`:**

   ```toml
   [youtube_tv]
   enabled = true
   tv_entity_id = "media_player.tv_sala"
   sound_output = "bt_soundbar"
   # Opcional: uno de estos Echo se conecta solo a la tele por Bluetooth.
   speaker_entity_id = "media_player.echo_sala"
   speaker_bt_source = "TV Sala[Audio]"
   min_volume = 0.2
   # Opcional: títulos parecidos se corrigen a estos (sesga el reconocimiento).
   favorites = ["Trivun", "Norte Estelar", "Planeta Azul", "Planeta Azul Z"]
   api_key_file = "/run/secrets/youtube_api_key"
   # Opcional: por área de [devices], el Echo que habla recibe el sonido.
   [youtube_tv.speakers.sala]
   entity_id = "media_player.echo_sala"
   bt_source = "TV Sala[Audio]"
   # Opcional: otros nombres para pedir ese parlante por voz.
   names = ["terraza", "comedor"]
   ```

   `speaker_entity_id` y `speaker_bt_source` son el `media_player` del Echo y el nombre exacto de su fuente
   Bluetooth, tal como aparece en `source_list`; van juntos o ninguno, y son el respaldo para áreas sin fila
   propia. `min_volume` (0 a 1, por defecto 0.2) solo sube el volumen del televisor en la salida nueva.
   `sound_output` debe ser una salida de webOS conocida (`bt_soundbar`, `tv_speaker`, `external_speaker`,
   `external_optical`, `external_arc`, `lineout`, `headphone`, `tv_external_speaker`,
   `tv_speaker_headphone`). `favorites` es una lista opcional de hasta 200 títulos de 1 a 60 caracteres.

   `[youtube_tv.speakers.<área>]` usa nombres de área de `[devices]`; `names` es opcional, de hasta 20 textos
   de 1 a 40 caracteres con al menos una letra o dígito, y no puede repetir el nombre de otro parlante. Si el
   Echo que habla tiene fila, se usa su `entity_id` y `bt_source`; si no, el par
   `speaker_entity_id`/`speaker_bt_source`; si tampoco existe, se omiten `altavoz` y `altavoz_fuente` y el
   script se comporta como antes. Un área que no está en `[devices]`, una fila con uno solo de los dos campos
   o una entidad que no sea `media_player.<algo>` dan un error de configuración al arrancar. `profile_wait`
   (entero de 0 a 20) es opcional y se envía como `espera_perfil`; ausente, no se envía (el script por defecto
   no pulsa nada). Si se activa, el script pulsa ENTER a ciegas para elegir el perfil resaltado.

5. **Probar:** «Tsukumo, pon norte estelar en youtube». Para devolver el sonido, «Tsukumo, vuelve el sonido a
   la tele» o «Tsukumo, desconecta el parlante». Para elegir el parlante: «conecta la tele al alexa del
   terraza» (solo conecta) o «conecta la tele al alexa del living y reproduce norte estelar en youtube».
   Al salir de YouTube en la tele, Home Assistant espera unos segundos y devuelve el sonido solo. Sin
   `enabled = true` (o sin la sección) todo sigue como antes: la clave ni se lee y la frase la responde el
   agente Control. El servicio debe arrancarse de nuevo para leer la configuración.

### Sumar otro Echo

1. Invoca la skill desde el Echo nuevo y agrega su `deviceId` con un área bajo `[devices]` (ver «Agregar un
   Echo»). Si el área ya existe, el Echo usa la fila de `[youtube_tv.speakers.<área>]` si la hay.
2. Empareja ese Echo con la tele por Bluetooth una sola vez, en el menú de sonido del televisor; anota el
   nombre de la fuente tal como aparece en la lista del Echo.
3. Si el área es nueva o el Echo es distinto de los ya configurados, agrega su fila:

   ```toml
   [youtube_tv.speakers.dormitorio]
   entity_id = "media_player.echo_dormitorio"
   bt_source = "TV Sala[Audio]"
   ```

4. Reinicia el contenedor y prueba desde ese Echo: el sonido debe salir en él.

## Agregar un Echo

1. Invoca la skill desde el Echo nuevo (por ejemplo, «Tsukumo»).
2. En el host, lee el `deviceId` que quedó registrado:

   ```sh
   docker logs jarvis-skill | grep unknown_device
   ```

   Cada `deviceId` desconocido se registra una sola vez por proceso, sin el texto de la consulta ni tokens. La memoria de ids vistos se acota a 64: si aparecen más, el más viejo se olvida y vuelve a registrarse.
3. Agrega la línea con el área bajo `[devices]` en el `config.toml` del host:

   ```toml
   [devices]
   "<deviceId>" = "<área>"
   ```

4. Reinicia el contenedor para que tome la configuración:

   ```sh
   docker restart jarvis-skill
   ```

## Modelo de interacción (catch-all)

El modelo listo para importar está en `skill/interaction-model.es-US.json` (nombre de invocación: `tsukumo`) y
es el mismo para los dos locales de la skill, `es-MX` y `es-US` (el segundo se clonó desde el primero). Ambos usan
`AskIntent` con el slot catch-all `TEXTO` (119 valores de ejemplo) y conservan las frases portadoras
antiguas (`dime {query}`, `oye {query}`, etc.). La frase que activa el asistente en el resto del producto sigue
siendo «Oye Jarvis» hasta que haya otro detector; aquí cambian la invocación con que se abre la skill en Alexa y
los nombres internos del intent y del tipo.

Se usa un slot catch-all en vez de `AMAZON.SearchQuery` con frases portadoras porque esas frases recortaban palabras:
si el usuario decía «enciende la luz del living», Alexa podía entregar solo «la luz del living» y el verbo se perdía.
Con `TEXTO` el enunciado completo llega en `query`.

Los valores de ejemplo dejan fuera a propósito «sí», «no», «gracias», «nada más» y «eso es todo» para que el
catch-all no se trague esas respuestas cortas de cierre como si fueran una consulta a Tsukumo. No son palabras de
`AMAZON.StopIntent` / `AMAZON.CancelIntent` (esas son «para», «detente», «cancela», …); simplemente no se incluyen
como valores de ejemplo.

Para aplicar el mismo archivo a cada locale, instala ASK CLI (pide Node.js) y autentícalo con tu cuenta de Amazon
Developer ([guía oficial](https://developer.amazon.com/en-US/docs/alexa/smapi/quick-start-alexa-skills-kit-command-line-interface.html)):

```sh
npm install -g ask-cli
ask configure
```

Después, desde la raíz del repositorio (el `skillId` no se guarda en él):

```sh
ask smapi set-interaction-model --skill-id <SKILL_ID> --stage development --locale es-MX \
  --interaction-model file:skill/interaction-model.es-US.json
ask smapi set-interaction-model --skill-id <SKILL_ID> --stage development --locale es-US \
  --interaction-model file:skill/interaction-model.es-US.json
```

El nombre de invocación `tsukumo` funciona solo porque la skill permanece en desarrollo: los nombres de una sola
palabra no se permiten para publicar. El modelo vivo se aplica con `ask smapi set-interaction-model` a los locales
`es-US` y `es-MX`. **Nadie ha comprobado todavía que Alexa entienda «Tsukumo» al hablar**; por eso las pruebas en
el simulador y en un Echo real son parte de la migración y existe la vuelta atrás de abajo.

### Migrar una instalación existente

El modelo se publica a mano en la consola de Alexa y el servidor se despliega aparte: no cambian en el mismo
instante. El servidor nuevo acepta durante la migración los dos nombres de intent (ver
`_ALEXA_MIGRATION_INTENT_NAMES` en `skill/skill_voz/server.py`) y quita del texto capturado tanto la invocación
vieja como la nueva y las formas en que un reconocedor en español puede escribirla (`jarvis`, `tsukumo`, `sukumo`,
`su kumo`, `tsucumo`, `zukumo`).

Orden y pasos exactos, partiendo de una instalación con el modelo anterior (`jarvis` y `AskJarvisIntent`):

1. **Desplegar primero el servidor nuevo**, sin tocar todavía la consola de Alexa ni `intent_name` en
   `config.toml` (déjalo como está, por ejemplo `AskJarvisIntent`). Comprueba que el servicio arranca y que el
   modelo viejo sigue respondiendo («Alexa, abre Jarvis» o «dile a Jarvis que…»). **Si lo saltas** y publicas antes
   el modelo nuevo, el servidor viejo solo espera `AskJarvisIntent`: todas las peticiones del intent nuevo reciben
   «No te entendí bien. ¿Me lo puedes repetir de otra forma?» y la skill queda inservible, también para Control,
   hasta desplegar el servidor.
2. **Guardar el modelo actual** de los dos locales (`es-US` y `es-MX`) desde el **JSON Editor** de la consola, o
   copiar la versión anterior del archivo del repositorio: es la copia para volver atrás. **Si lo saltas**, tendrás
   que reconstruir el modelo anterior a mano (invocación `jarvis`, muestra `jarvis {query}`, valores
   `dile a jarvis que…`, intent `AskJarvisIntent` y tipo de slot `JARVIS_TEXTO`).
3. **Pegar el modelo nuevo en la consola**: abre la skill en Alexa Developer Console, **Build** → **JSON Editor**,
   en cada locale (`es-US` y `es-MX`) reemplaza todo el JSON por el contenido de
   `skill/interaction-model.es-US.json`, guarda y pulsa **Build**. Equivale a los dos comandos `ask smapi
   set-interaction-model` de arriba; según la [documentación oficial de
   SMAPI](https://developer.amazon.com/en-US/docs/alexa/smapi/interaction-model-operations.html), ese comando ya
   inicia la compilación del modelo al actualizarlo, así que no hace falta un **Build** aparte. **Si te saltas un
   locale**, ese idioma sigue con la invocación `jarvis` y `AskJarvisIntent`: el servidor lo atiende, pero la
   migración queda a medias y ese Echo no responde a «Tsukumo». **Si te saltas el guardado o el Build**, la consola
   sigue con el modelo anterior y no cambia nada en el simulador ni en los Echos.
4. **Probar en el simulador**: en la pestaña **Test**, activa la etapa **Development**. Escribe «abre tsukumo» y
   comprueba que responde el saludo de `LaunchRequest` («Hola, dime en qué te puedo ayudar.»). Después prueba una
   frase de `AskIntent`, por ejemplo «dime qué hora es» o «dile a tsukumo que ponga un video de trigun en la tele»,
   y comprueba que llega a Chat/Control y no al mensaje de no entendido. El `deviceId` del simulador normalmente no
   está en `[devices]`, así que la frase de YouTube va a Chat y no abre YouTube; para probar YouTube usa un Echo
   real o un dispositivo configurado. Si probaste los locales por separado, repite la prueba en el otro locale.
   **Nadie ha comprobado todavía que Alexa entienda «Tsukumo» hablado**: el simulador escribe lo que tecleas y no
   prueba el reconocimiento de voz; confírmalo en un Echo real con «Alexa, abre Tsukumo» y una orden. **Si te
   saltas la prueba en un Echo**, no sabrás si Alexa transcribe la invocación como `sukumo`, `su kumo`, `tsucumo` o
   `zukumo`; esas variantes se limpian cuando ya llegaron al servidor, pero no sirven si Alexa no abre la skill.
5. **Cerrar la migración cuando Alexa ya entiende «Tsukumo»**: solo entonces cambia `intent_name` en `config.toml`
   a `AskIntent` (o quítalo para usar el valor por defecto) y reinicia el servicio. Si lo dejas en
   `AskJarvisIntent`, seguirá funcionando por el alias temporal, pero tendrás que cambiarlo cuando se borre ese
   bloque.
6. **Volver atrás si Alexa no entiende la palabra**: en el mismo **JSON Editor** de los dos locales pega la copia
   guardada en el paso 2 (o el modelo de la versión anterior del repositorio), guarda y pulsa **Build**. No hace
   falta revertir el servidor: durante la migración acepta `AskJarvisIntent` y `AskIntent`, y limpia las dos
   invocaciones. Si además vuelves al servidor anterior, restaura primero el modelo viejo en los dos locales y deja
   `intent_name` en `AskJarvisIntent` (o quítalo, porque es su valor por defecto) antes de desplegarlo; el servidor
   anterior no acepta `AskIntent`. No se pierde estado.

## Cómo correr localmente

Desde `skill/` usando `uv`:

```sh
cd skill
SKILL_CONFIG=/ruta/privada/config.toml uv run python -m skill_voz
```

O pasando `--config`:

```sh
uv run python -m skill_voz --config /ruta/privada/config.toml --log-level INFO
```

## Cómo correr las pruebas

Las pruebas corren completamente sin conexión (CA de prueba en memoria, fetcher falso y Home Assistant simulado con
`aiohttp`) e incluyen verificación cruzada contra `ask-sdk-webservice-support` como dependencia solo de desarrollo:

```sh
cd skill
uv run pytest --cov=skill_voz --cov-report=term-missing
```

Desde la raíz del repo, `scripts/check.sh skill` corre lo mismo.

## Cómo correrlo desde la imagen de Home Assistant (`--network host`)

En producción (o en la PoC), el servicio puede correr reutilizando exactamente la misma imagen de Home Assistant ya
descargada (0 bytes adicionales en disco), montando el código, la configuración y el token en solo lectura:

```sh
docker run -d \
  --name jarvis-skill \
  --restart unless-stopped \
  --network host \
  --read-only \
  -v /ruta/a/jarvis/skill:/app:ro \
  -v /ruta/privada/config.toml:/run/config/config.toml:ro \
  -v /ruta/privada/ha_token:/run/secrets/ha_token:ro \
  -e PYTHONPATH=/app \
  -e SKILL_CONFIG=/run/config/config.toml \
  --entrypoint python3 \
  ghcr.io/home-assistant/home-assistant:2026.12.1 \
  -m skill_voz
```

Asegúrate de que `/ruta/privada/ha_token` tenga modo `0600` (o `0400`) y pertenezca al mismo UID con que corre el
contenedor. Luego Tailscale Funnel publica únicamente ese prefijo de ruta (nunca Home Assistant):

```sh
# Ejemplo ilustrativo (usa la misma ruta generada en config.toml y el puerto configurado):
tailscale funnel --bg --set-path=/alexa/<PEGAR_TOKEN_GENERADO> http://127.0.0.1:8765/alexa/<PEGAR_TOKEN_GENERADO>
```

URL del endpoint HTTPS en la consola de Alexa (la misma ruta secreta; no debe compartirse):
`https://example.ts.net/alexa/<PEGAR_TOKEN_GENERADO>`.
