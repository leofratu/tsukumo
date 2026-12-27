# Tsukumo

[![Checks](https://github.com/pablojacobi/tsukumo/actions/workflows/checks.yml/badge.svg?branch=master)](https://github.com/pablojacobi/tsukumo/actions/workflows/checks.yml)
[![Licencia: MIT](https://img.shields.io/badge/licencia-MIT-232B5C.svg)](LICENSE)
[English](README.md)

<img src="docs/assets/tsukumo-icono.svg" alt="Ícono del farol de Tsukumo" width="96" align="right">

**Un asistente de voz propio para tu casa.** Tsukumo es un servidor pequeño (Core) más una app Android
que escucha «Hey Jarvis», conversa con un proveedor de voz usando tu propia clave, recuerda lo que le
pides, pone recordatorios y, si quieres, controla tu casa a través de Home Assistant. Corre en tu propia
máquina; no hay cuenta ni servicio en la nube de Tsukumo.

**Estado: alfa (`0.0.1`).** Es un proyecto personal, compartido tal como está. Hoy la voz habla **solo en
español** y la mayor parte de la documentación detallada de cada parte sigue en español.

<!-- Las cuatro caras de la marca: ilustración, no estados de la interfaz de la app. -->
<p>
  <img src="docs/assets/tsukumo-expresion-escuchando.svg" alt="Tsukumo escuchando" width="48">
  <img src="docs/assets/tsukumo-expresion-pensando.svg" alt="Tsukumo pensando" width="48">
  <img src="docs/assets/tsukumo-expresion-hablando.svg" alt="Tsukumo hablando" width="48">
  <img src="docs/assets/tsukumo-expresion-durmiendo.svg" alt="Tsukumo durmiendo" width="48">
</p>

## Qué hace y qué no hace

**Real hoy**

- **Palabra de activación en Android:** «Hey Jarvis» en un dispositivo `arm64-v8a` con Android 11 o
  superior, también con la pantalla bloqueada. La detección se queda en el dispositivo.
- **Conversación en vivo:** el audio va directo de la app al proveedor de voz por WebRTC, usando
  **Gemini Live** por defecto u **OpenAI** como experimento (solo luces). La voz es en español.
- **Memoria, recordatorios, alarmas y temporizadores:** pídele que recuerde u olvide algo; los
  recordatorios suenan en la tablet aunque Core esté caído. La memoria vive en la carpeta de datos de
  Core o en Home Assistant.
- **Control de casa opcional:** luces con `[luces]` y otros aparatos con `[dispositivos]`
  (interruptores, clima, riego, cortinas, tele, parlantes, sensores, scripts y más). Las cortinas están
  implementadas pero aún no se probaron con un aparato real; ver
  [docs/dispositivos/cortina.md](docs/dispositivos/cortina.md). El modelo nombra claves de
  configuración, nunca un `entity_id` de Home Assistant, y toda acción exige
  `input_boolean.asistente_control` encendido.
- **Encargos:** dicta un trabajo; Core lo guarda y el puente de macOS abre un chat de agente (Orca) para
  trabajarlo y reportar avances. Viene apagado; lee [SECURITY.md](SECURITY.md) antes de encenderlo.
- **Camino aparte de Alexa:** una skill de Alexa opcional («Alexa, abre Tsukumo») habla con Home
  Assistant, sin Core. Necesita un endpoint HTTPS público con una ruta secreta.
- **Demos sin red:** `./demo/run.sh` corre el camino real de la skill de Alexa con aparatos falsos y un
  agente de guion; `./demo/core.sh` corre una sesión simulada de Core contra un proveedor falso.

**No hoy**

- **No hay voz local ni modelo de lenguaje local.** El proveedor tiene que aceptar la oferta WebRTC de la
  app; un proveedor que solo ofrezca WebSocket, o una voz local, no sirve porque Core no hace de puente
  de audio. Ver [docs/proveedor-de-voz.md](docs/proveedor-de-voz.md).
- **Todavía no hay voz en inglés.** `[live] idioma` hoy solo acepta `es`; OpenAI también es solo español.
- **No hay APK ni imagen de contenedor publicados.** Compilas la app tú mismo y Core desde su Dockerfile.
- **No hay servicio alojado, cuentas ni descubrimiento de entidades.** Configuras cada clave de aparato a
  mano.
- **El proveedor OpenAI es experimental y solo luces:** sin aparatos, memoria, recordatorios ni encargos.
- **El aire por infrarrojo es solo envío** y no puede leer el estado real del aparato.
- **`confirmar` no es un seguro** y esto no es un sistema de seguridad para puertas, cerraduras ni portones.

## Demo

![Demo de Tsukumo: transcripción sin red del camino de la skill de Alexa](docs/assets/demo.svg)

La transcripción de arriba es la salida real de `./demo/run.sh` (con el título cambiado a «Tsukumo
demo»). Corre el camino real de la petición de la skill de Alexa con la verificación de firma encendida, un
**agente de guion** en lugar del modelo y **aparatos simulados**; nada habla con un Echo, una tele ni una
API pagada reales.

Frases reales en español de esa demo, con su traducción al inglés:

| Español (hoy) | Inglés |
| --- | --- |
| «Hola» | “Hi” |
| «Enciende la luz de la sala» | “Turn on the living-room light” |
| «Sube el volumen del televisor a 30» | “Set the TV volume to 30” |
| «Abre YouTube en el televisor» | “Open YouTube on the TV” |

## Inicio rápido

Hacen falta `git`, [`uv`](https://docs.astral.sh/uv/) y `curl` en macOS o Linux. Docker es opcional
(Linux); sin Docker hace falta Python 3.12 o superior. Para compilar la app Android necesitas además
JDK 17 y el SDK de Android (ver [android/README.md](android/README.md)).

Para probarlo sin claves ni aparatos primero: `./demo/run.sh` y `./demo/core.sh`
([demo/README.md](demo/README.md)).

1. **Crea la configuración.** Desde la raíz del repositorio:

   ```sh
   ./setup.sh
   ```

   Pide tu clave del proveedor, la dirección LAN de este equipo y tu zona horaria, y escribe
   `~/.config/nucleo/config.toml`, `~/.config/nucleo/gemini_key`, `~/.local/share/nucleo` y `.env`
   (archivos privados; no los commitees).

2. **Arranca Core** (elige una):

   Con Docker (Linux; [`compose.yaml`](compose.yaml)):

   ```sh
   docker compose up -d --build
   docker compose logs core   # muestra url= y pin=
   docker compose exec core nucleo --enroll tablet --data ~/.local/share/nucleo
   ```

   Sin Docker:

   ```sh
   cd core && uv run python -m nucleo --config ~/.config/nucleo/config.toml
   # en otra terminal, desde la raíz del repositorio:
   cd core && uv run python -m nucleo --enroll tablet --data ~/.local/share/nucleo
   ```

   `--enroll` imprime el token del aparato una sola vez. Sin Docker, Core se queda en primer plano. Core
   acepta solo una dirección LAN: **nunca lo expongas a internet**. Anota el `url=`, el `pin=` y el
   `token=` que imprime.

3. **Compila e instala la app** (opcional para una conversación real):

   ```sh
   cd android
   ./gradlew assembleDebug
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```

   Abre la app, escribe la URL, el pin y el token, pulsa **Empezar a escuchar**, da permiso de micrófono
   y di **«Hey Jarvis»**. Si no arranca al primer intento, mira [android/README.md](android/README.md).

4. **Opcional: conecta tu casa.** Instala en Home Assistant los paquetes que quieras
   ([ha/README.md](ha/README.md)) y copia a tu `config.toml` los ejemplos de `[home_assistant]`, `[luces]`
   y `[dispositivos.*]` desde [`core/config.example.toml`](core/config.example.toml).

La preparación y los checks de cada parte están en [docs/development.md](docs/development.md) (en inglés).

## Arquitectura

```mermaid
flowchart LR
  App["App Android<br/>palabra de activación, micrófono, UI"]
  Core["Core<br/>HTTPS, certificado autofirmado + pin"]
  Provider["Proveedor de voz<br/>Gemini Live (defecto)<br/>OpenAI (experimental)"]
  Store["Datos locales<br/>memoria, recordatorios, presupuesto"]
  HA["Home Assistant<br/>opcional"]
  Bridge["Puente / ejecutor propio<br/>opcional"]
  Agent["Agente en un Mac<br/>(Orca, por ejemplo)"]
  Echo["Echo con Alexa"]
  Skill["Skill de Alexa<br/>camino aparte"]

  App <-->|"HTTPS + pin: enrolar, eventos, sesión, herramientas, recordatorios"| Core
  App <-->|"audio por WebRTC, directo"| Provider
  Core -->|"abre y renueva la sesión"| Provider
  Core --> Store
  Core -->|"REST; toda acción de casa revisa asistente_control"| HA
  Core -->|"encargos si están encendidos"| Bridge
  Bridge --> Agent
  Echo -->|"ruta secreta pública"| Skill
  Skill --> HA
```

Más detalle —flujo de una conversación, de una acción de casa y de un encargo, límites de confianza y
dónde está cada cosa en el código— en [docs/architecture.md](docs/architecture.md) (en inglés).

## Partes y capacidades reales

| Carpeta | Qué es y qué funciona hoy | Necesita |
| --- | --- | --- |
| [`core/`](core/README.md) | Core: servidor HTTPS con enrolamiento y pin, sesiones de voz en vivo, herramientas, memoria, recordatorios/alarmas/temporizadores, cola de encargos, registro de gasto y control opcional de Home Assistant | Una clave del proveedor de voz |
| [`android/`](android/README.md) | App Android: palabra de activación, servicio de micrófono en primer plano (también bloqueada), conversación WebRTC, enrolamiento con URL/pin/token, sonido local de recordatorios | Core; JDK 17 + SDK de Android para compilar |
| [`host/puente/`](host/puente/README.md) | Puente para macOS: consulta a Core, abre un chat de Orca con un agente por encargo, reporta estado y preguntas | Core, Orca |
| [`ha/`](ha/README.md) | Paquetes de Home Assistant (agentes de voz, memoria, tele, avisos, vigía, recordatorios) e integración de aire por infrarrojo (solo envío) | Home Assistant |
| [`skill/`](skill/README.md) | Skill de Alexa que habla con Home Assistant por una sola ruta secreta | Home Assistant, Alexa, endpoint HTTPS público |
| [`wakeword/`](wakeword/README.md) | Receta y scripts para entrenar un modelo propio «Oye Jarvis»; los pesos entrenados no están en este repo | Una máquina de entrenamiento |
| [`contratos/`](contratos/README.md) | Peticiones y respuestas de ejemplo comunes a las partes | — |
| [`demo/`](demo/README.md) | Demos sin red (`run.sh` para la skill, `core.sh` para Core contra un proveedor falso) | `uv` |

Qué se puede usar por separado:

- **Core y la app:** conversación, memoria, recordatorios, alarmas y temporizadores. Sin luces ni Home
  Assistant.
- **La skill de Alexa** con Home Assistant, sin Core.
- **Los encargos:** Core más el puente (o [tu propio ejecutor](docs/ejecutor.md)). Sin Home Assistant,
  salvo para el aviso al teléfono.

## Requisitos

| Parte | Mínimo |
| --- | --- |
| Core | Linux o macOS; Python 3.12–3.14 con `uv`, o Docker en Linux. HTTPS saliente al proveedor; entrada solo desde tu red local |
| App Android | Un dispositivo `arm64-v8a` con Android 11 (API 30) o superior. Para compilar: JDK 17, SDK de Android (plataforma 36; Gradle/NDK/CMake los baja el wrapper) |
| Paquetes de Home Assistant | Home Assistant 2026.12 (ver [ha/README.md](ha/README.md)) |
| Puente | macOS con [Orca](https://github.com/stablyai/orca); Python 3.11 o superior. Otro sistema necesita [un ejecutor propio](docs/ejecutor.md) |
| Skill de Alexa | Cuenta de Amazon Developer, un Echo y un endpoint HTTPS público con ruta secreta (por ejemplo Tailscale Funnel) |
| Proveedor | Tu propia clave de la API de Gemini; la clave de OpenAI solo para el proveedor experimental |

El modelo de activación por defecto de la app es el público de microWakeWord **«Hey Jarvis»**
(Apache-2.0). El modelo español propio de `wakeword/` es personal y sus pesos no se publican.

## Proveedores de voz y voz local

- **`gemini`** (defecto): Gemini Live por WebRTC. Acepta llamadas a herramientas, renovar una conversación
  larga, voz en español y búsqueda de Google opcional. Modelo: `gemini-live-1`.
- **`openai`** (experimental): solo luces, solo español; sin aparatos, memoria, recordatorios ni encargos.

**Por qué hoy no hay voz local:** al oír la palabra de activación, la app manda su propia oferta WebRTC a
través de Core y después lleva el audio **directo** con el proveedor. Core no hace de puente de audio, así
que el proveedor tiene que aceptar la oferta SDP de la app y devolver una respuesta. Los proveedores que
solo ofrecen WebSocket y los modelos locales no calzan con ese camino, y la app solo conoce los dialectos
de canal de datos `gemini` y `openai`. Detalle y cómo agregar uno:
[docs/proveedor-de-voz.md](docs/proveedor-de-voz.md).

## Configuración esencial

Todo vive en `~/.config/nucleo/config.toml` (lo crea `./setup.sh`). El archivo completo y comentado es
[`core/config.example.toml`](core/config.example.toml); el comportamiento está en
[core/README.md](core/README.md).

| Tabla | Clave | Qué hace |
| --- | --- | --- |
| `[server]` | `host`, `port`, `data_dir` | Una sola dirección LAN (Core rechaza `0.0.0.0` y `::`), puerto HTTPS (8443 por defecto), carpeta de datos |
| `[live]` | `provider`, `idioma` | `gemini` u `openai`; idioma de la voz, hoy solo `es` |
| `[gemini]` | `key_file`, `model`, `voice`, `language`, `max_seconds`, `thinking_level`, `google_search` | Archivo de la clave del proveedor y ajustes de voz; `place` es opcional |
| `[budget]` | `day_limit_usd`, `total_limit_usd`, `timezone` | Límites estimados del registro de gasto y zona horaria para recordatorios y corte del día |
| `[recordatorios]` | `enabled`, `max_activos`, `texto_max` | Recordatorios, alarmas y temporizadores |
| `[home_assistant]` | `url`, `token_file`, `control_flag_entity`, `timeout_seconds`, `confirm_seconds` | Conexión opcional a Home Assistant; necesaria para `[luces]` y `[dispositivos.*]` |
| `[luces]` | `nombre = "switch.ejemplo"` | Luces/interruptores opcionales; solo dominios `light` y `switch` |
| `[dispositivos.<nombre>]` | `tipo`, `entidad`, `descripcion`, `confirmar` | Aparatos opcionales; el modelo solo puede nombrar estas claves |
| `[memoria]` | `donde` | `local` guarda las notas en `data_dir`; si no, se usa Home Assistant cuando está configurado |
| `[encargos]` | `enabled`, `activos`, `por_dia`, `avisos` | Encargos (apagados por defecto) y avisos al teléfono opcionales |
| `[sideband]` | `settle_ms`, `max_wait_ms` | Tiempos del sideband experimental de OpenAI |

`.env` (en la raíz del repositorio, lo escribe `./setup.sh`) lo lee Docker Compose. Fija `CORE_UID` y
`CORE_GID`, el usuario del host que el contenedor usa para leer `~/.config/nucleo` y escribir en
`~/.local/share/nucleo`; ver [`.env.example`](.env.example). Para preparar sin interacción, `./setup.sh`
también acepta `NUCLEO_GEMINI_KEY`, `NUCLEO_HOST` y `NUCLEO_TIMEZONE`.

## Privacidad y seguridad

**Qué sale de tu máquina**

- **El audio de la conversación** va de la app directo a tu proveedor de voz por WebRTC, incluidos hasta
  1,5 segundos antes de la palabra de activación y lo que digas mientras conecta la sesión. Ese audio queda
  sujeto a los términos del proveedor y no pasa por Core.
- **Hacia Core:** la negociación de la sesión, las llamadas a herramientas y, según el proveedor, las
  transcripciones o los argumentos de las herramientas. Con Gemini, las búsquedas web (si están activadas)
  salen a Google.
- **Hacia Home Assistant:** texto de memoria y recordatorios cuando Home Assistant está configurado;
  órdenes de la casa solo cuando lo configuras.
- **Hacia un ejecutor de encargos:** el texto dictado del encargo, solo con `[encargos] enabled = true`.
- **La skill de Alexa** necesita un endpoint HTTPS público con ruta secreta, a diferencia de Core. Publica
  solo esa ruta, nunca Home Assistant.

**Qué se queda local**

- La detección de la palabra de activación corre en el dispositivo y no se envía audio del micrófono
  mientras no haya activación. Al activarse, se envían al proveedor hasta 1,5 s previos junto con la
  conversación.
- Core guarda notas de memoria, recordatorios y encargos **sin cifrar** en su carpeta de datos (o las
  notas en Home Assistant). Protege esa máquina y sus respaldos.
- Los tokens de aparato se guardan solo como hash SHA-256; la clave del proveedor y el token de Home
  Assistant viven en archivos de la máquina de Core (o del host de la skill) y nunca se mandan a la app.
- El certificado TLS es autofirmado; la app acepta solo el pin que Core imprime al arrancar.

**La variante debug de la app guarda transcripciones** de las conversaciones en el dispositivo (las
últimas 30), guarda siempre el reporte de la última sesión y, si marcas la opción, también audio. Es
depurable y permite HTTP sin cifrar. La variante **release** no guarda transcripciones, reporte ni audio,
pero tienes que firmarla tú. Detalle: [android/README.md](android/README.md).

**Los límites de gasto son estimaciones, no un tope de la factura.** Por defecto `[budget]` limita a 2 USD
por día y 20 USD en total, y Core lo anota al abrir o renovar una sesión. Pon además un límite duro de
gasto en el proyecto del proveedor. Con Gemini, Core no puede terminar una conversación remota ya abierta;
el vencimiento de la última renovación y el límite del proveedor son el respaldo.

**Nunca expongas Core a internet** —sin port forwarding ni túnel público. Déjalo detrás de un firewall en
tu red local. La skill de Alexa es la excepción: necesita una ruta secreta pública hacia Home Assistant.
El puente incluido confía en Core, y lo que el modelo entienda como encargo se hace, también si oyó mal;
`confirmar` no es un seguro. Lee [SECURITY.md](SECURITY.md) antes de encender el control de casa o los
encargos.

## Tu clave, los términos de Google

Cada persona usa su propia clave y acepta los términos de Google. Dicen que la API de Gemini no es para
uso de consumo y que, en el nivel gratuito, Google puede usar y revisar tu contenido:
<https://ai.google.dev/gemini-api/terms>.

La versión es una sola para todo el repo; para cambiarla, edita los sitios que lista
[`scripts/tests/test_version.py`](scripts/tests/test_version.py), que falla si difieren.

## Hoja de ruta

Corta y honesta, sin fechas: voz en inglés, un APK firmado, una palabra de activación propia entrenada
con datos publicables, más proveedores de voz y la voz local como investigación. Ver [ROADMAP.md](ROADMAP.md).

## Cómo contribuir

Las issues y los pull requests en español o inglés son bienvenidos. Parte por
[CONTRIBUTING.md](CONTRIBUTING.md), busca las etiquetas `good first issue` y `help wanted`, y revisa
[docs/development.md](docs/development.md) (en inglés) para preparar cada parte y correr los checks. Hay CI
en GitHub Actions: [`.github/workflows/checks.yml`](.github/workflows/checks.yml); los mismos checks se
corren en local.

## Más

[Changelog](CHANGELOG.md) · [Cómo contribuir](CONTRIBUTING.md) · [Código de conducta](CODE_OF_CONDUCT.md) ·
[Seguridad](SECURITY.md) · [Licencia (MIT)](LICENSE) · [Avisos de terceros](THIRD_PARTY_NOTICES.md)
