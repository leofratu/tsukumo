# Base

**Qué hace:** Interruptores maestros (`asistente_pasivo`, `asistente_control`), contador y tope diarios, `script.asistente_aviso` y la automatización del modo pasivo (deshabilitada). Trae también los prompts de los agentes, [`asistente_chat.md`](asistente_chat.md) y [`asistente_control.md`](asistente_control.md), que se pegan a mano en HA; el de Control nombra herramientas de los módulos `memoria`, `tele`, `tele_reinicio` y `volumen`.

**Qué necesita:** Un Echo con la integración `alexa_devices`, los agentes de conversación y el grupo `notify.asistente_aviso` (ver `../../configuration.yaml`). El prompt de Chat lee la memoria del módulo `memoria`.

**Secretos:** `asistente_echo_evento_voz`, `asistente_echo_hablar` (ver `../../secrets.example.yaml`).

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_paquete_jarvis.py
```

Detalle en [`ha/README.md`](../../README.md).
