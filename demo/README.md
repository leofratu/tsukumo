# Demo

`./demo/run.sh` runs the real skill (`skill/`) request path against stubbed devices and prints a transcript.
```sh
./demo/run.sh
```

`./demo/core.sh` runs a simulated Core session against a fake provider and prints health, the created session, the provider and the remaining budget.
```sh
./demo/core.sh
```

The skill demo signs each Alexa request with a local test certificate, the same way `skill/tests` does. Signature verification stays on. There is no bypass flag in the service.

## What the stub replaces

Home Assistant and the conversation model are not started. A deterministic scripted agent answers `conversation.process`. It is not a live model and it makes no network call. The transcript says which agent the skill selected (Chat or Control), which device action the stub performed, the spoken reply, and the device state after the call.

The devices are two stub booleans, `demo_luz_sala` and `demo_luz_cocina`, plus a television stub with power, volume and source. Nothing here talks to a real Echo, a real television or a paid API.

## Transcript

Each step is six lines. The Spanish utterance and reply are followed by an
English translation, and `context` shows whether the Echo is listed and
whether the control switch is on:

```
utterance: “...” — "..."
context: echo=unknown|listed control_switch=off|on
agent: Chat|Control
action: ...
reply: “...” — "..."
state: ...
```
