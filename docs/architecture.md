# Tsukumo architecture

Tsukumo is a small self-hosted stack. The app detects the wake word and talks; Core keeps state and
talks to the provider and Home Assistant; the optional bridge/executor carries work requests; the Alexa
skill is a separate path that does not use Core.

## Parts

| Part | Where | Role |
| --- | --- | --- |
| Core | `core/nucleo/` | HTTPS server (self-signed certificate and SPKI pin), device tokens, live voice sessions, tools, memory, reminders/alarms/timers, work-request queue, spending ledger |
| Android app | `android/app/src/main/java/app/tsukumo/live/` | Wake-word detection, foreground microphone service, WebRTC conversation, enrollment, local reminder alarms |
| Bridge | `host/puente/` | macOS worker that polls Core for work requests and opens an Orca chat with an agent |
| Home Assistant packages | `ha/modulos/` | Optional YAML packages for HA voice agents, memory, TV, notices, watchdog and reminders; `ha/custom_components/tcl_infrared/` is a send-only IR climate integration |
| Alexa skill | `skill/skill_voz/` | Optional Alexa web service that verifies Alexa signatures and forwards to Home Assistant |
| Wake-word training | `wakeword/` | Scripts and recipe for a custom model; trained weights are not in the repo |

The contract shapes shared by parts are in `contratos/`.

## Flow of a conversation

1. `WakeWordService` (`android/app/src/main/java/app/tsukumo/live/wakeword/WakeWordService.kt`) keeps a
   foreground microphone service and runs microWakeWord locally on 16 kHz audio. Detection stays on the
   device and no microphone audio is sent while there is no activation; when the wake word triggers, up
   to the previous 1.5 seconds are sent to the provider along with the conversation.
2. On detection, the app uses its pinned HTTPS connection to Core (`android/.../core/CoreHttpClient.kt`,
   `CertificatePin.kt`): it listens on `GET /v1/live/events` (SSE) and posts its SDP offer to
   `POST /v1/live/session`.
3. `CoreServer` (`core/nucleo/server.py`) checks the device token, reserves the worst-case cost in
   `budget.py`, and asks the configured provider in `core/nucleo/voz/`. With `gemini`, Core creates the
   interaction and exchanges the SDP (`gemini.py`); with the experimental `openai` provider it creates
   the session and attaches the sideband (`openai.py`). The reply carries `provider`, `dialect`,
   `session_id`, `answer_sdp`, `max_seconds` and `idioma`.
4. The app connects WebRTC directly to the provider (`android/.../webrtc/LiveWebRtcSession.kt`). Audio
   travels app ↔ provider and does not pass through Core. With Gemini, tool calls arrive on the provider
   data channel and the app relays them to `POST /v1/live/session/{id}/tool` (`ToolRelay.kt`); Core
   executes them and returns the result. With OpenAI, Core interprets the transcript from the sideband
   and runs the lights tool itself.
5. The app extends a long conversation with `POST /v1/live/session/{id}/renew` and Core reserves another
   slice in `budget.py`. Gemini has no server-side close, so Core asks the app to close and relies on the
   last renewal expiry, token revocation and the provider's hard spend limit as backstops. Expired,
   revoked or stopped sessions emit the SSE `close` event and free the slot.

## Flow of a house action

1. The model names only a configuration key (a light name or `[dispositivos.<name>]` key), never an
   `entity_id`. Tool definitions come from `core/nucleo/herramientas.py`, `luz.py` and
   `dispositivos.py`.
2. Core validates the name, type and action (`tipos/`), checks that the device token is valid, and
   requires `input_boolean.asistente_control` to be on (`ha.py`). If the action is listed in `confirmar`,
   Core asks for a second identical order 2–60 seconds later; the app also reports whether it heard a
   person since the previous call (`hubo_voz`), which Core uses as an extra check, not a guarantee.
3. Core calls Home Assistant over REST (`ha.py`), one service per configured device type, with a
   per-device lock and timeout. It does not discover entities; `core/nucleo/config.py` rejects unknown
   keys, wrong domains and duplicate ids.
4. Core reads the state back and confirms the change when the integration supports it. A device marked
   `solo_envio = true` (IR climate) is send-only, so Core says it sent the order and cannot confirm the
   real state. If Home Assistant is not configured, the house tools are not declared at all.

## Flow of a work request

1. With `[encargos] enabled = true`, the voice model can store a dictated task via the work-request tool.
   `core/nucleo/encargos.py` persists it on disk, enforces the active/daily limits and exposes the
   `/v1/puente/*` routes (`routes` in `rutas_puente.py`) only to a token enrolled with `--role puente`.
2. An executor polls `POST /v1/puente/tomar`. The included bridge (`host/puente/puente.py`) does this
   every 15 seconds on macOS, checks Core's certificate pin, and opens an Orca chat with an agent for the
   task. It reports state changes (`trabajando`, `espera_ok`, `listo`, `fallido`) and questions through
   `POST /v1/puente/encargos/{id}`. A custom executor in any language can use the same HTTPS contract
   (`docs/ejecutor.md`).
3. If Home Assistant is configured, Core sends phone notices on state changes and questions through the
   `asistente_recordatorio_aviso` script. There is no way to answer a question from the notification or
   by voice; the person answers in the agent's chat. Voice can list or cancel requests.
4. Work requests are off by default and there is no confirmation outside the voice conversation: a
   misheard phrase can become a request. The bridge's brief is a prompt, not an enforced limit.

## Trust boundaries

- **App ↔ Core:** HTTPS on the LAN, self-signed certificate pinned by SPKI. Core refuses `0.0.0.0` and
  `::`; it must stay behind a firewall and never be exposed to the internet. Device tokens never expire
  and can be revoked without a restart.
- **App ↔ provider:** audio goes directly to the provider under its terms. The provider key stays on
  Core and is never sent to the app.
- **Core ↔ Home Assistant:** Core and the skill hold a long-lived HA token in a `0600` file; anyone with
  that file can bypass Core's keys and control flag.
- **Core ↔ executor:** the bridge trusts Core. Whoever controls Core or a device token that can talk to
  it can put text in front of an agent on the Mac.
- **Alexa ↔ skill ↔ Home Assistant:** the skill is the only part that needs a public HTTPS endpoint;
  one secret path is published (for example Tailscale Funnel), never Home Assistant itself.
- **On-device data:** the debug app build stores transcripts (and optionally audio) on the device; the
  release build stores none. Core stores memory, reminders and work requests unencrypted in its data
  directory.

## Where things live

| Path | What it contains |
| --- | --- |
| `core/nucleo/server.py` | Core HTTP app, TLS, enrollment, live session routes and SSE |
| `core/nucleo/voz/` | Provider registry and implementations (`gemini.py`, `openai.py`, `contrato.py`) |
| `core/nucleo/herramientas.py` | Tool dispatch and confirmation checks |
| `core/nucleo/luz.py`, `dispositivos.py`, `tipos/` | Lights and device types |
| `core/nucleo/memoria*.py`, `recordatorios.py`, `encargos.py`, `budget.py` | Persistent state |
| `core/nucleo/ha.py` | Home Assistant REST and script calls |
| `core/nucleo/gemini_live.py` | Gemini interaction/WebRTC handshake |
| `android/app/src/main/java/app/tsukumo/live/wakeword/` | Wake-word service and model runtime |
| `android/app/src/main/java/app/tsukumo/live/webrtc/` | WebRTC session and provider dialects |
| `android/app/src/main/java/app/tsukumo/live/core/` | Pinned Core client, enrollment, SSE |
| `android/app/src/main/java/app/tsukumo/live/reminders/` | Reminder client, store and local alarms |
| `host/puente/` | macOS bridge and its Orca CLI wrapper |
| `skill/skill_voz/` | Alexa request verification and Home Assistant client |
| `ha/modulos/`, `ha/armar.py` | Home Assistant packages and packer |
| `demo/run_demo.py`, `demo/run.sh` | Offline skill demo |
| `scripts/check.sh`, `scripts/guarda.sh`, `scripts/separacion.py` | Local checks and privacy guard |
