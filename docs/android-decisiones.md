# App Android: historia de decisiones

Registro de cómo se eligió el motor y cómo se instaló el primer entorno. No son instrucciones:
para compilar, [`android/README.md`](../android/README.md).

## Decisión: app propia con microWakeWord

Se compararon tres caminos. **Se eligió una app propia pequeña en Kotlin** que
integra el motor microWakeWord mediante LiteRT/TensorFlow Lite.

| Opción | Licencia | Veredicto |
| --- | --- | --- |
| Fork de Home Assistant Companion | App Apache-2.0 | Su soporte de microWakeWord existe y ya está fusionado: PR #6312 «Implement microwakeword detection», estado *merged* el 2026-02-09 (`https://github.com/home-assistant/android/pull/6312`). Pero es una app enorme con su propia arquitectura de servidor/notificaciones; forquearla para añadir WebRTC, cámara y dos modos complica cada cambio y las actualizaciones. |
| Ava (`brownard/Ava`) | Apache-2.0 | Ya corre microWakeWord y es una referencia excelente (se reutiliza su envoltorio JNI del frontend, con atribución). Pero es un satélite que *sirve* la API de ESPHome a Home Assistant; adoptar su arquitectura añade protocolo y acoplamiento que no queremos. `knoop7/Ava-Pro` es CC BY-NC-ND 4.0 (no comercial, sin obras derivadas), así que no sirve. |
| **App propia + microWakeWord** | **Apache-2.0** | **Elegida.** Código pequeño y nuestro, control total del ciclo de vida del micrófono y del callback. El motor microWakeWord y el modelo por defecto («hey_jarvis») son Apache-2.0. |

Licencias verificadas:

- microWakeWord: Apache-2.0 — `https://api.github.com/repos/kahrendt/microWakeWord` (`license.spdx_id = Apache-2.0`).
- Modelos `esphome/micro-wake-word-models`: Apache-2.0 — el README dice
  «These terms cover the entire contents of this repository, including the
  trained model weights (`.tflite`) and their manifests (`.json`)»
  (`https://github.com/esphome/micro-wake-word-models`). De ahí sale el modelo
  por defecto, `hey_jarvis`.
- openWakeWord: código Apache-2.0 (`https://api.github.com/repos/dscripka/openWakeWord`).
  La licencia concreta de sus modelos preentrenados no se verificó; no se usa.
- Frontend de audio de TensorFlow Lite Micro: Apache-2.0.
- kissfft: BSD-3-Clause (texto en las cabeceras).
- Ava: Apache-2.0.

## Toolchain instalado (macOS, sin Android Studio)

Comprobado antes de empezar: `java -version` → Zulu OpenJDK 17.0.18 (JDK real,
no el stub de `/usr/bin/java`), `brew` disponible, ni Gradle ni SDK instalados.
Comandos exactos ejecutados:

```sh
# SDK oficial (command-line tools) y Gradle
brew install --cask android-commandlinetools
brew install gradle

export JAVA_HOME=$(/usr/libexec/java_home)

# Licencias y paquetes bajo ~/Library/Android/sdk
yes | /opt/homebrew/share/android-commandlinetools/cmdline-tools/latest/bin/sdkmanager \
  --sdk_root="$HOME/Library/Android/sdk" --licenses
/opt/homebrew/share/android-commandlinetools/cmdline-tools/latest/bin/sdkmanager \
  --sdk_root="$HOME/Library/Android/sdk" \
  "platform-tools" "platforms;android-36" "build-tools;36.0.0" \
  "ndk;27.2.12479018" "cmake;3.22.1"
```

El wrapper de Gradle se generó con `gradle wrapper --gradle-version 8.13` y queda
commiteado (`gradlew`, `gradle/wrapper/`). El proyecto usa AGP 8.13.2, Kotlin
2.1.21, `compileSdk`/`targetSdk` 36 y `minSdk` 30. El NDK y CMake **sí son
necesarios**: el frontend de audio se compila en C/C++. `android/local.properties`
apunta al SDK y está ignorado por git.
