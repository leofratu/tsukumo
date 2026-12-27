# Tsukumo (Android)

App que escucha la palabra de activación («Hey Jarvis», o la del modelo con que se compile), también
con la pantalla bloqueada, y, registrada en Core, abre una conversación de voz.

- **Queda en el dispositivo:** la detección de la palabra. Sin registro en Core, el audio del
  micrófono no se envía a ninguna parte (salvo al stub local de desarrollo, solo debug y apagado
  por defecto).
- **Sale al detectar la palabra:** el audio de la conversación, por WebRTC, al proveedor de voz que
  elige Core (Gemini u OpenAI). Ese audio no pasa por Core.
- **También sale audio anterior:** hasta 1,5 s previos a la detección (la palabra y lo dicho justo
  antes) y lo dicho mientras conecta.
- **A Core, con los dos proveedores:** la negociación de la sesión.
- **A Core, con Gemini:** las herramientas que pide el modelo, con sus argumentos (pueden repetir lo
  que dijiste). La app se las pide y Core las ejecuta; despedirse y «no es para mí» las resuelve la
  app, y la búsqueda web, si está activada, la hace Google.
- **A Core, con OpenAI:** la transcripción de lo que dices. Core la interpreta y ejecuta él la única
  herramienta, la de las luces.
- **Home Assistant:** quien habla con él es Core, no la app.
- **Debug guarda la transcripción, con Gemini:** lo dicho por ambos lados y las herramientas con sus
  resultados (últimas 30 conversaciones).
- **Debug guarda la transcripción, con OpenAI:** un archivo por conversación (últimas 30) con el
  motivo del cierre, sin lo dicho ni herramientas.
- **Debug guarda además:** el reporte de la última sesión, siempre; audio, solo si se marca en la
  pantalla («Grabar audio de depuración»).
- **Release:** no guarda transcripciones, reporte ni audio.

Más: «Registrar el dispositivo», «Conversación con Tsukumo Live» y la
[historia de decisiones](../docs/android-decisiones.md).

## Requisitos

- JDK 17, con `java` en el `PATH` o en `JAVA_HOME`.
- SDK de Android (basta con las command-line tools) con las licencias aceptadas:
  `sdkmanager --licenses` y
  `sdkmanager "platform-tools" "platforms;android-36"`. Gradle baja el resto (build-tools, NDK, CMake).
- La ruta del SDK, en `ANDROID_HOME` o en `android/local.properties` (ignorado por git):
  `sdk.dir=/ruta/al/sdk`.
- Un dispositivo `arm64-v8a` con Android 11 o superior.

Desde la raíz del repo, `scripts/check.sh app` compila y corre las pruebas JVM.

## Modelo de activación

Se elige al compilar y la app lleva uno solo. Desde `android/`:

```sh
# Por defecto: «Hey Jarvis» (wakewords/hey_jarvis, Apache-2.0)
./gradlew assembleDebug

# Otro modelo: la propiedad wakeModel indica su carpeta
./gradlew -PwakeModel=/ruta/a/mi_modelo assembleDebug
```

La propiedad antigua `jarvisWakeModel` se sigue aceptando con un aviso; si
llegan las dos, la compilación falla. Cada compilación imprime la carpeta y el
nombre del modelo que empaqueta.

La carpeta lleva:

- `assets/wakewords/<modelo>.tflite` y `<modelo>.json` (un solo manifiesto, el de
  microWakeWord v2), más su licencia o aviso. Todo `assets/` entra al APK.
- `res/values/wake_word_strings.xml` (inglés, idioma por defecto) y
  `res/values-es/wake_word_strings.xml` (español), con los textos que nombran
  la palabra (copia los de `wakewords/hey_jarvis`). La forma antigua
  (`res/values` en español y `res/values-en` en inglés) detiene la compilación
  y dice qué carpetas mover.

Si la ruta no existe o está incompleta, la compilación falla; no se usa el
modelo por defecto en su lugar. El corte y la ventana salen del manifiesto, y el
umbral ajustado en la app se guarda por modelo.

El mismo manifiesto puede incluir un bloque opcional de confirmación, por
ejemplo `"confirm": {"mel": "melspectrogram.tflite", "embedding":
"embedding_model.tflite", "classifier": "classifier_norm.tflite", "cutoff":
0.0092}`. La carpeta debe traer exactamente los `.tflite` que declara (el
principal y los del bloque); si falta uno o el corte no está entre 0 y 1, la
compilación falla diciendo cuál. Con el bloque, después del detector y antes de
avisar, la app puntúa los 2 s previos del anillo (mel de 32 bandas, ventanas de
76 cuadros cada 8, codificador y clasificador) y rechaza si el máximo queda por
debajo del corte, sin sonar ni abrir sesión; si no hay 2 s puntúa lo que haya y
acepta cuando no alcanza una ventana. Al cargar se puntúa una vez 2 s de
silencio; si lanza o no devuelve un valor finito, la carga falla como con el
modelo principal. Tras un rechazo se espera a que la probabilidad quede bajo el
umbral durante toda la ventana del detector o a que pase 1 s de audio, lo que
ocurra primero. Un fallo al puntuar acepta y se registra. Sin bloque la app se
comporta igual que antes.

Para que el modelo valga en todas las compilaciones, incluida `./cobertura.sh`,
se deja `wakeModel=/ruta/a/mi_modelo` (ruta absoluta) en
`~/.gradle/gradle.properties`. **Sin la propiedad sale una app que escucha
«Hey Jarvis».**

La prueba instrumentada `WakeWordWavTest` usa `androidTest/assets/<modelo>.wav`.

## Qué hace la app

- `WakeWordService`: servicio en primer plano de tipo `microphone` con
  notificación persistente, `AudioRecord` a 16 kHz mono PCM16 y un
  `PARTIAL_WAKE_LOCK` para seguir con la pantalla bloqueada.
- `AudioFramer` (Kotlin puro): parte el PCM en tramas de 10 ms / 160 muestras.
- `MicroFrontend` + `app/src/main/cpp`: frontend de audio de TFLite Micro
  (ventana 30 ms, paso 10 ms, 40 features mel, reducción de ruido y AGC),
  compilado con NDK/CMake vía JNI.
- `WakeWordModel`: intérprete LiteRT del `.tflite` (int8 → uint8), umbral y
  ventana deslizante. El acceso al intérprete pasa por una interfaz pequeña
  (`WakeWordInterpreter`) para poder probar en la JVM el stride del modelo, la
  cuantización y la contabilidad de muestras sin cargar LiteRT.
- `WakeWordDecision`: media de las últimas N probabilidades, con enfriamiento
  posterior para no disparar dos veces con una sola frase. El enfriamiento
  cuenta muestras de audio reales: cada inferencia cubre `stride × 160` muestras
  (480 con `hey_jarvis`), así que 2 s son 66–67 inferencias.
- `reset()` reinicia a la vez el framer, el frontend nativo (`FrontendReset`) y
  los tensores de estado del intérprete (`Interpreter.resetVariableTensors()`).
- Si `FrontendPopulateState` falla al construir el frontend, la excepción llega a
  Kotlin y el servicio publica una notificación y se detiene en vez de seguir con
  punteros nulos.
- Cualquier salida de `listenLoop` (parada, excepción o `AudioRecord.read`
  negativo) pasa por un único punto de limpieza: `running=false`, wake lock
  liberado, `AudioRecord` parado y liberado, motor y acuse cerrados una sola vez.
  Un error de audio además notifica y detiene el servicio.
- Las librerías nativas se compilan alineadas a páginas de 16 KB
  (`ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`), como exige Android 15+.
- `MainActivity`: contador de detecciones, botón de arranque/parada, ajuste de
  umbral (0,50–0,999), permisos de micrófono y notificaciones, el estado de
  asistente predeterminado y de la exención de batería, y botones que abren
  las pantallas del sistema para elegir el asistente y pedir la exención. La
  app no cambia esos ajustes sola. El servicio emite un broadcast de estado
  al arrancar y al parar, así que la pantalla deja de quedarse en «Arrancando…».
- Idioma: hay textos en inglés (`res/values`, idioma por defecto) y español
  (`res/values-es`), declarados en `res/xml/locales_config.xml`. Desde Android 13
  se puede elegir en los ajustes de idioma por aplicación; en Android 11 y 12
  manda el idioma del sistema.
- `AssistantVoiceInteractionService`: asistente digital mínimo. Si el sistema lo
  enlaza (Tsukumo es el predeterminado, también tras reiniciar y desbloquear)
  y la escucha quedó pedida, arranca `WakeWordService` desde ese contexto:
  es la exención de inicio en segundo plano del micrófono. La sesión del
  gesto es una pantalla local, sin red. El reconocimiento que exige el
  metadato rechaza la petición y no sale a la red.
- Cada detección escribe `WakeWord: detected score=…` en logcat
  (`adb logcat -s WakeWord`), incrementa el contador y suena un acuse de
  ~150 ms. El acuse es sonificación de asistente (`USAGE_ASSISTANT`), no una
  notificación: sigue el volumen de medios, así que con los medios en 0 no
  suena, y se oye con la pantalla apagada y las notificaciones silenciadas.
  Pide `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` durante el tono y un margen
  corto para el mezclador, y luego lo suelta, para que la música baje un
  momento y vuelva.
- Órdenes que piden confirmación: cada llamada a `dispositivo` posterior a la
  primera con la misma orden (aparato, acción y valor, comparados como en Core)
  dice a Core (`hubo_voz`) si llegó transcripción de la persona desde la
  anterior. Si la transcripción llega después de la llamada, Core vuelve a
  preguntar y ese texto cuenta para la siguiente. La cola de la transcripción de
  la orden original puede contar como respuesta: es una barrera adicional, no
  una garantía ni un seguro para puertas, y la app no sabe qué se dijo ni quién
  lo dijo.

## Registrar el dispositivo

La app pide tres valores de Core. Se escriben en la pantalla principal, en **Enrolamiento en Core**,
y se pulsa **Enrolar**:

| Campo | De dónde sale |
| --- | --- |
| URL de Core (`https://…:8443`) | La línea `url=` que Core imprime al arrancar: su `server.host` (la IP de la red local) y su puerto. Sin usuario, ruta ni query. |
| Anclaje `sha256/…` | La línea `pin=` del mismo arranque: SHA-256 en Base64 de la clave pública del certificado. La app solo acepta ese certificado, no las autoridades del sistema. |
| Token de dispositivo (64 hex) | La línea `token=` que imprime, una sola vez, `--enroll`. |

El token se crea en el equipo de Core, con el mismo directorio que `server.data_dir` en su
configuración (`--enroll` no la lee; con otro directorio la app recibe 401):

```sh
cd core
uv run python -m nucleo --enroll tablet --data <data_dir>
```

Cómo arrancar Core: [`core/README.md`](../core/README.md).

Antes de guardar, la app pide `GET /v1/health` sin token y
`GET /v1/live/events` con el token; los dos tienen que responder 200. Si algo
falla no escribe nada. El token se guarda cifrado con una clave de Android
Keystore.

El canal de eventos (`GET /v1/live/events`, SSE) se mantiene abierto mientras la
pantalla esté visible o el servicio de escucha en marcha. Si se corta, o pasan
45 s sin recibir nada, reconecta con esperas crecientes de 1 a 30 s. Un 401 da el
registro por revocado: deja de reintentar y hay que volver a enrolar.

El proveedor de voz lo dice Core. Cada vez que el canal conecta (al enrolar, al
empezar a escuchar o tras reiniciarse Core), Core manda por él un evento `voice`
y la app guarda `provider`, `dialect` e `idioma`; también los toma de la respuesta a
`POST /v1/live/session` (201, o 409 `provider_mismatch`). Sin `dialect` vale el
nombre del proveedor. Con un Core que no los informa queda lo guardado, o Gemini
si no hay nada. Con un dialecto que la app no conoce no se pide sesión y el error
lo dice.

De las mismas respuestas sale `idioma` (si falta, `es`). Decide las palabras de
llamado de la compuerta y las frases que la app le contesta al modelo: un archivo
por idioma en `webrtc/idioma/`, registrado en `IdiomaVoz.kt`. Uno que la app no
conoce usa `es` y queda en el registro. La pantalla sigue a Android.

## Pasar de la app vieja a Tsukumo

La app nueva usa el paquete `app.tsukumo.live` y la vieja
`com.pablojacobi.jarvislive`. Android las instala como dos apps aparte, así que
la nueva no hereda registro, preferencias, Keystore, notificaciones, rol de
asistente, idioma por aplicación, exención de batería, grabaciones ni
recordatorios locales. Por eso se instala al lado, se prueba y recién al final
se retira la vieja; no hay migración de datos dentro de la app.

Pasos, con la tablet conectada y el repo actualizado:

1. **Instalar la nueva al lado de la vieja.**
   ```sh
   cd android
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
   La vieja sigue instalada y sigue siendo la que responde si estaba escuchando.
   Si se salta este paso y se desinstala la vieja antes de configurar la nueva,
   el teléfono queda sin asistente hasta terminar la configuración.

2. **Detener la escucha de la vieja.** En la app vieja pulsa **Detener** (o
   **Detener** en su notificación persistente). Si el servicio no está en
   marcha pero el pedido de escucha quedó guardado, pulsa **No reanudar la
   escucha**. Comprueba que desapareció la notificación persistente de la vieja.
   Las dos no pueden escuchar a la vez: si la vieja conserva el micrófono, la
   nueva no arranca o pierde activaciones.

3. **Crear un registro nuevo en Core.**
   ```sh
   cd core
   uv run python -m nucleo --enroll tablet-nueva --data <data_dir>
   ```
   Anota el `token=` que imprime una sola vez. Usa la URL y el anclaje `pin=`
   del mismo Core (ver «Registrar el dispositivo» arriba), no el token de la
   vieja. Nombrar el registro distinto (`tablet-nueva` en vez del nombre viejo,
   por ejemplo `tablet`) permite revocar después solo el viejo. Si se salta,
   la nueva no se puede enrolar y no abre conversaciones ni recibe
   recordatorios de Core.

4. **Registrar la nueva y dar permisos.** Abre **Tsukumo**, concede micrófono y
   notificaciones, ve a **Enrolamiento en Core**, escribe URL, anclaje y el
   token nuevo, y pulsa **Enrolar**. Si se salta el permiso de micrófono, el
   servicio muestra el aviso de permiso y no escucha; sin notificaciones no se
   ve el aviso del servicio.

5. **Elegir el rol de asistente.** Pulsa **Elegir Tsukumo como asistente
   predeterminado** y confírmalo en la pantalla del sistema. La vieja pierde el
   rol. Si se salta, Android 14+ no puede reactivar la escucha desde segundo
   plano tras reiniciar y la vieja podría seguir figurando como asistente.

6. **Idioma por aplicación.** En Android 13+ abre Ajustes → Aplicaciones →
   Tsukumo → Idioma y elige el mismo idioma de la vieja; en Android 11 y 12
   manda el idioma del sistema. La app usa ese idioma para las palabras de
   llamado de la compuerta y para contestarle al modelo. Si se salta en un
   teléfono que no está en español, cambian las palabras de llamado y las
   respuestas de la app.

7. **Batería sin restricciones.** En Tsukumo pulsa **Permitir funcionamiento
   sin optimización de batería** y acepta. Si se salta, Android puede cortar la
   escucha en segundo plano con la pantalla bloqueada.

8. **Comprobar la nueva antes de tocar la vieja.** En Tsukumo pulsa **Empezar
   a escuchar** y verifica, en este orden:
   - aparece la notificación persistente de Tsukumo y no la de la vieja;
   - con la pantalla bloqueada, di la palabra de activación: el contador sube
     y `adb logcat -s WakeWord` muestra `detected score=…`;
   - el gesto de asistente abre la pantalla local de Tsukumo;
   - con Core disponible, una conversación y un recordatorio de prueba
     funcionan (el canal SSE queda conectado, sin 401);
   - el rol de asistente y la exención de batería aparecen concedidos en la
     pantalla de Tsukumo.
   Si se salta esta comprobación y se desinstala la vieja o se revoca su token,
   un fallo de la nueva deja el teléfono sin asistente y sin vuelta atrás
   inmediata.

9. **Retirar la vieja y revocar su registro en Core.**
   ```sh
   adb uninstall com.pablojacobi.jarvislive
   cd core
   uv run python -m nucleo --revoke tablet --data <data_dir>
   ```
   Usa el nombre viejo (`tablet` es el ejemplo de los pasos anteriores). El
   `--revoke` imprime `revoked=…` y Core deja de aceptar ese token en el acto.
   Si se salta la desinstalación, quedan dos asistentes y dos consumidores de
   Core; si se salta la revocación, el token de la vieja sigue válido hasta que
   se revoque.

### Volver atrás

- **Antes del paso 9:** detén la escucha de Tsukumo, abre la app vieja y pulsa
  **Empezar a escuchar**; vuelve a elegirla como asistente predeterminado.
  Conserva sus permisos, idioma, exención de batería, registro en Core y datos
  locales. El registro nuevo se puede revocar con
  `uv run python -m nucleo --revoke tablet-nueva --data <data_dir>`.
- **Después del paso 9:** la app vieja ya no está instalada y su token está
  revocado. Reinstala su APK, créale un registro con
  `uv run python -m nucleo --enroll tablet --data <data_dir>`, vuelve a
  escribir URL, anclaje y token, y repite permisos, rol, idioma y batería. En la
  app vieja se perdió lo que estaba solo en su paquete (preferencias, umbral,
  contador, grabaciones y recordatorios locales) al desinstalarla.

### Qué se pierde si se salta un paso

| Si se salta | Consecuencia |
| --- | --- |
| Instalar la nueva antes de desinstalar la vieja | El teléfono queda sin asistente hasta completar la configuración. |
| Detener la escucha de la vieja | Las dos apps compiten por el micrófono; una no arranca o no detecta la palabra. |
| Crear un token nuevo | La nueva no se enrola y recibe 401 en Core. |
| Permisos de micrófono y notificaciones | La nueva no escucha o no muestra el aviso del servicio. |
| Rol de asistente | Android 14+ bloquea el reinicio de escucha en segundo plano; la vieja puede seguir como asistente. |
| Idioma por aplicación | Cambian las palabras de llamado de la compuerta y las respuestas de la app. |
| Exención de batería | Android puede detener la escucha en segundo plano. |
| Comprobar antes de desinstalar y revocar | No hay asistente de respaldo ni token viejo válido para volver. |
| Desinstalar la vieja | Quedan dos apps y dos registros consumiendo Core. |
| Revocar el token viejo | El token viejo sigue válido en Core aunque la app ya no esté instalada. |

Los datos de la vieja no se copian a la nueva (paquete y Keystore distintos):
umbral, contador, pedido de escucha, grabaciones de depuración y recordatorios
locales de la nueva empiezan de cero; el registro de Core se crea de nuevo.

## Conversación con Tsukumo Live

El camino de una orden:

1. El servicio de wake word detecta la frase y la app abre la sesión.
2. La app la pide a Core (`POST /v1/live/session`). Core valida el token del
   dispositivo, reserva el peor costo y cambia el SDP por WebRTC.
3. La voz viaja por WebRTC entre el dispositivo y el proveedor. La clave del
   proveedor vive solo en Core.
4. Con Gemini, las llamadas a herramientas llegan por el canal de datos
   `events` y la app responde por él; las de la casa las ejecuta Core
   (`POST /v1/live/session/{id}/tool`, ver `core/README.md`).

El audio guardado en el anillo mientras conecta se entrega a **1,5 veces tiempo
real**, no en ráfaga: una ráfaga desborda el búfer de recepción y se pierde la
primera orden.

Cuánto dura depende del proveedor configurado en Core:

- Con `gemini`, la app renueva la sesión por tramos de `max_seconds`
  (`POST /v1/live/session/{id}/renew`), mientras Core lo autorice. Termina
  también por despedida (`terminar_conversacion`, que la app ejecuta sola) o tras
  unos 60 s sin actividad.
- Con `openai` no hay renovación: la sesión se corta a los `max_seconds`.

En los dos casos se puede cerrar antes desde la pantalla.

### Captura de audio para depuración (solo builds debug)

Las builds release no registran receptores ni reservan buffers de captura. En
debug, el servicio puede guardar audio en su directorio privado (`filesDir`)
para entrenar la palabra de activación, **solo si se marca «Grabar audio de
depuración»** en la pantalla principal (apagado por defecto, también al
actualizar la app). Desmarcado no se escribe audio por ninguna vía: ni clips de
detección, ni casi activaciones, ni volcados ni captura ambiente, y la captura
en curso se cierra. Desmarcarlo no borra nada (la poda de 14 días de las casi
activaciones sigue); **Borrar grabaciones** pide confirmación, detiene la
captura ambiente en curso y borra clips, volcados, capturas y sus temporales, sin
seguir carpetas que sean enlaces simbólicos. Las transcripciones y el reporte de sesión son texto y no
dependen de este interruptor.

- **Casi activaciones** (`files/near-misses/near-<epochMillis>-<score>.wav`):
  4 s cuando el puntaje llega a 0,50 sin activar; hasta 200 clips, 26 MB y 14
  días. Además requieren su propia casilla (marcada por defecto).
- **Activaciones rechazadas** (`files/near-misses/reject-<epochMillis>-<puntaje
  detector>-<puntaje confirmación>.wav`): los mismos 4 s y límites que las casi
  activaciones, solo cuando la confirmación rechaza.
- **Volcado** (`files/dump-<epochMillis>.wav`): los últimos 32 s al recibir
  `app.tsukumo.live.DUMP_AUDIO`; se conservan 5.

- **Clips de detección** (`files/detections/det-<epochMillis>-<score>.wav`):
  en cada detección guarda los ~3 s anteriores y ~1 s posterior, 16 kHz mono
  16 bits. Se conservan los 300 más recientes.
- **Captura ambiente** (`files/ambient/amb-<epochMillis>-<n>.wav`): al recibir
  `app.tsukumo.live.START_CAPTURE` (extra opcional `minutes`, por
  defecto 30, máximo 120) escribe el PCM del bucle de escucha en trozos de
  5 minutos. Se para sola al llegar al límite de minutos, al dejar de escuchar
  o con `app.tsukumo.live.STOP_CAPTURE`. En `files/ambient/` se
  mantienen como máximo 150 MB (se borran primero los trozos más antiguos).
  Los receptores están protegidos con `android.permission.DUMP`, igual que
  `DUMP_AUDIO`; el arranque, cada trozo y la parada se registran con la etiqueta
  `WakeWord`.

```sh
# Empezar 20 minutos de captura ambiente (sin extra: 30 minutos)
adb shell am broadcast -p app.tsukumo.live \
  -a app.tsukumo.live.START_CAPTURE --ei minutes 20
# Parar antes de tiempo
adb shell am broadcast -p app.tsukumo.live \
  -a app.tsukumo.live.STOP_CAPTURE
adb logcat -s WakeWord
# Descargar lo capturado a ./files/detections y ./files/ambient
adb exec-out run-as app.tsukumo.live tar c files/detections files/ambient | tar x
```

Este audio es la **voz de quien usa el dispositivo**: son datos privados y **nunca** se commitean
ni se suben al repositorio. Se quedan solo en el dispositivo hasta que se
descarguen para entrenar en local.

### Oferta WebRTC y pista de audio al detectar

`io.github.webrtc-sdk:android:150.7871.10` es ahora dependencia de la app real
(`implementation`), junto con `INTERNET`, `ACCESS_NETWORK_STATE` y
`MODIFY_AUDIO_SETTINGS` en `app/src/main/AndroidManifest.xml` (necesarios para
ICE/DTLS/SRTP, recolección de candidatos y enrutamiento `MODE_IN_COMMUNICATION`).
`usesCleartextTraffic="true"` queda restringido a `src/debug`
(nunca en `release`).

- **Implementado en `master`:** el APK va solo `arm64-v8a`, con `libjingle_peerconnection_so.so`.
- **Sin conexiones al arrancar:** `WakeWordService` no crea ningún
  `RTCPeerConnection` al iniciar la escucha. El disparo WebRTC
  contra el stub queda detrás de un ajuste de desarrollo en `MainActivity`
  **apagado por defecto** y deshabilitado en `release`.
- **En el instante de la palabra clave:** al activarlo en `debug` con una URL
  loopback o RFC1918 (`StubUrlPolicy`), `WakeWordLiveTrigger` abre un cursor a
  `-1500 ms` sobre el `PcmRingBuffer` real del detector y `LiveWebRtcSession`
  crea el `RTCPeerConnection` (transceiver de audio `sendrecv`, video `sendonly`
  en Station y canal `oai-events`), negocia SDP contra `android/spike-stub/server.mjs`,
  vacía el anillo con `HandoverFeeder` (`AudioBufferCallback` +
  `setAudioRecordEnabled`, pista remota deshabilitada durante el vaciado y 300 ms)
  y al terminar restaura el detector. Con Core enrolado el canal es `events`
  si el dialecto es gemini y `oai-events` si es openai. Si `provider` o
  `dialect` no coinciden, la sesión se cierra antes de aplicar el answer.

### Stub WebRTC local

El stub del Mac está en `android/spike-stub/` (Node + `werift`), soporta ofertas
Station (`m=audio`, `m=video sendonly`, canal `oai-events`) y por defecto escucha
solo en `127.0.0.1`. El nombre viene del experimento 1.5 de inyección PCM, ya
retirado.

```sh
# Arrancar el stub en la IP de la LAN (no en 0.0.0.0)
cd android/spike-stub && npm install && node server.mjs --host <IP_LAN_MAC>

# Borrar los WAV de la sala que el stub dejó en el Mac. No se commitean.
rm -rf recordings
```

## Compilar y probar

```sh
cd android
./gradlew assembleDebug test assembleDebugAndroidTest lintDebug
```

- APK debug: `android/app/build/outputs/apk/debug/app-debug.apk`.
- Tests unitarios JVM: `app/src/test/` (framing de audio, decisión de umbral,
  stride/cuantización/enfriamiento del modelo con un intérprete falso y
  coherencia de los especificadores de formato de `strings.xml`).
- Tests instrumentados (frontend nativo, WAV, WebRTC, Keystore, preferencias y
  notificaciones): `app/src/androidTest/`. Se compilan con
  `assembleDebugAndroidTest` y se ejecutan en la tablet con
  `ADB_SERIAL=<serial> ./cobertura.sh`, que instala solo la variante aislada
  `app.tsukumo.live.cobertura` y la desinstala al terminar. Toda
  prueba instrumentada corre solo sobre `.cobertura`: el corredor
  `CoberturaTestRunner` comprueba el paquete destino en `onCreate`, antes de
  cargar ninguna clase de prueba, y lanza un error si no termina en
  `.cobertura`, pidiendo correr con `./cobertura.sh`. Contra la app instalada
  (`app.tsukumo.live`) las pruebas pueden borrar el registro de Core,
  el reporte de la última sesión y las transcripciones, además de preferencias,
  Keystore o notificaciones.

  Para ejecutar a mano una clase, siempre sobre la variante `.cobertura`
  (nunca `connectedDebugAndroidTest`, que desinstala la app y borra el registro
  de Core, ni `am instrument` contra `app.tsukumo.live`):

  ```sh
  adb devices                       # debe listar la tablet
  cd android
  ./gradlew -Pcobertura assembleCobertura assembleCoberturaAndroidTest
  adb install -r app/build/outputs/apk/cobertura/app-cobertura.apk
  adb install -r app/build/outputs/apk/androidTest/cobertura/app-cobertura-androidTest.apk
  adb shell am instrument -w -e class app.tsukumo.live.WakeWordWavTest \
    app.tsukumo.live.cobertura.test/app.tsukumo.live.CoberturaTestRunner
  adb uninstall app.tsukumo.live.cobertura.test
  adb uninstall app.tsukumo.live.cobertura
  ```

  La variante `.cobertura` no detiene el `WakeWordService` de la app instalada;
  cualquier `am instrument` contra `app.tsukumo.live` sí detiene la
  escucha.

  El positivo del detector es el clip del modelo compilado: `hey_jarvis.wav`, o
  un clip sintético de «Oye Jarvis», con dos segundos de silencio delante. Ese
  clip no entró al entrenamiento, aunque su voz sí; el origen de los tres WAV
  está en `THIRD_PARTY_NOTICES.md`. `hey_jarvis.wav` es además el fixture del
  frontend (los features del primer cuadro están fijados en el test).
  `negative.wav` sigue siendo la frase negativa. En la
  JVM no se pueden ejecutar porque el frontend de audio es código nativo
  Android (NDK); por eso quedan como test instrumentado.

### Cobertura unida (JVM + tablet), variante aislada

La variante `cobertura` y su `sourceSet` se crean solo cuando se pasa
`-Pcobertura`; sin esa propiedad `testBuildType` sigue siendo `debug` y el
listado de tareas de `test` es el mismo que en `master`. El script
`android/cobertura.sh` corre las pruebas JVM de esa variante, instala la app y
el APK de test `.cobertura`, concede solo a ese paquete `RECORD_AUDIO` y
`POST_NOTIFICATIONS`, ejecuta cada clase con `am instrument -w -r` y cobertura
(plazo propio de 300 s configurable con `INSTRUMENT_TIMEOUT`, con mensaje
distinto si se corta por tiempo), baja cada `.ec` con `run-as` a un temporal
nuevo por intento validando su cabecera JaCoCo, une JVM y tablet en un reporte
JaCoCo (XML y HTML) y desinstala solo `.cobertura` y `.cobertura.test`. El
serial de adb se pasa por entorno:

```sh
ADB_SERIAL=<serial> ./cobertura.sh
```

El script exige que el XML unido tenga líneas totales y al menos una clase
cubierta solo en la tablet (`MicroFrontend`), imprime los totales de líneas y
ramas, lista las pruebas saltadas y falla si aparece un salto fuera de
`GeminiLiveChannelDeviceTest`, `CoreLiveSessionDeviceTest` o
`CallVolumeDeviceTest`. Si al salir queda
instalado alguno de los dos paquetes `.cobertura`, lo dice y sale con error sin
tapar un error anterior. Descubre todas las clases con `@Test` de cada archivo o
falla si un archivo tiene más de una. No toca la app instalada
(`app.tsukumo.live`). El corredor `CoberturaTestRunner` deja puesta la
marca `call_volume_applied_once` en `.cobertura` antes de cargar pruebas y
aborta si no puede guardarla o releerla, para que medir cobertura no suba el
volumen real de la tablet. Las pruebas de `GeminiLiveChannelDeviceTest` y
`CoreLiveSessionDeviceTest` se saltan si no se pasan los argumentos de un Core
real; las de tonos no reproducen audio en la tablet compartida.
`CallVolumeDeviceTest` cambia el volumen de verdad y solo corre si se pasa
`-e call_volume_device true`; sin ese argumento se salta.

## Firmar una versión release

El repo no configura firma: `app/build.gradle.kts` no declara `signingConfigs`,
así que `./gradlew assembleRelease` deja
`app/build/outputs/apk/release/app-release-unsigned.apk`, que Android no
instala. Se firma aparte, con un almacén de claves propio guardado fuera del
repo y con `apksigner`, de las build-tools del SDK. Desde `android/`:

```sh
keytool -genkeypair -keystore "$HOME/tsukumo-release.jks" -alias tsukumo \
  -keyalg RSA -keysize 4096 -validity 10000   # una sola vez
./gradlew assembleRelease
"$ANDROID_HOME"/build-tools/<versión>/apksigner sign \
  --ks "$HOME/tsukumo-release.jks" --ks-key-alias tsukumo --out app-release.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk
```

Conserva el almacén y sus claves: Android solo actualiza una app con la misma
firma. Debug y release comparten el paquete, así que pasar de una a otra exige
desinstalar, y eso borra el registro en Core.

## Prueba manual

```sh
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb logcat -s WakeWord
```

1. Abre **Tsukumo**, concede micrófono y notificaciones.
2. Pulsa **Elegir Tsukumo como asistente predeterminado** y confírmalo en la
   pantalla del sistema. La app no lo selecciona sola.
3. Pulsa **Permitir funcionamiento sin optimización de batería** y acepta.
4. Pulsa **Empezar a escuchar** (aparece la notificación persistente).
5. Bloquea la pantalla y di la palabra de activación 10 veces, con pausas de al menos dos
   segundos (el enfriamiento es de 2 s de audio).
6. Desbloquea, abre la app y lee el contador; en logcat deben aparecer 10 líneas
   `detected score=…`.
7. Con la pantalla bloqueada, el gesto de asistente abre una pantalla local
   «Tsukumo» sin red. Ciérrala con **Cerrar**.
8. Opcional: con la escucha pedida, reinicia, desbloquea una vez sin abrir la
   app y comprueba que la notificación de escucha vuelve. **Detener** borra la
   petición. Si el servicio no está en marcha pero la escucha quedó pedida,
   **No reanudar la escucha** también la borra: tras el siguiente reinicio no
   vuelve sola.

### Medir batería durante 1 hora

```sh
adb shell dumpsys batterystats --reset
# dejar el servicio escuchando con la pantalla bloqueada 1 h
adb shell dumpsys batterystats | grep -i app.tsukumo.live
```

También sirve Ajustes → Batería → Uso por app, o Battery Historian con un
bugreport. Comparar con la misma hora sin el servicio.

## Límites conocidos

- **Reinicio tras morir el proceso en Android 14+.** El servicio es de tipo
  `microphone`, y Android no permite crearlo desde segundo plano salvo
  exenciones. La exención que usa la app es ser el asistente digital: el
  sistema mantiene enlazado `AssistantVoiceInteractionService` y, si la escucha
  quedó pedida, ese servicio llama a `startForegroundService` al quedar listo
  (también tras reiniciar y desbloquear, sin abrir la actividad). Documentación:
  https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start#wiu-restrictions-exemptions
  («The service starts by an app which provides the `VoiceInteractionService`»).
  Si Tsukumo no es el asistente, un reinicio `START_STICKY` ocurre ya en
  segundo plano y `startForeground` puede lanzar
  `ForegroundServiceStartNotAllowedException`/`SecurityException`. La app lo
  captura, registra el error, publica una notificación normal («Tsukumo dejó de
  escuchar. Toca para volver a escuchar.») y se detiene; el usuario reactiva desde
  la actividad. No se arranca el micrófono desde `BOOT_COMPLETED`.
- Mientras la app esté en primer plano, Tsukumo sea el asistente enlazado, o
  el servicio ya esté en marcha, la escucha con la pantalla bloqueada sigue
  el camino de arriba. Sin el rol no se puede *crear* el servicio de
  micrófono desde segundo plano.
