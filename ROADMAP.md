# Roadmap

Tsukumo is an alpha personal project shared as is. This list is a direction, not a promise: there are no
dates, and items may change or be dropped.

## Next

- **English voice.** Today the voice speaks Spanish only (`[live] idioma = "es"` is the only accepted
  value). Adding English means translations, prompts, provider language handling and app phrases.
- **Signed APK.** The app is built from source today. A release build needs a signing path and an
  installable artifact without debug-only behavior.
- **Our own wake word with publishable data.** The app uses the public microWakeWord “Hey Jarvis” model.
  Training a custom model with data whose license allows redistribution needs a new dataset recipe and
  an evaluation before it can ship in the repo.
- **More voice providers.** Today there are two: Gemini Live (default) and OpenAI (experimental, lights
  only). A new provider has to accept the app's WebRTC offer and, if it uses a new data channel
  dialect, needs app work too.

## Research

- **Local voice.** There is no local voice or local model today because Core does not relay audio: the
  app talks WebRTC directly with the provider, and a local model would need a compatible WebRTC endpoint
  or a different audio path. This is research, not a planned feature.

## Also wanted, smaller

- Broader device-type coverage and tests against real hardware where available.
- Better documentation in English for the detailed part guides.
- More offline tests and demos that need no keys or devices.
