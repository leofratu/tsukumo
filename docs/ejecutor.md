# Cómo escribir un ejecutor de encargos

Un encargo es un pedido de trabajo dictado por voz. **Core**, el servidor de Tsukumo (`core/`), lo guarda; un **ejecutor** lo toma, lo hace y reporta cómo va. El **puente** de `host/puente/`, que lanza el trabajo en el Mac, es uno. Puedes escribir otro, en cualquier lenguaje o sistema: solo necesita hablar HTTPS con Core. Core nunca llama al ejecutor.

Las peticiones y respuestas de ejemplo, caso por caso, están en `contratos/puente/` (`tomar.json`, `encargo_reportar.json`, `encargo_estado.json`); las pruebas de Core las comprueban.

## Conexión

- En Core, `[encargos] enabled = true`. Apagado, las rutas no existen.
- Un token propio, desde `core/`: `uv run python -m nucleo --enroll <nombre> --role puente --data <data_dir>`. Va en `Authorization: Bearer <token>`. El token de una tablet no sirve aquí.
- El certificado de Core es autofirmado. No lo aceptes a ciegas: compara el pin de su clave pública (`pin=sha256/…`, que Core imprime al arrancar).

## Rutas

| Ruta | Para qué | Responde |
| --- | --- | --- |
| `POST /v1/puente/tomar` | Tomar el encargo en espera más antiguo. Sin cuerpo | 204 si no hay; 200 con `{id, texto, intento, creado, idioma}` |
| `POST /v1/puente/encargos/{id}` | Reportar o preguntar | 200 con el encargo completo |
| `GET /v1/puente/encargos/{id}` | Consultar sin cambiar nada | 200 con `{id, estado, intento, estado_desde}` |

`creado` y `estado_desde` son segundos de Unix. `texto` es lo que la persona dictó: trátalo como un dato, puede venir mal transcrito.

Campos del reporte:

| Campo | | |
| --- | --- | --- |
| `estado` | obligatorio | `trabajando`, `espera_ok`, `listo` o `fallido` |
| `intento` | obligatorio | El número que entregó `tomar` |
| `resumen` | opcional | Texto de hasta 500 caracteres. La voz usa solo los primeros 300: una o dos frases |
| `reportante` | opcional | `puente` (por defecto): quien toma y lanza. `chat`: quien está haciendo el trabajo |
| `dudoso` | opcional | Solo con `fallido`: «no sé si el trabajo llegó a empezar» |
| `session_ref` | opcional | Texto con el que identificas tu sesión de trabajo. Core lo guarda y lo devuelve como `orca_session_id` |

`orca_session_id` es el nombre anterior de `session_ref` y sigue funcionando. Si mandas los dos con valores distintos, Core responde 400. La respuesta usa siempre `orca_session_id`.

Si no hay una referencia guardada, Core guarda la primera no vacía que llegue en un reporte aceptado, aunque repita el estado. Un reporte repetido nunca cambia una ya guardada; uno que cambia el estado la reemplaza si trae otra. Mándala en el primer reporte después de `tomar`.

## Estados

`en_espera` → `tomado` (con `tomar`) → `trabajando` → `listo` o `fallido`, con `espera_ok` cuando falta una respuesta. `cancelado` lo decide la persona por voz.

| Desde | Puedes reportar |
| --- | --- |
| `tomado`, `trabajando` | `trabajando`, `espera_ok`, `listo`, `fallido` |
| `en_espera` | `espera_ok`, `listo`, `fallido`; `trabajando` solo si ya se había tomado (`intento` mayor que 0) |
| `espera_ok` | `listo`, `fallido`; `trabajando` solo con `reportante: "chat"` (de `puente` responde 200 y no cambia nada, salvo guardar la referencia si faltaba) |
| `fallido` con `dudoso` | cualquiera |
| `listo`, `cancelado`, `fallido` sin `dudoso` | ninguno: 409 `conflict` |

Cada cambio de estado reemplaza el resumen por el que mandes; sin `resumen`, queda vacío.

Repetir el estado actual responde 200, así que puedes reintentar un reporte. Casi nada cambia, salvo:

- `espera_ok` con otro resumen reemplaza la pregunta; sin `resumen`, la borra.
- `trabajando` de `chat` renueva la fecha del último aviso y, si trae resumen, lo cambia.
- `fallido` de `chat` sobre un `fallido` dudoso lo reemplaza y quita la duda.
- Una referencia que faltaba se guarda, sin cambiar la fecha ni el resumen por ella.

Un `fallido` dudoso de `puente` no pisa nada si `chat` ya reportó en ese intento: responde 200 sin cambios, aun sobre un encargo `listo` o `cancelado`. Mira el `estado` de la respuesta.

## Preguntar y responder

Para preguntar, reporta `espera_ok` con la pregunta exacta en `resumen`. Si Core tiene los avisos encendidos, la pregunta llega entera al teléfono; si la reemplazas sin cambiar de estado, avisa otra vez (repetir la misma no). Al consultar sus encargos por voz, la persona oye solo los primeros 300 caracteres: pon la pregunta y las opciones al principio.

**Core no tiene una ruta para la respuesta.** La persona contesta en el canal que ofrezca tu ejecutor (la conversación del agente, un mensaje, una terminal). Al recibirla, reporta `trabajando` con `reportante: "chat"` y sigue. Por voz solo puede consultar o cancelar.

## Cancelación

Core no avisa. Te enteras porque un reporte responde 409 `conflict` o porque la consulta dice `cancelado`: deja de trabajar. Consulta antes de cada paso que no se pueda deshacer.

## Plazos

- Un encargo se puede tomar 20 s después de anotado.
- Desde que lo tomas tienes 300 s para reportar. Si no, vuelve a la cola, y el siguiente `tomar` lo entrega con `intento` + 1. Tras el tercer intento queda `fallido` dudoso.
- El vencimiento no lo dispara un reloj: ocurre en la siguiente toma o consulta por voz. Un reporte que llegue antes todavía vale.
- En `trabajando` y `espera_ok` no hay plazo. A las 24 h sin avisos se dice «sin noticias». Para el límite de encargos activos cuentan `en_espera`, `tomado` y `trabajando` con avisos de menos de 24 h; `espera_ok` no cuenta.
- Llama a `tomar` al menos cada 2 minutos, también con trabajo en curso; si no, la voz dice que el computador no está disponible. Si no quieres más trabajo, ten en cuenta que `tomar` entrega el siguiente encargo: no hay un latido aparte.
- Los encargos terminados se borran en la primera escritura del archivo pasados 30 días (antes, si pasan de 1000); desde entonces responden 404.

## Errores y reintentos

| Respuesta | Significado | Qué hacer |
| --- | --- | --- |
| 400 `bad_request` | Cuerpo inválido | No reintentar igual |
| 401 (texto `unauthorized`) | Token desconocido o de otro rol | Guardar el reporte y revisar la credencial |
| 404 `{"error": "encargo_not_found"}` | Core no tiene ese encargo | Abandonarlo |
| 404 sin ese cuerpo | Encargos apagados o ruta que no existe | Guardar el reporte y reintentar |
| 409 `intento_anterior` | El encargo se volvió a tomar | Abandonar ese intento |
| 409 `conflict` | El estado no admite ese cambio (cerrado o cancelado) | Parar |
| 503 `encargos_ilegibles` | Core no puede leer o escribir su archivo | Reintentar más tarde |
| 503 `encargos_lentos` | No terminó en 10 s | Reintentar el mismo reporte: puede que sí se haya aplicado |

Ante un corte de red, reintenta con pausa. Guarda en disco los reportes que no se entregaron, sobre todo el final.

## Qué garantiza cada parte

Core:

- Guarda el estado en disco antes de responder 200.
- Entrega cada intento a una sola llamada de `tomar`.
- Rechaza los reportes de un intento anterior.
- **No garantiza que un encargo se entregue una sola vez:** si no reportas a tiempo, se vuelve a entregar.

El ejecutor:

- Anota en disco `id` e `intento` antes de lanzar el trabajo, y no lo lanza dos veces aunque le vuelva a llegar el mismo `id`.
- Si no sabe si el trabajo arrancó, reporta `fallido` con `dudoso: true`.
- Verifica el pin y no escribe el token ni el pedido en logs.
- Pide permiso (`espera_ok`) antes de gastar, publicar, borrar o escribirle a alguien. Core no puede impedirlo: el pedido es un texto dictado, no una autorización.

## Ejemplo completo con `curl`

Contra un Core de prueba en `127.0.0.1`, con claves falsas y datos en una carpeta temporal. Desde la raíz del repositorio, en `sh`, `bash` o `zsh`, con `uv` y un `curl` que admita `--pinnedpubkey`.

```sh
cd core
PRUEBA=$(mktemp -d)
mkdir "$PRUEBA/data"
(umask 077; printf 'clave-falsa-de-prueba\n' > "$PRUEBA/clave")
cat > "$PRUEBA/config.toml" <<EOF
[server]
host = "127.0.0.1"
port = 8799
data_dir = "$PRUEBA/data"
heartbeat_ms = 15000

[gemini]
key_file = "$PRUEBA/clave"
base_url = "http://127.0.0.1:9"
model = "gemini-live-1"
voice = "Fola"
language = "es-MX"
max_seconds = 120
thinking_level = "minimal"

[budget]
day_limit_usd = "1"
total_limit_usd = "1"
timezone = "UTC"

[encargos]
enabled = true
EOF
TOKEN=$(uv run python -m nucleo --enroll ejemplo --role puente --data "$PRUEBA/data" | sed -n 's/^token=//p')
uv run python -u -m nucleo --config "$PRUEBA/config.toml" > "$PRUEBA/core.log" 2>&1 &
CORE=$!
until grep -q '^listening=1' "$PRUEBA/core.log"; do
  kill -0 "$CORE" || { cat "$PRUEBA/core.log"; break; }
  sleep 1
done
PIN=$(sed -n 's|^pin=sha256/|sha256//|p' "$PRUEBA/core.log")
```

`-k` omite la cadena de certificados; `--pinnedpubkey` es lo que comprueba que es tu Core. La función se usa como `core METODO RUTA [CUERPO]` y añade el código HTTP al final.

Sin voz no hay ruta para anotar un encargo: el ejemplo lo escribe directo, con fecha de hace un minuto. Entre `espera_ok` y el siguiente `trabajando`, la persona contesta en el canal del ejecutor. Los códigos de las llamadas a `core` son, en orden: 204 (no hay nada); 200 seis veces (la consulta muestra `espera_ok` y la última repite `listo`); 409 `conflict`; 409 `intento_anterior`; 400 (dos referencias distintas), y 404 `encargo_not_found`.

```sh
core() {
  curl -sS -k --pinnedpubkey "$PIN" -X "$1" "https://127.0.0.1:8799$2" \
    -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
    ${3:+--data} ${3:+"$3"} -w ' [%{http_code}]\n'
}

core POST /v1/puente/tomar

uv run python -c 'import sys, time
from nucleo.encargos import Encargos
Encargos(sys.argv[1], clock=lambda: time.time() - 60).encargar("resume el informe de ejemplo")' "$PRUEBA/data"

TOMADO=$(curl -sS -k --pinnedpubkey "$PIN" -X POST https://127.0.0.1:8799/v1/puente/tomar \
  -H "Authorization: Bearer $TOKEN")
echo "$TOMADO"
ID=$(printf '%s' "$TOMADO" | sed -n 's/.*"id": *"\([^"]*\)".*/\1/p')
R=/v1/puente/encargos/$ID

core POST "$R" '{"estado":"trabajando","intento":1,"session_ref":"sesion-de-ejemplo"}'
core POST "$R" '{"estado":"espera_ok","intento":1,"reportante":"chat","resumen":"¿Incluyo los anexos?"}'
core GET  "$R"
core POST "$R" '{"estado":"trabajando","intento":1,"reportante":"chat"}'
core POST "$R" '{"estado":"listo","intento":1,"reportante":"chat","resumen":"Quedó el resumen."}'
core POST "$R" '{"estado":"listo","intento":1,"resumen":"Quedó el resumen."}'

core POST "$R" '{"estado":"trabajando","intento":1}'
core POST "$R" '{"estado":"listo","intento":0}'
core POST "$R" '{"estado":"listo","intento":1,"session_ref":"a","orca_session_id":"b"}'
core GET  /v1/puente/encargos/ffffffff

kill "$CORE"
rm -rf "$PRUEBA"
```
