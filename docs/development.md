# Development

Nothing here needs real provider keys or real devices. Detailed part documentation is in Spanish:
[`core/README.md`](../core/README.md), [`android/README.md`](../android/README.md),
[`skill/README.md`](../skill/README.md), [`ha/README.md`](../ha/README.md),
[`host/puente/README.md`](../host/puente/README.md), [`demo/README.md`](../demo/README.md).

## Prerequisites by part

| Part | Needed |
| --- | --- |
| Core | `uv` (Python 3.12–3.14), Node and a JDK for `scripts/check.sh core` |
| Skill | `uv` (Python 3.14 in CI) |
| Bridge | Python 3.11 or later, standard library only |
| Home Assistant | `uv`, Python 3.14; Docker only if it is already running |
| Android app | JDK 17 and the Android SDK (platform 36); Gradle downloads NDK/CMake |
| Cross-part checks | `uv`, `git`, `python3` |
| Privacy guard | `git`, `python3`; `gitleaks` is optional |

The Android build needs `ANDROID_HOME` (or `android/local.properties` with `sdk.dir=…`); see
[`android/README.md`](../android/README.md). The app builds for `arm64-v8a` and Android 11+.

To prepare Core configuration without the interactive assistant, run `./setup.sh` with
`NUCLEO_GEMINI_KEY`, `NUCLEO_HOST` and `NUCLEO_TIMEZONE` set; it creates `~/.config/nucleo/config.toml`,
`~/.config/nucleo/gemini_key`, `~/.local/share/nucleo` and `.env` (`CORE_UID` and `CORE_GID` for Docker
Compose). Use a fake key and `127.0.0.1` for experiments.

## Run the checks

From the repository root:

```sh
scripts/check.sh <core|skill|puente|ha|app|conjuntas|guarda|todo>
```

- `core`: `pytest` in `core/` plus the Node/WebRTC end-to-end script (`e2e.mjs`).
- `skill`: `pytest` with coverage in `skill/` plus the smoke demo.
- `puente`: `python3 -m unittest discover -s host/puente/tests`.
- `ha`: `ha/tests`; runs `./ha/check.sh` in Docker only if Docker is already available.
- `app`: `./gradlew assembleDebug test assembleDebugAndroidTest lintDebug` (does not use a device).
- `conjuntas`: `scripts/separacion.py` (no part may import or read another part's files; only
  `contratos/` is shared, and app packages must not depend on each other in a cycle) plus
  `pruebas-conjuntas/`.
- `guarda`: the tests in `scripts/tests` and `scripts/guarda.sh`, which looks for personal data and keys.

Before pushing, run at least:

```sh
python3 -m unittest discover -s scripts/tests
scripts/check.sh guarda
scripts/check.sh conjuntas
```

`scripts/check.sh todo` runs every area. It needs the Android SDK for `app`; on a machine without it, run
the other areas individually.

`scripts/guarda.sh` also accepts a private list of literal terms in `JARVIS_GUARDA_PRIVADA` (one term per
line, outside the repo) to check for home-specific names, addresses or paths. The workflow in
`.github/workflows/checks.yml` runs the same checks on GitHub Actions.

## Test without keys

- **Offline skill demo:** `./demo/run.sh` runs the real `skill_voz` request path with signature
  verification on, a scripted agent and stub devices. No network, no keys.
- **Simulated Core session:** `./demo/core.sh` runs Core against a fake provider in a temporary
  directory with the minimal configuration. No keys, no devices.
- **Core tests:** `core/e2e_fake.py` is the fake Gemini/OpenAI provider used by the test suite and by
  manual experiments. Use made-up values (`127.0.0.1`, `192.0.2.0/24`, fake keys).
- **Bridge tests:** `host/puente/tests` use fake Core clients and a fake `orca`/`launchctl`; they do not
  touch a real installation.
- **Android JVM tests:** run with `scripts/check.sh app`; they use fakes and do not touch the platform.
  Instrumented tests that use Android APIs must run only on the isolated `.cobertura` variant (read
  [`AGENTS.md`](../AGENTS.md) first); never run `connectedAndroidTest` against the real app.

## Adding things

- **Device type:** use `core/nucleo/tipos/cortina.py` as the model; the checklist is in
  [`docs/dispositivos/cortina.md`](dispositivos/cortina.md#para-aportar-otro-tipo).
- **Voice provider:** one module in `core/nucleo/voz/` plus an entry in `voz/registro.py`; a new
  data-channel dialect also needs app work. Guide: [`docs/proveedor-de-voz.md`](proveedor-de-voz.md).
- **Work-request executor:** any language over HTTPS with a `--role puente` token and pin checking.
  Guide with a `curl` example: [`docs/ejecutor.md`](ejecutor.md).

## Rules that matter in review

- No personal data, places, devices, addresses, home paths or keys in code, tests, prompts or docs.
- Test first: write the failing test, then the code, and show both results in the pull request.
- A refactoring pull request either moves code or simplifies it, not both. Each defect gets its own pull
  request with a test that fails first.
- Keep the parts independent: a part may not read another part's files; `contratos/` is the shared
  contract surface.
