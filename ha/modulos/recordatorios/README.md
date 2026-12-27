# Recordatorios de Core

**Qué hace:** `script.asistente_recordatorio_aviso`, que entrega al teléfono los avisos que vencen en Core.

**Qué necesita:** Core y la app móvil de HA en el teléfono.

**Secretos:** `asistente_telefono` (ver `../../secrets.example.yaml`).

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_recordatorios.py
```

Detalle en [`ha/README.md`](../../README.md).
