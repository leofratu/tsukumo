#!/usr/bin/env bash
# Guarda contra datos personales y claves: scripts/guarda.sh
#
# Mira lo que git versiona y lo nuevo que no ignora. Nunca imprime lo que
# encontró, solo `archivo:línea: tipo`. Alcance: scripts/README.md.
#
# Excepciones: scripts/guarda-excepciones.txt.
# JARVIS_GUARDA_PRIVADA: archivo con términos propios, uno por línea (`#`
# comenta). Se buscan tal cual, sin distinguir mayúsculas. No va al repo.
# Es texto literal, no expresiones regulares: un término con barra invertida
# detiene la guarda, porque nunca calzaría.
# `=término` calza solo como palabra completa: sin una letra, dígito o `_`
# pegado a ningún lado. Un `=` sin término detiene la guarda.
#
# Sale con 0 si está limpio, 1 si hay hallazgos y 2 si no pudo revisar.
set -euo pipefail

RAIZ="$(CDPATH='' cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
command -v python3 >/dev/null || { echo "guarda.sh: falta python3" >&2; exit 2; }

exec python3 -I - "$RAIZ" <<'PY'
import fnmatch
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unicodedata
from pathlib import Path

RAIZ = Path(sys.argv[1])
EXCEPCIONES = "scripts/guarda-excepciones.txt"

_OCTETO = r"(?:25[0-5]|2[0-4]\d|1?\d?\d)"
# El rango 100.64/10 es el de Tailscale.
_CGNAT = r"100\.(?:6[4-9]|[7-9]\d|1[01]\d|12[0-7])"
PATRONES = {
    "ip-privada": rf"(?<![\d.])(?:10\.{_OCTETO}|{_CGNAT}|192\.168|172\.(?:1[6-9]|2\d|3[01]))"
    rf"\.{_OCTETO}\.{_OCTETO}(?!\.?\d)",
    # No empieza a mitad de una cadena más larga de pares, como una huella.
    "mac": r"(?<![0-9A-Fa-f])(?<!\b[0-9A-Fa-f]{2}[:-])[0-9A-Fa-f]{2}([:-])(?:[0-9A-Fa-f]{2}\1){4}"
    r"[0-9A-Fa-f]{2}(?![:-]?[0-9A-Fa-f])",
    "tailnet": r"(?i)\b(?:[a-z0-9-]+\.)+ts\.net\b",
    "ruta-usuario": r"(?<![\w.-])/(?:Users|home)/[A-Za-z0-9._-]+"
    r"|\b[A-Za-z]:\\{1,2}Users\\{1,2}[A-Za-z0-9._-]+",
    "correo": r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}",
    # La serie solo se reconoce junto a adb o con la forma de las de Samsung.
    "serie-adb": r"(?:\badb[\"']?\s+(?:-s|--serial)\s+|\bfastboot[\"']?\s+-s\s+|\b(?:ADB_SERIAL|ANDROID_SERIAL)=[\"']?)"
    r"[A-Za-z0-9][A-Za-z0-9.:-]{5,}"
    r"|\"serial\"\s*:\s*\"(?=[A-Za-z.:-]*\d)[A-Za-z0-9.:-]{6,}\""
    r"|\bR(?=[A-Z]*\d)[0-9A-Z]{10}\b",
    "clave-privada": r"-----BEGIN [A-Z ]*PRIVATE KEY",
    "token-telegram": r"(?<!\d)\d{8,10}:[A-Za-z0-9_-]{35}(?![A-Za-z0-9_-])",
}
# UTF-32 va primero: su marca empieza como la de UTF-16.
MARCAS = (
    (b"\xff\xfe\0\0", "utf-32"),
    (b"\0\0\xfe\xff", "utf-32"),
    (b"\xff\xfe", "utf-16"),
    (b"\xfe\xff", "utf-16"),
)


def error(mensaje):
    print(f"guarda.sh: {mensaje}", file=sys.stderr)
    sys.exit(2)


def archivos():
    """Cada ruta con su número de línea en la salida de `git ls-files`."""
    salida = subprocess.run(
        ["git", "-C", str(RAIZ), "ls-files", "-z", "-co", "--exclude-standard"],
        capture_output=True,
    )
    if salida.returncode:
        error("git no pudo listar los archivos")
    rutas = {}
    listadas = filter(None, os.fsdecode(salida.stdout).split("\0"))
    for numero, ruta in enumerate(listadas, 1):
        if (RAIZ / ruta).is_symlink() or (RAIZ / ruta).is_file():
            rutas.setdefault(ruta, numero)
    return rutas


def lee(ruta):
    """Lo que git versiona: de un enlace simbólico, su destino."""
    archivo = RAIZ / ruta
    if archivo.is_symlink():
        return os.fsencode(os.readlink(archivo))
    return archivo.read_bytes()


def con_marca(datos):
    """El texto de un UTF-16 o UTF-32 con marca; None si no lo es."""
    for marca, codec in MARCAS:
        if datos.startswith(marca):
            try:
                return datos.decode(codec)
            except UnicodeError:
                break
    return None


def vistas(datos):
    """Pares de texto para patrones y lista, uno por lectura, y si es texto."""
    try:
        utf8 = datos.decode("utf-8")
        # Leer UTF-8 válido como latin-1 partiría las palabras con tilde.
        cruda = (utf8, utf8)
    except UnicodeError:
        cruda = (datos.decode("utf-8", "replace"), datos.decode("latin-1"))
    texto = con_marca(datos)
    if texto is None:
        return [cruda], b"\0" not in datos
    # La marca puede ser casual o llevar texto de 8 bits anexado: van ambas.
    return [(texto, texto), cruda], True


def plegar(texto):
    nfc = unicodedata.normalize("NFC", texto).casefold()
    return unicodedata.normalize("NFC", nfc)


def lee_excepciones():
    ruta = RAIZ / EXCEPCIONES
    excepciones = []
    if not ruta.exists():
        return excepciones
    for numero, linea in enumerate(ruta.read_text(encoding="utf-8").splitlines(), 1):
        if not linea.strip() or linea.startswith("#"):
            continue
        campos = [c.strip() for c in linea.split(" | ", 3)]
        if len(campos) != 4 or not all(campos):
            error(f"{EXCEPCIONES}:{numero}: va `tipo | ruta | valor | motivo`")
        tipo, glob, valor, _motivo = campos
        if tipo not in (*PATRONES, "privado", "gitleaks", "*"):
            error(f"{EXCEPCIONES}:{numero}: tipo desconocido")
        try:
            patron = None if valor == "*" else re.compile(valor)
        except re.error:
            error(f"{EXCEPCIONES}:{numero}: el valor no es una expresión válida")
        excepciones.append((tipo, glob, patron))
    return excepciones


def exceptuado(excepciones, tipo, ruta, valor):
    return any(
        t in (tipo, "*")
        and fnmatch.fnmatchcase(ruta, glob)
        and (patron is None or patron.fullmatch(valor))
        for t, glob, patron in excepciones
    )


def lee_privada():
    nombre = os.environ.get("JARVIS_GUARDA_PRIVADA")
    if not nombre:
        print("guarda.sh: sin lista privada (JARVIS_GUARDA_PRIVADA)")
        return []
    try:
        lineas = Path(nombre).expanduser().read_text(encoding="utf-8-sig").splitlines()
    except (OSError, UnicodeError):
        error("no se pudo leer la lista de JARVIS_GUARDA_PRIVADA")
    terminos = []
    for numero, linea in enumerate(lineas, 1):
        termino = plegar(linea.strip())
        if not termino or termino.startswith("#"):
            continue
        entera = termino.startswith("=")
        if entera:
            termino = termino[1:].strip()
            if not termino:
                error(f"línea {numero} de JARVIS_GUARDA_PRIVADA: `=` sin término")
        if "\\" in termino:
            error(
                f"línea {numero} de JARVIS_GUARDA_PRIVADA: la lista es de texto literal, "
                "sin barra invertida"
            )
        patron = re.escape(termino)
        terminos.append(re.compile(rf"(?<![\w\ufffd]){patron}(?![\w\ufffd])" if entera else patron))
    if not terminos:
        error("la lista de JARVIS_GUARDA_PRIVADA está vacía")
    return terminos


def huella(texto):
    """Ata una excepción a ese contenido sin copiarlo."""
    junto = "\n".join(linea.strip() for linea in texto.split("\n"))
    return hashlib.sha256(junto.encode()).hexdigest()[:12]


def con_gitleaks(rutas):
    """Corre gitleaks sobre una copia, para que no lea lo que git ignora."""
    programa = shutil.which(os.environ.get("JARVIS_GUARDA_GITLEAKS", "gitleaks"))
    if not programa:
        print("guarda.sh: gitleaks no está instalado; corren solo los patrones propios")
        return []
    hallazgos = corre_gitleaks(programa, {r: lee(r) for r in rutas})
    # gitleaks no entiende UTF-16 ni UTF-32: además de los bytes, recibe el texto.
    textos = {r: con_marca(lee(r)) for r in rutas}
    textos = {r: t.encode() for r, t in textos.items() if t is not None}
    if textos:
        hallazgos += corre_gitleaks(programa, textos)
    return hallazgos


def corre_gitleaks(programa, copias):
    with tempfile.TemporaryDirectory() as copia:
        for ruta, datos in copias.items():
            destino = Path(copia, ruta)
            destino.parent.mkdir(parents=True, exist_ok=True)
            destino.write_bytes(datos)
        salida = subprocess.run(
            [programa, "dir", ".", "--no-banner", "--redact", "--exit-code", "0",
             "--log-level", "error", "--report-format", "json", "--report-path", "-"],
            cwd=copia,
            capture_output=True,
            text=True,
        )
    if salida.returncode:
        error(f"gitleaks falló (código {salida.returncode})")
    hallazgos = []
    for h in json.loads(salida.stdout or "[]"):
        ruta, inicio = h["File"], h["StartLine"]
        # La línea y la huella salen de la misma lectura que vio gitleaks.
        texto = copias[ruta].decode("utf-8", "replace")
        lineas = texto.split("\n")[inicio - 1 : h["EndLine"]]
        valor = f"{h['RuleID']}:{huella(chr(10).join(lineas))}"
        hallazgos.append((ruta, inicio, "gitleaks", valor))
    return hallazgos


def main():
    excepciones = lee_excepciones()
    privada = lee_privada()
    rutas = archivos()
    hallazgos = []
    informe = set()
    donde = {}
    binarios = 0
    for ruta, orden in rutas.items():
        en_nombre = [
            tipo
            for tipo, patron in PATRONES.items()
            for hallado in re.finditer(patron, ruta)
            if not exceptuado(excepciones, tipo, ruta, hallado.group())
        ]
        privado = any(t.search(plegar(ruta)) for t in privada)
        # Si el nombre es el dato, se indica por su posición en git.
        donde[ruta] = f"archivo n.º {orden}" if privado or en_nombre else ruta
        if privado and not exceptuado(excepciones, "privado", ruta, ""):
            en_nombre.append("privado")
        informe.update(f"{donde[ruta]}: {tipo} (en el nombre)" for tipo in en_nombre)

        lecturas, legible = vistas(lee(ruta))
        binarios += not legible
        for texto, otra in lecturas:
            pares = zip(texto.split("\n"), otra.split("\n"))
            for numero, (linea, cruda) in enumerate(pares, 1):
                for tipo, patron in PATRONES.items():
                    for hallado in re.finditer(patron, linea):
                        hallazgos.append((ruta, numero, tipo, hallado.group()))
                # La huella es la de la lectura donde calzó.
                for leida in (linea, cruda):
                    plegada = plegar(leida)
                    if any(t.search(plegada) for t in privada):
                        hallazgos.append((ruta, numero, "privado", huella(leida)))
                        break
    hallazgos += con_gitleaks(rutas)

    for ruta, numero, tipo, valor in hallazgos:
        if not exceptuado(excepciones, tipo, ruta, valor):
            sufijo = f" {valor}" if tipo in ("gitleaks", "privado") else ""
            informe.add(f"{donde[ruta]}:{numero}: {tipo}{sufijo}")

    if binarios:
        print(
            f"guarda.sh: {binarios} binarios revisados solo como bytes; "
            "lo que lleven comprimido o en UTF-16 sin BOM no se revisa"
        )
    for linea in sorted(informe):
        print(linea)
    if any(linea.startswith("archivo n.º ") for linea in informe):
        print(
            "guarda.sh: «archivo n.º N» es la línea N de "
            "`git ls-files -co --exclude-standard`, desde la raíz"
        )
    if informe:
        print(f"guarda.sh: {len(informe)} hallazgos en {len(rutas)} archivos", file=sys.stderr)
        sys.exit(1)
    print(f"guarda.sh: OK ({len(rutas)} archivos)")


try:
    main()
except SystemExit:
    raise
except BaseException as fallo:
    # El mensaje de una excepción puede llevar una ruta o un dato: solo el tipo.
    error(f"no se pudo revisar ({type(fallo).__name__})")
PY
