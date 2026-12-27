# Cómo agregar un proveedor de voz

Un proveedor de voz es quien conversa en vivo. **Core** (`core/`) lo abre, lo atiende y le pone precio; la app habla el audio directo con él por WebRTC. Cada proveedor es un archivo en `core/nucleo/voz/` y una entrada en `voz/registro.py`.

El ejemplo completo y que se ejecuta es el proveedor de juguete de `core/tests/test_voz_juguete.py`: completa una sesión entera (salud, apertura, herramienta, cierre y presupuesto) registrándose solo dentro de la prueba.

## Qué no se admite hoy

- **Proveedores que solo ofrecen WebSocket.** Core no hace de puente de audio: el proveedor tiene que aceptar la oferta SDP de la app y devolver una respuesta.
- **Voz local.** Por lo mismo.

Además, la app trae su propio código para cada dialecto y hoy solo conoce `gemini` y `openai`. Un proveedor con un dialecto nuevo necesita también su parte en `android/`, que esta guía no cubre.

## La entrada del registro

`voz/contrato.py` define las dos piezas:

```python
"juguete": Proveedor(
    capacidades=Capacidades(dialecto="juguete-v1", herramientas="app", renovable=False, preparada=False),
    leer_config=_leer_config,
    abrir=_abrir,
    atender=_atender,
    costo=lambda oferta, segundos: Decimal("0.010000"),
)
```

| Capacidad | Qué decide |
| --- | --- |
| `dialecto` | Cómo se habla por el canal de datos. Core lo informa como `dialect` |
| `herramientas` | `"app"`: la app reenvía cada llamada a `/tool`. `"core"`: las atiende el proveedor y `/tool` responde 404 |
| `renovable` | Si `/renew` extiende la sesión. Entonces hacen falta `renovar` y `costo_renovacion` |
| `preparada` | Si Core deja una sesión lista de antemano. Entonces hace falta `preparar` |

## Las funciones

- `leer_config(raw, idioma)` lee solo la tabla propia del TOML y devuelve `(configuración, max_seconds)`. La configuración tiene que tener `key`, la clave: Core la oculta en los registros y la informa en `/v1/health` como `configured` o `missing`, bajo el nombre del proveedor. `idiomas` en la entrada limita `live.idioma`. Si usa otra tabla además de la de su nombre, va en `tablas_extra`.
- `abrir(core, slot, aparato, oferta, petición)` reserva el costo, abre la sesión, la anota en el presupuesto, pone `slot.session_id`, crea la tarea de `atender` y responde 201 con `session_id`, `answer_sdp`, `max_seconds`, `provider`, `dialect` e `idioma` (y `renewable` si corresponde). Si la sesión no llegó a abrirse, devuelve la reserva. Los errores que la app entiende son 402 `budget`, 429 `provider_quota` y 502 `upstream`.
- `atender(core, slot)` dura lo que dura la sesión. **El servidor no vigila las sesiones por su cuenta**: `atender` tiene que terminarla cuando se pide el cierre (`slot.close_requested`), cuando vence (`slot.expires_at`) y cuando se revoca el aparato (`token_enrolled(...)` falso, mirado cada `REVOKE_POLL_S`). El de juguete hace las tres con `core._tool_allowed(slot)`. Al terminar avisa a la app, anota el cierre y, siempre, retira la sesión: si no, el cupo del aparato queda tomado hasta reiniciar Core.
- `costo(oferta, segundos)` es lo que se reserva al abrir.

Estas funciones usan piezas internas de `CoreServer` (presupuesto, tareas, retiro): mira `voz/gemini.py` y `voz/openai.py` para los casos de cancelación y de cliente que se va, que el de juguete no cubre.

## Los pasos

1. Escribe `voz/<nombre>.py` y su entrada en `voz/registro.py`.
2. Documenta su tabla en `core/config.example.toml`.
3. Sus textos: en cada idioma que admita, `voz["<nombre>"]` en `core/nucleo/idiomas/<código>.py`. Si no dice nada propio, anótalo en `SIN_TEXTOS` de `core/tests/test_idioma_paridad.py`; sin una cosa o la otra, esa prueba falla.
4. Pruebas: una sesión entera con un servidor falso del proveedor, el vencimiento y la revocación (dejan libre el cupo), el cupo agotado, el fallo y la cancelación antes y después de que pueda cobrar.

No hay que editar las demás pruebas ni `contratos/app/health.json`: fijan los casos de `gemini` y `openai`, y a uno nuevo lo comprueban contra lo que declara en el registro.

`server.py` no se toca, y `tests/test_server_sin_proveedores.py` falla si vuelve a nombrar un proveedor.
