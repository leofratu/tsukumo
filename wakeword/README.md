# Oye Jarvis

Modelo microWakeWord v2 para la frase «Oye Jarvis», con pronunciación del
español de Latinoamérica. Es de uso personal y no se puede publicar (ver
«Licencia de los datos»), así que el `.tflite` y su manifiesto no están en este
repositorio: la app se compila con su carpeta mediante `wakeModel`
(`android/README.md`, «Modelo de activación»). El corte es el del manifiesto
(0,99).

La entrada del modelo es int8 `[1, 3, 40]` y la salida uint8. El frontal es
el de TFLite Micro: 16 kHz, ventanas de 30 ms, un cuadro cada 10 ms, 40
bandas. La decisión es la media de 5 probabilidades seguidas. El corte de este
modelo es 0.99.

## Resultado de esta corrida

Entrenamiento en CPU, 10 000 pasos, 293 segundos de reloj (incluye la
cuantización y la curva del modelo streaming). Pico de disco del árbol de
datos: unos 5,9 GB, dentro del tope de 7 GB. Al terminar quedaban 5,6 GB.

Datos:

- 7 voces de Piper, 8 hablantes (sharvard trae dos). 2720 positivos de
  entrenamiento y 304 reservados, 0 fallos. 768 casi-aciertos.
- Espectrogramas de entrenamiento: 10 880 positivos y 3070 casi-aciertos
  (`slide_frames=5`, una repetición).
- `dinner_party_background` completo (768 MB): CHiME6 para entrenar y
  validar, DipCo para los falsos aceptados por hora.
- De `speech_background` solo entró `voices_lav_clo_training_mmap`
  (114 909 espectrogramas, 2,2 GB). Los otros tres grupos (lejos, medio y
  LibriSpeech, este último de 5,7 GB) no cabían con el zip todavía en disco.
- 270 impulsos del conjunto del cuaderno y 210 pistas de `fma_xs` (el zip
  trae 210, no 250). AudioSet no se bajó.

En el test streaming cuantizado del cuaderno (positivos aumentados que
vieron ruido y reverberación, ambiente DipCo):

- corte 0.98: 18,4 % de rechazos, 0 falsos aceptados por hora
- corte 0.96: 16,9 % de rechazos, 0,375 falsos aceptados por hora

En los 304 positivos sintéticos que no entraron al entrenamiento, con 2 s
de silencio delante (el modelo espera la frase al final de una ventana, y
la app siempre tiene audio antes):

- corte 0.97: 1 rechazo (0,3 %). Media del pico 0,995, mínimo 0,743
- corte 0.99: 2 rechazos (0,7 %)

El corte de la app queda en 0,99, el del manifiesto. En DipCo el punto
publicado más cercano (0,98) está en 0 falsos aceptados por hora. Un «hey
jarvis» dicho en español todavía puede activarlo a 0,99: conviene sumarlo al
entrenamiento de una segunda ronda como negativo.

## Cómo se entrena

La receta es el cuaderno `notebooks/basic_training_notebook.ipynb` de
[OHF-Voice/micro-wake-word](https://github.com/OHF-Voice/micro-wake-word)
en el commit `4665173` (arquitectura mixednet del cuaderno, stride 3,
10 000 pasos, lote 128, pesos de clase 1 y 20). Los pesos se eligen maximizando
`average_viable_recall`, como hace ese cuaderno.

Los positivos salen de Piper en esta máquina, sin ningún servicio de voz
en línea. Se usan las siete voces españolas publicadas en
[rhasspy/piper-voices](https://huggingface.co/rhasspy/piper-voices), con
`es_MX` primero:

- `es_MX-ald-medium`, `es_MX-ald-x_low`, `es_MX-claude-high`
- `es_ES-davefx-medium`, `es_ES-sharvard-medium` (hablantes M y F), `es_ES-carlfm-x_low`
- `es_AR-daniela-high`

Cada voz dice «oye jarvis», «oye, jarvis» y «oye jarvis,», más «Oye Jarvis»
y «oye. jarvis» con una pausa entre las dos palabras. Cambian la velocidad
(`length_scale`), el ruido del generador (`noise_scale`, `noise_w_scale`)
y, en la aumentación, el tono (`PitchShift` con probabilidad 0.5; el
cuaderno usa 0.1). Un 10 % de esos wav, repartido por voz, queda fuera del
entrenamiento y solo sirve para medir rechazos.

Los casi-aciertos, también con Piper, son negativos: «oye», «jarvis»,
«oye javier», «hey jarvis», «ok google» y frases cortas en español
(hola, buenos días, gracias, oye amigo, qué hora es, prende la luz,
apaga la tele, cómo estás, no sé, está bien, oye mira).

Los negativos largos son los espectrogramas precalculados de
[kahrendt/microwakeword](https://huggingface.co/datasets/kahrendt/microwakeword).
En esta máquina se usa la variante chica que documenta el README de ese
dataset (`dinner_party_background`: CHiME6 para entrenar y validar, DipCo
para probar). `speech_background` pesa 2,7 GB comprimido y 12,6 GB abierto;
`extract_negatives.py` borra el zip y se queda con el grupo que cabe
(`voices_lav_clo_training_mmap`). `no_speech` (~1 GB comprimido, unas 5 veces
eso abierto) no entra.

La reverberación es el conjunto de impulsos del cuaderno
(`davidscripka/MIT_environmental_impulse_responses`). El fondo musical es
`mchl914/fma_xsmall`, el zip chico del cuaderno, recortado a como mucho
250 pistas de 30 s (el zip actual trae 210). El tar `bal_train09.tar` de
AudioSet que nombra el cuaderno ya no está publicado; los fragmentos
actuales pesan unos 680 MB cada uno y en wav se pasan del tope, así que
no se bajan.

Nada de esto se versiona. Datos, entorno y checkpoints van a
`/tmp/orca-worker/jarvis-oye/` (variable `JARVIS_WAKEWORD_DATA`).

## Reproducir

Hace falta Python 3.12, `ffmpeg` y unos 7 GB libres. El tope está en
`JARVIS_WAKEWORD_BUDGET_BYTES` (por defecto 7 GiB).

```sh
export JARVIS_WAKEWORD_DATA=/tmp/orca-worker/jarvis-oye
uv venv --python 3.12 "$JARVIS_WAKEWORD_DATA/venv"
uv pip install --python "$JARVIS_WAKEWORD_DATA/venv/bin/python" \
  -r wakeword/requirements.txt
git clone https://github.com/OHF-Voice/micro-wake-word.git \
  "$JARVIS_WAKEWORD_DATA/src/micro-wake-word"
git -C "$JARVIS_WAKEWORD_DATA/src/micro-wake-word" checkout 4665173
export PYTHONPATH="$JARVIS_WAKEWORD_DATA/src/micro-wake-word"

# Voces: los .onnx y .onnx.json de las siete voces de arriba, en
# $JARVIS_WAKEWORD_DATA/voices/
#   https://huggingface.co/rhasspy/piper-voices/tree/main/es
# Negativos: dinner_party_background.zip y, si entra, speech_background.zip
# en $JARVIS_WAKEWORD_DATA/work/zips/
#   https://huggingface.co/datasets/kahrendt/microwakeword

"$JARVIS_WAKEWORD_DATA/venv/bin/python" wakeword/download_augmentation.py
"$JARVIS_WAKEWORD_DATA/venv/bin/python" wakeword/extract_negatives.py
"$JARVIS_WAKEWORD_DATA/venv/bin/python" wakeword/synthesize.py
"$JARVIS_WAKEWORD_DATA/venv/bin/python" wakeword/prepare_features.py
bash wakeword/train.sh
export JARVIS_WAKE_NEGATIVE_WAV=/ruta/al/negative.wav
"$JARVIS_WAKEWORD_DATA/venv/bin/python" wakeword/evaluate.py
```

`wakeword/requirements.txt` fija las versiones que tenía el venv de esta
corrida, salvo `audiomentations`, que pasó a 0.43.1 para que se pueda instalar.
Con ese juego no se ha entrenado: en macOS arm64 se probaron los imports y la
generación de espectrogramas; en Linux x86_64, solo la resolución de versiones.
`download_augmentation.py` baja FMA y los impulsos en las
revisiones `bfef24fd1e1334e4631b917c98e0dbc3dd653ab2`
(`mchl914/fma_xsmall`) y `b824a1ef2821f112fda0b9cb26e4278c62b425bb`
(`davidscripka/MIT_environmental_impulse_responses`), el `main` resuelto
al documentar la receta. No había copia de esos datasets en la caché
local. `synthesize.py` termina con error si `voices/` no tiene ningún
`.onnx`. `evaluate.py` lee el wav negativo de `JARVIS_WAKE_NEGATIVE_WAV`
y, si no está definida en la evaluación completa, termina con error. El
modo `JARVIS_WAKEWORD_OWNER_ONLY` no la usa.

`prepare_features.py` usa `slide_frames=5` y una repetición. El cuaderno
usa 10 y dos repeticiones; con eso los espectrogramas de varios miles de
clips no dejan sitio a los negativos.

El modelo cuantizado queda en
`trained_models/oye_jarvis/tflite_stream_state_internal_quant/stream_state_internal_quant.tflite`.
La curva de corte del propio entrenamiento (rechazo en el test sintético
aumentado y falsos aceptados por hora en el ambiente de prueba) queda en
`tflite_streaming_roc.txt` al lado. `evaluate.py` vuelve a puntuar los wav
reservados con el frontal de la app.

## Entorno aislado y avisos de seguridad

`requirements.txt` es solo el entorno de entrenamiento: se instala en un venv
aparte y no se instala con el producto ni entra en la app, Core o la skill.
`uv pip compile --python-version 3.12 wakeword/requirements.txt` resuelve sin
instalar TensorFlow. Las restricciones mínimas de `aiohttp`, `certifi`,
`httpx2` y `pillow` evitan las versiones vulnerables antiguas.

Al revisar el entorno resuelto con `osv-scanner`, quedan avisos que no se
pueden subir sin cambiar pines directos o que aún no tienen versión corregida:

- `datasets` 2.21.0 (pin directo; PYSEC-2026-3716 y GHSA-379c-qx7v-6h59): se
  corrige en 5.0.1, que cambiaría el pin directo.
- `fsspec` 2024.6.1 (transitiva de `datasets`; PYSEC-2026-4217 y
  GHSA-27vj-qcqg-25rc): se corrige en 2026.6.0, pero `datasets` 2.21.0 exige
  `<=2024.6.1`.
- `pillow` 13.0.0 (transitiva de `tensorboard`; GHSA-rr9w-vmjp-9cg9): no hay
  versión corregida publicada.

Es una herramienta de entrenamiento que no se distribuye; por eso el riesgo se
acota manteniéndola aislada y sin datos no confiables. Una futura subida de
`datasets` o `tensorflow` debe volver a resolver el entorno y repetir la
revisión.

## Licencia de los datos

Uso: personal, no comercial. Antes de redistribuir el modelo o de usarlo
con fines comerciales hay que reentrenar sin las fuentes CC-BY-SA,
CC-BY-NC y sin las de licencia desconocida. Las voces de Piper solo
generan los wav de entrenamiento; no se copian al repo. La licencia de
cada una es la de su MODEL_CARD en
[rhasspy/piper-voices](https://huggingface.co/rhasspy/piper-voices):

- `es_AR-daniela-high`: CC-BY-SA-4.0, OpenSLR 61 (https://www.openslr.org/61/).
- `es_ES-sharvard-medium`: CC-BY-3.0 (https://datashare.ed.ac.uk/handle/10283/574).
- `es_ES-davefx-medium`: CC0 (https://github.com/OHF-Voice/voice-datasets).
- `es_ES-carlfm-x_low`: dominio público (https://github.com/carlfm01/my-speech-datasets).
- `es_MX-ald-medium`: Unlicense (http://unlicense.org), dataset
  https://huggingface.co/datasets/rmcpantoja/Ald_Mexican_Spanish_speech_dataset.
- `es_MX-ald-x_low`: CC-BY-2.0 FR (Tatoeba). La ficha dice que el audio es
  sintético, generado con `es_MX-ald-medium` a partir de frases del
  proyecto Tatoeba (https://tatoeba.org/en/downloads).
- `es_MX-claude-high`: Apache-2.0.

Otras fuentes:

- `davidscripka/MIT_environmental_impulse_responses`: licencia desconocida
  (la ficha de Hugging Face está etiquetada `license:unknown`).
- FMA: las pistas tienen licencias Creative Commons distintas. El dataset
  `mchl914/fma_xsmall` que usa esta receta está etiquetado MIT.
- Negativos de `kahrendt/microwakeword`: CC-BY-NC-4.0.

## Segunda ronda con tu voz

Los wav propios (`oye-*.wav` con la frase, `neg-*.wav` sin ella) no entran a la
primera corrida: solo se puntúan. Para una segunda ronda hacen falta varias
decenas de «oye jarvis» dichos por quien lo va a usar, en la habitación, de
lejos y con la tele, más negativos de la misma voz. Un «hey jarvis» en español
que se acepte hay que sumarlo como negativo, no como un caso suelto. Esos
positivos se augmentan igual que los sintéticos y se agregan al conjunto de
verdad, sin reemplazar a Piper. Después hay que volver a medir falsos aceptados
por hora en DipCo antes de mover el corte. El habla completo (12,6 GB abiertos:
tres distancias de 2,3 GB y LibriSpeech de 5,7 GB) y `no_speech_background`
mejorarían el rechazo de conversación; con poco disco hay que entrenar en otro o
borrar el entorno (1,9 GB) y los espectrogramas antes de abrirlos enteros.
