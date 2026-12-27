# Contributing

Issues and pull requests in Spanish or English are welcome. Detailed documentation inside each part is
mostly in Spanish; the top-level READMEs and the architecture and development guides are in English.

## Where to start

- Look for issues labelled **`good first issue`** and **`help wanted`**. Maintainers add these labels;
  if you are unsure whether an issue is still open, ask in the issue.
- Small documentation fixes, offline demo improvements and tests that need no keys or devices are good
  first contributions.
- Read [`docs/development.md`](docs/development.md) for how to set up each part and run the checks.
- Report security issues privately through
  [GitHub private vulnerability reporting](https://github.com/pablojacobi/tsukumo/security/advisories/new),
  not in a public issue. See [`SECURITY.md`](SECURITY.md).
- By participating you agree to follow the [`CODE_OF_CONDUCT.md`](CODE_OF_CONDUCT.md).

## Checks

CI runs on GitHub Actions (`.github/workflows/checks.yml`). The same checks run locally, and the local
checks are the proof:

```sh
scripts/check.sh <core|skill|puente|ha|app|conjuntas|guarda|todo>
python3 -m unittest discover -s scripts/tests
```

- `core` needs `uv`, Node and a JDK; `app` needs JDK 17 and the Android SDK; `ha` validates with Docker
  only if it is already running. More detail and key-free testing: [`docs/development.md`](docs/development.md).
- Test first: write the failing test, then the code, and show both outputs in the pull request.
- Code that uses Android platform APIs also needs an instrumented test on a device, on the isolated
  `.cobertura` variant only. Read [AGENTS.md](AGENTS.md) before running any: against the real app, tests
  can delete its data.
- No personal data, places, devices, addresses or home-specific paths in code, prompts, tests or docs. Run
  `scripts/check.sh guarda` before pushing. Never commit keys, tokens or real configuration files.
- No part may use files from another; only `contratos/` is shared (`scripts/check.sh conjuntas`).
- A refactoring pull request either moves code or simplifies it, not both. Fix each defect in its own pull
  request, with a test that fails first.
## Add a device type

A device type teaches Core a new kind of thing to control through Home Assistant. Use the cover as the model:
add `core/nucleo/tipos/<type>.py` and its phrases, register both, add its tests, and document it. The
full list of files is in [`docs/dispositivos/cortina.md`](docs/dispositivos/cortina.md#para-aportar-otro-tipo).
Another device of an existing type is only configuration.

## Add a voice provider

A provider is one file in `core/nucleo/voz/` and one entry in `voz/registro.py`. It has to accept the
app's WebRTC offer (WebSocket-only and local voice are not supported), and a new data channel dialect also
needs work in the app. Guide: [`docs/proveedor-de-voz.md`](docs/proveedor-de-voz.md).

## Add an executor

An executor takes dictated work requests from Core over HTTPS, does them and reports back, in any language.
It needs a token enrolled with `--role puente` and must check the certificate pin. Guide, with a `curl`
example: [`docs/ejecutor.md`](docs/ejecutor.md).
