# Home Assistant de Tsukumo

Lo que Tsukumo instala en Home Assistant: los paquetes YAML de [`modulos/`](modulos/) (agentes de voz,
memoria, tele, avisos y otros; se arman con `armar.py`), una `configuration.yaml` base y, aparte, la
integración [`tcl_infrared`](custom_components/tcl_infrared/) para un aire acondicionado por
infrarrojo. Pensado para Home Assistant 2026.12.

## Cómo se prueba

Desde la raíz del repo, con `uv`:

```sh
scripts/check.sh ha
```

Corre `ha/tests` y, si Docker responde, `./ha/check.sh`, que valida la configuración en un contenedor
sin tocar ninguna instalación; si no, la última línea avisa que quedó sin correr.

## Archivos

- **`configuration.yaml`**: configuración mínima para el Mac en español de Chile (`country: CL`, `language: es`, `time_zone: America/Santiago`, `unit_system: metric`, `currency: CLP`; país, zona y moneda son un ejemplo que hay que cambiar), `default_config`, los `!include` estándar que HA crea en el onboarding (`automations.yaml`, `scripts.yaml`, `scenes.yaml` y `themes/`), carga de paquetes con `!include_dir_named packages`, exclusiones de privacidad en `recorder` y `logbook` para `event.*_evento_de_voz` y `event.*_voice_event` (además de `event_types: [call_service]` en `recorder` para no guardar transcripciones ni respuestas habladas), y un grupo `notify:` llamado `asistente_aviso` (`notify.asistente_aviso`) que en la PoC reenvía a `persistent_notification`. No incluye ajustes de `http` ni secretos.
- **`secrets.example.yaml`**: ejemplo ficticio de las claves que los paquetes piden con `!secret` (ver «Secretos de la casa»).
- **`automations.yaml`, `scripts.yaml`, `scenes.yaml`, `themes/.gitkeep`**: archivos vacíos gestionados por la UI para que `./ha/check.sh` valide la configuración de forma aislada; las automatizaciones del paquete `asistente.yaml` se fusionan con `automations.yaml`.
- **`modulos/<nombre>/`**: cada paquete con su README y, en `jarvis`, los prompts. Home Assistant los carga desde una carpeta plana `packages/`.
- **`armar.py`**: arma esa carpeta, sin dependencias: `python3 ha/armar.py DESTINO [modulo ...] --secretos secrets.yaml`. Sin módulos van todos; DESTINO no debe existir o debe estar vacío, y no escribe nada si dos módulos chocan por nombre de archivo o falta un secreto. No resuelve dependencias entre módulos (cada README las dice). Con `--modulos-extra CARPETA` (se puede repetir) suma módulos propios que viven fuera del repo, con la misma forma que `modulos/`; un nombre de módulo repetido también detiene todo, igual que una de esas carpetas sin ningún módulo (subcarpeta con `.yaml`) o un módulo sin `.yaml` nombrado a mano.
- **`modulos/jarvis/asistente.yaml`**: paquete con:
  - Interruptores maestros `input_boolean.asistente_pasivo` e `input_boolean.asistente_control` y `input_boolean.asistente_inicio_listo` (siempre apagado al arrancar HA; se enciende a los 60 s mediante `asistente_habilitar_tras_inicio`). `asistente_pasivo` e `asistente_inicio_listo` arrancan apagados; `asistente_control` no define `initial`, así que mantiene su último estado al reiniciar HA (igual que producción).
  - Contador diario `counter.asistente_hoy`, automatización de reinicio a las `00:00:00` (`asistente_reset_contador_diario`) y tope `input_number.asistente_tope` sin `initial` (arranca cerrado en `0` en una instancia nueva y persiste los cambios hechos en la UI entre reinicios).
  - No define entidades de prueba ni scripts de luz: las entidades ficticias viven solo en `modulos/pruebas/asistente_pruebas.yaml`.
  - Script `script.asistente_aviso` (`mode: queued`, `max: 4`, `trace: stored_traces: 0`) para el respaldo de ~8 s del modo explícito (`docs/alexa-8s.md` §8): recibe `desenlace`, `objetivos`, `fallidos`, `texto` e `inicio`, sanea los `entity_id` con el formato `VALID_ENTITY_ID` de HA (`^(?!.+__)(?!_)[a-z0-9_]+(?<!_)\.(?!_)[a-z0-9_]+(?<!_)\Z`, únicos, máximo 10), neutraliza aperturas Jinja (`{{`, `{%`, `{#`) en el texto del agente, nombres de entidades y estados traducidos, y trunca `texto` a 500 caracteres. Nunca afirma *«Hecho.»* porque HA solo devuelve `tool_results[-1]` y no indica el estado pedido. Cuando `inicio` es una marca de tiempo válida con zona horaria, escanea `states` en los 12 dominios accionables (`light`, `switch`, `fan`, `cover`, `climate`, `media_player`, `lock`, `valve`, `humidifier`, `water_heater`, `vacuum`, `input_boolean`) buscando entidades con `last_changed >= inicio` que HA no haya devuelto, y arma el listado «Estado ahora» en orden `fallidos`, `objetivos` y `extras` (tope total de 10; `unavailable` como *no disponible* y `unknown` como *desconocido*). Sin entidades y con `desenlace: listo`, emite solo `Respuesta: <texto>` (o el aviso conservador si no hay texto); con al menos una entidad y `desenlace: listo`, usa *«Lo mandé, pero no pude confirmarlo; revisa antes de repetir.»* seguido de «Estado ahora» y, si hay texto, `\nRespuesta: …`; en `error`/`timeout` usa *«No pude confirmar si se hizo; revisa antes de repetir.»* con las mismas partes. Límites residuales: un cambio no relacionado dentro de la ventana también se lista, y una herramienta previa que falló sin cambiar `.state`, tocó solo atributos o un dominio fuera de la lista puede omitirse, pero nunca se afirma éxito. Envía un único aviso vía `notify.asistente_aviso` (`title: Tsukumo`).
  - Borrador deshabilitado (`initial_state: false`) de la automatización `asistente_pasivo` con `trace: stored_traces: 0`, disparo solo en cambios reales de estado (`not_from`/`not_to` `unknown`/`unavailable` y `from != to`), ventana de gracia de 60 s tras el arranque, descarte de eventos cuyo par `(voice_command, voice_reply)` repita al estado anterior, tope diario con fallo cerrado, verificación en ejecución de que Tsukumo Chat esté disponible y sin capacidad `CONTROL` (`supported_features` bit 1 == 0), llamada a `conversation.process` con Tsukumo Chat, respuesta por `notify.send_message` solo si `response_type != 'error'`, el texto no está vacío y han pasado menos de 12 s desde la recepción en HA, y enfriamiento de 15 s.
- **`modulos/pruebas/asistente_pruebas.yaml`**: entidades ficticias de F2, separadas para que producción no las tenga. No se instala en producción (ver «Qué paquetes instala producción»).
  - Nivel 1: `input_boolean.prueba_luz_living`, `input_boolean.prueba_luz_cocina` e `input_boolean.prueba_luz_dormitorio`.
  - Nivel 2: `input_boolean.prueba_computador`, que **no debe exponerse a Assist**. La exposición se define en la UI de HA (*Ajustes → Asistentes de voz → Exponer*) y es global para todos los agentes.
  - Tsukumo Live (Gemini) no usa estas entidades: controla las luces de la casa declaradas en la tabla `[luces]` de la configuración de Core (solo dominios `light` y `switch`), con `input_boolean.asistente_control` encendido.
- **`modulos/tele_reinicio/asistente_tele_reinicio.yaml`**: script `tele_reiniciar` (reinicio verificado del televisor; detalle más abajo).
- **`modulos/memoria/asistente_memoria.yaml`**: memoria persistente (`sensor.asistente_memoria`, scripts `asistente_recordar` y `asistente_olvidar`, automatización de compresión), script de pronóstico `asistente_pronostico` y sus exclusiones de privacidad (detalle más abajo).
- **`modulos/volumen/asistente_volumen.yaml`**: script `asistente_volumen`, que ajusta el volumen de un `media_player`, espera a que el equipo esté encendido, verifica el nivel leído y reintenta hasta 3 veces (detalle más abajo).
- **`modulos/vigia/asistente_vigia.yaml`**: sensor REST de salud de Core (`binary_sensor.asistente_core`), sensor de plantilla `binary_sensor.asistente_core_caido` con los retardos de 3 y 2 minutos, y automatización `asistente_vigia_caida`, que avisa al teléfono cuando Core deja de responder o cuando vuelve (detalle más abajo).
- **`modulos/recordatorios/asistente_recordatorios.yaml`**: script `asistente_recordatorio_aviso`, que Core llama cuando vence un recordatorio, alarma o temporizador y entrega el mensaje al teléfono. El destino (secreto `asistente_telefono`) vive solo en la variable `telefono` de ese script. El texto que manda Core se usa únicamente como valor de la plantilla `{{ mensaje }}` y nunca se vuelve a interpretar como plantilla (detalle más abajo).
- **`modulos/tele/asistente_tele.yaml`**: scripts `asistente_tele_boton`, `asistente_tele_abrir`, `asistente_tele_youtube`, `asistente_tele_conectar`, `asistente_tele_sonido`, `asistente_tele_texto`, `asistente_tele_reproductor`, `asistente_tele_pantalla` y el interno `asistente_tele_altavoz` para controlar un televisor `webostv` por voz, más `input_boolean.asistente_tele_ha_iniciado`, la automatización `asistente_tele_marcar_inicio` que lo enciende al terminar el arranque de HA, `input_text.asistente_tele_conexion` y la automatización `asistente_tele_volver_sonido` que devuelve el sonido al salir de YouTube (detalle más abajo).
- **`modulos/jarvis/asistente_control.md` y `modulos/jarvis/asistente_chat.md`**: texto exacto de las instrucciones de cada agente de conversación.
- **`check.sh`**: copia `ha/` (sin ningún `secrets.yaml`) a un directorio temporal, arma `packages/` y ejecuta `python -m homeassistant --script check_config -c /config --fail-on-warnings` sobre la imagen `ghcr.io/home-assistant/home-assistant:2026.12.1` sin montar ni modificar `~/jarvis-poc`.
- **`migrar.py`**: migra solo las entidades, `unique_id` y seis secretos del proyecto de una instalación anterior con nombres `jarvis_` a `asistente_`, con Home Assistant detenido; acepta `--simular` (ver «Migración desde los nombres `jarvis_`»).

## Secretos de la casa (`!secret`)

Los valores propios de cada casa no están en los paquetes: Home Assistant los lee de `secrets.yaml`, junto a `configuration.yaml`. [`secrets.example.yaml`](secrets.example.yaml) explica cada clave con un valor ficticio; `check.sh` y las pruebas lo usan tal cual.

| Clave | Paquete |
|---|---|
| `asistente_core_salud_url` | `asistente_vigia.yaml` |
| `asistente_telefono` | `asistente_vigia.yaml`, `asistente_recordatorios.yaml` |
| `asistente_clima` | `asistente_memoria.yaml` |
| `asistente_tarea_ia` | `asistente_memoria.yaml` |
| `asistente_echo_evento_voz` | `asistente.yaml` |
| `asistente_echo_hablar` | `asistente.yaml` |

Agrega las seis claves al `secrets.yaml` de la instancia, sin borrar las que ya tenga, y recién
entonces copia los paquetes. Antes de recargar o reiniciar, valida la configuración
(*Herramientas para desarrolladores → YAML → Comprobar configuración*).

Si falta un solo secreto, Home Assistant rechaza la configuración entera, no solo el paquete que lo pide: por eso las claves van antes que los paquetes. No copies el ejemplo encima del `secrets.yaml` real.

## Cómo instalarlo

El ejemplo usa `~/jarvis-poc`, una carpeta de configuración de prueba; no lo corras sobre una instancia en uso, porque pisa `configuration.yaml`. Desde la raíz del repositorio, con el contenedor de esa instancia detenido (o reiniciándolo después de copiar). Funciona tanto sobre un directorio `~/jarvis-poc` nuevo como sobre uno ya inicializado (`cp -n` evita sobrescribir archivos creados por la UI):

```sh
mkdir -p ~/jarvis-poc/packages ~/jarvis-poc/themes
cp ha/configuration.yaml ~/jarvis-poc/configuration.yaml
# Los secretos van antes que los paquetes. -n no pisa un secrets.yaml existente:
# si ya había uno, agrégale a mano las claves que falten.
cp -n ha/secrets.example.yaml ~/jarvis-poc/secrets.yaml
armado=$(mktemp -d)
python3 ha/armar.py "$armado" --secretos ~/jarvis-poc/secrets.yaml && cp "$armado"/*.yaml ~/jarvis-poc/packages/
rm -rf "$armado"
cp -n ha/automations.yaml ~/jarvis-poc/automations.yaml
cp -n ha/scripts.yaml ~/jarvis-poc/scripts.yaml
cp -n ha/scenes.yaml ~/jarvis-poc/scenes.yaml
```

Edita `~/jarvis-poc/configuration.yaml`: pon tu `country`, tu `time_zone` y tu `currency`.

No ejecutes `check.sh` contra `~/jarvis-poc`; para validar los archivos del repo antes de copiarlos, ejecuta:

```sh
./ha/check.sh
```

## Qué paquetes instala producción

Producción carga `configuration.yaml` y, en su carpeta `packages/` (con `!include_dir_named packages`), lo que arma:

```sh
python3 ha/armar.py DESTINO jarvis memoria volumen vigia recordatorios tele tele_reinicio --secretos RUTA/secrets.yaml
```

Son estos archivos:

- `asistente.yaml`
- `asistente_memoria.yaml`
- `asistente_volumen.yaml`
- `asistente_vigia.yaml`
- `asistente_recordatorios.yaml`
- `asistente_tele.yaml`
- `asistente_tele_reinicio.yaml`

**Producción no instala `modulos/pruebas/asistente_pruebas.yaml`**: las entidades ficticias de F2 solo existen en la PoC. Al copiar, no incluyas ese archivo en la instancia real.

## Migración desde los nombres `jarvis_`

Esta versión cambia los scripts, sensores, ayudantes, contador, sensores binarios, automatizaciones,
`notify`, eventos, claves de `secrets.yaml`, `unique_id` y nombres de archivo de los módulos que
empezaban con `jarvis_` por el prefijo neutro `asistente_`. Los agentes `conversation.*` los crea
cada usuario en la interfaz: no se migran. Si creas agentes nuevos, los ejemplos sugieren
`conversation.asistente_chat` y `conversation.asistente_control`; si reutilizas los existentes,
deja sus `entity_id` reales en `chat_agent_id` del paquete y en la configuración de la skill.

**`migrar.py` solo toca lo que es del proyecto.** Usa una lista explícita de `entity_id` completos
(con dominio), de sus `unique_id`, de la plataforma que los define y de las seis claves de
`secrets.yaml` del proyecto. Una entrada del registro es del proyecto solo si coinciden dominio,
plataforma y `unique_id` esperados, o si su `entity_id` está en la lista con la plataforma del
proyecto; si le cambiaste el `entity_id` a mano a una entidad del proyecto, conserva el tuyo y
solo cambia su `unique_id`. No renombra nunca `conversation.*` ni entidades, `unique_id` o
secretos `jarvis_*` ajenos; lo que empiece con `jarvis_` y no cumpla ese criterio se informa al
final como `no tocado`. Los nombres visibles solo cambian en las entidades de la lista. Los
textos visibles que no derivan un `entity_id` (por ejemplo «Tsukumo modo pasivo») quedan iguales;
los `name` y `alias` que sí derivan uno (`Asistente memoria`, `Asistente Core`,
`Asistente Core caido` y los alias `Asistente: …`) cambian juntos para que el `entity_id`
resultante sea `asistente_memoria`, `asistente_core`, `asistente_core_caido` y
`automation.asistente_*`.

### Antes de escribir: todo o nada, simulación y destinos existentes

Primero lee, valida y planea todos los archivos y la base; si hay un JSON inválido, la base está
bloqueada, una clave nueva de secretos ya existe o un destino `asistente_*` ya está ocupado,
termina con error sin haber escrito nada. Cada archivo se escribe con un temporal en la misma
carpeta, `fsync` y `os.replace`, conservando permisos y dueño; la base se actualiza dentro de una
transacción exclusiva que se confirma al final. Si un fallo interrumpe la escritura a mitad, la
transacción de la base queda revertida y cada archivo quedó completo o como estaba: **corre
`migrar.py` otra vez** y termina lo que falte. Una segunda corrida sobre algo ya migrado termina
bien y sin cambios.

Antes de la corrida real usa `--simular`: muestra cada cambio que haría (entidades, `unique_id`,
nombres visibles, filas del recorder y claves de secretos) y no escribe ningún archivo.

En `core.entity_registry` solo es choque lo que Home Assistant no admite: dos entidades activas
con el mismo `entity_id`, o la misma clave `(dominio, plataforma, unique_id)` dentro de su grupo,
activas o borradas por separado. Home Assistant 2026.12.1 identifica las activas por `entity_id` y
por esa clave (`homeassistant/helpers/entity_registry.py:3-4`, `EntityRegistryItems` y
`async_update_entity` líneas 2150-2172), y sus `deleted_entities` se indexan por la clave sin
exigir unicidad de `entity_id` (`2566-2583`, y `_entity_id_available` líneas 1435-1444); por eso
las borradas pueden repetir `entity_id` entre sí o compartirlo con una activa, y compartir clave
con una activa (`async_get_or_create` línea 1689). Si en `.storage/core.restore_state` o en
`.storage/core.entity_registry` ya existe un `asistente_*` que sería destino de una entidad
`jarvis_*` (por ejemplo, porque arrancaste HA con los paquetes nuevos antes de migrar), el script
se detiene sin escribir y dice cuáles chocan. No elige solo cuál
conservar porque las notas de la memoria y el resto del estado pueden estar solo en un lado. Para
resolverlo, con HA detenida, revisa cuál de las dos entradas tiene los datos (las notas están en el
atributo `notas` de `sensor.jarvis_memoria` y de `sensor.asistente_memoria`): si la nueva está vacía
y la vieja tiene los datos, quita a mano la entrada nueva vacía de `core.restore_state` y de
`core.entity_registry` (o restaura el respaldo anterior a ese arranque) y vuelve a correr
`migrar.py`; si ambas tienen datos que te importan, cópialos a mano antes de decidir y conserva el
respaldo. No ejecutes `migrar.py` sobre una instalación ya migrada esperando deshacer.

### Comprobaciones y límites

- **HA detenida:** el script abre la base del recorder con una transacción exclusiva; si otra
  conexión la tiene bloqueada, falla sin escribir. Eso no detecta Home Assistant, Core ni la skill
  corriendo si la base no existe, no está bloqueada o no se usó la base del recorder. Detenlos tú
  antes de migrar; `--simular` sirve para revisar el plan sin tocar nada.
- **WAL y SHM:** SQLite puede tener `home-assistant_v2.db-wal` y `home-assistant_v2.db-shm`. El
  script migra con la base completa y confirma/checkpoint el WAL al terminar; en el respaldo y en
  la vuelta atrás hay que incluirlos o retirarlos junto con `home-assistant_v2.db`, como se indica
  en los pasos. Si otra conexión tiene la base abierta, el checkpoint responde ocupado: el script
  lo avisa y dice qué hacer, y los datos ya quedaron confirmados (no es un fallo de la migración);
  detén Home Assistant y las demás conexiones que la usen para que SQLite integre el WAL, sin
  necesidad de repetir `migrar.py`.
- **Secretos:** el renombrado solo mira claves de primer nivel en la columna 0 y fuera de bloques
  multilínea; conserva byte a byte todo lo que no es esa clave: saltos LF y CRLF, comentarios,
  comillas, claves anidadas, bloques multilínea y última línea sin salto. Solo cambia el nombre de
  las seis claves del proyecto.

### Dónde guarda cada cosa y cómo se migra

| Dato | Dónde lo guarda Home Assistant | Cómo se migra | Si se salta |
|---|---|---|---|
| Notas de la memoria (`sensor.jarvis_memoria`, atributo `notas`) | `.storage/core.restore_state` (atributos de estado restaurado; `recorder` y `logbook` lo excluyen) y `.storage/core.entity_registry` (`entity_id` y `unique_id`) | `migrar.py` renombra la entidad y su `unique_id` y conserva el estado y la lista `notas` | El sensor nuevo arranca vacío: las notas dejan de verse en HA (quedan solo en el respaldo) |
| Contador del día (`counter.jarvis_hoy`) | `.storage/core.restore_state` | `migrar.py` renombra la clave | Vuelve a `0` (`initial: 0`) y se pierde el conteo del día |
| Tope diario (`input_number.jarvis_tope`) | `.storage/core.restore_state` | `migrar.py` renombra la clave | Arranca en `0`; el modo pasivo queda cerrado hasta configurarlo en la UI |
| Estado de los interruptores (`input_boolean.jarvis_control`, `jarvis_pasivo`, `jarvis_inicio_listo`, `jarvis_tele_ha_iniciado`, `jarvis_vigia_caida_avisada`) | `.storage/core.restore_state` | `migrar.py` renombra cada clave; `jarvis_control` conserva su último estado | `asistente_control` arranca apagado (falla cerrado); los demás arrancan en su valor inicial y se pierden marcas como la caída ya avisada |
| Ayudante de la tele (`input_text.jarvis_tele_conexion`) | `.storage/core.restore_state` | `migrar.py` renombra la clave y conserva el valor | Se pierde la salida previa y las marcas de YouTube; el retorno de sonido no actúa hasta crear una conexión nueva |
| Sensores con `unique_id` (`binary_sensor.jarvis_core`, `binary_sensor.jarvis_core_caido`) y automatizaciones | `.storage/core.entity_registry` | `migrar.py` renombra `entity_id`, `unique_id` y nombres visibles; el estado se recalcula solo | Queda una entrada vieja huérfana en el registro y los `entity_id` nuevos no heredan los que ya existían |
| Fichas borradas del proyecto (`deleted_entities`) | `.storage/core.entity_registry`, lista `deleted_entities` | `migrar.py` también renombra las fichas borradas del proyecto (`entity_id`, `unique_id` y `name`); las ajenas quedan intactas | Quedan fichas borradas viejas con el nombre `jarvis_*`; no se pierden notas ni estado, pero el registro no queda limpio |
| Historial y estadísticas del recorder | Base SQLite `home-assistant_v2.db` (con sus `-wal` y `-shm` si existen): `states_meta.entity_id` y `statistics_meta.statistic_id` | `migrar.py` actualiza las filas si el `entity_id` nuevo todavía no tiene datos; si ya existen, avisa y deja las filas viejas. La base se confirma al final junto con los archivos ya escritos | El estado actual sigue bien, pero el historial y las estadísticas quedan bajo el `entity_id` viejo |
| Claves de `secrets.yaml` (`jarvis_core_salud_url`, `jarvis_telefono`, `jarvis_clima`, `jarvis_tarea_ia`, `jarvis_echo_evento_voz`, `jarvis_echo_hablar`) | `secrets.yaml` de la instancia | `migrar.py` renombra solo esas seis claves conservando el resto byte a byte; si la clave nueva ya existe, se detiene sin escribir | Home Assistant rechaza toda la configuración si falta una clave nueva |
| Archivos de paquetes (`jarvis*.yaml`) | `packages/` de la instancia con `!include_dir_named packages` | Borra los `jarvis*.yaml` viejos y copia los `asistente*.yaml` que arma `armar.py` | Si conviven, HA carga ambos paquetes y quedan entidades y automatizaciones duplicadas |
| Instrucciones de los agentes y exposición de scripts | Instrucciones de cada subentrada de conversación y lista de exposición a Assist (UI de HA) | Vuelve a pegar [`asistente_chat.md`](modulos/jarvis/asistente_chat.md) y [`asistente_control.md`](modulos/jarvis/asistente_control.md) y expón los scripts `script.asistente_*` | El agente de Control sigue llamando a herramientas `jarvis_*` que ya no existen y los scripts nuevos no están expuestos: no controla la casa |

### Orden de despliegue

Core y skill viejos contra HA nueva (o al revés) fallan cerrado y dejan de controlar la casa, de
leer la memoria y de avisar. Por eso el corte se hace con los tres servicios en la misma ventana:
se detienen Core y skill, se migra HA y se despiertan ya con la versión nueva. No hace falta un
paquete de doble nombre.

1. **Detén Core, la skill y Home Assistant.** No dejes Core ni skill viejos corriendo contra HA
   nueva, ni Core o skill nuevos contra HA vieja. El respaldo se hace después, con los tres
   servicios detenidos.
2. **Respalda** la carpeta de configuración de HA y la configuración de Core y skill. El respaldo
   se arma desde dentro de `/ruta/a/config`, queda fuera de esa carpeta y con permisos solo para
   el dueño porque lleva secretos; incluye `-wal`/`-shm` y los YAML propios que existan, y
   comprueba que se lee completo antes de seguir. Por ejemplo:
   ```sh
   (
     set -e
     umask 077
     cd /ruta/a/config
     set --
     for archivo in .storage configuration.yaml secrets.yaml packages \
       home-assistant_v2.db home-assistant_v2.db-wal home-assistant_v2.db-shm \
       automations.yaml scripts.yaml scenes.yaml; do
       if [ -e "$archivo" ]; then
         set -- "$@" "$archivo"
       fi
     done
     tar -czf /ruta/al/respaldo-ha-antes-asistente.tgz "$@"
     chmod 600 /ruta/al/respaldo-ha-antes-asistente.tgz
     tar -tzf /ruta/al/respaldo-ha-antes-asistente.tgz >/dev/null
   )
   ```
   `home-assistant_v2.db`, `home-assistant_v2.db-wal` y `home-assistant_v2.db-shm` entran si
   existen en ese momento; no respaldes solo el `.db` con un WAL pendiente. También entran
   `automations.yaml`, `scripts.yaml` y `scenes.yaml` si existen, porque la guía manda revisarlos
   y editarlos a mano. Si falta este respaldo no hay vuelta atrás completa.
3. **Con HA detenida, migra:** revisa primero el plan y luego ejecuta:
   ```sh
   python3 ha/migrar.py /ruta/a/config --simular
   python3 ha/migrar.py /ruta/a/config
   ```
   Revisa cuántos estados, entidades, filas y secretos cambió, los avisos de filas del recorder
   que no pudo renombrar y la lista de `no tocado`. Si el script se detiene por destinos
   `asistente_*` existentes, resuélvelo como se explica arriba y vuelve a correrlo; si se
   interrumpe a mitad, córrelo otra vez.
4. **Instala los archivos nuevos con HA todavía detenida:**
   - **No reemplaces `configuration.yaml`**: edita el tuyo conservando todo lo propio. Cambia en
     `recorder.exclude.entities` y `logbook.exclude.entities` estas cuatro líneas (antes → después):
     ```text
     - sensor.jarvis_memoria         → - sensor.asistente_memoria
     - script.jarvis_recordar        → - script.asistente_recordar
     - script.jarvis_olvidar         → - script.asistente_olvidar
     - script.jarvis_olvidar_exacta  → - script.asistente_olvidar_exacta
     ```
     Y en el grupo `notify`, `name: jarvis_aviso` → `name: asistente_aviso` (deja el resto de
     ese bloque, `http:`, país, zona horaria y tus integraciones como están).
   - Borra los `packages/jarvis*.yaml` viejos y copia los `asistente*.yaml` que arma
     `ha/armar.py` (los siete de «Qué paquetes instala producción»).
   - Deja `chat_agent_id` con el `entity_id` real de tu agente de Chat (si es
     `conversation.jarvis_chat`, no lo cambies) y vuelve a pegar los dos prompts en la UI.
   - `secrets.yaml` ya quedó con las seis claves `asistente_*` y los mismos valores.
5. **Arranca Home Assistant** y valida la configuración antes de recargar
   (*Herramientas para desarrolladores → YAML → Comprobar configuración*). Vuelve a exponer a
   Assist los scripts `script.asistente_recordar`, `script.asistente_olvidar`,
   `script.asistente_pronostico`, `script.asistente_volumen`, `script.asistente_tele_*` y
   `script.tele_reiniciar` (la exposición de entidades no se hereda al cambiar el `entity_id`).
6. **Despliega y arranca Core y skill nuevos.** Ambos leen y escriben los nombres `asistente_*`
   definidos en este repositorio. Las seis claves viejas del proyecto ya no están en
   `secrets.yaml` (solo quedan en el respaldo); si tienes claves `jarvis_*` propias que el script
   informó como `no tocado`, decides tú si se quedan o se renombran a mano.

### Nombres `jarvis_` propios que el script no toca

`migrar.py` no edita tableros, automatizaciones, scripts ni escenas propios, ni archivos de
integración personalizados. Búscalos y actualízalos a mano si apuntan a entidades del proyecto:

```sh
grep -rn 'jarvis_' /ruta/a/config \
  --exclude-dir=.storage --exclude-dir=__pycache__ --exclude='home-assistant_v2.db*'
grep -rn 'jarvis_' /ruta/a/config/.storage/lovelace*
```

Revisa `automations.yaml`, `scripts.yaml`, `scenes.yaml`, tableros en `.storage/lovelace*` (tarjetas,
botones, vistas) y cualquier YAML propio: cambia las referencias a `entity_id`, `unique_id`, eventos
y secretos del proyecto que sigan con `jarvis_`, y deja intactos tus propios agentes
`conversation.*`, entidades y secretos ajenos. La lista de `no tocado` que imprime el script cubre
lo que encontró en `.storage`, la base del recorder y `secrets.yaml`; no escanea esos archivos
propios.

### Cómo comprobar

- En *Herramientas para desarrolladores → Estados* existen `sensor.asistente_memoria` con sus
  `notas`, `counter.asistente_hoy` con el valor del día, `input_number.asistente_tope` con el tope
  configurado e `input_boolean.asistente_control` con el mismo estado que tenía `jarvis_control`.
- `sensor.asistente_memoria`, `binary_sensor.asistente_core` y
  `binary_sensor.asistente_core_caido` muestran los mismos valores que antes de la migración.
- `input_text.asistente_tele_conexion` conserva el registro de la última conexión y
  `input_boolean.asistente_vigia_caida_avisada` conserva la marca si había una caída avisada.
- Desde Core, recuerda una nota, pídele una luz o la tele y comprueba en *Estados* que el contador
  sube y que el script invocado es `script.asistente_*`; el aviso de un recordatorio vencido llega
  al teléfono y la skill responde con Control solo con `input_boolean.asistente_control` en `on`.
- Si hay historial del recorder, abre una entidad renombrada y comprueba que conserva sus gráficos.
- Si corriste `migrar.py --simular`, no debe haber cambiado ningún archivo; tras la corrida real,
  otra corrida debe decir `0 estados restaurados, 0 entidades registradas, 0 filas del recorder,
  0 secretos`.

### Cómo volver atrás

Detén Core, la skill y Home Assistant. Primero comprueba que el respaldo se lee completo, y solo
si eso pasa retira los `-wal` y `-shm` actuales para no mezclar un WAL de la corrida migrada con el
respaldo y restaura el respaldo completo (archivos de configuración, paquetes, `.storage`,
`secrets.yaml`, los YAML propios y `home-assistant_v2.db` con sus `-wal`/`-shm` si los tenía);
vuelve a la versión anterior de Core y skill y arranca primero HA y después Core y skill:

```sh
(
  set -e
  tar -tzf /ruta/al/respaldo-ha-antes-asistente.tgz >/dev/null
  rm -f /ruta/a/config/home-assistant_v2.db-wal /ruta/a/config/home-assistant_v2.db-shm
  rm -rf /ruta/a/config/packages
  tar -xzf /ruta/al/respaldo-ha-antes-asistente.tgz -C /ruta/a/config
)
```

La comprobación con `tar -tzf` va antes de cualquier `rm`: si el respaldo no se lee completo, el
subshell se detiene con error sin tocar la instalación. Al retirar `packages/` se eliminan los
`asistente*.yaml` nuevos y el `tar` vuelve a crear los `jarvis*.yaml` del respaldo; al retirar
`-wal`/`-shm` no queda un WAL migrado mezclado, y el `tar` restaura los que hubiera en el respaldo
(si no había, no quedan). También restaura `configuration.yaml`, `secrets.yaml`, `.storage` y los
YAML propios (`automations.yaml`, `scripts.yaml`, `scenes.yaml`) que el respaldo incluyó. El
`migrar.py` no borra el respaldo ni los archivos viejos fuera de la carpeta de configuración; no
lo ejecutes dos veces esperando deshacer: es idempotente hacia adelante, no una vuelta atrás.

### Si se salta un paso

- Saltar `migrar.py`: se pierden las notas de la memoria, el conteo del día, el tope, el estado de
  los interruptores y el ayudante de la tele; además quedan registros viejos huérfanos.
- Saltar el respaldo (o respaldar solo `.db` sin `-wal`/`-shm`): un error o la vuelta atrás deja sin
  recuperar las notas, el resto del estado guardado o el WAL pendiente.
- Saltar `--simular` y no revisar los destinos existentes: si ya hay `asistente_*`, la corrida real
  se detiene sin escribir; no fuerces la migración a mano sin conservar las notas de ambos lados.
- Editar o reemplazar `configuration.yaml` en bloque: pierdes tus integraciones, `http:` y ajustes
  propios; edita solo las líneas indicadas.
- Saltar el borrado de `packages/jarvis*.yaml`: HA carga paquetes viejos y nuevos a la vez, con
  automatizaciones y scripts duplicados.
- Saltar el re-pegado de prompts o la re-exposición a Assist: Control llama herramientas que ya
  no existen o no las ve, y falla cerrado.
- Saltar la revisión de tableros, automatizaciones, scripts o escenas propios: esas referencias
  siguen apuntando a `jarvis_*` y dejan de funcionar.
- Arrancar Core o skill nuevos antes de HA nueva: sus llamadas a `script.asistente_*`,
  `sensor.asistente_memoria` e `input_boolean.asistente_control` fallan; no se controla la casa.
- Arrancar Core o skill viejos contra HA nueva: igual, fallan cerrado; no hay acciones
  equivocadas, pero no responde memoria, avisos ni control.
- Saltar la migración de `home-assistant_v2.db`: el estado actual sigue bien; solo se pierde la
  historia y las estadísticas bajo el nombre nuevo (quedan bajo el viejo).

## Memoria (`modulos/memoria/asistente_memoria.yaml`)

- **Dónde vive:** en los atributos de `sensor.asistente_memoria`. El estado es la cantidad de notas y el atributo `notas`
  es una lista de textos cortos, cada uno con su fecha (`2026-12-12: prefiere las respuestas cortas`). Las entidades de
  plantilla basadas en disparadores restauran estado y atributos al reiniciar HA; se comprobó en el código de
  2026.12.1 (`template/trigger_entity.py` llama a `async_restore_last_state` y `template/entity.py` restaura los
  atributos de las plantillas).
- **Cómo se escribe:** los scripts `asistente_recordar` y `asistente_olvidar` disparan los eventos
  `asistente_memoria_agregar` y `asistente_memoria_olvidar`; `asistente_olvidar_exacta` dispara
  `asistente_memoria_borrar_exacta`; la automatización de compresión dispara
  `asistente_memoria_reemplazar`. Esos eventos también se pueden disparar a mano desde *Herramientas para desarrolladores
  → Eventos*. Al agregar se quitan saltos de línea, caracteres de control y los delimitadores `<<<MEMORIA`/`MEMORIA>>>`
  del texto, se recorta a 200 caracteres y se ignoran los duplicados exactos; un texto que parece número se guarda tal
  cual («1.50» no se convierte en «1.5»). `asistente_olvidar` mantiene su contrato y borra las notas que contengan el
  texto, sin distinguir mayúsculas; `asistente_olvidar_exacta` borra solo la nota completa indicada, que es lo que usa
  Core para no borrar de más. El evento de reemplazo solo acepta una lista de textos de hasta 20
  notas y 1500 caracteres (sin saltos de línea); `notas: []` es válido y borra la memoria.
- **Tope y compresión:** la automatización `asistente_memoria_comprimir` se dispara cuando cambia el sensor y hay más de 40
  notas o más de 2500 caracteres en total. Llama a `ai_task.generate_data` (secreto `asistente_tarea_ia`; en el ejemplo
  `ai_task.claude_ai_task`) para fusionar duplicados, conservar lo más reciente cuando dos notas se contradicen y mantener las fechas,
  con un máximo de 20 notas y 1500 caracteres. Solo reemplaza la lista si la respuesta es una lista de textos (no un
  diccionario) dentro de esos límites y si el sensor sigue igual que la instantánea que se envió a comprimir; si alguien
  agregó u olvidó una nota durante la llamada, no reemplaza y el siguiente cambio vuelve a disparar la compresión.
- **Usuarios y exposición:** el único usuario no administrador previsto en la PoC es el de la skill. La exposición de
  entidades a Assist es global, no por agente, así que cualquier usuario autenticado que pueda usar Assist puede llamar
  a `script.asistente_recordar`, `script.asistente_olvidar` y `script.asistente_olvidar_exacta` y, al superar los topes, provocar llamadas a la IA. Los scripts
  no comprueban quién llama. Riesgo residual aceptado: mantén las cuentas no administradoras al mínimo y revisa quién
  tiene acceso a Assist y a la instancia.
- **Cómo verla y borrarla:** en *Herramientas para desarrolladores → Estados* se ve `sensor.asistente_memoria` con su
  atributo `notas`. Por voz, «olvida…» borra las notas que contengan ese texto. Para borrar todas las notas, dispara una
  vez el evento `asistente_memoria_reemplazar` con `notas: []` desde *Herramientas para desarrolladores → Eventos*.
- **Privacidad:** `sensor.asistente_memoria`, `script.asistente_recordar`, `script.asistente_olvidar` y `script.asistente_olvidar_exacta` están excluidos del
  `recorder` y del `logbook` en `configuration.yaml`, y los scripts y la automatización no guardan trazas
  (`stored_traces: 0`), así que las notas no quedan en el historial, el logbook ni las trazas de script o automatización.
  No es una garantía total: `.storage/core.restore_state` guarda los atributos del sensor en texto plano para que las
  notas sobrevivan a los reinicios, y la depuración de conversaciones de HA conserva en memoria las últimas
  conversaciones con las instrucciones ya renderizadas, incluidas las notas; es visible solo para administradores y no
  se escribe a disco, pero existe.

## Pronóstico del clima (`script.asistente_pronostico`)

`script.asistente_pronostico` recibe `tipo` (`diario` por defecto o `por_hora`), llama a `weather.get_forecasts` sobre
la entidad del secreto `asistente_clima` (variable `entidad_clima`; en el ejemplo `weather.home`) y devuelve un diccionario `{"tipo": ..., "pronostico": [...]}` (los scripts de
HA exigen un diccionario en `response_variable`): para `diario`, los próximos 3 días con `fecha`, `condicion`, `maxima`,
`minima` y `precipitacion_mm` (de `precipitation`), más `probabilidad_precipitacion` solo si la fuente la entrega; para
`por_hora`, las próximas 12 horas con `hora`, `condicion`, `temperatura`, `precipitacion_mm` y la probabilidad si
existe. Las claves cuyo valor falta se omiten. El clima actual se consulta directamente en la entidad del clima; este
script es para el pronóstico futuro («¿va a llover mañana?»).

## Volumen del televisor (`script.asistente_volumen`)

`script.asistente_volumen` recibe la entidad `media_player` (su `entity_id` o su nombre, por ejemplo «TV sala») y un ajuste: `nivel`, un valor absoluto en la
escala 0–100 que dijo el usuario («volumen 6» se pasa como `nivel: 6`), o `cambio`, un ajuste relativo
en puntos (`-10` para «bájale un poco»). Si se indican los dos, `nivel` tiene prioridad; si no se indica
ninguno, se aplica un paso de `-10`. Un valor presente pero inválido (`nivel: ""`, `cambio: "subir"` o un
booleano como `nivel: true`) no cae al valor por defecto: responde `fallo` con `motivo: entrada_invalida`
sin llamar al servicio. El objetivo se compara siempre en la escala entera 0–100 del televisor
(`volume_level` de HA es 0–1, así que se multiplica por 100 y se redondea).

- **Encendido:** espera hasta 8 s a que el equipo salga de `off`, `unavailable`, `unknown` o `standby` **y**
  publique un `volume_level` numérico. En HA 2026.12.1 webostv pasa a `on` en cuanto el televisor reporta
  energía, antes de que llegue la actualización de audio, así que esperar solo el estado dejaría lecturas
  vacías. Si no lo logra, responde `fallo` con `motivo: apagado`. El objetivo se calcula **después** de esa
  espera: con el equipo apagado `volume_level` no es legible, así que un cambio relativo no asume 0; sin
  lectura responde `fallo` con `motivo: sin_lectura` sin llamar al servicio.
- **Verificación y reintentos:** hasta 3 intentos. En cada uno lee `volume_level`; si ya coincide con el
  objetivo no llama al servicio, y si no, llama a `media_player.volume_set` con `continue_on_error: true` y
  espera hasta 2 s (`wait_template`) a que la lectura coincida antes del siguiente intento. La lectura final,
  no la llamada, decide el resultado.
- **Peor caso:** 8 s de la espera inicial más 3 × 2 s de las esperas de lectura, unos 14 s; queda por debajo
  del `background_timeout_seconds = 25` de la skill, que además necesita turnos del LLM alrededor del script.
- **Respuesta:** un diccionario con `resultado` (`listo` solo si el nivel leído coincide con el objetivo),
  `nivel` (lo leído, o `null` si no es legible), `objetivo`, `intentos` (llamadas al servicio usadas) y
  `motivo` (`ok`, `entrada_invalida`, `apagado`, `sin_lectura` o `no_coincide`; un nivel ilegible con `nivel`
  dado es `sin_lectura`). El estado de encendido se vuelve a evaluar al final. Nunca informa `listo` sin que
  la lectura coincida.

Esa escala la usa tal cual el agente de Control (ver `ha/modulos/jarvis/asistente_control.md`); el televisor de la PoC es
`media_player.tv_ejemplo` y el audio sale por sus propios parlantes.

## Vigía de Tsukumo Core (`modulos/vigia/asistente_vigia.yaml`)

- **Sensor:** `binary_sensor.asistente_core` (clase `connectivity`) consulta cada 60 s
  `https://<IP_LAN_DE_CORE>:8443/v1/health` con `verify_ssl: false` y un timeout de 10 s.
  La URL completa sale del secreto `asistente_core_salud_url` (en el ejemplo, `jarvis-core.local`):
  pon la IP LAN de Core o un nombre que resuelva ese equipo. El sensor solo
  está `on` con HTTP 200 y un JSON con `ok: true` y `version`; un fallo de red deja la
  entidad `unavailable` y un 200 con otra respuesta la deja `off`.
- **Sensor de caída:** `binary_sensor.asistente_core_caido` es una plantilla
  (`{{ not is_state('binary_sensor.asistente_core', 'on') }}`) con `delay_on` de 3 minutos y
  `delay_off` de 2 minutos. Así la entidad ausente, `off`, `unavailable` y `unknown` cuentan
  como lo mismo y hay un solo temporizador; el estado de la fuente ya no se usa para medir la
  duración.
- **Avisos:** la automatización `asistente_vigia_caida` (`mode: single`) se dispara con cada
  cambio del sensor de caída y con `time_pattern` cada minuto. La caída sale solo con tres
  condiciones: el sensor de caída está `on`, el flag está exactamente en `off` y
  `binary_sensor.asistente_core` no está `on`. La vuelta sale solo con otras tres: el sensor está
  `off`, el flag está exactamente en `on` y `binary_sensor.asistente_core` está `on`. En ambos
  casos, antes de enviar, la entidad del teléfono debe existir y no estar `unavailable`; si
  falta, la automatización corta con error y deja el flag intacto para reintentar al minuto.
  Si el sensor o el flag están ausentes, `unknown` o `unavailable`, no hace nada (`unknown` sí
  vale para el teléfono, que es su estado normal antes del primer envío). El mensaje de caída
  es siempre «Tsukumo no responde desde hace al menos 3 minutos.» y no lleva hora ni `tag`.
- **Errores del push:** `notify.send_message` propaga el error del envío (500, 429, timeout),
  así que el flag queda intacto y el minuto siguiente reintenta; no hay waits ni avisos en
  cola. El servicio viejo `notify.mobile_app_iphone` se traga esos errores, prende el flag y
  pierde el aviso: no lo uses. Si la app está conectada por push local, HA puede no informar
  el fallo del envío, porque el aviso local no confirma de inmediato; que el servicio termine
  sin error no garantiza la entrega.
- **Entity ID del teléfono:** sale del secreto `asistente_telefono` (en el ejemplo `notify.iphone`:
  `iPhone` es el nombre del dispositivo y HA lo convierte así). Confirma el real en Herramientas
  para desarrolladores → Estados: busca la entidad `notify.<teléfono>` de la integración
  `mobile_app` (se usa tanto en el `target` del envío como en la comprobación de que la entidad
  exista). El servicio viejo `notify.mobile_app_<teléfono>` también existe, pero no sirve para
  este reintento.
- **Arranque y recarga:** no hay una rama especial de arranque. El sensor de caída restaura su
  estado, y la automatización lo concilia con el flag: una caída que ya existía avisa a los
  3 minutos, y con el flag prendido no se repite la caída. Como la rama de caída exige que
  `binary_sensor.asistente_core` no esté `on`, un reinicio con Core sano no avisa aunque el sensor
  restaurado haya quedado en `on`. Si Core vuelve estando el flag prendido, la vuelta sale
  cuando el sensor lleva 2 minutos en `off` y Core está `on`. Un deploy normal de Core (menos
  de 1 minuto) no alcanza los 3 minutos y no avisa.
- **Instalación sin reiniciar HA:** agrega primero `asistente_core_salud_url` y `asistente_telefono`
  a `secrets.yaml`, copia el paquete y ejecuta, en este orden, `input_boolean.reload`,
  `rest.reload`, `template.reload` y `automation.reload` (Herramientas para desarrolladores →
  Acciones). Si la integración `rest:` no estaba cargada, reinicia HA. `rest.reload` relee
  el recurso y `template.reload` crea el sensor de caída.
- **Límites:** HA corre en el mismo equipo que Core. Si se apaga el equipo completo o se cae
  internet, el teléfono no recibe ningún aviso; tampoco se detecta una tablet desconectada,
  porque lo que se vigila es Core, no la tablet. Si HA se reinicia justo después de un notify
  que había fallado, el reintento espera al siguiente `time_pattern`, así que el primer aviso
  puede salir hasta un minuto más tarde. Un `template.reload` durante la espera reinicia el
  temporizador de 3 minutos de la caída.

## Recordatorios de Core (`modulos/recordatorios/asistente_recordatorios.yaml`)

Core calcula la hora y llama al script por REST cuando vence un recordatorio,
alarma o temporizador, pidiendo la respuesta del script:

```text
POST /api/services/script/asistente_recordatorio_aviso?return_response
{"mensaje": "Alarma «despertar» de las 07:00."}
```

- **Destino único:** el teléfono está solo en `variables.telefono` del script,
  y sale del secreto `asistente_telefono`. Si cambias de teléfono, cambia ese
  valor en `secrets.yaml` y recarga los scripts.
- **Texto como dato:** `message: "{{ mensaje }}"` inserta el valor tal cual. HA no
  vuelve a evaluar ese resultado, así que comillas, llaves de plantilla o saltos
  de línea no ejecutan nada.
- **Confirmación de entrega:** después de `notify.send_message` el script devuelve
  `{"entregado": true}` con `stop` y `response_variable`. Core solo da el aviso por
  entregado si recibe esa confirmación explícita; una respuesta vacía, de otra
  forma o un código de error se tratan como no entregado y se reintenta.
- **Errores:** antes de enviar, el script corta con `stop` y `error: true` si la
  entidad del teléfono no existe o está `unavailable`; en ese caso no hay
  confirmación de entrega, así que Core lo cuenta como fallo. `notify.send_message`
  además propaga el fallo del push (500, 429, timeout).
- **Despliegue:** instala y recarga este paquete antes de encender
  `[recordatorios]` en Core. Si Core ya está corriendo, un aviso que falle en ese
  momento queda en reintento; no se pierde.
- **Pruebas:** `ha/tests/test_recordatorios.py` comprueba el destino único, el
  campo `mensaje`, que un texto con plantilla llega al notify sin renderizarse y,
  por la API REST real del HA de pruebas con `return_response`, que la entrega se
  confirma solo con éxito y falla con entidad ausente, `unavailable` o error de la
  acción.

## Control del televisor (`modulos/tele/asistente_tele.yaml`)

Siete scripts agrupan el control remoto completo de un televisor `webostv`. Todos devuelven un diccionario con
`resultado` (`listo`/`fallo`), `motivo` y los datos propios de la acción en la `response_variable`; usan `mode: queued`
y `trace: stored_traces: 0`. Ningún script declara variables de nivel superior: todo valor se calcula en un primer
paso `variables` dentro de `sequence`, para que claves extra en la llamada (por ejemplo `botones_permitidos` o
`datos_youtube`) no puedan sobrescribir la lista blanca, la URL fija, el tope de texto ni el resultado. Ningún script
acepta un comando, URI o payload webOS elegido por el LLM: las únicas llamadas a `webostv.command` llevan una
constante del YAML. La entidad debe pertenecer a la integración `webostv` (los selectores usan
`integration: webostv` y cada script valida `integration_entities('webostv')`); el campo `entidad` acepta tanto el
`entity_id` como el nombre del televisor (o un texto parcial), que cada script resuelve una sola vez al inicio y cae
al único `media_player` de `webostv` si solo hay uno. Los datos de entrada se validan por
tipo: `null` se trata como ausente, los escalares numéricos se convierten a texto donde corresponde y una entrada
inválida devuelve `fallo` con un `motivo` claro en vez de provocar un error.

**Fin del arranque:** `input_boolean.asistente_tele_ha_iniciado` arranca apagado y la automatización
`asistente_tele_marcar_inicio` lo enciende en el evento `start` de HA, sin retardo. Sirve para que un módulo que
reciba una petición durante el arranque la guarde y la lance al encenderse el booleano, en vez de esperar dentro de
un script: Home Assistant no dispara `STARTED` mientras un script iniciado en el arranque sigue corriendo. Los
scripts de este archivo no lo usan: reintentan `turn_on` de forma acotada, sin esperar el fin del arranque de HA.

- **`script.asistente_tele_boton`**: recibe `entidad`, `boton` y `veces` (1–10, por defecto 1). La lista blanca es la de
  `aiowebostv/buttons.py` de HA 2026.12.1 sin `POWER`: navegación, ENTER, BACK, HOME, EXIT, MENU, INFO, GUIDE, DASH,
  ASTERISK, CC, teclas de color, dígitos 0–9, CHANNELUP/CHANNELDOWN, VOLUMEUP/VOLUMEDOWN, MUTE, PLAY, PAUSE, STOP,
  REWIND, FASTFORWARD, NETFLIX, AMAZON y las demás teclas que publica la integración. Cualquier otro botón devuelve
  `fallo` con «boton no permitido»; `veces` fuera de rango también devuelve `fallo`. El botón se compara y se envía
  siempre como texto, así que los dígitos `0`–`9` funcionan. `veces: null` usa 1 y un `0` explícito sigue siendo
  inválido. Pulsa `webostv.button` una vez por repetición, con 500 ms entre pulsaciones y sin retardo después de la
  última. `POWER` se excluye a propósito: el encendido y apagado van por `media_player` en
  `asistente_tele_reproductor`.
- **`script.asistente_tele_abrir`**: recibe `entidad` y `nombre`, y abre una app o entrada con
  `media_player.select_source` comparando el nombre sin distinguir mayúsculas ni acentos contra `source_list`
  (filtro `slugify`). Rechaza un `nombre` vacío, no textual o que quede vacío al normalizar (solo puntuación), para
  que no coincida con todas las fuentes. Si el televisor está apagado, lo enciende y espera de forma acotada a que
  aparezcan las fuentes. Si no hay coincidencia exacta devuelve `fallo` con `candidatos`, los nombres parecidos o la
  lista de fuentes, limitados a 10.
- **`script.asistente_tele_youtube`**: recibe `entidad` y exactamente uno de `busqueda` (texto de hasta 100
  caracteres, se rechaza si es más largo) o `video` (id de YouTube de 11 caracteres, `[A-Za-z0-9_-]{11}`). Abre
  YouTube con `system.launcher/launch` y el payload `{"id": "youtube.leanback.v4", "contentId": URL, "params":
  {"contentTarget": URL}}`, donde `URL` es `https://www.youtube.com/tv?q=<búsqueda URL-encoded>` o
  `https://www.youtube.com/tv?v=<id>`. Si el televisor está apagado, lo enciende y espera de forma acotada. La URI,
  el id de la app y los prefijos de URL son constantes; el LLM solo aporta la búsqueda o el id. Fuentes del
  payload: `d-gubert/lgtv-remote` (`src/domain/youtube.ts`) y `merdok/homebridge-webos-tv`
  (`lib/LgTvController.js`); son dos proyectos independientes y **el televisor real aún debe confirmarlo**.
  `webostv.command` añade `ssap://` por su cuenta. Opcionalmente recibe `salida_sonido` con uno de los nombres de
  salida de `webostv` (`tv_speaker`, `external_speaker`, `external_optical`, `external_arc`, `lineout`, `headphone`,
  `tv_external_speaker`, `tv_speaker_headphone`, `bt_soundbar`): tras encender y abrir la app llama a
  `webostv.select_sound_output`; un valor desconocido se ignora y un fallo del televisor se registra una vez sin
  cambiar el resultado de la apertura. Tras el cambio espera de forma acotada (5 s) a que `sound_output` coincida y
  un segundo más para que se actualice `volume_level`; solo si la salida cambio de verdad y el volumen quedó por
  debajo del mínimo, lo sube hasta ese mínimo sin bajarlo nunca. Opcionalmente recibe `altavoz` (un `media_player`,
  por ejemplo el Echo), `altavoz_fuente` (texto de la fuente Bluetooth) y `volumen_minimo` (número entre 0 y 1, por
  defecto 0.2; `0.0` desactiva el mínimo): si llegan `altavoz` y `altavoz_fuente` no vacíos, conecta el altavoz con
  `media_player.select_source` en paralelo con la espera del perfil: la conexión se lanza con   `script.turn_on` sin
  bloquear el ENTER y solo se espera a que termine antes de cambiar `salida_sonido`; la conexión se decide por el
  `source` real del altavoz (también si ya estaba conectado a mano) y, si falló, no se cambia la salida y se
  responde `fallo` con `no pude conectar el altavoz` sin dejar de abrir el video. Antes de encender la tele limpia
  las marcas `visto`/`apagada` del ayudante para que ese encendido no dispare el retorno. `volumen_minimo` se aplica
  siempre que se use `salida_sonido`. El ENTER del selector de perfil viene apagado: solo se pulsa si llega `espera_perfil`
  de 1 a 20 (segundos tras abrir, más 3 si el televisor se encendió recién); ausente, nulo o inválido vale 0. Core
  lo manda desde la clave `espera_perfil` del aparato tele; el agente de Home Assistant, solo si sus instrucciones
  lo piden (ver [`docs/dispositivos/tele.md`](../docs/dispositivos/tele.md)).
- **`script.asistente_tele_altavoz`**: interno. Recibe `entidad` (entity_id del televisor), `altavoz`,
  `altavoz_fuente` y `salida_sonido` (opcional, interno). Si `input_text.asistente_tele_conexion` anota otro altavoz
  nuestro conectado a la misma tele, lo suelta primero con `source: "Local Speaker"`; después conecta el nuevo con
  `media_player.select_source` y espera acotado (10 s) a que `source` coincida. Solo cuando el script conectó el
  altavoz (o ya era el anotado) guarda en `input_text.asistente_tele_conexion`
  `"<tele>|<altavoz>|<salida_previa>|<visto_youtube>|<apagada_con_altavoz>"`: la `sound_output` que tenía la tele
  antes de conectar (vacía si ya era la salida del parlante, si no se conoce o si el ayudante venía de un formato
  viejo o corrupto) y las dos marcas en `1`/`0`, que empiezan en `0`. Al cambiar de un parlante a otro conserva la
  salida previa original. Si el nuevo parlante no conecta después de soltar el anterior, vuelve a esa salida previa
  (o `tv_speaker` si no se conocía) y borra el ayudante solo cuando la tele confirma el retorno; si tampoco se
  confirma, el ayudante conserva los datos para reintentar. Un altavoz que estaba conectado por su cuenta no se
  anota. Devuelve `resultado` (`listo` o `fallo`), `altavoz`, `altavoz_fuente` y `motivo`.
- **`script.asistente_tele_conectar`**: recibe `entidad`, `altavoz`, `altavoz_fuente`, `salida_sonido` (opcional, por
  defecto `bt_soundbar`) y `volumen_minimo` (opcional, 0.2). Conecta el altavoz con `asistente_tele_altavoz` sin abrir
  YouTube, cambia la salida del televisor y aplica el volumen mínimo igual que `asistente_tele_youtube`. Si el
  televisor está apagado o en espera, lo enciende con los mismos reintentos acotados que `asistente_tele_youtube`;
  antes de encender limpia las marcas de retorno del ayudante para que ese encendido explícito no dispare la
  automatización. La automatización de retorno nunca enciende la tele. Si el altavoz nuevo no conecta, vuelve a la
  salida previa original como `asistente_tele_altavoz` y devuelve `fallo`; borra el ayudante solo si ese retorno se
  confirma. `resultado` es `listo` solo si la entidad reflejó la salida nueva.
- **`script.asistente_tele_sonido`**: recibe `entidad`, `salida_sonido` (opcional; mismas salidas de `webostv` que
  `asistente_tele_youtube`, y un valor desconocido devuelve `fallo` con «salida de sonido no permitida») y `altavoz`
  (opcional, un `media_player`). Si no llega `salida_sonido`, devuelve la `sound_output` previa guardada para esa
  tele en `input_text.asistente_tele_conexion` si es válida, y si no se conoce o el ayudante es viejo o corrupto usa
  `tv_speaker`. No enciende un televisor apagado. Cambia la salida con `webostv.select_sound_output`, espera de
  forma acotada (5 s) a que `sound_output` coincida y solo responde `listo` si la entidad reflejó el cambio;   si no
  lo ve, devuelve `fallo` con «no pude confirmar el cambio de sonido» sin soltar el altavoz ni borrar el ayudante,
  para que la tele siga sonando por el Echo y se pueda reintentar. Solo si el cambio se confirmó, si llega `altavoz`
  lo desconecta del Bluetooth con `media_player.select_source` y `source: "Local Speaker"`, la forma que usa Alexa
  Media Player (`custom_components/alexa_media/media_player.py`, `async_select_source`: `LOCAL_SPEAKER` llama a
  `disconnect_bluetooth()`; `const.py`: `LOCAL_SPEAKER = "Local Speaker"`). También suelta el altavoz que
  `input_text.asistente_tele_conexion` tenga anotado para esa tele y limpia el ayudante solo si el registro es de esa
  misma tele. Un fallo del parlante no cambia el resultado del televisor. Usa `media_player.select_source` sobre el
  parlante, no sobre el televisor; la entidad del parlante no necesita la integración `webostv`.
- **Automatización `asistente_tele_volver_sonido`**: escucha cambios de estado y mantiene en el ayudante si esa
  conexión ya se vio en YouTube (cuando la tele tiene una fuente `YouTube` válida, al entrar o al salir) o si la
  tele se apagó con el altavoz puesto. Cuando, con esa marca, la tele está encendida con una fuente válida distinta
  de YouTube, espera 5 s y vuelve a comprobar que siga así, que el ayudante conserve la misma conexión y sus marcas,
  y que no haya un script nuestro (`asistente_tele_youtube`, `asistente_tele_conectar`, `asistente_tele_altavoz` o
  `asistente_tele_sonido`) en curso. Si al cumplirse la espera hay un script corriendo, espera acotado (60 s) a que
  termine y reevalúa; si no se cumple, la marca queda y el siguiente cambio la vuelve a evaluar. Si todo se cumple
  lanza `asistente_tele_sonido` desacoplado con `script.turn_on` y la salida previa guardada (o `tv_speaker`), para que
  un cambio de la tele no cancele el retorno a mitad; el script devuelve el sonido y suelta el altavoz. No depender de una
  transición exacta cubre `YouTube → sin fuente → otra app`, `YouTube → unavailable → on` y el encendido primero sin
  fuente y después con la app; quedarse encendida sin fuente no es una app nueva, así que no devuelve hasta que
  aparezca una fuente válida distinta de YouTube. Un corte a `unavailable`, `unknown` o sin fuente tampoco cuenta
  como salir ni borra la marca. Nunca enciende la tele ni toca un altavoz sin la marca del ayudante; el ayudante
  restaura su valor entre reinicios de HA y un valor viejo de dos campos o corrupto no rompe nada.
- **`script.asistente_tele_texto`**: recibe `entidad`, `texto` (máximo 100 caracteres) y `enviar` (por defecto `true`).
  Escribe con la URI fija `com.webos.service.ime/insertText` y el payload `{"text": ..., "replace": true}` y, si
  `enviar` es verdadero, pulsa `com.webos.service.ime/sendEnterKey` (endpoints de `aiowebostv/endpoints.py`). Solo
  funciona cuando hay un campo de texto enfocado con el teclado nativo abierto; requiere el televisor encendido.
- **`script.asistente_tele_reproductor`**: recibe `entidad` y `accion` (`encender`, `apagar`, `play`, `pausa`,
  `detener`, `siguiente`, `anterior`, `silenciar`, `activar_sonido`, `canal_arriba`, `canal_abajo`). Usa los
  servicios de `media_player` (`turn_on`, `turn_off`, `media_play`, `media_pause`, `media_stop`,
  `media_next_track`, `media_previous_track`, `volume_mute`); `siguiente`/`anterior` y `canal_arriba`/`canal_abajo`
  llaman a los mismos servicios de pista, que `webostv` traduce a canal cuando está en TV en vivo. Si el televisor
  está apagado, las acciones distintas de encender o apagar esperan 10 s y fallan. `encender` hace hasta 3 intentos de
  `turn_on` (4 s cada uno) y una espera final de 8 s (unos 20 s); `apagar` espera hasta 20 s. Si el estado no cambia, devuelven `fallo` con «el televisor no se encendio» o
  «el televisor no se apago» en vez de decir `listo`.
- **`script.asistente_tele_pantalla`**: recibe `entidad` y `estado` (`apagar`/`encender`) y llama a `webostv.command`
  con las constantes `com.webos.service.tvpower/power/turnOffScreen` y
  `com.webos.service.tvpower/power/turnOnScreen` de `aiowebostv/endpoints.py`. Antes y después lee
  `com.webos.service.tvpower/power/getPowerState`: si la pantalla ya está en el estado pedido devuelve `listo`, y el
  comando va con `continue_on_error` para que el rechazo de webOS («ya está así») no aborte el script. Si no puede
  confirmar el cambio, devuelve `fallo`, nunca un `listo` sin comprobar. Requiere el televisor encendido y apaga solo
  la pantalla, no el equipo.
- **Límites:** la búsqueda y el video de YouTube usan el payload fijo verificado en código, pero dependen de la app
  de YouTube instalada y de su versión, y falta confirmarlos en el televisor real. El texto en teclados solo
  funciona cuando el campo está enfocado y el teclado nativo abierto, y no se puede usar a ciegas. El selector de
  perfiles de YouTube se resuelve con `asistente_tele_boton` (ENTER para el primero, RIGHT y ENTER para el segundo).
- **Exposición manual:** expón los siete scripts a Assist en *Ajustes → Asistentes de voz → Exponer*, igual que los
  demás scripts. El `media_player` del televisor también debe estar expuesto para que Control pueda elegirlo. La
  exposición automática de entidades nuevas sigue apagada.
- **Prueba en contenedor:** `ha/container/run.sh` levanta un HA 2026.12.1 desechable y sin red con un stub
  `webostv` que registra cada llamada, más un `media_player` de otra integración. Llama a los siete scripts por REST
  con `return_response` y comprueba los casos límite (claves extra, dígitos, tipos, entidad ajena, encendido que no
  ocurre, pantalla ya apagada y nombres sin letras) sin tocar un televisor real. Al terminar elimina el contenedor.

## Reinicio del televisor (`modulos/tele_reinicio/asistente_tele_reinicio.yaml`)

`script.tele_reiniciar` es el reinicio verificado del televisor. Si el televisor está encendido,
lo apaga y espera hasta 20 s a que quede apagado; espera 8 s; luego lo enciende con hasta 15 intentos de 4 s y una
espera final de 8 s a que quede `on` (unos 68 s); por último devuelve `resultado: {prendida: <bool>}`, el estado real leído.
No afirma que prendió si no lo comprobó.

El campo opcional `entidad` usa el mismo bloque de resolución nombre→`entity_id` que `asistente_tele.yaml`: acepta el
`entity_id` o el nombre del televisor y, si se omite, cae al único `media_player` de `webostv`. Así el script no
lleva nombres reales de dispositivos en el repositorio. En producción, expón `script.tele_reiniciar` a Assist como
los demás scripts.

## Aire acondicionado TCL por infrarrojo (`custom_components/tcl_infrared`)

Integración personalizada para un split TCL. El aparato no se puede leer: el estado es
asumido (`assumed_state`) y se restaura al reiniciar sin enviar nada. Está pensada para Home Assistant 2026.12.2,
Python 3.14 e `infrared-protocols` 10.9.0, y usa el emisor del dominio `infrared` (selector de entidad, como
`gree_infrared`).

- **Origen de los códigos:** se leyeron del control remoto de un aire TCL propio y se probaron en ese
  aparato. Con otro modelo pueden no servir.
- **Emisor:** este componente no habla con el hardware. Antes hace falta otra integración que exponga una entidad del
  dominio `infrared`: por ejemplo ESPHome con un proxy infrarrojo, o `tuya-local` (HACS) con un emisor Tuya.
- **Instalación:** copia `custom_components/tcl_infrared/` dentro de `custom_components/` de la instancia de HA y
  reinicia. No instala requisitos propios (`requirements` vacío en `manifest.json`); depende de la integración
  `infrared`. No hay que tocar la configuración YAML.
- **Configuración:** *Ajustes → Dispositivos y servicios → Añadir integración → TCL Infrared*. Pide el nombre del
  aparato y la entidad emisora. El nombre escrito pasa a ser el del dispositivo y, al ser la entidad principal
  (`name = None`), también el de la entidad: «Polar» crea `climate.polar`. Una segunda entrada con el mismo
  emisor se rechaza. Textos en `strings.json` y en `translations/en.json` y `es.json`.
- **Entidad:** `off`, `heat`, `cool`, `dry`, `fan_only` y `auto`; temperatura de 16 a 30 °C entera; ventilador
  `auto`, `low`, `medium` y `high`; `turn_on` y `turn_off`. Sin historial arranca en `off`, 24 °C y ventilador
  `auto`. `turn_on` usa el último modo distinto de `off` (`cool` si no hay). `set_temperature` acepta `hvac_mode` y
  manda una sola orden; con el aparato apagado y sin `hvac_mode` solo guarda la temperatura. Cada servicio envía
  exactamente una trama, con un `asyncio.Lock`, y el estado solo cambia si el envío no falló. Si el emisor está
  `unavailable`, la entidad también lo está.
- **Trama:** 14 bytes `23 CB 26 01 00 P M T F 00 00 00 88 CS`, bit menos significativo primero. `P` = `0x24`
  encendido y `0x20` apagado (el apagado es siempre `23cb26010020030f0000000088cf`); `M` = heat 1, dry 2, cool 3,
  fan_only 7, auto 8; `T` = 31 − temperatura; `F` = auto 0, low 2, medium 3, high 5; `CS` = suma de los 13 bytes
  anteriores y `0xFF`. Tiempos en µs: cabecera 3000 y −1650, bit 500 y −1050 (uno) o −325 (cero), cierre 500; 227
  tiempos con el último positivo porque el emisor agrega la pausa. 38 kHz y sin repetición: dos tramas juntas no
  funcionan. El codificador propio está en `command.py`; no usa `Tcl112Command`.
- **Copias del televisor, sin Docker ni Home Assistant:**
  `uv run --no-project --with pytest pytest --noconftest ha/tests/test_copias_tele.py` (desde la raíz del repo).
  Falla si las copias de `entidad_tv` o las guardas de `asistente_tele.yaml` dejan de ser iguales, o si las opciones del
  botón no coinciden con `botones_permitidos`. `--noconftest` evita el `conftest.py`, que exige Home Assistant.
- **Pruebas:** `uv run --python 3.14 --with pytest-homeassistant-custom-component==0.13.375 --with infrared-protocols==10.9.0 --with habluetooth==6.26.11 --with xmltodict pytest ha` (o el `pytest` de un entorno con esas dependencias; `habluetooth` se fija porque las versiones nuevas quitan `recover_adapter`, que el plugin todavía parchea, y `xmltodict` es la dependencia que declara la integración `rest`, que una prueba carga de verdad). La versión más reciente de
  `pytest-homeassistant-custom-component` corresponde a Home Assistant 2026.10.4: **no existe una versión publicada
  para 2026.12**, así que las pruebas de entidad y config flow corren contra 2026.10.4. La lógica de la trama
  (`test_tcl_command.py`) se ejecutó también con Home Assistant 2026.12.2 instalado y el plugin de pytest desactivado,
  para comprobar el código con la versión objetivo.

## Instrucciones de los agentes

`ha/modulos/jarvis/asistente_control.md` y `ha/modulos/jarvis/asistente_chat.md` contienen exactamente el texto que se pega en las
instrucciones de cada subentrada de conversación de HA (se permiten plantillas de HA). Ambos incluyen el bloque de
memoria y las reglas para no nombrar entidades ni la palabra «prueba»; solo Control puede escribir la memoria y usar el
pronóstico.

Los scripts `asistente_recordar`, `asistente_olvidar`, `asistente_pronostico`, `asistente_volumen`, `asistente_tele_boton`, `asistente_tele_abrir`,
`asistente_tele_youtube`, `asistente_tele_conectar`, `asistente_tele_sonido`, `asistente_tele_texto`, `asistente_tele_reproductor`, `asistente_tele_pantalla` y `tele_reiniciar`
deben exponerse a
Assist **a mano** en *Ajustes → Asistentes de voz → Exponer*; la exposición automática de entidades nuevas sigue
apagada. `asistente_tele_altavoz` es interno y no hace falta exponerlo.
Control también debe ver expuesto el `media_player` del televisor para poder elegirlo al llamar a los scripts de
control.

## Pendientes (TODO) y placeholders

1. **Entidades del modo pasivo en `modulos/jarvis/asistente.yaml`**:
   - Con `language: es`, HA 2026.12.1 genera los `entity_id` de `alexa_devices` en español (`event.<echo>_evento_de_voz` y `notify.<echo>_hablar`).
   - Secreto `asistente_echo_evento_voz`: el `entity_id` real `event.<echo>_evento_de_voz` del Echo de prueba creado por `alexa_devices`.
   - Secreto `asistente_echo_hablar`: la entidad `notify.<echo>_hablar` del mismo Echo.
   - `chat_agent_id` (bloque `variables:` del paquete): reemplazar `conversation.asistente_chat` si la subentrada de Tsukumo Chat recibe otro `entity_id`.
2. **Subentrada de Tsukumo Chat sin herramientas**: al crear la subentrada de Tsukumo Chat en la UI, **quitar la API de herramientas Assist que HA marca por defecto** para que el agente no tenga capacidad `CONTROL`. Como defensa en profundidad, `asistente_pasivo` rechaza cualquier agente cuya entidad no esté disponible o tenga el bit `CONTROL` activo en `supported_features`.
3. **Tope diario (`input_number.asistente_tope`)**: no define `initial` para no pisar ajustes manuales tras reinicios; en una instancia nueva parte cerrado en `0`. Configurarlo una vez en la UI (por ejemplo en `100`) antes de probar.
4. **Regla de fallo y verificación anti-bucle (etapa 9a)**: agregar la condición en `asistente_pasivo` para disparar solo cuando Alexa no pudo responder, a partir de los 30 ensayos guionados de la etapa 9a. En la etapa 9a se debe confirmar expresamente que la respuesta hablada de Tsukumo (`notify.send_message`) nunca genera un nuevo evento de voz en `alexa_devices`.
5. **Habilitación del modo pasivo (etapa 9b)**: `asistente_pasivo` queda con `initial_state: false` hasta completar 9a y agregar la regla de fallo.
6. **Exposición a Assist en la UI (F2)**: en la PoC (paquete `asistente_pruebas.yaml`) exponer solo `prueba_luz_living`, `prueba_luz_cocina` y `prueba_luz_dormitorio`; mantener `prueba_computador` sin exponer. Producción no instala ese paquete.
7. **Grupo `notify.asistente_aviso` en producción**: en la PoC (`ha/configuration.yaml`), `notify.asistente_aviso` reenvía a `persistent_notification`. En producción se define el mismo grupo `notify:` con `name: asistente_aviso` apuntando al servicio `mobile_app_<telefono>` de la app móvil del teléfono (sin guardar nombres reales de dispositivos en este repositorio).
8. **Volumen del televisor**: exponer `script.asistente_volumen` a Assist (como los scripts de memoria) y también `media_player.tv_ejemplo`, para que el agente de Control pueda pasarlo como `entidad`. Confirmar en la UI que el agente ve ambos.
9. **IP de Core**: el secreto `asistente_core_salud_url` debe apuntar a la IP LAN real de Core en producción. Si el firewall del host restringe el 8443 a la tablet, agrega también la IP del propio equipo o usa el recurso de loopback antes de recargar `rest` y `template`.
