# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project uses
[Semantic Versioning](https://semver.org/) once it leaves alpha. Dates are UTC.

## [0.0.1] - 2026-12-27

Initial public alpha. Shared as is; interfaces, configuration keys and behavior may change without
notice. The voice speaks Spanish only today.

### Added

- **Core** (`core/`): HTTPS server with self-signed certificate and SPKI pin, device enrollment and
  revocation, Gemini Live voice sessions (default), experimental OpenAI provider (lights only), optional
  Home Assistant lights and device control with `input_boolean.asistente_control`, memory, reminders,
  alarms and timers, work-request queue, spending ledger, and `--check` configuration validation.
- **Android app** (`android/`): local microWakeWord detection (“Hey Jarvis”), foreground microphone
  service that also works with the screen locked, WebRTC conversation, enrollment with URL/pin/token,
  local reminder alarms, and an isolated coverage test variant.
- **Bridge** (`host/puente/`): macOS bridge that polls Core and opens Orca agent chats for work requests.
- **Home Assistant** (`ha/`): voice-agent, memory, TV, volume, reminders, notice and watchdog packages,
  plus a send-only infrared air-conditioner integration.
- **Alexa skill** (`skill/`): optional Alexa web service with request signature verification and a
  single secret path to Home Assistant.
- **Wake-word training** (`wakeword/`): recipe, scripts and results for a custom “Oye Jarvis” model; the
  trained weights are not published.
- **Offline demos** (`demo/`): `demo/run.sh` for the Alexa skill path and `demo/core.sh` for a simulated
  Core session against a fake provider.
- **Developer tooling**: `scripts/check.sh` per-area checks, privacy guard, cross-part separation check,
  and GitHub Actions workflow.
- **Documentation**: English and Spanish READMEs, architecture and development guides, contributing
  guide, code of conduct, roadmap, security policy and third-party notices.

[0.0.1]: https://github.com/pablojacobi/tsukumo/releases/tag/v0.0.1
