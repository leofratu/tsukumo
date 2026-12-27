#!/usr/bin/env bash
# Instala la tabla inet nucleo y la unidad que la repone al arrancar.
# No toca /etc/nftables.conf ni otras tablas: estas reglas viven en su propio
# archivo y su propia unidad, con la tabla nucleo como único alcance.
set -euo pipefail

PROG=$(basename -- "$0")
DIR=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
SCRIPT_ABS="$DIR/${BASH_SOURCE[0]##*/}"
ARGUMENTOS_ORIGINALES=("$@")
NUCLEO_NFT_DADO=${NUCLEO_NFT:-}
NFT_BIN_DADO=${NFT_BIN:-}
PLANTILLA=${NUCLEO_NFT:-"$DIR/core-port.nft"}
UNIDAD_ORIGEN="$DIR/nucleo-firewall.service"
NFT_BIN=${NFT_BIN:-/usr/sbin/nft}
IP_BIN=${IP_BIN:-ip}
RAIZ_PRUEBAS=${NUCLEO_RAIZ:-}

DESTINO_DIR=/etc/nucleo
DESTINO_UNIDAD=/etc/systemd/system/nucleo-firewall.service
OLD_DESTINO_UNIDAD=/etc/systemd/system/jarvis-core-firewall.service
if [[ -n $RAIZ_PRUEBAS ]]; then
  DESTINO_DIR="$RAIZ_PRUEBAS/etc/nucleo"
  DESTINO_UNIDAD="$RAIZ_PRUEBAS/etc/systemd/system/nucleo-firewall.service"
  OLD_DESTINO_UNIDAD="$RAIZ_PRUEBAS/etc/systemd/system/jarvis-core-firewall.service"
fi
DESTINO_NFT="$DESTINO_DIR/firewall.nft"

TABLET_IP=""
CORE_IP=""
TABLET_MAC=""
DRY_RUN=0

TMP_NFT=""
TMP_UNIDAD=""
TMP_DESTINO=""
BACKUP_DIR=""
UNIDAD_INSTALADA=0
HABIA_NFT=0
HABIA_UNIDAD=0
HABIA_BAK=0
ESTABA_HABILITADA=0
ESTABA_ACTIVA=0
TOCANDO_VIVO=0
TABLA_PREVIA=""
ARCHIVO_TABLA_PREVIA=""
INSTALANDO=0
RESTAURACION_FALLOS=""
CONSERVAR_RESPALDO=0

uso() {
  cat <<'FIN'
Uso: instalar-firewall.sh --tablet-ip IP --core-ip IP --tablet-mac MAC [--dry-run]

Genera /etc/nucleo/firewall.nft desde core-port.nft, lo comprueba con
nft -c -f, respalda lo anterior, instala el archivo y la unidad
nucleo-firewall.service y la deja habilitada y arrancada. Si existía la
instalación anterior (tabla inet jarvis_core y jarvis-core-firewall.service),
carga la tabla nueva antes de retirar la vieja.

  --tablet-ip IP    IPv4 de la tablet (la única que puede usar el 8443 de Core)
  --core-ip IP      IPv4 LAN de Core (destino del 8443); en la instalación real
                    tiene que ser una dirección local del equipo
  --tablet-mac MAC  MAC de la tablet (regla IPv6 por ether saddr)
  --dry-run         Muestra lo que haría, sin sudo y sin cambiar nada
  -h, --help        Muestra esta ayuda
FIN
}

error() {
  printf '%s: error: %s\n' "$PROG" "$*" >&2
  exit 1
}

ipv4_valida() {
  local ip=$1 octeto
  [[ $ip =~ ^([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3})$ ]] || return 1
  for octeto in "${BASH_REMATCH[@]:1}"; do
    [[ $octeto =~ ^(0|[1-9][0-9]{0,2})$ ]] || return 1
    ((10#$octeto <= 255)) || return 1
  done
  [[ $ip != 0.0.0.0 && $ip != 255.255.255.255 ]] || return 1
}

mac_valida() {
  local mac=$1 primero
  [[ $mac =~ ^[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$ ]] || return 1
  primero=$((16#${mac:0:2}))
  ((primero != 0)) || return 1
  (( (primero & 1) == 0 )) || return 1
  [[ $mac != ff:ff:ff:ff:ff:ff ]] || return 1
}

rango_rechazado() {
  local ip=$1 primero segundo
  IFS=. read -r primero segundo _ _ <<<"$ip"
  primero=$((10#$primero))
  segundo=$((10#$segundo))
  if ((primero == 127)); then
    printf 'loopback'
    return 0
  fi
  if ((primero >= 224 && primero <= 239)); then
    printf 'multicast'
    return 0
  fi
  if ((primero == 169 && segundo == 254)); then
    printf '169.254.0.0/16'
    return 0
  fi
  return 1
}

es_root() {
  local uid=${1:-${NUCLEO_UID_SIMULADO:-$EUID}}
  if ((EUID == 0)); then
    return 0
  fi
  [[ $uid -eq 0 ]]
}

leer_valor() {
  local arg=$1 valor
  [[ $# -ge 2 ]] || error "$arg requiere un valor"
  valor=$2
  [[ -n $valor ]] || error "$arg no puede quedar vacío"
  [[ $valor != -* ]] || error "$arg no acepta '$valor'"
  printf '%s\n' "$valor"
}

resolver_binario() {
  local bin=$1
  if [[ $bin == */* ]]; then
    [[ -x $bin ]] || return 1
  else
    bin=$(command -v "$bin" 2>/dev/null) || return 1
    [[ -x $bin ]] || return 1
  fi
  printf '%s' "$bin"
}

ip_local() {
  local ip=$1
  "$IP_BIN" -4 -o addr show 2>/dev/null |
    awk '$3 == "inet" { sub(/\/.*/, "", $4); print $4 }' |
    grep -Fxq -- "$ip"
}

instalar_archivo() {
  local modo=$1 origen=$2 destino=$3
  mkdir -p -- "$(dirname -- "$destino")"
  install -m "$modo" "$origen" "$destino"
}

limpiar() {
  [[ -n $TMP_NFT ]] && rm -f "$TMP_NFT"
  [[ -n $TMP_UNIDAD ]] && rm -f "$TMP_UNIDAD"
  [[ -n $TMP_DESTINO ]] && rm -f "$TMP_DESTINO"
  if ((CONSERVAR_RESPALDO == 0)); then
    [[ -n $BACKUP_DIR ]] && rm -rf "$BACKUP_DIR"
  fi
  return 0
}

registrar_fallo() {
  local detalle=$1
  if [[ -n $RESTAURACION_FALLOS ]]; then
    RESTAURACION_FALLOS="$RESTAURACION_FALLOS, $detalle"
  else
    RESTAURACION_FALLOS=$detalle
  fi
  CONSERVAR_RESPALDO=1
}

anunciar_restauracion_fallida() {
  ((CONSERVAR_RESPALDO == 1)) || return 0
  printf '%s: aviso: no pude restaurar todo (%s); conservo el respaldo en %s\n' \
    "$PROG" "$RESTAURACION_FALLOS" "$BACKUP_DIR" >&2 || true
  return 0
}

restaurar_archivo() {
  local origen=$1 destino=$2
  mkdir -p -- "$(dirname -- "$destino")" || return 1
  cp -a "$origen" "$destino"
}

restaurar_tabla_viva_previa() {
  local archivo="$BACKUP_DIR/previa-atomica.nft" vivas
  if vivas=$("$NFT_BIN" list table inet nucleo 2>/dev/null); then
    if [[ $(printf '%s\n' "$vivas" | normalizar_listado) == \
      $(printf '%s\n' "$TABLA_PREVIA" | normalizar_listado) ]]; then
      return 0
    fi
  fi
  {
    printf 'table inet nucleo\n'
    printf 'delete table inet nucleo\n'
    printf '%s\n' "$TABLA_PREVIA"
  } >"$archivo" 2>/dev/null || return 1
  if "$NFT_BIN" -c -f "$archivo" >/dev/null 2>&1; then
    "$NFT_BIN" -f "$archivo" >/dev/null 2>&1 && return 0
    if "$NFT_BIN" -f "$TMP_NFT" >/dev/null 2>&1; then
      printf '%s: aviso: no pude reponer la tabla previa; quedó cargada la tabla nueva, respaldo en %s\n' \
        "$PROG" "$ARCHIVO_TABLA_PREVIA" >&2
    else
      printf '%s: error: no pude reponer la tabla previa ni recargar la nueva; respaldo en %s\n' \
        "$PROG" "$ARCHIVO_TABLA_PREVIA" >&2
    fi
    return 1
  fi
  if "$NFT_BIN" -f "$TMP_NFT" >/dev/null 2>&1; then
    printf '%s: aviso: nft rechazó la tabla previa; quedó cargada la tabla nueva, respaldo en %s\n' \
      "$PROG" "$ARCHIVO_TABLA_PREVIA" >&2
  else
    printf '%s: error: nft rechazó la tabla previa y no pude recargar la nueva; respaldo en %s\n' \
      "$PROG" "$ARCHIVO_TABLA_PREVIA" >&2
  fi
  return 1
}

tabla_viva_presente() {
  local listado
  listado=$("$NFT_BIN" list tables 2>/dev/null) || return 2
  grep -Eq '^[[:space:]]*table[[:space:]]+inet[[:space:]]+nucleo([[:space:]]|$)' <<<"$listado"
}

retirar_instalacion_vieja() {
  local tablas
  if [[ -e $OLD_DESTINO_UNIDAD ]]; then
    systemctl stop jarvis-core-firewall.service >/dev/null 2>&1 ||
      error "no pude detener jarvis-core-firewall.service; la unidad vieja sigue instalada y la tabla inet nucleo quedó cargada"
    systemctl disable jarvis-core-firewall.service >/dev/null 2>&1 ||
      error "no pude deshabilitar jarvis-core-firewall.service; la unidad vieja sigue instalada y la tabla inet nucleo quedó cargada"
    rm -f "$OLD_DESTINO_UNIDAD"
    systemctl daemon-reload >/dev/null 2>&1 || true
    echo "retirada jarvis-core-firewall.service"
  fi
  tablas=$("$NFT_BIN" list tables 2>/dev/null) ||
    error "no pude comprobar si sigue la tabla inet jarvis_core; la tabla inet nucleo quedó cargada"
  if grep -Eq '^[[:space:]]*table[[:space:]]+inet[[:space:]]+jarvis_core([[:space:]]|$)' <<<"$tablas"; then
    "$NFT_BIN" delete table inet jarvis_core >/dev/null ||
      error "no pude retirar la tabla inet jarvis_core; la tabla inet nucleo quedó cargada"
    echo "retirada la tabla inet jarvis_core"
  fi
}

restaurar() {
  set +e
  printf '%s: error: restauro lo anterior\n' "$PROG" >&2 || true
  if ((!ESTABA_ACTIVA)) && ((HABIA_UNIDAD || UNIDAD_INSTALADA)); then
    systemctl stop nucleo-firewall.service >/dev/null 2>&1 ||
      registrar_fallo "detener el servicio"
  fi
  if ((!ESTABA_HABILITADA)) && ((HABIA_UNIDAD || UNIDAD_INSTALADA)); then
    systemctl disable nucleo-firewall.service >/dev/null 2>&1 ||
      registrar_fallo "deshabilitar el servicio"
  fi
  if ((HABIA_NFT)); then
    restaurar_archivo "$BACKUP_DIR/firewall.nft" "$DESTINO_NFT" ||
      registrar_fallo "el archivo de reglas"
  else
    rm -f "$DESTINO_NFT" || registrar_fallo "borrar el archivo de reglas"
  fi
  if ((HABIA_UNIDAD)); then
    restaurar_archivo "$BACKUP_DIR/unidad" "$DESTINO_UNIDAD" ||
      registrar_fallo "la unidad"
  else
    rm -f "$DESTINO_UNIDAD" || registrar_fallo "borrar la unidad"
  fi
  if ((HABIA_BAK)); then
    restaurar_archivo "$BACKUP_DIR/bak" "${DESTINO_NFT}.bak" ||
      registrar_fallo "el respaldo .bak"
  else
    rm -f "${DESTINO_NFT}.bak" || registrar_fallo "borrar el respaldo .bak"
  fi
  systemctl daemon-reload >/dev/null 2>&1 || registrar_fallo "recargar systemd"
  if ((TOCANDO_VIVO)); then
    if ((ESTABA_ACTIVA)); then
      systemctl restart nucleo-firewall.service >/dev/null 2>&1 ||
        registrar_fallo "reiniciar el servicio"
    fi
    if [[ -n $TABLA_PREVIA ]]; then
      restaurar_tabla_viva_previa || registrar_fallo "la tabla viva anterior"
    else
      local presente
      tabla_viva_presente
      presente=$?
      if ((presente == 0)); then
        "$NFT_BIN" delete table inet nucleo >/dev/null 2>&1
        tabla_viva_presente
        presente=$?
      fi
      if ((presente != 1)); then
        registrar_fallo "borrar la tabla viva"
      fi
    fi
  fi
  anunciar_restauracion_fallida
  return 0
}

al_salir() {
  trap '' HUP INT TERM PIPE
  set +e
  if ((INSTALANDO)); then
    INSTALANDO=0
    restaurar
  fi
  limpiar
}

normalizar_listado() {
  awk '
    function limpiar(s) {
      sub(/^[ \t]+/, "", s)
      sub(/[ \t]+$/, "", s)
      return s
    }
    {
      linea = limpiar($0)
      if (linea == "" || linea ~ /^#/) next
      if (linea ~ /^(table|flush|\})/) next
      if (linea ~ /^chain /) {
        sub(/[ \t]*\{[ \t]*$/, "", linea)
        print "C|" linea
        next
      }
      if (linea ~ /^type /) {
        gsub(/[ \t]+/, " ", linea)
        sub(/priority filter - /, "priority -", linea)
        sub(/priority filter \+ /, "priority +", linea)
        sub(/priority - /, "priority -", linea)
        sub(/priority \+ /, "priority +", linea)
        print "T|" linea
        next
      }
      gsub(/[ \t]+/, " ", linea)
      n = split(linea, t, " ")
      m = 0
      i = 1
      while (i <= n) {
        tok = t[i]
        if (tok == "iif" || tok == "oif") {
          c = tok " " t[i + 1]
          i += 2
        } else if (tok == "ip" || tok == "ip6") {
          c = tok " " t[i + 1] " " t[i + 2]
          i += 3
        } else if (tok == "tcp" || tok == "udp" || tok == "sctp" || tok == "dccp") {
          if (t[i + 2] == "{") {
            c = tok " " t[i + 1] " {"
            j = i + 3
            while (j <= n && t[j] != "}") {
              c = c " " t[j]
              j++
            }
            if (j <= n) {
              c = c " }"
              j++
            }
            i = j
          } else {
            c = tok " " t[i + 1] " " t[i + 2]
            i += 3
          }
        } else if (tok == "ether" || tok == "meta") {
          c = tok " " t[i + 1] " " t[i + 2]
          i += 3
        } else if (tok == "jump" || tok == "goto") {
          c = tok " " t[i + 1]
          i += 2
        } else {
          c = tok
          i += 1
        }
        m++
        cl[m] = c
      }
      for (a = 1; a <= m; a++)
        for (b = a + 1; b <= m; b++)
          if (cl[b] < cl[a]) {
            x = cl[a]; cl[a] = cl[b]; cl[b] = x
          }
      salida = ""
      for (a = 1; a <= m; a++)
        salida = salida (a > 1 ? " " : "") cl[a]
      print "R|" salida
    }
  '
}

mostrar_diff() {
  local previas nuevas
  previas=$(printf '%s\n' "$1" | normalizar_listado)
  nuevas=$(printf '%s\n' "$2" | normalizar_listado)
  if [[ $previas == "$nuevas" ]]; then
    echo "la tabla viva ya coincide con la tabla nueva"
    return 0
  fi
  printf '%s: cambios en la tabla viva:\n' "$PROG" >&2
  diff -u <(printf '%s\n' "$previas") <(printf '%s\n' "$nuevas") >&2 || true
}

guardar_tabla_previa() {
  local base archivo i
  base="$DESTINO_DIR/tabla-previa-$(date -u +%Y%m%dT%H%M%SZ)"
  archivo="$base.nft"
  i=1
  while [[ -e $archivo ]]; do
    archivo="$base-$i.nft"
    i=$((i + 1))
  done
  (umask 077; printf '%s\n' "$TABLA_PREVIA" >"$archivo")
  chmod 0600 "$archivo"
  ARCHIVO_TABLA_PREVIA=$archivo
  echo "respaldo de la tabla viva anterior en $archivo"
}

escribir_atomico() {
  local destino=$1 contenido=$2 directorio temporal
  directorio=$(dirname -- "$destino")
  temporal=$(mktemp "$directorio/.firewall.nft.XXXXXX") || return 1
  TMP_DESTINO=$temporal
  if ! printf '%s\n' "$contenido" >"$temporal"; then
    rm -f "$temporal"
    TMP_DESTINO=""
    return 1
  fi
  if ! chmod 0644 "$temporal"; then
    rm -f "$temporal"
    TMP_DESTINO=""
    return 1
  fi
  if ! sync; then
    rm -f "$temporal"
    TMP_DESTINO=""
    return 1
  fi
  if ! mv -f "$temporal" "$destino"; then
    rm -f "$temporal"
    TMP_DESTINO=""
    return 1
  fi
  TMP_DESTINO=""
}

validar_plantilla_segura() {
  local texto=$1 registro profundidad sentencia registros palabra
  if ! registros=$(printf '%s\n' "$texto" | awk '
    BEGIN { prof = 0; s = ""; q = 0 }
    {
      linea = $0
      for (i = 1; i <= length(linea); i++) {
        c = substr(linea, i, 1)
        if (q) {
          if (c == "\"") q = 0
          s = s c
          continue
        }
        if (c == "#") break
        if (c == "\"") { q = 1; s = s c; continue }
        if (c == "{") {
          imprimir(prof, s); s = ""
          prof++
          continue
        }
        if (c == "}") {
          imprimir(prof, s); s = ""
          if (prof > 0) prof--
          else { print "ERR|sobra una llave de cierre"; prof = 0 }
          continue
        }
        if (c == ";") { imprimir(prof, s); s = ""; continue }
        s = s c
      }
      if (!q) { imprimir(prof, s); s = "" }
    }
    END {
      if (q) print "ERR|queda una comilla sin cerrar"
      imprimir(prof, s)
      if (prof != 0) print "ERR|queda una llave sin cerrar"
    }
    function imprimir(d, x) {
      gsub(/[ \t\r]+/, " ", x)
      sub(/^ /, "", x)
      sub(/ $/, "", x)
      if (x != "") print d "|" x
    }
  '); then
    error "no pude analizar la plantilla"
  fi
  while IFS= read -r registro; do
    case "$registro" in
      "ERR|"*)
        error "la plantilla no está bien formada: ${registro#ERR|}"
        ;;
    esac
    profundidad=${registro%%|*}
    sentencia=${registro#*|}
    [[ -n $sentencia ]] || continue
    palabra=${sentencia%%[[:space:]]*}
    if [[ $palabra =~ ^(include|define|redefine|undefine)([^[:alnum:]_]|$) ]]; then
      if [[ $profundidad != 0 ]]; then
        error "la plantilla tiene una sentencia no permitida dentro de un bloque: $sentencia"
      fi
    fi
    if [[ $profundidad == 0 ]]; then
      case "$sentencia" in
        "table inet nucleo" | "flush table inet nucleo" | \
          "delete table inet nucleo" | "destroy table inet nucleo")
          ;;
        *)
          error "la plantilla tiene una sentencia de nivel superior no permitida: $sentencia"
          ;;
      esac
    fi
  done <<<"$registros"
}

if [[ ${BASH_SOURCE[0]} != "$0" ]]; then
  return 0
fi

if [[ -n ${JARVIS_CORE_RAIZ:-} ]]; then
  error "JARVIS_CORE_RAIZ ya no se usa; usa NUCLEO_RAIZ"
fi
if [[ -n ${JARVIS_CORE_NFT:-} ]]; then
  error "JARVIS_CORE_NFT ya no se usa; usa NUCLEO_NFT"
fi
if [[ -n ${JARVIS_CORE_UID_SIMULADO:-} ]]; then
  error "JARVIS_CORE_UID_SIMULADO ya no se usa; usa NUCLEO_UID_SIMULADO"
fi

if [[ -n $RAIZ_PRUEBAS ]] && es_root; then
  error "NUCLEO_RAIZ solo sirve para pruebas y no se puede usar como root"
fi

while [[ $# -gt 0 ]]; do
  case "$1" in
    --tablet-ip)
      TABLET_IP=$(leer_valor "$1" "${2-}") || exit 1
      shift 2
      ;;
    --core-ip)
      CORE_IP=$(leer_valor "$1" "${2-}") || exit 1
      shift 2
      ;;
    --tablet-mac)
      TABLET_MAC=$(leer_valor "$1" "${2-}") || exit 1
      shift 2
      ;;
    --dry-run)
      DRY_RUN=1
      shift
      ;;
    -h | --help)
      uso
      exit 0
      ;;
    *)
      error "argumento desconocido: $1 (usa --help)"
      ;;
  esac
done

[[ -n $TABLET_IP ]] || error "falta --tablet-ip"
[[ -n $CORE_IP ]] || error "falta --core-ip"
[[ -n $TABLET_MAC ]] || error "falta --tablet-mac"

ipv4_valida "$TABLET_IP" || error "--tablet-ip no es una IPv4 válida: $TABLET_IP"
ipv4_valida "$CORE_IP" || error "--core-ip no es una IPv4 válida: $CORE_IP"
mac_valida "$TABLET_MAC" || error "--tablet-mac no es una MAC válida: $TABLET_MAC"
[[ $TABLET_IP != "$CORE_IP" ]] || error "--tablet-ip y --core-ip no pueden ser iguales"

for pareja in "tablet:$TABLET_IP" "core:$CORE_IP"; do
  nombre=${pareja%%:*}
  valor=${pareja#*:}
  if motivo=$(rango_rechazado "$valor"); then
    error "--$nombre-ip no acepta $motivo: $valor"
  fi
done

TABLET_MAC=$(printf '%s' "$TABLET_MAC" | tr 'A-F' 'a-f')

if ((!DRY_RUN)) && [[ -z $RAIZ_PRUEBAS && -n $NUCLEO_NFT_DADO ]]; then
  error "NUCLEO_NFT no se permite en una instalación real; usa --dry-run o NUCLEO_RAIZ"
fi

[[ -f $PLANTILLA ]] || error "no encuentro la plantilla: $PLANTILLA"
[[ -f $UNIDAD_ORIGEN ]] || error "no encuentro la unidad: $UNIDAD_ORIGEN"

renderizar() {
  sed \
    -e "s|<IP_DE_LA_TABLET>|$TABLET_IP|g" \
    -e "s|<IP_LAN_DE_CORE>|$CORE_IP|g" \
    -e "s|<MAC_DE_LA_TABLET>|$TABLET_MAC|g" \
    "$PLANTILLA"
}

RENDERIZADO=$(renderizar)
ACTIVAS=$(grep -vE '^[[:space:]]*#' <<<"$RENDERIZADO" || true)
if grep -qE '<[A-Za-z0-9_]+>' <<<"$ACTIVAS"; then
  error "la plantilla todavía tiene marcadores sin sustituir: $(grep -oE '<[A-Za-z0-9_]+>' <<<"$ACTIVAS" | sort -u | tr '\n' ' ')"
fi
grep -q '^table inet nucleo' <<<"$RENDERIZADO" ||
  error "la plantilla generada no declara la tabla inet nucleo"

validar_plantilla_segura "$RENDERIZADO"

IP_RESUELTA=""
if IP_RESUELTA=$(resolver_binario "$IP_BIN"); then
  IP_BIN=$IP_RESUELTA
  if ! ip_local "$CORE_IP"; then
    if ((DRY_RUN)); then
      printf '%s: aviso: %s no está entre las direcciones locales de este equipo (normal si corres --dry-run en otra máquina)\n' \
        "$PROG" "$CORE_IP" >&2
    else
      error "--core-ip $CORE_IP no está entre las direcciones locales de este equipo"
    fi
  fi
else
  if ((DRY_RUN)); then
    printf '%s: aviso: no encuentro ip, no compruebo si %s es local\n' "$PROG" "$CORE_IP" >&2
  else
    error "no encuentro el comando ip para comprobar que $CORE_IP es local"
  fi
fi

if ((DRY_RUN)); then
  cat <<FIN
$PROG: simulación, no se ejecuta nada y no se pide sudo.
tabla de la tablet: $TABLET_IP
IP LAN de Core:     $CORE_IP
MAC de la tablet:   $TABLET_MAC

Archivo que escribiría en $DESTINO_NFT (0644, root):

$RENDERIZADO
Comandos, en orden:
  1. $NFT_BIN -c -f <archivo temporal>   (comprueba la sintaxis)
  2. guardaría el listado de la tabla viva anterior en $DESTINO_DIR (0600)
  3. mostraría el diff entre la tabla viva anterior y la nueva
  4. respaldaría $DESTINO_NFT como ${DESTINO_NFT}.bak si ya existe
  5. escribiría $DESTINO_NFT de forma atómica (temporal, sync, mv)
  6. install -m 0644 core/deploy/nucleo-firewall.service $DESTINO_UNIDAD
  7. systemctl daemon-reload
  8. systemctl enable nucleo-firewall.service
  9. systemctl start nucleo-firewall.service
 10. compara $NFT_BIN list table inet nucleo con el archivo generado
 11. si existe, detiene y quita jarvis-core-firewall.service y borra la tabla inet jarvis_core
FIN
  exit 0
fi

if ((EUID != 0)) && [[ -z $RAIZ_PRUEBAS ]]; then
  command -v sudo >/dev/null 2>&1 ||
    error "hay que ejecutarlo como root y no encuentro sudo"
  SUDO_ENTORNO=()
  [[ -n $NUCLEO_NFT_DADO ]] && SUDO_ENTORNO+=("NUCLEO_NFT=$NUCLEO_NFT_DADO")
  [[ -n $NFT_BIN_DADO ]] && SUDO_ENTORNO+=("NFT_BIN=$NFT_BIN_DADO")
  if ((${#SUDO_ENTORNO[@]})); then
    exec sudo -- env "${SUDO_ENTORNO[@]}" "$SCRIPT_ABS" "${ARGUMENTOS_ORIGINALES[@]}"
  fi
  exec sudo -- "$SCRIPT_ABS" "${ARGUMENTOS_ORIGINALES[@]}"
fi

[[ $NFT_BIN == /* ]] || NFT_BIN=$(command -v "$NFT_BIN" || true)
[[ -x $NFT_BIN ]] || error "no encuentro nft en $NFT_BIN"

TMP_NFT=$(mktemp)
TMP_UNIDAD=$(mktemp)
BACKUP_DIR=$(mktemp -d)

trap al_salir EXIT
trap 'al_salir; exit 129' HUP
trap 'al_salir; exit 130' INT
trap 'al_salir; exit 143' TERM
trap 'al_salir; exit 141' PIPE

printf '%s\n' "$RENDERIZADO" >"$TMP_NFT"

"$NFT_BIN" -c -f "$TMP_NFT" ||
  error "nft rechazó el archivo generado; no cambio nada"

if [[ -e $DESTINO_NFT ]]; then
  HABIA_NFT=1
  cp -a "$DESTINO_NFT" "$BACKUP_DIR/firewall.nft"
fi
if [[ -e $DESTINO_UNIDAD ]]; then
  HABIA_UNIDAD=1
  cp -a "$DESTINO_UNIDAD" "$BACKUP_DIR/unidad"
fi
if [[ -e ${DESTINO_NFT}.bak ]]; then
  HABIA_BAK=1
  cp -a "${DESTINO_NFT}.bak" "$BACKUP_DIR/bak"
fi
systemctl is-enabled --quiet nucleo-firewall.service && ESTABA_HABILITADA=1 || true
systemctl is-active --quiet nucleo-firewall.service && ESTABA_ACTIVA=1 || true

TABLAS_VIVAS=$("$NFT_BIN" list tables 2>/dev/null) ||
  error "nft no pudo listar las tablas; no cambio nada"
TABLA_PREVIA=""
if grep -Eq '^[[:space:]]*table[[:space:]]+inet[[:space:]]+nucleo([[:space:]]|$)' <<<"$TABLAS_VIVAS"; then
  TABLA_PREVIA=$("$NFT_BIN" list table inet nucleo 2>/dev/null) ||
    error "nft no pudo listar la tabla inet nucleo; no cambio nada"
fi

if [[ -n $TABLA_PREVIA ]]; then
  mostrar_diff "$TABLA_PREVIA" "$RENDERIZADO"
fi

INSTALANDO=1

install -d -m 0755 "$DESTINO_DIR"

if [[ -n $TABLA_PREVIA ]]; then
  guardar_tabla_previa
fi

if ((HABIA_NFT)) && cmp -s "$TMP_NFT" "$DESTINO_NFT"; then
  echo "sin cambios en $DESTINO_NFT"
else
  if ((HABIA_NFT)); then
    cp -a "$DESTINO_NFT" "${DESTINO_NFT}.bak"
    chmod 0644 "${DESTINO_NFT}.bak"
    echo "respaldo anterior en ${DESTINO_NFT}.bak"
  fi
  escribir_atomico "$DESTINO_NFT" "$RENDERIZADO"
  echo "instalado $DESTINO_NFT"
fi

instalar_archivo 0644 "$UNIDAD_ORIGEN" "$DESTINO_UNIDAD"
UNIDAD_INSTALADA=1
echo "instalada $DESTINO_UNIDAD"

systemctl daemon-reload
systemctl enable nucleo-firewall.service
TOCANDO_VIVO=1
if systemctl is-active --quiet nucleo-firewall.service; then
  systemctl restart nucleo-firewall.service
else
  systemctl start nucleo-firewall.service
fi

ESPERADAS=$(normalizar_listado <"$TMP_NFT")
VIVAS=$("$NFT_BIN" list table inet nucleo 2>/dev/null | normalizar_listado || true)

if [[ $ESPERADAS != "$VIVAS" ]]; then
  printf '%s: la tabla viva no coincide con la esperada\n' "$PROG" >&2
  diff -u <(printf '%s\n' "$ESPERADAS") <(printf '%s\n' "$VIVAS") >&2 || true
  error "comparación de reglas fallida"
fi

INSTALANDO=0
retirar_instalacion_vieja
echo "listo: nucleo-firewall.service habilitado y arrancado"
