# Memoria y pronóstico

**Qué hace:** Notas permanentes en `sensor.asistente_memoria`, sus scripts y compresión, y `script.asistente_pronostico`.

**Qué necesita:** Una entidad `weather.*` y una `ai_task.*`. Las exclusiones de privacidad de `recorder` y `logbook` están en `../../configuration.yaml`.

**Secretos:** `asistente_clima`, `asistente_tarea_ia` (ver `../../secrets.example.yaml`).

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_memoria.py
```

Detalle en [`ha/README.md`](../../README.md).
