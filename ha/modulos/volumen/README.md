# Volumen del televisor

**Qué hace:** `script.asistente_volumen`, con verificación y reintentos.

**Qué necesita:** Un `media_player` de un televisor `webostv`.

**Secretos:** Ninguno.

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_paquete_volumen.py
```

Detalle en [`ha/README.md`](../../README.md).
