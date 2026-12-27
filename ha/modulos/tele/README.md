# Control del televisor

**Qué hace:** Scripts de botones, apps, YouTube, sonido, texto, reproducción y pantalla.

**Qué necesita:** Un televisor con la integración `webostv`.

**Secretos:** Ninguno.

YouTube se abre con la app oficial instalada en el televisor. Este proyecto no tiene relación con YouTube ni con LG. Cada persona acepta los términos de esos servicios.

**Selector de perfil de YouTube:** `asistente_tele_youtube` no pulsa nada salvo que reciba `espera_perfil` de 1 a 20; el ENTER elige el perfil resaltado, que puede ser el de otra persona. Cómo activarlo: [`docs/dispositivos/tele.md`](../../../docs/dispositivos/tele.md).

**Sonido:** `asistente_tele_sonido` devuelve la salida a la `salida_sonido` que reciba o, si no la recibe, a la salida previa guardada para esa tele en `input_text.asistente_tele_conexion` (si no se conoce o es inválida, `tv_speaker`). No enciende una tele apagada. Solo dice `listo` si la tele reflejó la salida nueva; si no la confirma, no suelta el altavoz ni borra el ayudante para poder reintentar. Confirmado el cambio, si recibe `altavoz` lo desconecta del Bluetooth con `source: "Local Speaker"` de Alexa Media Player, suelta el altavoz anotado y limpia el ayudante solo si el registro es de esa misma tele.

`input_text.asistente_tele_conexion` guarda `tele|altavoz|salida_previa|visto_youtube|apagada_con_altavoz` solo cuando un script nuestro conecta el parlante; la salida previa se conserva al cambiar de parlante y un valor viejo o corrupto se trata como sin salida previa ni marcas. `asistente_tele_conectar` conecta un parlante sin abrir YouTube (usando el interno `asistente_tele_altavoz`, que cambia de parlante sin dejar el anterior conectado y anota la conexión propia); si el segundo parlante no conecta, vuelve a la salida previa original y solo borra el ayudante si ese cambio se confirma. Si la tele está apagada, la enciende igual que `asistente_tele_youtube`, sin disparar el retorno automático. `asistente_tele_youtube` usa el mismo interno, lanzado en paralelo con la espera del perfil de YouTube, y decide por el estado real del parlante antes de cambiar la salida de sonido: si no conectó, no cambia la salida y lo informa sin dejar de abrir el video. Antes de encender la tele limpia las marcas de visto y apagada del ayudante.

La automatización `asistente_tele_volver_sonido` anota si la conexión ya se vio en YouTube o si la tele se apagó con el altavoz puesto, y devuelve el sonido y suelta el parlante cuando la tele lleva unos segundos encendida con una fuente válida distinta de YouTube (o al encenderla fuera de YouTube después de apagarla con el altavoz). Quedarse encendida sin fuente no es una app nueva: espera a que aparezca una fuente válida. Los cortes breves de estado o fuente no borran la marca; si al cumplirse la espera hay un script nuestro corriendo (incluido un retorno), reevalúa cuando termina o en el siguiente cambio. Lanza `asistente_tele_sonido` desacoplado para que un cambio de la tele no cancele un retorno a mitad, y reevalúa que siga correspondiendo antes de lanzarlo. Nunca enciende la tele ni toca un parlante sin la marca del ayudante. El ayudante sobrevive a reinicios.

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_paquete_tele.py ha/tests/test_paquete_tele_sonido.py ha/tests/test_copias_tele.py
```

Detalle en [`ha/README.md`](../../README.md).
