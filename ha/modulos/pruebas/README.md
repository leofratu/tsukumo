# Entidades de prueba

**Qué hace:** Luces y computador ficticios para la PoC. **No se instala en producción.**

**Qué necesita:** Nada.

**Secretos:** Ninguno.

**Cómo probarlo** (desde la raíz del repo, sin Docker):

```sh
uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest \
  ha/tests/test_paquete_pruebas.py
```

Detalle en [`ha/README.md`](../../README.md).
