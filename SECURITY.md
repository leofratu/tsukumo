# Security

## Supported versions

Only **0.0.1 alpha** is supported, on the default branch of
[`pablojacobi/tsukumo`](https://github.com/pablojacobi/tsukumo). Other versions, forks or modified copies
do not receive fixes.

## Reporting a vulnerability

Use GitHub's private vulnerability reporting in
[`pablojacobi/tsukumo`](https://github.com/pablojacobi/tsukumo): open the **Security** tab and choose
**Report a vulnerability**, or go directly to
<https://github.com/pablojacobi/tsukumo/security/advisories/new>. Do not open a public issue or pull
request with the details.

Do not include anyone's personal data: no transcripts, recordings, tokens, keys, real addresses, names or
home configuration. Reproduce with made-up values (`127.0.0.1`, `192.0.2.0/24`) and fake keys, for instance
with `core/e2e_fake.py`.

This is a personal project: there is no promised response time and only the default branch gets fixes.

## What you have to do when you run it

- **Run Core only on your local network, behind a firewall. Never expose it to the internet**: no port
  forwarding, no public tunnel. An example firewall is described in [`core/README.md`](core/README.md).
- **A device token does not expire and gives full control** of what that role can do: a tablet token opens
  conversations (which spend your money) and acts on your house and memory. Revoke it when a device is lost
  or replaced; no restart needed:

  ```sh
  cd core
  uv run python -m nucleo --revoke <name> --data <data_dir>
  # Docker Compose: docker compose exec core nucleo --revoke <name> --data ~/.local/share/nucleo
  # Docker: docker exec nucleo nucleo --revoke <name> --data /var/lib/nucleo
  ```

  Revoking stops the token from opening or renewing sessions and from running commands in your house. With
  Gemini, Core cannot end a conversation that is already open: it asks the app to close it, and an app that
  does not obey can keep talking, and spending, until the session expires.
- **Core's spending limit is not a cap on your bill.** It is an estimate that Core records when it opens or
  renews a session. Also set a hard spending limit in your provider project
  ([`core/README.md`](core/README.md)).
- **The Alexa skill (optional) needs a public endpoint**, unlike Core: one secret path published with
  Tailscale Funnel, which ends in Home Assistant. Publish only that path, never Home Assistant, and do not
  share it ([`skill/README.md`](skill/README.md)).
- **Core and the skill store a long-lived Home Assistant token.** Whoever gets the file or that machine can
  act on Home Assistant directly, skipping your configured keys and `input_boolean.asistente_control`. Use a
  non-administrator user (that limits the damage, it does not stop device control) and keep the file at
  `0600` or `0400`. To revoke it, delete it in Home Assistant under that user's profile, **Security**,
  **Long-lived access tokens**; then create a new one, put it in the file and restart.
- **The bridge trusts Core.** Whoever controls Core, or holds a tablet token and can talk to it, can get text
  in front of an agent on your computer.
- **A work request opens an agent on that machine**, with whatever that agent can do there. It ships turned
  off (`[encargos] enabled = false`). There is no confirmation outside the voice channel: a misheard phrase,
  the television or a visitor can create one, and web search results and saved notes share the model's
  context. The "ask before spending, publishing or deleting" rules in the bridge's brief are instructions in
  a prompt, not an enforced limit.
- **`confirmar` is not a safety.** It is off unless you set it for an action. It reduces mistakes by asking
  before that action. Checking that someone spoke in between depends on the client reporting it; if it does
  not, Core only checks the time between the two requests. It never knows what was said or who said it. Do
  not rely on it for doors, locks, gates or anything that heats.
- **The app's debug build stores transcripts** of conversations on the device (and audio, if you tick the
  option). It is also debuggable and allows cleartext HTTP. The release build stores none of that; you have
  to sign it yourself. Details: [`android/README.md`](android/README.md).
- Core keeps memory notes, reminders and work requests unencrypted in its data directory (or notes in Home
  Assistant). Protect that machine.
- Audio goes to your voice provider under its terms; see the [README](README.md#your-key-googles-terms).

## Experimental

- Work requests and the bridge.
- The `openai` voice provider (lights only).
- `confirmar`, as a protection.
- The infrared air conditioner integration in `ha/`: it sends and cannot read back the real state.
