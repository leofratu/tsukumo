#!/usr/bin/env bash
# Checks del repo, un comando por área: scripts/check.sh <core|skill|puente|ha|app|conjuntas|guarda|todo>
#
# No instala herramientas ni arranca Docker. `uv run` y Gradle sí bajan sus
# propias dependencias, como al correr los checks a mano.
#
# JARVIS_GRADLE_ENVOLTORIO: comando que envuelve a Gradle en `app`, por ejemplo
# una fila de turnos. Se ejecuta desde android/ como
# `$JARVIS_GRADLE_ENVOLTORIO ./gradlew <tareas>`. Se separa por espacios, así
# que ni su ruta ni sus argumentos pueden llevarlos.
set -euo pipefail

RAIZ="$(CDPATH='' cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
HA_PENDIENTE=""
AREA=""
FALTAN=""

al_salir() {
  local rc=$?
  if [ -n "$AREA" ]; then
    [ "$rc" -ne 0 ] || rc=1
    echo "check.sh: FALLÓ el área $AREA (código $rc)" >&2
  fi
  exit "$rc"
}
trap al_salir EXIT

uso() {
  echo "uso: scripts/check.sh <core|skill|puente|ha|app|conjuntas|guarda|todo>" >&2
  exit 2
}

falta() { # área, qué
  FALTAN="${FALTAN}  - $1: $2"$'\n'
}

pide() { # área, comando
  command -v "$2" >/dev/null 2>&1 || falta "$1" "$2"
}

sdk_android() {
  local dir
  if [ -f "$RAIZ/android/local.properties" ] &&
    grep -q '^sdk\.dir=' "$RAIZ/android/local.properties"; then
    return 0
  fi
  for dir in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" \
    "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
    if [ -n "$dir" ] && [ -d "$dir/platforms" ]; then
      export ANDROID_HOME="$dir"
      return 0
    fi
  done
  return 1
}

requisitos() {
  case "$1" in
    core)
      pide core uv
      pide core node
      # e2e.mjs usa los del PATH, no JAVA_HOME. Se ejecutan porque sin JDK
      # macOS igual trae /usr/bin/java y /usr/bin/javac.
      { java -version && javac -version; } >/dev/null 2>&1 || falta core "JDK"
      ;;
    skill) pide skill uv ;;
    puente)
      python3 -c 'import tomllib' >/dev/null 2>&1 || falta puente "python3 3.11 o superior"
      ;;
    ha) pide ha uv ;;
    conjuntas)
      pide conjuntas uv
      pide conjuntas git
      pide conjuntas python3
      ;;
    guarda)
      pide guarda git
      pide guarda python3
      ;;
    app)
      local java=java
      [ -z "${JAVA_HOME:-}" ] || java="$JAVA_HOME/bin/java"
      "$java" -version >/dev/null 2>&1 || falta app "JDK"
      sdk_android || falta app "SDK de Android (define ANDROID_HOME)"
      ;;
  esac
}

check_core() {
  cd "$RAIZ/core"
  uv run pytest -q
  node e2e.mjs
}

check_skill() {
  cd "$RAIZ/skill"
  uv run pytest -q --cov=skill_voz --cov-report=term-missing
  # Prueba de humo: la demo usa las ayudas de las pruebas de la skill.
  uv run python ../demo/run_demo.py
}

check_puente() {
  cd "$RAIZ"
  python3 -m unittest discover -s host/puente/tests
}

# Primero que ninguna parte use archivos de otra; después, las pruebas que
# usan dos partes a la vez, con las dependencias de Core.
check_conjuntas() {
  cd "$RAIZ"
  python3 scripts/separacion.py
  uv run --project core pytest -q -c pruebas-conjuntas/pytest.ini pruebas-conjuntas
}

check_guarda() {
  cd "$RAIZ"
  python3 -m unittest discover -s scripts/tests
  ./scripts/guarda.sh
}

check_ha() {
  cd "$RAIZ"
  # Versiones fijadas: ver ha/README.md.
  uv run --python 3.14 \
    --with pytest-homeassistant-custom-component==0.13.375 \
    --with infrared-protocols==10.9.0 \
    --with habluetooth==6.26.11 \
    --with xmltodict \
    pytest ha
  if ! command -v docker >/dev/null 2>&1; then
    HA_PENDIENTE="Docker no está instalado"
  elif ! docker info >/dev/null 2>&1; then
    HA_PENDIENTE="Docker no responde"
  else
    ./ha/check.sh
  fi
}

check_app() {
  local envoltorio
  envoltorio=()
  read -r -a envoltorio <<<"${JARVIS_GRADLE_ENVOLTORIO:-}" || true
  cd "$RAIZ/android"
  ${envoltorio[@]+"${envoltorio[@]}"} ./gradlew assembleDebug test assembleDebugAndroidTest lintDebug
}

[ "$#" -eq 1 ] || uso
case "$1" in
  core | skill | puente | ha | app | conjuntas | guarda) AREAS="$1" ;;
  todo) AREAS="core skill puente ha app conjuntas guarda" ;;
  *) uso ;;
esac

for area in $AREAS; do
  requisitos "$area"
done
if [ -n "$FALTAN" ]; then
  printf 'check.sh: falta instalar o configurar:\n%s' "$FALTAN" >&2
  exit 1
fi

for area in $AREAS; do
  AREA="$area"
  echo "check.sh: == $area =="
  # En un subshell para que el `cd` no pase al área siguiente. `ha` corre aquí
  # mismo porque deja anotado si la parte de Docker quedó sin correr.
  if [ "$area" = ha ]; then
    check_ha
  else
    ("check_$area")
  fi
  AREA=""
done

echo "check.sh: OK ($AREAS)"
if [ -n "$HA_PENDIENTE" ]; then
  echo "check.sh: SIN CORRER ha/check.sh (validación de Home Assistant): $HA_PENDIENTE."
fi
