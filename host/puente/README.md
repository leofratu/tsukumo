# Puente de encargos (Mac)

Core no abre conexiones hacia el Mac. Este puente es el que pregunta a Core cada
15 s si hay un encargo, y cuando lo hay abre un chat de Orca que lo trabaja.

Core exige Python 3.12 o posterior. El puente del Mac solo usa la biblioteca
estándar de Python 3.11 o posterior. Al arrancar comprueba la versión y que
`orca.binary` exista, y falla con un mensaje claro si falta algo.

El puente son varios archivos en `host/puente/`: `puente.py` (el script que se
arranca), `cierre.py`, `core_cliente.py`, `orca_cli.py`, `estado.py` y `frases.py`.
`encargo_cli.py` también los usa. Si lo corres desde una copia, copia juntos en la misma carpeta
todos los `.py` y `brief.md`, la plantilla que el puente lee en cada encargo.
`jarvis_encargo.py` es un lanzador de compatibilidad que ejecuta `encargo_cli.py` con los
mismos argumentos, entrada, salida y código de salida; se borra cuando no queden encargos
abiertos cuyo brief use la ruta vieja.

El puente usa el `idioma` que Core manda al tomar un encargo (`es` si falta).
Cada idioma son sus frases en `frases.py` y su plantilla: `brief.md` para `es` y
`brief.<idioma>.md` para los demás, que también hay que copiar. Si falta alguna
de las dos cosas, o la plantilla no se puede leer, usa `es` y lo anota en el log.
Si la que no se puede leer es `brief.md`, el encargo se reporta fallido sin duda:
Orca no se llegó a llamar.

En todos los comandos se parte de la raíz del repo:

```sh
cd /ruta/al/repo
```

## En la máquina de Core

1. Instala `uv` y comprueba que Core arranca con Python 3.12 o posterior. En el
   repo, `core/pyproject.toml` fija `requires-python = ">=3.12,<3.15"`.

2. Enciende los encargos en la configuración de Core y reinicia el proceso. Sin
   `[encargos] enabled = true` las rutas del puente responden 404:

   ```toml
   [encargos]
   enabled = true
   ```

   ```sh
   uv --directory core run python -m nucleo --config /ruta/privada/config.toml
   ```

   Reinicia el servicio que tengas corriendo (o vuelve a lanzar el comando
   anterior). El arranque imprime `pin=sha256/...` y `url=https://...`: el pin
   se usa en el Mac.

3. Enrola un token para el puente. `--data` es la carpeta `server.data_dir` de tu
   configuración de Core. Con la de `core/README.md`:

   ```sh
   uv --directory core run python -m nucleo --enroll puente --role puente --data ~/.local/share/nucleo
   ```

   Con Core en Docker, usa en su lugar:

   ```sh
   docker exec nucleo nucleo --enroll puente --role puente --data /var/lib/nucleo
   ```

   Imprime el token una sola vez (`token=` y `name=`). Cópialo al Mac en ese
   momento; Core no lo vuelve a mostrar.

## En el Mac

1. Guarda el token en un archivo privado. Se pega solo, como valor, sin comillas
   ni texto alrededor:

   ```sh
   umask 077
   mkdir -p ~/.config/tsukumo-puente
   chmod 700 ~/.config/tsukumo-puente
   cat > ~/.config/tsukumo-puente/puente-token
   ```

   Pega el token, pulsa Enter y luego Ctrl-D. El archivo queda en `0600`; el
   puente no arranca si no son 64 dígitos hexadecimales.

2. Copia la plantilla de configuración y ajusta el pin, `core.token_file`
   (la ruta del archivo del paso anterior), `orca.worktree`, `orca.binary` y
   `puente.state_dir`:

   ```sh
   cp host/puente/config.example.toml ~/.config/tsukumo-puente/config.toml
   ```

   `orca.binary` es la ruta absoluta al ejecutable real de Orca, no el enlace de
   `/usr/local/bin/orca`: los LaunchAgents corren con un PATH mínimo y sin las
   variables de Orca, y ese enlace puede fallar al resolver Orca.app (sale con
   código 1 y escribe `Unable to determine Orca.app path from symlink`).
   Comprueba la ruta con el mismo entorno limpio del servicio:

   ```sh
   env -i HOME="$HOME" PATH=/usr/bin:/bin:/usr/sbin:/sbin \
     /Applications/Orca.app/Contents/Resources/bin/orca status --json
   ```

   La respuesta tiene que traer `"ok": true` y
   `"result": {"runtime": {"reachable": true, ...}}`. En la plantilla de este
   repo `binary` ya apunta a
   `/Applications/Orca.app/Contents/Resources/bin/orca`.

   `puente.state_dir` es la carpeta donde el puente guarda la cola y el
   historial. Tiene que poder crearla o escribir en ella: si no, el puente no
   arranca y dice qué carpeta falló, sin traceback.

3. Core escucha en una sola IP de la red local, no en loopback, así que el Mac
   llega por un túnel ssh. El túnel usa `BatchMode=yes`: ssh no puede pedir
   contraseña ni confirmar el host, así que la clave ssh y el host conocido
   tienen que funcionar de antes. Compruébalo a mano; el comando tiene que
   terminar sin preguntar nada:

   ```sh
   ssh -o BatchMode=yes usuario@host true
   ```

   Si eso falla, arregla la clave (por ejemplo con `ssh-copy-id`) y el host
   conocido (con `ssh-keyscan` o `~/.ssh/known_hosts`) antes de seguir. Luego,
   en tres pasos separados:

   a. Copia la plantilla sin cargarla todavía:

      ```sh
      cp host/puente/launchd/com.tsukumo.tunel.plist ~/Library/LaunchAgents/
      ```

   b. Edita el archivo copiado y reemplaza `IP_LAN_DE_CORE` por la IP de la
      máquina de Core y `usuario@core.example` por el usuario y el host ssh de
      esa máquina. Ajusta también la ruta de los logs si no usas tu usuario.

   c. Comprueba que no quedan marcadores y solo entonces carga el túnel:

      ```sh
      if grep -nE 'IP_LAN_DE_CORE|usuario@core\.example|/Users/tu-usuario/' \
        ~/Library/LaunchAgents/com.tsukumo.tunel.plist; then
        echo "quedan marcadores: no cargues el túnel"
      else
        launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.tsukumo.tunel.plist
        launchctl print gui/$(id -u)/com.tsukumo.tunel | grep -E "state|pid"
        tail -n 20 ~/Library/Logs/tsukumo-tunel.log
      fi
      ```

      Copiar la plantilla encima del plist ya editado borra tus cambios: si
      vuelves a copiarla, repite la edición antes de cargar.

   El túnel va de `127.0.0.1:<puerto-local>` del Mac a `IP_LAN_DE_CORE:8443`, y
   `KeepAlive` lo levanta si se cae. Ahora sí, comprueba que el puerto local
   responde antes de cargar el puente:

   ```sh
   nc -z 127.0.0.1 <puerto-local> || echo "el túnel todavía no está arriba"
   ```

   La config del puente usa `https://127.0.0.1:<puerto-local>`: se valida solo
   el pin, no el nombre del certificado.

4. Con el túnel comprobado, prueba una pasada del puente. Usa el mismo Python
   3.11 o posterior con su ruta absoluta (por ejemplo `/ruta/a/python3.11`): los
   LaunchAgents no heredan el PATH:

   ```sh
   PYTHON=/ruta/a/python3.11
   "$PYTHON" host/puente/puente.py --config ~/.config/tsukumo-puente/config.toml --once
   ```

   Para saber que Core respondió, busca en la salida una de estas líneas:
   `Core respondió: no hay encargos pendientes` o
   `encargo <id> tomado con intento <n>`. Si en su lugar ves
   `no se pudo tomar un encargo`, Core o el túnel no respondieron: revísalos
   antes de seguir.

5. Con la pasada funcionando, copia y carga el LaunchAgent del proceso principal,
   `host/puente/launchd/com.tsukumo.puente.plist`, en tres pasos separados:

   a. Copia la plantilla sin cargarla todavía:

      ```sh
      cp host/puente/launchd/com.tsukumo.puente.plist ~/Library/LaunchAgents/
      ```

   b. Edita el archivo copiado y ajusta las rutas absolutas: el Python 3.11 o
      posterior, la ruta del repo y la ruta de `config.toml`. Reemplaza
      `/Users/tu-usuario/` por tu carpeta.

   c. Comprueba que no quedan marcadores y solo entonces carga el puente:

      ```sh
      if grep -nE '/Users/tu-usuario/' \
        ~/Library/LaunchAgents/com.tsukumo.puente.plist; then
        echo "quedan marcadores: no cargues el puente"
      else
        launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.tsukumo.puente.plist
        launchctl print gui/$(id -u)/com.tsukumo.puente | grep -E "state|pid|last exit"
        tail -n 20 ~/Library/Logs/tsukumo-puente.log
      fi
      ```

   Para descargar los dos, primero el puente y después el túnel (el orden inverso
   al de carga):

   ```sh
   launchctl bootout gui/$(id -u)/com.tsukumo.puente
   launchctl bootout gui/$(id -u)/com.tsukumo.tunel
   ```

   Si un servicio ya estaba cargado, `bootstrap` falla con «already bootstrapped»:
   descárgalo con `bootout` y vuelve a cargarlo.

## Migrar una instalación existente

Las etiquetas y rutas anteriores (`com.jarvis.puente`, `com.jarvis.tunel`,
`~/.config/jarvis-puente`, `~/Library/Application Support/jarvis-puente` y los
logs `jarvis-puente.log` y `jarvis-tunel.log`) no se borran solas. Una etiqueta
nueva es un servicio nuevo: si se copian los plists nuevos sin descargar los
viejos, launchd carga los cuatro y dos puentes podrían abrir el mismo encargo.
Haz el corte en este orden. Mientras exista la carpeta de estado vieja
`~/Library/Application Support/jarvis-puente` al lado de la nueva, aunque la
nueva ya exista, el puente se niega a arrancar, no crea nada y dice las dos
rutas y qué hacer.

1. Deja la cola vacía y sin un lanzamiento a medias. Si el puente viejo sigue
   arriba, espera a que entregue los reportes pendientes y se despeje
   `lanzamiento.json`; no arranques el nuevo hasta que esto pase:

   ```sh
   python3 - <<'PY'
   import json, pathlib
   estado = pathlib.Path.home() / "Library/Application Support/jarvis-puente"
   if not estado.is_dir():
       raise SystemExit("no se encontró la carpeta de estado vieja; revisa si ya migraste")
   if (estado / "lanzamiento.json").exists():
       raise SystemExit("hay un lanzamiento a medias; espera o revisa el log")
   cola = estado / "reportes-pendientes.json"
   if cola.exists():
       datos = json.loads(cola.read_text(encoding="utf-8"))
       if datos.get("reportes"):
           raise SystemExit("la cola tiene reportes pendientes; espera a que se entreguen")
   print("cola vacía")
   PY
   ```

   Si te saltas este paso, un reporte en vuelo puede quedar en la carpeta vieja
   después de moverla o entregarse dos veces; esperar a que la cola esté vacía
   evita ese corte.

2. Descarga los servicios viejos, primero el puente y después el túnel, quita
   sus plists de `~/Library/LaunchAgents/` de inmediato y guárdalos en una
   carpeta de respaldo que no se mueva en los pasos siguientes. Así launchd no
   puede volver a cargarlos si el Mac se reinicia a media migración.
   Comprueba que ninguno queda cargado ni en `LaunchAgents`:

   ```sh
   launchctl bootout gui/$(id -u)/com.jarvis.puente 2>/dev/null || true
   launchctl bootout gui/$(id -u)/com.jarvis.tunel 2>/dev/null || true
   if launchctl print gui/$(id -u)/com.jarvis.puente >/dev/null 2>&1; then echo "sigue el puente viejo"; fi
   if launchctl print gui/$(id -u)/com.jarvis.tunel >/dev/null 2>&1; then echo "sigue el túnel viejo"; fi
   mkdir -p ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo
   chmod 700 ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo
   for plist in com.jarvis.puente.plist com.jarvis.tunel.plist; do
     if [ -e ~/Library/LaunchAgents/$plist ] && [ ! -e ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo/$plist ]; then
       mv ~/Library/LaunchAgents/$plist ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo/
     fi
   done
   test ! -e ~/Library/LaunchAgents/com.jarvis.puente.plist && test ! -e ~/Library/LaunchAgents/com.jarvis.tunel.plist && echo "plists viejos fuera de LaunchAgents"
   ```

   Si te saltas este paso, el puente viejo sigue escribiendo su estado mientras
   mueves la carpeta, y si reinicias entre este paso y el 6 launchd vuelve a
   cargar los servicios viejos junto a los nuevos, con dos puentes que pueden
   lanzar el mismo encargo dos veces.

3. Mueve la configuración y el token, y corrige las dos rutas internas de
   `config.toml` (`core.token_file` y `puente.state_dir`) para que apunten a
   `tsukumo-puente`. Comprueba antes que el destino no exista, para no anidar
   una carpeta dentro de la otra:

   ```sh
   if [ -e ~/.config/tsukumo-puente ]; then
     echo "ya existe ~/.config/tsukumo-puente: no se mueve para no anidar"
   elif [ -e ~/.config/jarvis-puente ]; then
     mv ~/.config/jarvis-puente ~/.config/tsukumo-puente
   fi
   ```

   Edita `~/.config/tsukumo-puente/config.toml` y reemplaza en esas dos claves
   `jarvis-puente` por `tsukumo-puente`; no cambies nada más. Después comprueba
   que no quedan rutas viejas y que los permisos se conservaron (carpeta `700`,
   `config.toml` y `puente-token` `600` o `400`):

   ```sh
   grep -n 'jarvis-puente' ~/.config/tsukumo-puente/config.toml || echo "config sin rutas viejas"
   stat -f '%Sp %N' ~/.config/tsukumo-puente ~/.config/tsukumo-puente/config.toml ~/.config/tsukumo-puente/puente-token
   ```

   Si te saltas este paso, el puente no encuentra la configuración o el token y
   no arranca; si copias la configuración sin corregir las rutas, arranca
   apuntando a la carpeta vieja y pierde la cola y el historial.

4. Mueve la carpeta de estado conservando permisos, comprobando antes que el
   destino no exista, y verifica que la vieja ya no está y la nueva sí:

   ```sh
   if [ -e ~/Library/Application\ Support/tsukumo-puente ]; then
     echo "ya existe ~/Library/Application Support/tsukumo-puente: no se mueve para no anidar"
   elif [ -e ~/Library/Application\ Support/jarvis-puente ]; then
     mv ~/Library/Application\ Support/jarvis-puente ~/Library/Application\ Support/tsukumo-puente
   fi
   test ! -e ~/Library/Application\ Support/jarvis-puente && echo "estado viejo retirado"
   test -d ~/Library/Application\ Support/tsukumo-puente && echo "estado nuevo listo"
   ```

   Ahí están la cola de reportes, `abiertos.json`, `intentos.json` y
   `espacios.json`. Si te saltas este paso, el puente nuevo se niega a arrancar
   mientras exista la carpeta vieja al lado de la nueva; si creas una carpeta
   nueva vacía o borras la vieja, se pierden el historial de chats abiertos y
   los reportes pendientes, y un encargo reentregado podría abrir un segundo
   chat.

5. Deja la configuración vieja como puente para los chats que ya estaban
   abiertos. Su brief guardó `--config ~/.config/jarvis-puente/config.toml` y
   el comando `encargo_cli.py` (o `jarvis_encargo.py`, que sigue en
   `host/puente/` como lanzador de compatibilidad). El enlace hace que ese
   `--config` lea la configuración nueva y reporte en la carpeta de estado
   nueva:

   ```sh
   mkdir -p ~/.config/jarvis-puente
   chmod 700 ~/.config/jarvis-puente
   ln -sfn ~/.config/tsukumo-puente/config.toml ~/.config/jarvis-puente/config.toml
   test -L ~/.config/jarvis-puente/config.toml && echo "enlace de compatibilidad listo"
   ```

   Si te saltas este paso, los chats abiertos antes del corte no pueden reportar:
   el CLI sale `1` con «no se pudo leer la configuración» y el reporte no queda
   guardado hasta que repongas el enlace. No borres el enlace ni
   `jarvis_encargo.py` mientras quede un chat abierto de antes de la migración.

6. Copia y carga los plists nuevos con los pasos 3 y 5 de «En el Mac», usando
   `com.tsukumo.tunel.plist` y `com.tsukumo.puente.plist`, y con el
   `config.toml` y los logs `tsukumo-*.log` nuevos. Antes de cargar cada uno,
   quita los marcadores; después comprueba los dos servicios, que el túnel
   responde y que el log del puente dice que Core respondió:

   ```sh
   launchctl print gui/$(id -u)/com.tsukumo.tunel | grep -E "state|pid"
   launchctl print gui/$(id -u)/com.tsukumo.puente | grep -E "state|pid|last exit"
   tail -n 20 ~/Library/Logs/tsukumo-tunel.log
   tail -n 20 ~/Library/Logs/tsukumo-puente.log
   ps -ax -o pid=,command= | grep '[p]uente.py' || echo "no hay ningún proceso puente.py"
   ```

   Debe aparecer un solo proceso `puente.py` y su línea debe usar
   `tsukumo-puente/config.toml`; si aparece otro con
   `jarvis-puente/config.toml` o sin ese archivo, hay dos puentes o quedó uno
   viejo cargado. Si te saltas la comprobación de marcadores, el servicio
   arranca con una ruta de ejemplo y falla; si dejas el puente viejo cargado,
   al reiniciar se cargan los dos.

7. Recién ahora retira los logs viejos. Los plists viejos ya salieron de
   `LaunchAgents` en el paso 2 y siguen guardados en
   `~/Library/Application Support/tsukumo-puente-respaldo-viejo/`, así que
   launchd no los vuelve a cargar y el respaldo sirve para volver atrás desde
   cualquier paso:

   ```sh
   rm -f ~/Library/Logs/jarvis-puente.log ~/Library/Logs/jarvis-tunel.log
   test ! -e ~/Library/LaunchAgents/com.jarvis.puente.plist && test ! -e ~/Library/LaunchAgents/com.jarvis.tunel.plist && echo "plists viejos siguen fuera de LaunchAgents"
   test -e ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo/com.jarvis.puente.plist && test -e ~/Library/Application\ Support/tsukumo-puente-respaldo-viejo/com.jarvis.tunel.plist && echo "respaldo de plists viejos listo"
   ```

   Si te saltas este paso, solo quedan los logs viejos; el respaldo sigue en
   `~/Library/Application Support/tsukumo-puente-respaldo-viejo/`.

8. Cuando ya no quede ningún chat abierto anterior a la migración, borra el
   enlace de compatibilidad y la carpeta vieja. Si lo haces antes, esos chats
   vuelven a fallar al reportar:

   ```sh
   rm ~/.config/jarvis-puente/config.toml
   rmdir ~/.config/jarvis-puente
   ```

   Cuando el puente nuevo lleve unos días estable, puedes borrar
   `~/Library/Application Support/tsukumo-puente-respaldo-viejo`.

### Volver atrás

Si el puente nuevo no arranca o no entrega reportes, vuelve a la instalación
anterior en este orden, sin dejar los dos servicios cargados. Los cuatro pasos
sirven aunque te hayas cortado en cualquier punto de la migración: cada paso
comprueba qué existe antes de mover o borrar.

1. Descarga los nuevos, primero el puente y después el túnel, y quita sus
   plists de `~/Library/LaunchAgents/` antes de devolver los viejos, para que
   launchd no los recargue si reinicias a mitad de la vuelta atrás:

   ```sh
   launchctl bootout gui/$(id -u)/com.tsukumo.puente 2>/dev/null || true
   launchctl bootout gui/$(id -u)/com.tsukumo.tunel 2>/dev/null || true
   rm -f ~/Library/LaunchAgents/com.tsukumo.puente.plist ~/Library/LaunchAgents/com.tsukumo.tunel.plist
   if launchctl print gui/$(id -u)/com.tsukumo.puente >/dev/null 2>&1; then echo "sigue el puente nuevo"; fi
   if launchctl print gui/$(id -u)/com.tsukumo.tunel >/dev/null 2>&1; then echo "sigue el túnel nuevo"; fi
   test ! -e ~/Library/LaunchAgents/com.tsukumo.puente.plist && test ! -e ~/Library/LaunchAgents/com.tsukumo.tunel.plist && echo "plists nuevos retirados"
   ```

2. Quita el enlace de compatibilidad si existe, devuelve la carpeta de
   configuración a su nombre viejo si ya se había movido y revierte
   `core.token_file` y `puente.state_dir` en `config.toml` a `jarvis-puente`:

   ```sh
   if [ -L ~/.config/jarvis-puente/config.toml ]; then rm ~/.config/jarvis-puente/config.toml; fi
   rmdir ~/.config/jarvis-puente 2>/dev/null || true
   if [ -e ~/.config/tsukumo-puente ] && [ ! -e ~/.config/jarvis-puente ]; then
     mv ~/.config/tsukumo-puente ~/.config/jarvis-puente
   fi
   ```

3. Devuelve el estado si ya se había movido:

   ```sh
   if [ -e ~/Library/Application\ Support/tsukumo-puente ] && [ ! -e ~/Library/Application\ Support/jarvis-puente ]; then
     mv ~/Library/Application\ Support/tsukumo-puente ~/Library/Application\ Support/jarvis-puente
   fi
   test -d ~/Library/Application\ Support/jarvis-puente && echo "estado viejo restaurado"
   test ! -e ~/Library/Application\ Support/tsukumo-puente && echo "estado nuevo retirado"
   ```

4. Devuelve los plists viejos desde
   `~/Library/Application Support/tsukumo-puente-respaldo-viejo/` a
   `~/Library/LaunchAgents/` si no siguen ya ahí. Si los servicios viejos
   seguían cargados (por ejemplo si te cortaste antes de descargarlos en el
   paso 2 de la migración), descárgalos antes de volver a cargarlos para no
   repetir `bootstrap`. Carga primero el túnel viejo y después el puente viejo
   con `launchctl bootstrap` y comprueba con `launchctl print` y los logs
   `jarvis-tunel.log` y `jarvis-puente.log`:

   ```sh
   RESPALDO="$HOME/Library/Application Support/tsukumo-puente-respaldo-viejo"
   for plist in com.jarvis.puente.plist com.jarvis.tunel.plist; do
     if [ -e "$RESPALDO/$plist" ] && [ ! -e ~/Library/LaunchAgents/$plist ]; then
       mv "$RESPALDO/$plist" ~/Library/LaunchAgents/
     fi
   done
   test -e ~/Library/LaunchAgents/com.jarvis.puente.plist && test -e ~/Library/LaunchAgents/com.jarvis.tunel.plist && echo "plists viejos devueltos"
   launchctl bootout gui/$(id -u)/com.jarvis.tunel 2>/dev/null || true
   launchctl bootout gui/$(id -u)/com.jarvis.puente 2>/dev/null || true
   launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.jarvis.tunel.plist
   launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.jarvis.puente.plist
   launchctl print gui/$(id -u)/com.jarvis.tunel | grep -E "state|pid"
   launchctl print gui/$(id -u)/com.jarvis.puente | grep -E "state|pid|last exit"
   ```

## Cómo se comporta

- Verifica el pin SHA-256 del certificado de Core **antes** de mandar el token.
  No compara el nombre del host: sirve igual por túnel a `127.0.0.1`.
- Si el túnel o Core están caídos, reintenta con espera; no es un error fatal ni
  marca el encargo como fallido. Si el chat ya abrió y Core no responde, deja
  anotado el lanzamiento y reintenta reportarlo. Si la respuesta del lanzamiento
  se perdió del todo y no hay forma de saber si abrió, recién ahí reporta fallido.
- Antes de pedir un encargo a Core comprueba, sin shell y con
  `health_timeout_seconds` de plazo, que `<binary> status --json` sale con
  código 0, responde `"ok": true` y trae el runtime alcanzable. El JSON se lee
  solo de `stdout` y se elige por forma, no por posición: primero se prueba si
  todo `stdout` es un solo objeto; si no, solo se miran las llaves `{` que
  empiezan una línea, con un tope de 32 intentos contados desde el final (así
  los avisos delante no esconden la respuesta). Un objeto es estado sano si
  trae `ok` booleano y además `result` o `error`; un aviso JSON detrás del
  estado sano no lo tapa. Si aparecen dos respuestas válidas que se contradicen,
  se toma como no sano. Si falta cualquiera de las tres cosas, no llama a
  tomar: el encargo sigue en espera en Core y el log lo dice con el motivo. Una
  sola línea al empezar a fallar y otra al recuperarse (la primera vuelta sana
  no avisa que «volvió»). La comprobación va justo antes de la única toma de
  cada vuelta: es el punto más barato que garantiza no tomar un encargo con
  Orca caído, porque Core no ofrece una consulta que no tome.
- El puente exige `runtime.reachable: true`, pero no exige `state: "ready"`. No
  se pudo confirmar en el CLI instalado que un chat no se pueda abrir con
  `graph_not_ready` (`agent launch` no consulta ese estado), así que ese estado
  no se penaliza. El runtime no alcanzable sí cuenta como Orca no saludable.
- Si un lanzamiento falla, el motivo lo arma solo el puente: el código de salida
  y `error.code` cuando está en una lista cerrada conocida (por ejemplo
  `runtime_unavailable` para «Orca no está abierto», `selector_not_found` para
  «no se encontró el proyecto o el worktree» o `runtime_timeout` para «no
  respondió a tiempo»). Un código que no está en esa lista se informa como
  «código no reconocido» sin copiarlo. Cualquier otro `error.code`, y siempre
  `message`, `detail` o `stderr`, quedan fuera: el log y el resumen nunca llevan
  texto libre de Orca, ni el prompt, ni el pedido, ni un token.
- La salida de Orca se lee como bytes y con un tope de 1 MB entre `stdout` y
  `stderr`. Al vencer el plazo o pasarse del tope se mata el grupo de procesos
  entero usando el pid del líder como grupo, así que no quedan nietos vivos
  aunque el líder ya haya salido. La espera final usa lo que queda del plazo y
  nunca queda sin límite, tampoco la de después de matar: un proceso que cierra
  sus tuberías y sigue vivo no cuelga el puente. Leer la respuesta es lineal:
  1 MB de avisos, de comillas o de llaves sueltas tarda menos de un segundo. Un
  byte que no sea UTF-8, un JSON muy anidado o un entero enorme no lanzan una
  excepción: se tratan como Orca no saludable y avisan una sola vez, también
  con `--once`.
- Para el lanzamiento vale una respuesta con `ok`, `error`, `result` u
  `outcome`, o la que traiga `sessionId` u `operationId`. La regla del único
  `operationId` vale también cuando llega una sola respuesta: se juntan todos
  los `operationId` de la respuesta, a cualquier profundidad, y solo se
  reintenta una vez con `--retry-launch` si hay exactamente uno distinto. Si
  una única respuesta trae dos ids distintos no se reintenta con ninguno
  (podría abrir un segundo chat): se reporta fallido con `dudoso: true`. Si
  llegan dos respuestas válidas que se contradicen se aplica lo mismo sobre el
  conjunto de todas ellas. El `operationId` se busca en toda la respuesta, no
  solo arriba, porque el CLI instalado lo pone en `error.data.operationId`, a
  veces dentro de listas y a veces como `operation_id`.
- Si Orca responde `agent_session_operation_unknown`, o un error con
  `error.data.launchOutcome` igual a `"unknown"`, sin `operationId`, también se
  reporta con `dudoso: true`: el chat pudo haber abierto y Core no debe darlo
  por fallo seguro. Lo mismo si el código de salida no es `0` pero la respuesta
  trae `sessionId`: hay indicio de chat abierto, se reporta `dudoso: true` y no
  se relanza solo, porque Core rechaza los reportes posteriores de un fallido
  sin duda. Si el CLI muere por una señal sin escribir nada
  (`returncode < 0`), también se reporta con `dudoso: true`: pudo haber abierto
  el chat antes de morir. El puente sigue sin relanzar solo.
- Los fallos por respuestas de lanzamiento que no concuerdan y por código `0`
  con salida ilegible dejan en el log el id del encargo, el código de salida y
  el motivo, sin el prompt ni textos de Orca.
- Si Orca se cae justo entre la comprobación y el lanzamiento, ese encargo se
  reporta `fallido`: no se reintenta solo. Es el precio de comprobar justo antes
  de la única toma; el reintento lo decide Core al vencer el plazo.
- `interval_seconds`, `launch_timeout_seconds` y `health_timeout_seconds` tienen
  que ser plazos positivos, finitos y como máximo `86400` segundos: `inf`, `nan`
  y un entero gigante se rechazan con el error de configuración de siempre.
- Si el token tiene permisos más abiertos que `0600` o `0400`, no arranca.
- Antes de lanzar escribe en disco qué encargo e intento está abriendo. Si el
  puente muere en medio y no puede saber si el chat se abrió, reporta `fallido`
  con ese motivo; nunca abre un segundo chat.
- Si se pierde la respuesta de la toma, Core ya pudo marcar el encargo como
  tomado y subir el intento. Se acepta esa pérdida: al vencer el plazo el
  encargo vuelve a la cola, y como no hay constancia de que el intento anterior
  abriera, el puente prefiere fallarlo antes que arriesgar dos chats.
- Recuerda en `abiertos.json` los encargos cuyo chat abrió o pudo abrir. Si Core
  los vuelve a entregar, reporta `trabajando` o `fallido` según lo que sepa, sin
  lanzar otro chat. Si el reporte no se entrega, queda pendiente en disco y se
  reintenta en la vuelta siguiente. El historial se poda a 30 días o 200
  entradas, conservando lo pendiente.
- `intentos.json` (el intento que usa `encargo_cli.py` sin `--intento`) se poda
  igual. Si está ilegible, al anotar se aparta como `intentos.json.ilegible-<fecha>`
  y se avisa en el registro. Ningún lanzamiento depende de este archivo.
- Un `trabajando` se anota en disco antes de reportarlo y solo se suelta con un
  200, un 409, un `encargo_not_found` o un 400. Mientras Core responda otra cosa,
  se reintenta y no toma otro encargo. Si el puente muere después de anotar el
  chat como abierto, al volver lo reporta `trabajando`, no `fallido`.
- Si el token no son 64 dígitos hexadecimales, no arranca y no lo muestra en
  ningún mensaje ni traceback.
- Toma un candado exclusivo sobre el directorio de estado mientras vive. Un
  segundo puente sale con un mensaje claro y código 2, sin tocar nada.
- Si Core no responde 200 al reporte que cierra un lanzamiento, conserva la
  constancia de que el chat pudo abrirse: nunca lo olvida por un 400, 401, 404,
  409, 5xx o un corte. Un 409, un `encargo_not_found` o un 400 al reintentar ese
  reporte borra solo `lanzamiento.json`: Core no lo va a aceptar y no se reenvía
  más. Mientras ese reintento reciba otra respuesta, salvo un 200, no toma
  otro encargo, para no pisar el fallo pendiente.
- Si Core responde siempre un error a ese pendiente (por ejemplo un 500) y no se
  puede arreglar en Core, la única salida es detener el puente (`bootout`) y
  borrar solo `lanzamiento.json` del directorio de estado, sin tocar
  `abiertos.json`. Core no recibe ese reporte y el chat puede existir ya: revisa
  en Orca antes de volver a pedir el encargo, porque podrías repetir el chat.
  Si Core vuelve a entregar ese encargo y el 500 sigue, el puente se frena otra
  vez, hasta que Core llegue a `intentos_max`, sin abrir otro chat.
- Si llega un encargo con intento mayor que 1 y no hay constancia en
  `abiertos.json`, no lanza nada: lo reporta fallido con un texto honesto.
- Usa una lista de argumentos, sin shell. Si la respuesta del lanzamiento se
  pierde y Orca entrega un único `operationId` (también en una sola respuesta),
  reintenta una sola vez con `--retry-launch`; nunca lanza de nuevo. El reenvío
  está limitado a uno: una respuesta siempre ambigua se falla tras el primer
  reintento en vez de repetir sin fin, y una respuesta con `sessionId` no se
  reintenta. Si ya se reenvió con `--retry-launch`, cualquier fallo posterior se
  reporta con `dudoso=true`: el chat pudo haber abierto.
- Un archivo de estado ilegible no se toma como «nada pendiente»: no lanza
  trabajo y deja un error claro en el log. Lo valida antes de pedir encargos.
- El chat reporta con `host/puente/encargo_cli.py estado <id> <estado>
  --resumen "..."`. Si el reporte no se puede entregar, queda en
  `reportes-pendientes.json` (0600, en el directorio de estado) y el puente lo
  reintenta en orden en cada vuelta.
- Solo el 404 con `{"error": "encargo_not_found"}` dice que ese encargo no
  existe. Un 400 significa que el reporte es inválido, no que el encargo esté
  cerrado. Un 409 o `encargo_not_found` sacan el reporte de la cola y lo dejan en
  `reportes-rechazados.json` (0600, los 50 más nuevos) sin su resumen. Cualquier
  otro 404 se trata como Core no disponible: la cola se conserva y se frena la
  vuelta. Un 5xx conserva ese encargo y sus reportes posteriores para no
  desordenarlos, y sigue con los demás. Un 401 o un Core caído frenan la vuelta
  entera. Si un reporte de la cola recibe 409 por `intento_anterior` y el
  intento vigente es del mismo chat reentregado, se entrega con ese intento
  vigente en vez de descartarlo, conservando el orden de los reportes del
  encargo.
- Si `reportes-pendientes.json` está ilegible, no se pisa: se aparta renombrado
  con marca de tiempo y permisos `0600`, se avisa en el log sin su contenido y se
  sigue con una cola nueva.
- El CLI valida el id (8 dígitos hexadecimales, sin saltos ni sobrantes) antes
  de enviar o encolar. Si ya hay un reporte pendiente del mismo encargo, el nuevo
  se encola detrás, bajo el candado de la cola, en vez de adelantársele.
- Códigos de salida del CLI: `0` aceptado por Core o guardado en la cola; `1`
  falla y el reporte NO quedó guardado (o configuración inesperada): reintentar,
  sobre todo el reporte final `listo` o `fallido`, y no parar el trabajo por eso;
  `2` datos inválidos (id, resumen o un 400 de Core): corregirlos; `3` encargo
  cerrado o cancelado (409 por conflicto o `encargo_not_found`): parar de
  trabajar. Un 409 por `intento_anterior` deja el reporte en la cola y sale `0`:
  el servicio decide si es del mismo chat reentregado.
- Si falla al encolar por un error de disco (lleno, EACCES, EMFILE…), avisa que
  el reporte NO quedó guardado, sin traceback. Antes de rendirse hace un intento
  directo a Core: si lo acepta, sale `0` y avisa por stderr que la cola local
  falló; si no, sale `1` con el motivo. Nunca adelanta un reporte nuevo a uno
  viejo pendiente del mismo encargo.

- Si `reportes-pendientes.json` no se puede leer por un error de disco, no se
  entrega ni se pisa: la vuelta no toca la cola, el log dice el error y el CLI
  sale `1` avisando que el reporte NO quedó guardado. Solo se aparta lo que está
  mal por su contenido (codificación, JSON o forma).
- Cada encargo se abre en su propio espacio de Orca con
  `orca worktree create --repo path:<carpeta> --name encargo-<id> --no-parent
  --setup skip`, y el puente anota en `espacios.json` (0600, en
  `puente.state_dir`) solo qué abrió: el id completo del espacio, la sesión, la
  ruta (`result.worktree.path`), el intento para ese encargo y si alguna vez se
  vio un agente de ese espacio por su `worktreeId`. No guarda el estado del
  encargo; el estado solo lo dice Core. Si hubo dos intentos con dos espacios, se
  conservan ambos. Cuando Core reentrega un encargo cuyo chat ya abrió, el
  registro de ese espacio pasa al intento nuevo antes de reportar y aunque el
  reporte falle. El archivo se escribe bajo un candado corto propio y sobrevive
  a los reinicios. Si está ilegible, se aparta renombrado con marca de tiempo y
  permisos `0600`, se avisa en el log sin su contenido y se sigue anotando en un
  archivo nuevo.
- El puente consulta `GET /v1/puente/encargos/{id}` en Core para saber el estado
  vigente, el intento y desde cuándo está en ese estado. Como máximo hace una
  consulta por minuto y por espacio. Si Core no tiene esa ruta, no responde, la
  consulta falla o devuelve un estado desconocido, no se cierra nada: un chat se
  queda abierto antes que cerrar uno que todavía trabaja o espera al dueño. Un
  fallo puntual de consulta conserva lo observado si la clave del espacio no
  cambió. Ante `encargo_not_found`, se pregunta a Orca: si `worktree list`
  confirma que el espacio ya no existe, se olvida su constancia; si existe, no
  se cierra, se avisa una vez y se vuelve a consultar con espera creciente.
- El puente cierra solo un chat con prueba positiva, comprobada justo antes de
  cada `rm`: Core dice `listo` o `cancelado`, o `fallido` con 24 horas desde que
  entró en ese estado; todos los agentes de ese espacio (buscados por
  `worktreeId` en `orca agent list --json`) están en `done`; la lista no viene
  truncada; y pasaron `puente.close_idle_seconds` segundos (600 por defecto,
  configurable) desde la última actividad de cualquiera de ellos. Además, el
  proceso tiene que haber visto ese espacio inactivo durante todo el plazo con
  el reloj monótono desde que arrancó: un salto hacia adelante del reloj de
  pared no adelanta un cierre.   `espera_ok` no se cierra nunca, y un encargo
  todavía activo no se cierra. Un espacio de un intento anterior al vigente se
  cierra con la misma regla de agentes e inactividad, salvo que Core diga
  `espera_ok`, `tomado`, `en_espera` o `trabajando`. Nunca se cierra un chat que
  tiene un reporte suyo en la cola. Si `agent list` falla o viene truncado, no
  se cierra en esa vuelta y se conserva la espera observada.
- Si el espacio no tiene filas de agentes, no se cierra. La excepción es que
  `orca worktree list --json` (sin truncar) confirme que el espacio ya no existe:
  entonces se olvida su constancia sin llamar a `rm`. Una lista de espacios
  vacía no basta en la primera vuelta: se confirma en otra antes de olvidar. Si el espacio existe sin
  agentes durante 24 horas y Core dice que el encargo está cerrado, se puede
  quitar, pero solo si antes se vio al menos una vez un agente de ese espacio por
  su `worktreeId`; sin haberlo visto nunca no se cierra y se avisa una vez. Un
  espacio de la raíz nunca se cierra. `selector_not_found` al quitar
  cuenta como que el espacio ya no existía y da el cierre por bueno; Orca tiene
  que confirmar `removed: true` y código de salida 0 para darlo por cerrado.
- Solo se quitan espacios que el puente creó y tiene anotados, siempre por su id
  completo (`orca worktree rm --worktree "id:<id>" --json`). Nunca se usa el
  nombre, la ruta, un prefijo ni `--force`.
- Antes de cerrar se revisa git en la ruta guardada del espacio
  (`worktree.path`), no en `orca.worktree`. Si esa ruta es un repo git, no se
  cierra si `git status --porcelain --ignored --untracked-files=all` devuelve
  cualquier salida (cambios, archivos nuevos no rastreados, ignorados por
  `.gitignore`, repos anidados) o si hay commits que no están en ningún remoto
  (también con HEAD suelto), ni si git falla al responder. No hay lista de
  cachés permitidas: el costo es que una copia con `node_modules`, `.venv` u
  otra carpeta ignorada tampoco se cerrará sola y hay que limpiarla o quitarla a
  mano. Si la ruta del espacio es desconocida y `orca.worktree` es un repo git,
  tampoco se cierra.
- El cierre no frena la toma ni el reporte de encargos: una excepción ahí se
  registra y la vuelta sigue. Se intenta como máximo un `rm` por vuelta, con el
  plazo corto propio `puente.close_timeout_seconds` (10 s por defecto, no
  `launch_timeout_seconds`), y tras cada fallo ese espacio espera cada vez más
  antes de reintentarse. El aviso repetido de un mismo motivo se registra una
  sola vez por espacio. Un cierre fallido queda en `espacios.json` y se reintenta
  también después de reiniciar el puente.
- `orca.worktree` tiene que ser la raíz registrada en Orca para esa carpeta de
  encargos. Si es una copia de trabajo o no está registrada, `worktree create`
  falla con `selector_not_found`: el log lo dice claro como raíz no registrada y
  el encargo se reporta fallido para no perderlo. Por eso mismo el puente pasa
  `--setup skip` explícito: no ejecuta scripts de preparación del repo al abrir
  un espacio. El límite conocido es que una carpeta que no sea la raíz
  registrada no se usa; hay que apuntar `orca.worktree` a la raíz.
- La configuración anterior a este cambio sigue funcionando sin editarla:
  `close_idle_seconds` es opcional y vale 600 si falta, y
  `close_timeout_seconds` es opcional y vale 10 si falta; los dos tienen que ser
  plazos positivos, finitos y como máximo `86400`. Un encargo que ya estaba
  abierto antes de actualizar no tiene espacio anotado en `espacios.json`: se
  sigue reportando como antes y su chat simplemente no se cierra solo.
- Orden de despliegue: primero Core y después el puente. Con Core primero, el
  puente viejo sigue igual (la ruta nueva es de solo lectura). Si se actualiza
  el puente antes que Core, el puente no encuentra `GET /v1/puente/encargos/{id}`,
  no cierra ningún chat y los deja abiertos sin perder constancias ni encargos;
  en cuanto se actualiza Core empieza a cerrarlos con la prueba positiva.
- Si falla guardar en `reportes-rechazados.json`, se avisa en el log y el
  reporte se quita igual de la cola: la vuelta sigue y puede tomar trabajo. Si
  ese archivo no se puede leer, no se toma como vacío ni se reescribe: se
  registra la causa y se deja intacto.
- Un `--config` relativo se resuelve a ruta absoluta antes de usarlo, también en
  el CLI.

Las pruebas viven en `host/puente/tests` y usan un `orca` falso y un Core HTTPS
local con un certificado de prueba. Se corren desde la raíz del repo con:

```sh
PYTHON=/ruta/a/python3.11
"$PYTHON" -m unittest discover -s host/puente/tests -v
```

Desde la raíz del repo, `scripts/check.sh puente` corre las mismas pruebas.
