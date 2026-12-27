# Cortina

**No se probó con un aparato real.** Solo con el Home Assistant falso de las pruebas.

Cortinas, persianas y toldos del dominio `cover` de Home Assistant.

```toml
[dispositivos.cortina_living]
tipo = "cortina"
entidad = "cover.ejemplo"
# confirmar = ["abrir"]
```

| Acción | Servicio | Qué dice |
|---|---|---|
| `abrir` | `cover.open_cover` | «Listo, abro …» cuando HA muestra que abre |
| `cerrar` | `cover.close_cover` | «Listo, cierro …» cuando HA muestra que cierra |
| `detener` | `cover.stop_cover` | «Listo, detuve …» si antes avisaba movimiento y dejó de avisarlo |
| `estado` | ninguno | abierta, cerrada, abriéndose o cerrándose |

Si no puede comprobar el resultado, dice «Lo mandé, pero no pude confirmarlo.».

## Límites

- **Solo se manejan cortinas, persianas y toldos.** `device_class` `awning`,
  `blind`, `curtain`, `shade`, `shutter` o sin declarar. Con cualquier otra
  (`door`, `garage`, `gate`, `window`, `damper` o una que Home Assistant agregue
  después) rechaza todas las acciones, también `estado`.
- **No se manejan grupos.** Un `cover` que publica `entity_id` (sus miembros)
  rechaza todas las acciones, con o sin `device_class`, porque adentro puede ir
  un garaje. Configura cada cortina por separado.
- **Sin `device_class`, Core no puede saber qué es.** Un portón o una puerta sin
  clase quedaría manejable por voz: antes de configurarlo, comprueba en Home
  Assistant qué es y no declares como cortina algo que dé acceso a la casa.
- No elige posición: no hay acción para dejarla a medias.
- Sin `current_position`, una cortina en `open` se da por abierta del todo y
  `abrir` no manda nada.
- Si la integración no avisa `opening` ni `closing`, `detener` manda la orden pero
  no la puede confirmar.
- Un `cover` en `unknown` (sin estado) responde «no responde».
- Las frases concuerdan en femenino, aunque el aparato se llame «toldo».

## Para aportar otro tipo

Este tipo sirve de modelo. Estos son los archivos que se tocan, con `<tipo>` como
nombre del nuevo (rutas desde la raíz del repo):

- `core/nucleo/tipos/<tipo>.py`: el tipo, nuevo.
- `core/nucleo/tipos/__init__.py`: su `import` y su línea en `TIPOS`.
- `core/nucleo/idiomas/es/tipos/<tipo>.py`: sus frases, nuevo.
- `core/nucleo/idiomas/es/__init__.py`: su `import` y su línea en `tipos`.
- `core/tests/test_tipo_<tipo>.py`: sus pruebas, con `EJEMPLOS`, nuevo.
- `core/tests/test_contrato_tipos.py`: sumar los `EJEMPLOS` a `_ejemplos()`, un
  aparato a `_casa_de_ejemplo()` y su parte en `test_la_declaracion_completa_no_cambia`;
  si el tipo tiene `validar`, también a `MIRAN_ANTES_DE_PREGUNTAR`.
- `core/config.example.toml`: un aparato de ejemplo, comentado.
- `core/README.md`: el tipo y sus acciones en la lista.
- `docs/dispositivos/<tipo>.md`: su página, nueva.

### Una opción propia

Si el tipo necesita una clave suya en `[dispositivos.<nombre>]`, la declara en
su `TIPO`, en el mismo archivo. No se toca nada más del núcleo:

```python
def _velocidad(valor: object) -> None:
    if type(valor) is not int or not 1 <= valor <= 5:
        raise ValueError("tiene que ser un entero de 1 a 5")


TIPO = Tipo(
    nombre="ventilador",
    ...
    opciones={"velocidad_max": Opcion(_velocidad)},
)
```

`Opcion` y `Tipo` salen de `contrato.py`:

- La función de validación recibe lo que venga del TOML, de cualquier clase. Si
  no vale lanza `ValueError`, y Core antepone el aparato y la clave:
  `dispositivos.<nombre>.velocidad_max tiene que ser un entero de 1 a 5`. El
  mensaje no repite el valor. Para sí o no ya está `booleano`.
- `no_junto_con=("confirmar",)` nombra las claves que no pueden ir en la misma
  tabla.

El tipo la lee con `casa.opciones.get("velocidad_max")`, que da `None` si la
configuración no la trae. En otro tipo de aparato Core no arranca y dice para
cuál vale. No puede llamarse `tipo`, `entidad`, `descripcion` ni `confirmar`:
falla al importar. Una opción no cambia el permiso, la confirmación, los
servicios permitidos ni el plazo, que los impone el núcleo.
