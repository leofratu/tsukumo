# Tsukumo

[![Checks](https://github.com/pablojacobi/tsukumo/actions/workflows/checks.yml/badge.svg?branch=master)](https://github.com/pablojacobi/tsukumo/actions/workflows/checks.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-232B5C.svg)](LICENSE)
[Español](README.es.md)

<img src="docs/assets/tsukumo-icono.svg" alt="Tsukumo lantern icon" width="96" align="right">

**A self-hosted voice assistant for your home.** Tsukumo is a small server (Core) plus an Android app
that listens for “Hey Jarvis”, talks to a voice provider with your own key, remembers what you ask,
sets reminders and, if you want, controls your house through Home Assistant. It runs on your own
machine; there is no Tsukumo account or cloud service.

**Status: alpha (`0.0.1`).** A personal project shared as is. The voice speaks **Spanish only** today,
and most detailed documentation inside each part is still in Spanish.

<!-- The four faces of the mark: artwork only, not app UI states. -->
<p>
  <img src="docs/assets/tsukumo-expresion-escuchando.svg" alt="Tsukumo listening" width="48">
  <img src="docs/assets/tsukumo-expresion-pensando.svg" alt="Tsukumo thinking" width="48">
  <img src="docs/assets/tsukumo-expresion-hablando.svg" alt="Tsukumo speaking" width="48">
  <img src="docs/assets/tsukumo-expresion-durmiendo.svg" alt="Tsukumo sleeping" width="48">
</p>

## What it does — and what it does not

**Real today**

- **Wake word on Android:** “Hey Jarvis” on an `arm64-v8a` device with Android 11 or later, including
  with the screen locked. Detection stays on the device.
- **Live conversation:** audio goes directly from the app to the voice provider over WebRTC, using
  **Gemini Live** by default or **OpenAI** as an experiment (lights only). The voice is Spanish.
- **Memory, reminders, alarms and timers:** ask it to remember or forget something; reminders sound on
  the tablet even if Core is down. Memory lives in Core’s data directory or in Home Assistant.
- **Optional home control:** lights through `[luces]`, and other devices through `[dispositivos]`
  (switches, climate, irrigation, covers, TV, speakers, sensors, scripts and more). Covers are
  implemented but not yet tested on real hardware; see
  [docs/dispositivos/cortina.md](docs/dispositivos/cortina.md). The model names configuration keys,
  never Home Assistant entity ids, and every action requires `input_boolean.asistente_control` to be
  on.
- **Work requests:** dictate a task; Core stores it, and the macOS bridge opens an agent chat (Orca) to
  work on it and report progress. Off by default; see [SECURITY.md](SECURITY.md) before enabling.
- **Separate Alexa path:** an optional Alexa skill (“Alexa, abre Tsukumo”) talks to Home Assistant,
  without Core. It needs a public HTTPS endpoint with a secret path.
- **Offline demos:** `./demo/run.sh` runs the real Alexa skill request path with stubbed devices and a
  scripted agent; `./demo/core.sh` runs a simulated Core session against a fake provider.

**Not today**

- **No local voice or local language model.** Providers must accept the app’s WebRTC offer; a provider
  that only offers WebSocket, or a local voice, is not supported because Core does not relay audio. See
  [docs/proveedor-de-voz.md](docs/proveedor-de-voz.md).
- **No English voice yet.** `[live] idioma` currently accepts only `es`; OpenAI is Spanish only too.
- **No published APK or container image.** You build the app yourself and build Core from its Dockerfile.
- **No hosted service, accounts or entity discovery.** You configure each device key explicitly.
- **OpenAI provider is experimental and lights only:** no devices, memory, reminders or work requests.
- **Infrared climate is send-only** and cannot read back the real appliance state.
- **`confirmar` is not a safety mechanism**, and this is not a security system for doors, locks or gates.

## Demo

![Tsukumo demo: offline transcript of the Alexa skill path](docs/assets/demo.svg)

The transcript above is the real output of `./demo/run.sh` (with the title changed to “Tsukumo demo”).
It runs the actual Alexa skill request path with signature verification on, a **scripted agent** in place
of the model, and **simulated devices**; nothing talks to a real Echo, TV or paid API.

Real Spanish phrases from that demo, with their English translation:

| Spanish (today) | English |
| --- | --- |
| «Hola» | “Hi” |
| «Enciende la luz de la sala» | “Turn on the living-room light” |
| «Sube el volumen del televisor a 30» | “Set the TV volume to 30” |
| «Abre YouTube en el televisor» | “Open YouTube on the TV” |

## Quick start

You need `git`, [`uv`](https://docs.astral.sh/uv/) and `curl` on macOS or Linux. Docker is optional
(Linux); without Docker you need Python 3.12 or later. To build the Android app you also need JDK 17 and
the Android SDK (see [android/README.md](android/README.md)).

To try it without keys or devices first: `./demo/run.sh` and `./demo/core.sh`
([demo/README.md](demo/README.md)).

1. **Create the configuration.** From the repository root:

   ```sh
   ./setup.sh
   ```

   It asks for your provider key, the machine’s LAN address and your timezone, and writes
   `~/.config/nucleo/config.toml`, `~/.config/nucleo/gemini_key`, `~/.local/share/nucleo` and `.env`
   (private files; do not commit them).

2. **Start Core** (choose one):

   With Docker (Linux; [`compose.yaml`](compose.yaml)):

   ```sh
   docker compose up -d --build
   docker compose logs core   # shows url= and pin=
   docker compose exec core nucleo --enroll tablet --data ~/.local/share/nucleo
   ```

   Without Docker:

   ```sh
   cd core && uv run python -m nucleo --config ~/.config/nucleo/config.toml
   # in another terminal, from the repository root:
   cd core && uv run python -m nucleo --enroll tablet --data ~/.local/share/nucleo
   ```

   `--enroll` prints the device token once. Core stays in the foreground without Docker. Core accepts
   only one LAN address — **never expose it to the internet**. Write down the `url=`, `pin=` and
   `token=` it prints.

3. **Build and install the app** (optional for a live conversation):

   ```sh
   cd android
   ./gradlew assembleDebug
   adb install app/build/outputs/apk/debug/app-debug.apk
   ```

   Open the app, enter the URL, pin and token, press **Start listening**, allow the microphone, then say
   **“Hey Jarvis”**. See [android/README.md](android/README.md) if it does not start on the first try.

4. **Optional: connect your house.** Install the packages you want in Home Assistant
   ([ha/README.md](ha/README.md)), then copy the `[home_assistant]`, `[luces]` and
   `[dispositivos.*]` examples from [`core/config.example.toml`](core/config.example.toml) into your
   `config.toml`.

Per-part setup and checks live in [docs/development.md](docs/development.md).

## Architecture

```mermaid
flowchart LR
  App["Android app<br/>wake word, microphone, UI"]
  Core["Core<br/>HTTPS, self-signed certificate + pin"]
  Provider["Voice provider<br/>Gemini Live (default)<br/>OpenAI (experimental)"]
  Store["Local data<br/>memory, reminders, budget"]
  HA["Home Assistant<br/>optional"]
  Bridge["Bridge / custom executor<br/>optional"]
  Agent["Agent on a Mac<br/>(Orca, for example)"]
  Echo["Alexa Echo"]
  Skill["Alexa skill<br/>separate path"]

  App <-->|"HTTPS + pin: enroll, events, session, tools, reminders"| Core
  App <-->|"WebRTC audio, direct"| Provider
  Core -->|"open and renew session"| Provider
  Core --> Store
  Core -->|"REST; every house action checks asistente_control"| HA
  Core -->|"work requests when enabled"| Bridge
  Bridge --> Agent
  Echo -->|"public secret path"| Skill
  Skill --> HA
```

More detail — conversation flow, house action flow, work request flow, trust boundaries and where each
part lives in the code — is in [docs/architecture.md](docs/architecture.md).

## Parts and real capabilities

| Folder | What it is and what works today | Needs |
| --- | --- | --- |
| [`core/`](core/README.md) | Core: HTTPS server with device enrollment and pin, live voice sessions, tools, memory, reminders/alarms/timers, work-request queue, spending ledger, optional Home Assistant control | A voice provider key |
| [`android/`](android/README.md) | Android app: wake word, foreground microphone service (also locked), WebRTC conversation, enrollment with URL/pin/token, local reminder sounds | Core; JDK 17 + Android SDK to build |
| [`host/puente/`](host/puente/README.md) | Bridge for macOS: polls Core, opens an Orca chat with an agent for each work request, reports status and questions | Core, Orca |
| [`ha/`](ha/README.md) | Home Assistant packages (voice agents, memory, TV, notices, watchdog, reminders) and an infrared air-conditioner integration (send-only) | Home Assistant |
| [`skill/`](skill/README.md) | Alexa skill that talks to Home Assistant through a single secret path | Home Assistant, Alexa, public HTTPS endpoint |
| [`wakeword/`](wakeword/README.md) | Training recipe and scripts for a custom “Oye Jarvis” model; the trained weights are not in this repo | A training machine |
| [`contratos/`](contratos/README.md) | Example requests and responses shared between parts | — |
| [`demo/`](demo/README.md) | Offline demos (`run.sh` for the skill, `core.sh` for Core against a fake provider) | `uv` |

What works on its own:

- **Core and the app:** conversation, memory, reminders, alarms and timers. No lights, no Home Assistant.
- **The Alexa skill** with Home Assistant, without Core.
- **Work requests:** Core plus the bridge (or [your own executor](docs/ejecutor.md)). No Home Assistant,
  except for the phone notification.

## Requirements

| Part | Minimum |
| --- | --- |
| Core | Linux or macOS; Python 3.12–3.14 with `uv`, or Docker on Linux. Outbound HTTPS to the provider; inbound access only from your LAN |
| Android app | An `arm64-v8a` device with Android 11 (API 30) or later. To build: JDK 17, Android SDK (platform 36; Gradle/NDK/CMake handled by the wrapper) |
| Home Assistant packages | Home Assistant 2026.12 (see [ha/README.md](ha/README.md)) |
| Bridge | macOS with [Orca](https://github.com/stablyai/orca); Python 3.11 or later. Any other system needs a [custom executor](docs/ejecutor.md) |
| Alexa skill | Amazon Developer account, an Echo, and a public HTTPS endpoint with a secret path (for example Tailscale Funnel) |
| Provider | Your own Gemini API key; OpenAI key only for the experimental provider |

The app’s default wake word is the public microWakeWord **“Hey Jarvis”** model (Apache-2.0). The custom
Spanish model in `wakeword/` is personal and its weights are not published.

## Voice providers and local voice

- **`gemini`** (default): Gemini Live over WebRTC. It supports tool calls, renewing a long conversation,
  Spanish voice output and optional Google Search. Model: `gemini-live-1`.
- **`openai`** (experimental): only lights, Spanish only; no devices, memory, reminders or work requests.

**Why there is no local voice today:** when the app hears the wake word, it sends its own WebRTC offer
through Core and then carries the audio **directly** with the provider. Core does not relay audio, so the
provider must accept the app’s SDP offer and return an answer. WebSocket-only providers and local voice
models do not fit that path, and the app only knows the `gemini` and `openai` data-channel dialects.
Details and how to add one: [docs/proveedor-de-voz.md](docs/proveedor-de-voz.md).

## Configuration essentials

Everything lives in `~/.config/nucleo/config.toml` (created by `./setup.sh`). The full annotated file is
[`core/config.example.toml`](core/config.example.toml); detailed behavior is in [core/README.md](core/README.md).

| Table | Key | What it does |
| --- | --- | --- |
| `[server]` | `host`, `port`, `data_dir` | Single LAN address (Core refuses `0.0.0.0` and `::`), HTTPS port (default 8443), data directory |
| `[live]` | `provider`, `idioma` | `gemini` or `openai`; voice language, currently only `es` |
| `[gemini]` | `key_file`, `model`, `voice`, `language`, `max_seconds`, `thinking_level`, `google_search` | Provider key file and voice settings; `place` is optional |
| `[budget]` | `day_limit_usd`, `total_limit_usd`, `timezone` | Estimated spending ledger limits and the timezone for reminders/day rollover |
| `[recordatorios]` | `enabled`, `max_activos`, `texto_max` | Reminders, alarms and timers |
| `[home_assistant]` | `url`, `token_file`, `control_flag_entity`, `timeout_seconds`, `confirm_seconds` | Optional Home Assistant connection; required for `[luces]` and `[dispositivos.*]` |
| `[luces]` | `nombre = "switch.ejemplo"` | Optional lights/switches; only `light` and `switch` domains |
| `[dispositivos.<name>]` | `tipo`, `entidad`, `descripcion`, `confirmar` | Optional devices; the model can only name these keys |
| `[memoria]` | `donde` | `local` keeps notes in `data_dir`; otherwise Home Assistant is used when configured |
| `[encargos]` | `enabled`, `activos`, `por_dia`, `avisos` | Work requests (off by default) and optional phone notices |
| `[sideband]` | `settle_ms`, `max_wait_ms` | Timing for the experimental OpenAI sideband |

`.env` (at the repository root, written by `./setup.sh`) is read by Docker Compose. It sets `CORE_UID`
and `CORE_GID`, the host user the container uses to read `~/.config/nucleo` and write to
`~/.local/share/nucleo`; see [`.env.example`](.env.example). For unattended setup, `./setup.sh` also
accepts `NUCLEO_GEMINI_KEY`, `NUCLEO_HOST` and `NUCLEO_TIMEZONE`.

## Privacy and security

**What leaves your machine**

- **Audio for the conversation** goes from the app directly to your voice provider over WebRTC, including
  up to 1.5 seconds before the wake word and what you say while the session connects. That audio is
  subject to the provider’s terms and is not routed through Core.
- **To Core:** session negotiation, tool calls and, depending on the provider, transcripts or tool
  arguments. With Gemini, web-search queries (if enabled) go to Google.
- **To Home Assistant:** memory and reminder text when Home Assistant is configured; house-control
  commands only when you configure it.
- **To a work-request executor:** the dictated request text, only when `[encargos] enabled = true`.
- **The Alexa skill** needs a public HTTPS endpoint with a secret path, unlike Core. Publish only that
  path, never Home Assistant.

**What stays local**

- Wake-word detection runs on the device, and no microphone audio is sent while there is no activation.
  Once the wake word triggers, up to the previous 1.5 seconds are sent to the provider along with the
  conversation.
- Core stores memory notes, reminders and work requests **unencrypted** in its data directory (or notes
  in Home Assistant). Protect that machine and its backups.
- Device tokens are stored only as SHA-256 hashes; the provider key and Home Assistant token live in
  files on the Core machine (or the skill host). They are never sent to the app.
- The TLS certificate is self-signed; the app accepts only the pin Core prints at startup.

**The app’s debug build stores transcripts** of conversations on the device (up to the last 30), always
stores the last session report, and optionally stores audio if you tick the option. It is debuggable and
allows cleartext HTTP. The **release** build stores no transcripts, report or audio, but you have to sign
it yourself. Details: [android/README.md](android/README.md).

**Spending limits are estimates, not a cap on your bill.** The default `[budget]` limits are 2 USD per
day and 20 USD in total, recorded by Core when it opens or renews a session. Also set a hard spending
limit in your provider project. With Gemini, Core cannot end an already open remote conversation; the
last renewal expiry and your provider’s spend limit are the backstops.

**Do not expose Core to the internet** — no port forwarding, no public tunnel. Keep it behind a firewall
on your LAN. The Alexa skill is the exception: it needs one public secret path to Home Assistant. The
included bridge trusts Core, and whatever the model hears as a work request gets done, including a
misheard phrase; `confirmar` is not a safety mechanism. Read [SECURITY.md](SECURITY.md) before enabling
house control or work requests.

## Your key, Google’s terms

Each person uses their own key and accepts Google’s terms. They say the Gemini API is not for consumer
use, and that on the free tier Google may use and review your content:
<https://ai.google.dev/gemini-api/terms>.

The version is the same for every part; to change it, edit the places listed in
[`scripts/tests/test_version.py`](scripts/tests/test_version.py), which fails if they differ.

## Roadmap

Short and honest, with no dates: English voice, a signed APK, our own wake word trained on publishable
data, more voice providers, and local voice as research. See [ROADMAP.md](ROADMAP.md).

## Contributing

Issues and pull requests in Spanish or English are welcome. Start with [CONTRIBUTING.md](CONTRIBUTING.md),
look for labels `good first issue` and `help wanted`, and check [docs/development.md](docs/development.md)
for how to set up each part and run the checks. CI runs on GitHub Actions
([`.github/workflows/checks.yml`](.github/workflows/checks.yml)); the same checks run locally.

## More

[Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Code of conduct](CODE_OF_CONDUCT.md) ·
[Security](SECURITY.md) · [License (MIT)](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)
