# Avisos de terceros

El código propio es MIT (`LICENSE`). Lo de esta página conserva su licencia. Las versiones salen de
`core/uv.lock`, `skill/uv.lock` y el grafo `releaseRuntimeClasspath` de la app; las licencias, de cada
paquete o repositorio en esa versión.

## Qué se distribuye y qué falta por comprobar

Hoy este repositorio publica solo código fuente: no incluye un APK ni una imagen de contenedor. Los
textos de licencia que hacen falta para el código versionado están en el árbol y en esta página.

Si compilas y distribuyes un APK, ese APK ya lleva los avisos de `libwebrtc` y de LiteRT, pero sus listas
descansan en suposiciones que no se pudieron comprobar. Antes de distribuirlo hay que revisarlas:

| Qué | Qué no está demostrado |
|---|---|
| Lista de `libwebrtc` | Se generó para otra compilación de la misma rama, no para este binario (ver [WebRTC](#webrtc)) |
| Lista y versiones de LiteRT | No hay forma de reconstruir la compilación 1.4.2 (ver [LiteRT](#litert)) |

Ninguna dependencia de paquetes prohíbe redistribuir.

## Audio de prueba

Los WAV de `android/app/src/androidTest/assets/` son voz sintética; nadie los grabó. Se generaron con
[Piper](https://github.com/OHF-Voice/piper1-gpl) (`piper-tts` 1.9.2, que no se distribuye aquí) y voces de
[rhasspy/piper-voices](https://huggingface.co/rhasspy/piper-voices). No entran en el APK de la app.

| Archivo | Frase | Voz | Datos de la voz (según su `MODEL_CARD`) |
|---|---|---|---|
| `oye_jarvis.wav` | «Oye Jarvis.», con 2 s de silencio antes y 0,5 s después | `es_ES-davefx-medium` | CC0; parte de un modelo base también CC0 |
| `negative.wav` | «Buenos días, hoy el tiempo está muy agradable.» | `es_ES-davefx-medium` | CC0 |
| `hey_jarvis.wav` | «Hey Jarvis.» | `en_US-ljspeech-medium` | dominio público (LJ Speech) |

Cada uno sale de `echo "<frase>" | piper -m <voz>.onnx --noise-scale 0 --noise-w-scale 0 -f raw.wav` y
`ffmpeg -i raw.wav -ar 16000 -ac 1 -c:a pcm_s16le -map_metadata -1 -fflags +bitexact -flags:a +bitexact`
(el positivo añade `-af adelay=2000:all=1,apad=pad_dur=0.5`). `davefx` es una de las voces con que se entrenó
`oye_jarvis`, así que el positivo comprueba que el detector funciona, no que generaliza. `oye_jarvis.wav` es
voz sintética CC0 y se publica como dato de prueba; el modelo «Oye Jarvis» no está en el repositorio.

Los otros archivos binarios versionados son datos de prueba propios, también fuera del APK:
`host/puente/tests/fixtures/cert.pem` y `key.pem` son un par autofirmado de prueba con sujeto
`CN=core.invalid`, y `core/tests/datos/cert_cryptography_47.pem` es un certificado de prueba con sujeto
`CN=192.0.2.10` y sin clave privada, generado con `cryptography` 47 para comprobar que el pin no cambia.
Se rigen por la licencia MIT del repositorio.

## Código incluido en el repositorio

| Componente | Versión | Licencia | Dónde está | Aviso |
|---|---|---|---|---|
| TensorFlow Lite Micro, frontend de audio | commit `96c8ad77` | Apache-2.0 | `android/app/src/main/cpp/tensorflow/` | Copyright 2018 The TensorFlow Authors. Texto en `android/third_party/LICENSE` |
| kissfft | v1.3.0, con un `memcpy` comentado | BSD-3-Clause | `android/app/src/main/cpp/kissfft/` | Texto completo en su `COPYING` |
| Modelo de activación `hey_jarvis` ([micro-wake-word-models](https://github.com/esphome/micro-wake-word-models)) | commit `40ff33f5` | Apache-2.0 | `android/wakewords/hey_jarvis/` | Copyright 2024-2026 Open Home Foundation; autor del modelo: Kevin Ahrendt. `LICENSE` y `NOTICE` junto al modelo |
| Envoltorio JNI, adaptado de [Ava](https://github.com/brownard/Ava) | commit `2c76f510` | Apache-2.0 | `android/app/src/main/cpp/MicroFrontend.cpp` | Texto en `android/third_party/LICENSE` |
| Gradle Wrapper | `jar` oficial de Gradle 9.9.x; descarga la distribución 8.13 | Apache-2.0 | `android/gradlew`, `gradlew.bat`, `gradle/wrapper/gradle-wrapper.jar` | Copyright © 2015 the original authors. El `jar` trae `META-INF/LICENSE` |

El frontend, kissfft, el modelo y el envoltorio van también en el APK, con sus avisos en `android/app/src/main/assets/third_party/`.

## App Android (se distribuye en el APK)

| Paquete | Versión | Licencia | Aviso de copyright |
|---|---|---|---|
| `org.jetbrains.kotlin:kotlin-stdlib` | 2.1.21 | Apache-2.0 | JetBrains y colaboradores de Kotlin |
| `org.jetbrains:annotations` | 13.0 | Apache-2.0 | JetBrains |
| `com.google.ai.edge.litert:litert` | 1.4.2 | Apache-2.0 | The TensorFlow Authors; el AAR trae `LICENSE` |
| `com.google.ai.edge.litert:litert-api` | 1.4.2 | Apache-2.0 | The TensorFlow Authors; el AAR trae `LICENSE` |
| `io.github.webrtc-sdk:android` | 150.7871.10 | BSD-3-Clause (POM) | The WebRTC project authors; el AAR no trae avisos (ver abajo) |

El texto de Apache-2.0 está en `android/third_party/LICENSE`. Además entra `libc++` del NDK 27
(`c++_static`): Apache-2.0 con excepciones de LLVM, que eximen de aviso a lo compilado dentro de un binario.

Los avisos viven solo en `android/app/src/main/assets/third_party/`, que entra en el APK. El APK lleva
`arm64-v8a` y nada más.

### LiteRT

Textos en `litert/`: `NOTICE`, el `LICENSE` del AAR y `MPL-2.0`.

| Biblioteca | Licencia | Rastro en `libtensorflowlite_jni.so` |
|---|---|---|
| XNNPACK | BSD-3-Clause | sí |
| cpuinfo | BSD-2-Clause | sí |
| FP16 | MIT | sí |
| ruy | Apache-2.0 | sí, con rutas de su código |
| gemmlowp | Apache-2.0 | sí |
| FlatBuffers | Apache-2.0 | sí |
| Eigen | MPL-2.0 en su mayor parte | sí |
| fft2d (Takuya Ooura) | propia | sí |
| pthreadpool, FXdiv | BSD-2-Clause, MIT | no; XNNPACK depende de ellas |
| FarmHash | MIT | no; TensorFlow Lite la usa |

**Demostrado:** el rastro de la tabla (cadenas del binario) y que se declara TensorFlow `2.22.0-dev0+selfbuilt`.

**Suposición:** las dos últimas filas van por precaución. Los textos son los de la rama principal de cada
proyecto; el de Ooura, el de TensorFlow `v2.17.0`.

**Pendiente:** la versión usada de cada biblioteca (no hay etiqueta `v1.4.2`, así que tampoco el commit de
Eigen cuyo código fuente corresponde) y que la lista esté completa. La licencia de Ooura permite distribuir
el paquete «ORIGINAL» y no dice nada de versiones modificadas o compiladas.

### WebRTC

Textos en `webrtc/`:

- `NOTICE`: copia sin cambios del que Shiguredo publica en
  [`m150.7871.3.5`](https://github.com/shiguredo-webrtc-build/webrtc-build/releases/tag/m150.7871.3.5), dentro
  de `webrtc.android_sdk.tar.gz` (SHA-256 `cc03e5b2d3a77cf93ec15483ff467b29f4174b3422ae1e74bc6059b7b617c963`),
  como `webrtc/NOTICE`, junto a su AAR (el AAR no lo lleva dentro).
- `EXTRA_NOTICE`: lo de `webrtc-sdk` (su `NOTICE` y sus archivos de LiveKit, Apache-2.0) y tres bibliotecas
  que van dentro de libaom y que esa lista no nombra (fastfeat, vector, libwebm).
- `PATENTS`: la concesión de patentes de WebRTC.
- `AOM_PATENT_LICENSE`: AOM Patent License 1.0; el binario lleva AV1 (libaom y dav1d).

**Demostrado:**

- El `DEPS` de [`webrtc-sdk/webrtc@45da21b2e4`](https://github.com/webrtc-sdk/webrtc/tree/45da21b2e4), fuente de
  nuestro `150.7871.10`, y el de WebRTC en `1f975dfd`, base de Shiguredo, fijan los mismos commits de BoringSSL,
  dav1d, libaom, libvpx y `chromium/src/third_party`.
- El `.so` del AAR de Maven es el mismo que el de la release `v150.7871.10` de `webrtc-sdk/android`.
- En el `.so` hay cadenas de abseil, BoringSSL, dav1d, g711, g722, jni_zero, libaom, libc++, libsrtp,
  libunwind, libvpx, libyuv y Opus. No hay rastro de OpenH264, y `webrtc-sdk` compila con `rtc_use_h264=false`
  y `rtc_enable_protobuf=false`
  ([`webrtc-build@deee3315`](https://github.com/webrtc-sdk/webrtc-build/tree/deee3315bb4973125f23026e0e78ce26541f988c),
  `scripts/build.py`).

**Suposición:** las demás entradas de `NOTICE` se dejan aunque no se vean en el binario. El `.so` viene sin
símbolos internos, así que la falta de rastro no prueba que falten, y un aviso de más no daña. No se
compararon los argumentos de `gn` de Shiguredo con los de `webrtc-sdk`.

**Pendiente:** generar la lista para nuestra compilación exacta con
`tools_webrtc/libs/generate_licenses.py`, que necesita el checkout completo de WebRTC para Android (solo en
Linux, decenas de GB).

### Al subir de versión

Descarga cada archivo en una carpeta nueva de `/tmp`, sin ejecutarlo, y bórrala al terminar.

1. WebRTC: de la release de `webrtc-sdk/android` saca el commit de `webrtc-sdk/webrtc` y el de `webrtc-build`.
2. Busca la release de Shiguredo de la misma rama (`m150.7871.*` para `150.7871.x`), descarga
   `webrtc.android_sdk.tar.gz` y copia su `webrtc/NOTICE` a `webrtc/NOTICE`. Ajusta `APK_SECTIONS` en
   `scripts/check_notices.py` a sus títulos.
3. Compara los commits de `DEPS` de `webrtc-sdk` con los de la base de Shiguredo (`VERSIONS` del archivo). Si
   difiere alguno, mira la licencia de esa biblioteca en el commit de `webrtc-sdk`.
4. Contrasta el `.so` del AAR: `strings -n 6 libjingle_peerconnection_so.so` y busca cada título de `NOTICE`
   (y `third_party/` para las rutas). Revisa en `scripts/build.py` de `webrtc-build` las opciones de Android.
5. Rehaz `webrtc/EXTRA_NOTICE` (`NOTICE` de `webrtc-sdk`, cabeceras de copyright ajenas, `third_party/` de
   libaom en su commit de `DEPS`), `webrtc/PATENTS` y `webrtc/AOM_PATENT_LICENSE` (`PATENTS` de libaom).
6. LiteRT: `strings` sobre `libtensorflowlite_jni.so`, y la licencia de cada biblioteca leída en su
   repositorio.

## Core y skill (Python)

El repositorio no copia estos paquetes: `uv` los descarga. Quien distribuya una imagen de Core los
redistribuye, con los `LICENSE` y `NOTICE` que cada uno instala en su `dist-info`; no hay que borrarlos.
La skill, como la describe `skill/README.md`, corre con los paquetes de la imagen de Home Assistant, cuyas
versiones pueden ser otras.

### Ejecución

| Paquete | Versión | Licencia | Aviso de copyright |
|---|---|---|---|
| `aiohappyeyeballs` | 2.7.1 | PSF-2.0 | Python Software Foundation y anteriores (ver su `LICENSE`) |
| `aiohttp` | 3.14.5 | Apache-2.0 AND MIT | Copyright aio-libs contributors; `llhttp` incluido: © 2018 Fedor Indutny (MIT) |
| `aiosignal` | 1.4.0 | Apache-2.0 | 2013-2019 Nikolay Kim y Andrew Svetlov |
| `attrs` | 26.1.0 | MIT | © 2015 Hynek Schlawack y colaboradores de attrs |
| `cffi` | 2.1.1 | MIT-0 | no exige aviso |
| `cryptography` | 50.0.2 | Apache-2.0 OR BSD-3-Clause | © colaboradores individuales (Core) |
| `cryptography` | 51.0.1 | Apache-2.0 OR BSD-3-Clause | © colaboradores individuales (skill) |
| `frozenlist` | 1.8.0 | Apache-2.0 | 2013-2019 Nikolay Kim y Andrew Svetlov |
| `idna` | 3.21 | BSD-3-Clause | © 2013-2026 Kim Davies y colaboradores (skill) |
| `idna` | 3.22 | BSD-3-Clause | © 2013-2026 Kim Davies y colaboradores (Core) |
| `multidict` | 7.2.1 | Apache-2.0 | sin línea de copyright en su `LICENSE` (skill) |
| `multidict` | 7.3.0 | Apache-2.0 | sin línea de copyright en su `LICENSE` (Core) |
| `propcache` | 0.5.4 | Apache-2.0 | `NOTICE`: 2016-2021 Andrew Svetlov y equipo aio-libs |
| `pycparser` | 3.12 | BSD-3-Clause | © 2008-2027 Eli Bendersky |
| `typing-extensions` | 4.16.0 | PSF-2.0 | Python Software Foundation y anteriores (ver su `LICENSE`) |
| `yarl` | 1.25.1 | Apache-2.0 | `NOTICE`: 2016-2021 Andrew Svetlov y equipo aio-libs |

Las ruedas de `cryptography` llevan OpenSSL (Apache-2.0) y crates de Rust enlazados, que `uv.lock` no
lista. No se revisaron uno por uno.

La imagen de `core/Dockerfile` suma la base `python:3.13-slim-bookworm` (Python, PSF-2.0, y paquetes de
Debian con licencias propias, GPL incluida, en `/usr/share/doc`) y el binario de `uv` 0.11.8 (Apache-2.0 o
MIT). Publicar esa imagen exige cumplirlas; el repositorio solo publica el `Dockerfile`.

### Solo desarrollo y pruebas (no se distribuyen)

| Paquete | Versión | Licencia | Aviso de copyright |
|---|---|---|---|
| `ask-sdk-core` | 1.19.0 | Apache-2.0 (metadatos; el paquete no trae `LICENSE`) | Amazon, Alexa Skills Kit |
| `ask-sdk-model` | 1.82.0 | Apache-2.0 | Amazon, Alexa Skills Kit |
| `ask-sdk-runtime` | 1.19.0 | Apache-2.0 (metadatos; el paquete no trae `LICENSE`) | Amazon, Alexa Skills Kit |
| `ask-sdk-webservice-support` | 1.3.3 | Apache-2.0 (metadatos; el paquete no trae `LICENSE`) | Amazon, Alexa Skills Kit |
| `asn1crypto` | 1.5.1 | MIT | © 2015-2022 Will Bond |
| `certifi` | 2026.11.20 | MPL-2.0 | ver su `LICENSE` |
| `certvalidator` | 0.11.1 | MIT (metadatos; el paquete no trae `LICENSE`) | wbond |
| `charset-normalizer` | 3.5.3 | MIT | © 2025 Ahmed R. Tahri |
| `colorama` | 0.4.6 | BSD-3-Clause | © 2010 Jonathan Hartley |
| `coverage` | 7.18.0 | Apache-2.0 | `NOTICE`: 2001 Gareth Rees, 2004-2026 Ned Batchelder |
| `freezegun` | 1.5.5 | Apache-2.0 | 2012 Steve Pulec |
| `iniconfig` | 2.3.1 | MIT | © 2010-2023 Holger Krekel y otros |
| `oscrypto` | 1.3.0 | MIT | © 2015-2022 Will Bond |
| `packaging` | 26.4 | Apache-2.0 OR BSD-2-Clause | © Donald Stufft y colaboradores |
| `pluggy` | 1.7.0 | MIT | © 2015 Holger Krekel |
| `pygments` | 2.21.0 | BSD-2-Clause | © 2006-2022 sus autores (`AUTHORS`) |
| `pytest` | 9.2.0 | MIT | © 2004 Holger Krekel y otros |
| `pytest-aiohttp` | 1.1.1 | Apache-2.0 | 2016-2018 Andrew Svetlov y equipo aiohttp |
| `pytest-asyncio` | 1.5.0 | Apache-2.0 | sin línea de copyright en su `LICENSE` |
| `pytest-cov` | 7.1.0 | MIT | © 2010 Meme Dough |
| `python-dateutil` | 4.0.0 | BSD-3-Clause | © 2017- Paul Ganssle y colaboradores; © 2003-2011 Gustavo Niemeyer |
| `requests` | 2.34.2 | Apache-2.0 | `NOTICE`: 2019 Kenneth Reitz |
| `six` | 1.17.0 | MIT | © 2010-2024 Benjamin Peterson |
| `tzdata` | 2026.6 | Apache-2.0 | © 2020 Paul Ganssle, © 2026 Stan Ulbrych |
| `urllib3` | 2.8.0 | MIT | © 2008-2020 Andrey Petrov y colaboradores |

`certifi` es MPL-2.0: si algún día se distribuye, hay que ofrecer el fuente de sus archivos.

## Fuera de esta lista

No se incluyen ni se distribuyen con la app, Core o la skill: los complementos de compilación, las
dependencias de prueba de la app, `android/spike-stub/` (banco local, con su `package-lock.json`),
`wakeword/requirements.txt` (entorno de entrenamiento) y las imágenes que usa `ha/check.sh`. El modelo «Oye Jarvis»
tampoco: no es publicable (datos CC-BY-NC, CC-BY-SA y de licencia desconocida, ver `wakeword/README.md`) y
vive fuera de este repositorio.

## Cómo comprobar la lista

```sh
python3 scripts/check_notices.py
cd android && ./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath > /tmp/android-deps.txt
cd .. && python3 scripts/check_notices.py /tmp/android-deps.txt
```

El script compara nombres y versiones, y comprueba que los avisos del APK traen cada componente declarado.
Al añadir o subir una dependencia, la licencia y el aviso se miran
en el paquete (`LICENSE`, `NOTICE`, metadatos o POM) y se anotan a mano.
