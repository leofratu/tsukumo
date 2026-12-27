#!/usr/bin/env bash
# Cobertura unida (JVM + tablet) de la variante aislada .cobertura.
# Requiere ADB_SERIAL en el entorno; nunca usa un serial fijo.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

: "${ADB_SERIAL:?define ADB_SERIAL con el serial de la tablet}"

ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ADB="${ADB:-$ANDROID_HOME/platform-tools/adb}"
APP_ID="app.tsukumo.live.cobertura"
TEST_ID="${APP_ID}.test"
RUNNER="${TEST_ID}/app.tsukumo.live.CoberturaTestRunner"
EC_DIR="app/build/cobertura/ec"
UNIT_EXEC="app/build/outputs/unit_test_code_coverage/coberturaUnitTest/testCoberturaUnitTest.exec"
SOURCE_DIR="app/src/androidTest/java"
APP_APK="app/build/outputs/apk/cobertura/app-cobertura.apk"
TEST_APK="app/build/outputs/apk/androidTest/cobertura/app-cobertura-androidTest.apk"
REPORT_BASE="app/build/reports/jacoco/coberturaUnifiedReport/coberturaUnifiedReport"
INSTRUMENT_TIMEOUT="${INSTRUMENT_TIMEOUT:-300}"
EXPECTED_SKIP_CLASSES="app.tsukumo.live.core.CoreLiveSessionDeviceTest app.tsukumo.live.webrtc.GeminiLiveChannelDeviceTest app.tsukumo.live.webrtc.CallVolumeDeviceTest"

export ANDROID_HOME

adb_cmd() {
    timeout "${ADB_TIMEOUT:-45}" "$ADB" -s "$ADB_SERIAL" "$@" </dev/null
}

adb_retry() {
    local attempts=0
    until adb_cmd "$@"; do
        attempts=$((attempts + 1))
        if [ "$attempts" -ge 5 ]; then
            echo "adb fallo tras $attempts intentos: adb $*" >&2
            return 1
        fi
        echo "adb sin respuesta, reintento $attempts: adb $*" >&2
        sleep 3
    done
}

classes_file=""
skips_file=""
cleanup() {
    local rc=$?
    set +e
    [ -n "$classes_file" ] && rm -f "$classes_file"
    [ -n "$skips_file" ] && rm -f "$skips_file"
    timeout 30 "$ADB" -s "$ADB_SERIAL" uninstall "$TEST_ID" >/dev/null 2>&1
    timeout 30 "$ADB" -s "$ADB_SERIAL" uninstall "$APP_ID" >/dev/null 2>&1
    local remaining
    remaining="$(timeout 30 "$ADB" -s "$ADB_SERIAL" shell pm list packages 2>/dev/null \
        | grep -E "^package:(${APP_ID}|${TEST_ID})$" || true)"
    if [ -n "$remaining" ]; then
        echo "FALLO: quedaron paquetes instalados:" >&2
        echo "$remaining" >&2
        if [ "$rc" -eq 0 ]; then
            rc=1
        fi
    fi
    exit "$rc"
}
trap cleanup EXIT

discover_classes() {
    local file pkg decls count cls
    while IFS= read -r file; do
        grep -q '@Test' "$file" || continue
        pkg="$(sed -n 's/^[[:space:]]*package[[:space:]]\{1,\}\([^[:space:]]*\).*/\1/p' "$file" | head -n 1)"
        decls="$(grep -E '^[[:space:]]*(internal[[:space:]]+)?(open[[:space:]]+)?class[[:space:]]+[A-Za-z0-9_]+' "$file" || true)"
        count="$(printf '%s\n' "$decls" | grep -c . || true)"
        if [ "$count" -gt 1 ]; then
            echo "FALLO: mas de una clase con @Test en $file; no se puede elegir una sola" >&2
            return 1
        fi
        cls="$(printf '%s\n' "$decls" | head -n 1 | sed -E 's/.*class[[:space:]]+([A-Za-z0-9_]+).*/\1/')"
        [ -n "$pkg" ] && [ -n "$cls" ] || { echo "no pude leer clase de $file" >&2; return 1; }
        echo "$pkg.$cls"
    done < <(find "$SOURCE_DIR" -name '*.kt' | sort)
}

download_ec() {
    local class_name="$1" ec_file="$2" attempt=0 tmp magic
    while [ "$attempt" -lt 5 ]; do
        attempt=$((attempt + 1))
        tmp="$(mktemp "$EC_DIR/.ec.XXXXXX")"
        if timeout "${ADB_TIMEOUT:-45}" "$ADB" -s "$ADB_SERIAL" exec-out run-as "$APP_ID" cat files/coverage.ec </dev/null >"$tmp" 2>/dev/null; then
            if [ -s "$tmp" ]; then
                magic="$(head -c 3 "$tmp" | od -An -tx1 | tr -d ' \n')"
                if [ "$magic" = "01c0c0" ]; then
                    mv "$tmp" "$ec_file"
                    return 0
                fi
            fi
        fi
        rm -f "$tmp"
        if [ "$attempt" -lt 5 ]; then
            echo "adb sin .ec valido, reintento $attempt: $class_name" >&2
            sleep 3
        fi
    done
    echo "FALLO: $class_name no dejo un .ec valido (cabecera JaCoCo 01 c0 c0)" >&2
    return 1
}

is_expected_skip_class() {
    local cls="$1" expected
    for expected in $EXPECTED_SKIP_CLASSES; do
        if [ "$cls" = "$expected" ]; then
            return 0
        fi
    done
    return 1
}

echo "== Compilando y ejecutando pruebas JVM de cobertura"
env -u XDG_CONFIG_HOME ANDROID_HOME="$ANDROID_HOME" ./gradlew \
    -Pcobertura \
    :app:testCoberturaUnitTest \
    :app:assembleCobertura \
    :app:assembleCoberturaAndroidTest
[ -s "$UNIT_EXEC" ] || { echo "falta el .exec JVM: $UNIT_EXEC" >&2; exit 1; }

rm -rf "$EC_DIR"
mkdir -p "$EC_DIR"
cp "$UNIT_EXEC" "$EC_DIR/jvm.exec"
classes_file="$(mktemp)"
skips_file="$(mktemp)"

echo "== Esperando a la tablet"
timeout 60 "$ADB" -s "$ADB_SERIAL" wait-for-device
adb_retry install -r "$APP_APK" >/dev/null
adb_retry install -r "$TEST_APK" >/dev/null
adb_retry shell pm grant "$APP_ID" android.permission.RECORD_AUDIO
adb_retry shell pm grant "$APP_ID" android.permission.POST_NOTIFICATIONS

echo "== Pruebas instrumentadas clase por clase"
discover_classes > "$classes_file"
[ -s "$classes_file" ] || { echo "no se encontraron clases instrumentadas" >&2; exit 1; }
while IFS= read -r class_name; do
    [ -n "$class_name" ] || continue
    echo "-- $class_name"
    adb_retry shell "run-as $APP_ID rm -f files/coverage.ec" >/dev/null
    set +e
    output="$(timeout "$INSTRUMENT_TIMEOUT" "$ADB" -s "$ADB_SERIAL" shell am instrument -w -r \
        -e coverage true -e class "$class_name" "$RUNNER" 2>&1 </dev/null)"
    instrument_rc=$?
    set -e
    if [ "$instrument_rc" -eq 124 ]; then
        echo "$output"
        echo "FALLO: $class_name se corto por tiempo (am instrument > ${INSTRUMENT_TIMEOUT}s)" >&2
        exit 1
    fi
    if [ "$instrument_rc" -ne 0 ]; then
        echo "$output"
        echo "FALLO: am instrument devolvio error (rc=$instrument_rc) en $class_name" >&2
        exit 1
    fi
    echo "$output"
    if echo "$output" | grep -qE 'FAILURES!!!|INSTRUMENTATION_FAILED|Process crashed'; then
        echo "FALLO: $class_name no paso" >&2
        exit 1
    fi
    passed="$(printf '%s\n' "$output" | awk '/^INSTRUMENTATION_STATUS_CODE: / {if ($2 == 0) c++} END {print c+0}')"
    failed="$(printf '%s\n' "$output" | awk '/^INSTRUMENTATION_STATUS_CODE: / {if ($2 == -2) c++} END {print c+0}')"
    skipped="$(printf '%s\n' "$output" | awk '/^INSTRUMENTATION_STATUS_CODE: / {if ($2 == -3 || $2 == -4) c++} END {print c+0}')"
    if [ "$failed" -gt 0 ]; then
        echo "FALLO: $class_name tuvo $failed pruebas fallidas" >&2
        exit 1
    fi
    if [ "$passed" -eq 0 ] && [ "$skipped" -eq 0 ]; then
        echo "FALLO: $class_name no ejecuto pruebas (0 tests)" >&2
        exit 1
    fi
    skipped_lines="$(printf '%s\n' "$output" | awk '
        /^INSTRUMENTATION_STATUS: / {
            line = $0
            sub(/^INSTRUMENTATION_STATUS: /, "", line)
            key = line
            sub(/=.*/, "", key)
            val = substr(line, length(key) + 2)
            if (key == "class") cls = val
            else if (key == "test") test = val
        }
        /^INSTRUMENTATION_STATUS_CODE: / {
            code = $2
            if (code == -3 || code == -4) {
                if (cls == "") cls = "?"
                if (test == "") test = "?"
                printf "%s#%s code=%s\n", cls, test, code
                cls = ""
                test = ""
            }
        }
    ')"
    if [ -n "$skipped_lines" ]; then
        while IFS= read -r skip_line; do
            [ -n "$skip_line" ] || continue
            skip_cls="${skip_line%%#*}"
            echo "$skip_line" >> "$skips_file"
            if ! is_expected_skip_class "$skip_cls"; then
                echo "FALLO: $class_name salto una prueba no esperada: $skip_line" >&2
                exit 1
            fi
        done <<< "$skipped_lines"
    fi
    ec_file="$EC_DIR/${class_name}.ec"
    download_ec "$class_name" "$ec_file"
done < "$classes_file"

if [ -s "$skips_file" ]; then
    echo "== Pruebas saltadas (esperadas)"
    cat "$skips_file"
fi

echo "== Uniendo JVM y tablet en un solo reporte JaCoCo"
env -u XDG_CONFIG_HOME ANDROID_HOME="$ANDROID_HOME" ./gradlew \
    -Pcobertura \
    :app:coberturaUnifiedReport
[ -s "${REPORT_BASE}.xml" ] || { echo "falta el XML unido" >&2; exit 1; }
[ -s "app/build/reports/jacoco/coberturaUnifiedReport/html/index.html" ] || {
    echo "falta el HTML unido" >&2
    exit 1
}
report_summary="$(python3 - "${REPORT_BASE}.xml" <<'PY'
import sys
import xml.etree.ElementTree as ET

path = sys.argv[1]
root = ET.parse(path).getroot()

def counter(element, kind):
    for node in element.findall("counter"):
        if node.get("type") == kind:
            return int(node.get("covered", "0")), int(node.get("missed", "0"))
    return 0, 0

line_c, line_m = counter(root, "LINE")
branch_c, branch_m = counter(root, "BRANCH")
if line_c + line_m <= 0:
    print("FALLO: el XML unido no tiene lineas totales", file=sys.stderr)
    sys.exit(1)
if line_c <= 0:
    print("FALLO: el XML unido no tiene lineas cubiertas", file=sys.stderr)
    sys.exit(1)
micro = None
for cls in root.iter("class"):
    if cls.get("name") == "app/tsukumo/live/MicroFrontend":
        micro = counter(cls, "LINE")
        break
if micro is None or micro[0] <= 0:
    print("FALLO: MicroFrontend no aparece con lineas cubiertas en el XML unido", file=sys.stderr)
    sys.exit(1)
print(
    "Totales unidos: lineas {}/{} ({:.2f}%); ramas {}/{} ({:.2f}%)".format(
        line_c,
        line_c + line_m,
        line_c * 100.0 / (line_c + line_m),
        branch_c,
        branch_c + branch_m,
        branch_c * 100.0 / (branch_c + branch_m) if branch_c + branch_m else 0.0,
    )
)
print("MicroFrontend: lineas {}/{}".format(micro[0], micro[0] + micro[1]))
PY
)"
echo "$report_summary"
echo "Reporte XML: ${REPORT_BASE}.xml"
echo "Reporte HTML: app/build/reports/jacoco/coberturaUnifiedReport/html/index.html"
