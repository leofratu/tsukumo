# Tele

Televisor `media_player` manejado con los scripts del módulo [`ha/modulos/tele`](../../ha/modulos/tele/README.md) y `asistente_volumen`.

```toml
[dispositivos.tele]
tipo = "tele"
entidad = "media_player.ejemplo_tele"
# confirmar = ["apagar"]
# espera_perfil = 5
# altavoz = "media_player.ejemplo_parlante"

# Opcional: parlantes con nombre para la acción `sonido`.
# [dispositivos.tele.altavoces.living]
# entidad = "media_player.echo_living"
# fuente = "TV Sala[Audio]"
```

## Devolver el sonido a la tele o mandarlo a un parlante

Con `altavoz = "media_player.ejemplo_parlante"` en el aparato tele, el modelo ve la acción `sonido`: «vuelve el sonido a la tele», «que suene en la tele» o «desconecta el parlante». Core llama a `script.asistente_tele_sonido` con la entidad de la tele y ese parlante; el script devuelve la salida que tenía la tele antes de conectar (guardada en el ayudante; si no se conoce o es inválida, `tv_speaker`), espera acotado a que `sound_output` lo refleje y después desconecta el parlante del Bluetooth. No enciende una tele apagada y solo responde `listo` si vio el cambio.

Con `[dispositivos.tele.altavoces.<nombre>]` la acción `sonido` acepta además un valor con el nombre de un parlante: «conecta la tele al living» se hace con `sonido` y valor `living`, que llama a `script.asistente_tele_conectar` sin abrir YouTube, enciende la tele si está apagada, cambia la salida a `bt_soundbar` y suelta el parlante anterior si otro script lo había conectado. Al cambiar de un parlante a otro se conserva la salida previa original. Sin valor (o con `tele`, `tv`) sigue devolviendo el sonido a la tele. El modelo ve los nombres disponibles en la descripción de la herramienta; un nombre desconocido se rechaza con la lista de los disponibles y no se reproduce en otro. Cada fila necesita `entidad` (`media_player.<algo>`) y `fuente` (el nombre Bluetooth del Echo, de 1 a 100 caracteres); un valor inválido impide arrancar. Sin `altavoz` ni `altavoces`, la acción no existe y el prompt y las herramientas quedan igual que antes.

Al salir de YouTube hacia otra app o entrada, Home Assistant espera unos segundos y devuelve el sonido y suelta el parlante si fue un script nuestro el que lo conectó, siempre que esa conexión ya se haya visto en YouTube. El ayudante `input_text.asistente_tele_conexion` guarda la tele, el parlante, la salida previa y las marcas de haber visto YouTube o de haberse apagado la tele con el parlante puesto; sobrevive a reinicios y un valor viejo o corrupto no rompe nada. No hace falta una transición exacta: los pasos por «sin fuente», `unavailable` o un encendido primero sin fuente y después con la app se resuelven cuando aparece una fuente válida distinta de YouTube. Quedarse encendida sin fuente no cuenta como app nueva. Una tele apagada con el parlante puesto se devuelve al encenderse fuera de YouTube; la automatización nunca enciende la tele, y un encendido explícito con `asistente_tele_conectar` no dispara el retorno. Si al cumplirse la espera hay un script nuestro corriendo, se reevalúa al terminar o en el siguiente cambio.

## Selector de perfil de YouTube

Al abrir YouTube puede aparecer «¿quién está mirando?». El script puede pulsar ENTER a ciegas para pasarlo, y eso elige el perfil resaltado, que puede ser el de otra persona. Por eso viene apagado.

`espera_perfil` son los segundos entre abrir la app y el ENTER, de 1 a 20 (3 más si el televisor se encendió recién). Ausente o 0, no pulsa nada. Hay que activarlo por cada camino que uses:

- **Core:** `espera_perfil = 5` en el aparato tele del TOML. Un valor fuera de 0 a 20 impide arrancar. Si vienes de una versión que ya pulsaba ENTER sola y quieres conservarlo: actualiza Core, agrega la clave y reinícialo, y solo después actualiza los scripts en Home Assistant.
- **Agente de Home Assistant:** agrega al final de las instrucciones pegadas en la subentrada de Control: «Cuando llames a `asistente_tele_youtube`, pasa siempre `espera_perfil` = 5.» Depende de que el modelo lo cumpla. No usa secretos.
- **Automatización o script propio:** pasa `espera_perfil: 5` en los datos de `script.asistente_tele_youtube`.
