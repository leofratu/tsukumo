# Contratos

Ejemplos en JSON de los mensajes entre la app y Core (`app/`) y entre el puente y Core (`puente/`). Las pruebas de los dos lados leen estos archivos: si uno cambia un campo que el otro lee, falla alguna de ellas.

| Quién | Prueba | Qué comprueba |
| --- | --- | --- |
| Core | `core/tests/test_contratos.py` | El servidor real acepta cada petición y produce cada respuesta. |
| App | `android/app/src/test/java/app/tsukumo/live/core/ContratosTest.kt` | Sus clientes producen las peticiones y leen las respuestas. |
| Puente | `host/puente/tests/test_contratos.py` | `Cliente`, igual; el puente abre el chat de un encargo y cierra el espacio de uno terminado con esas respuestas. |

`callar_gate_cases.json` son los casos de la compuerta de «callar», compartidos por la app y el banco en Python. Escriben `{{palabra}}` en lugar de la palabra de activación; cada lector lo reemplaza por la suya (la app por la del modelo compilado y el banco por `WAKE_NAME`) y falla si falta el marcador o si queda cualquier `{{` o `}}` dentro de un texto de los casos.

## Qué no protege

- Core compara sus respuestas completas con el ejemplo. La app y el puente solo comprueban lo que leen: un campo que ignoran (el cuerpo de `health`, `creado`, la respuesta a un reporte, casi todos los `error` que se distinguen por el estado HTTP) puede cambiar en el ejemplo sin que falle su prueba.
- Los tipos de una petición los comprueba Core, que es quien la lee; la app y el puente comprueban que la mandan como está en el ejemplo.
- Un campo que Core lee y que tiene valor por defecto solo queda protegido si algún caso manda otro valor y la respuesta cambia con él.

## Compatibilidad

- En un mensaje solo se **agregan** campos. No se quitan, renombran ni cambian de tipo, y los que ya existen conservan su significado.
- Core se despliega **antes** que la app: la app instalada tiene que seguir funcionando con el Core nuevo.

## Formato

```json
{
  "metodo": "POST",
  "ruta": "/v1/live/session/{sesion}/renew",
  "parametros": {"sesion": "sesion-de-ejemplo"},
  "peticion": {},
  "casos": [
    {"nombre": "extiende", "estado": 200, "respuesta": {"max_seconds": 240}}
  ]
}
```

- `parametros` y `peticion` valen para todos los casos; un caso puede poner los suyos. Sin `peticion`, el cuerpo va vacío.
- La respuesta es `respuesta` (JSON), `texto` (texto plano), `sse` (un bloque de eventos) o nada (sin cuerpo).
- Los casos 401 usan un token que Core no conoce; los 403, el de un puente.
- Core no responde 504 en ninguna de estas rutas, así que no hay ejemplos.
- Datos ficticios siempre.

## Agregar un ejemplo

1. Agrega el caso al archivo de la ruta.
2. Prepara en `core/tests/test_contratos.py` el estado con el que Core responde así. Si algún valor cambia en cada corrida, decláralo en `VARIABLES`: se le exige el mismo tipo.
3. Di qué hace el cliente con él: en `ContratosTest.kt` o en `ESPERADO` del puente. Si el cliente empieza a leer un campo, compruébalo contra algo que no salga de la misma clave del mismo ejemplo: un valor escrito en la prueba (`LEE` en el puente) o el efecto que tiene.
4. Corre las tres pruebas. Un caso sin preparación o sin resultado esperado falla.
