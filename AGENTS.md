# Tsukumo

Stack de voz para casa: skill de Alexa, Home Assistant, Core y la app Android Tsukumo (se activa diciendo «Hey Jarvis»). Los checks corren en GitHub Actions (`.github/workflows/checks.yml`) y también se pueden ejecutar en local con los comandos de abajo.

## Mapa

- Skill de Alexa: `skill/` (`skill/README.md`).
- Core: `core/` (`core/README.md`).
- App: `android/` (`android/README.md`).
- Home Assistant: `ha/` (`ha/README.md`); un módulo por carpeta en `ha/modulos/`, y `ha/armar.py` los junta.
- Palabra de activación: `wakeword/`.
- Encargos en el Mac: `host/puente/`.
- Aire por infrarrojo: `ha/README.md`, `core/README.md` (`solo_envio`).

## Checks

```sh
scripts/check.sh <core|skill|puente|ha|app|conjuntas|guarda|todo>
```

La cobertura de la skill tiene piso 97 % (`skill/pyproject.toml`). `ha` corre `ha/tests` y, solo si Docker ya responde, `./ha/check.sh`, que no toca una instalación real; si no, la última línea avisa que quedó sin correr. `conjuntas` comprueba que ninguna parte (`core`, `skill`, `android`, `ha`, `host/puente`, `wakeword`) use archivos de otra (solo `contratos/` es común) y que los paquetes de la app no dependan en círculo, y corre `pruebas-conjuntas/`. `guarda` busca datos personales y claves (excepciones en `scripts/guarda-excepciones.txt`; opcionalmente con tu lista local en `JARVIS_GUARDA_PRIVADA`). `app` no usa el dispositivo; `JARVIS_GRADLE_ENVOLTORIO` antepone un comando a Gradle.

## Pruebas

- TDD: primero el test que falla, después el código. En el informe van la salida roja y la verde.
- Código que toca APIs de Android (AudioTrack, AudioRecord, Keystore, WebRTC, roles, servicio en primer plano, Direct Boot) lleva `androidTest` en un dispositivo. Un test JVM con fakes no prueba la plataforma.
- Toda prueba instrumentada corre solo sobre la variante aislada `.cobertura`, con `ADB_SERIAL=<serial> ./cobertura.sh` o instalando a mano los dos APK `.cobertura` y usando `CoberturaTestRunner`. El corredor comprueba el paquete destino en `onCreate`, antes de cargar ninguna clase de prueba, y lanza un error si no termina en `.cobertura`. Nunca corras `am instrument` contra `app.tsukumo.live`: contra la app real las pruebas pueden borrar el registro de Core, el reporte de la última sesión y las transcripciones, además de preferencias, Keystore o notificaciones.
- Nunca `connectedAndroidTest` ni `connectedDebugAndroidTest`: al terminar desinstalan la app y borran el registro de Core.
- `CoberturaTestRunner` deja puesta la marca `call_volume_applied_once` en `.cobertura` antes de cargar pruebas y aborta si no puede. `CallVolumeDeviceTest` cambia el volumen real y solo corre con `-e call_volume_device true`; sin ese argumento se salta.
- El paquete `.cobertura` no detiene el `WakeWordService` de la app instalada y se desinstala al cerrar. Cualquier `am instrument` contra `app.tsukumo.live` sí detiene la escucha.

## Reglas

- Código, prompts y valores por defecto sin personas, sitios, dispositivos ni rutas de una casa concreta. Eso va en configuración o en el texto del encargo.
- Secretos, tokens, claves y `config.toml` reales fuera de git. No leer configs vivas del host salvo que la tarea lo pida.
- Grabaciones, transcripciones y audio personales no se commitean ni salen de la máquina de prueba.
- Chat no tiene herramientas. Control solo corre si el Echo está en `[devices]` y `input_boolean.asistente_control` está encendido. El modelo no elige su permiso.
- Toda acción de casa exige `input_boolean.asistente_control`. El modelo nombra claves de configuración, nunca un `entity_id`.
- El anillo de audio se vacía a 1,5× tiempo real, no en ráfaga. Una ráfaga pierde la primera orden. Detalle: `android/README.md`, «Conversación con Tsukumo Live».
- En el refactor, un PR mueve código o lo simplifica, nunca las dos cosas. Cada defecto va en su propio PR, con una prueba que primero falle.
- En commits, PR, issues y docs no se nombra qué modelo o herramienta hizo el trabajo. Las menciones declarativas del producto sí van.
