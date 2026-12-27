#!/usr/bin/env python3
"""Comprueba que THIRD_PARTY_NOTICES.md lista las dependencias actuales.

Python sale de core/uv.lock y skill/uv.lock. Android, si se pasa como archivo
la salida de este comando (desde android/):

    ./gradlew -q :app:dependencies --configuration releaseRuntimeClasspath

Uso: python3 scripts/check_notices.py [salida-de-gradle.txt]
Comprueba además que los avisos que viajan en el APK traen cada componente
declarado. No comprueba licencias: eso se hace a mano al añadir o subir una
dependencia (THIRD_PARTY_NOTICES.md dice cómo).
"""
import pathlib
import re
import sys
import tomllib

ROOT = pathlib.Path(__file__).resolve().parent.parent
DOC = ROOT / "THIRD_PARTY_NOTICES.md"
ROW = re.compile(r"^\| `([^`]+)` \| ([0-9][^ |]*) \|", re.M)
GRADLE = re.compile(r"[+\\]--- ([\w.-]+:[\w.-]+):(\S+)(?: -> (\S+))?")

APK = ROOT / "android/app/src/main/assets/third_party"
# Secciones `# nombre`, cada una con texto debajo.
APK_SECTIONS = {
    "webrtc/NOTICE": """
        webrtc abseil-cpp android_sdk boringssl compiler-rt cpu_features dav1d fft fiat g711 g722 ijar
        jni_zero kotlin_stdlib libaom libc++ libc++abi libjpeg_turbo libsrtp libunwind libvpx libyuv llvm-libc
        ooura opus perfetto pffft protobuf rnnoise spl_sqrt_floor zlib
    """.split(),
    "webrtc/EXTRA_NOTICE": ["webrtc-sdk", "fastfeat", "vector", "libwebm"],
    "litert/NOTICE": [
        "XNNPACK", "cpuinfo", "FP16", "pthreadpool", "FXdiv", "ruy", "gemmlowp",
        "FlatBuffers", "FarmHash", "Eigen", "Ooura FFT",
    ],
}
# Textos completos: el archivo y una frase que debe contener.
APK_TEXTS = {
    "NOTICE": "Third-party components bundled",
    "LICENSE": "Apache License",
    "kissfft/COPYING": "Mark Borgerding",
    "webrtc/PATENTS": "Additional IP Rights Grant (Patents)",
    "webrtc/AOM_PATENT_LICENSE": "Alliance for Open Media Patent License 1.0",
    "litert/LICENSE": "Apache License",
    "litert/MPL-2.0": "Mozilla Public License Version 2.0",
}


def missing_apk_notices(base):
    missing = []
    for file, marker in APK_TEXTS.items():
        path = base / file
        if not path.is_file() or marker not in path.read_text():
            missing.append(file)
    for file, names in APK_SECTIONS.items():
        path = base / file
        text = path.read_text() if path.is_file() else ""
        for name in names:
            body = re.search(rf"^# {re.escape(name)}\n(.*?)(?=^# |\Z)", text, re.M | re.S)
            if not body or not body[1].strip():
                missing.append(f"{file}: {name}")
    return missing


def python_packages():
    found = set()
    for lock in ("core/uv.lock", "skill/uv.lock"):
        for package in tomllib.loads((ROOT / lock).read_text())["package"]:
            source = package["source"]
            if "registry" in source or "git" in source:
                found.add((package["name"], package["version"]))
    return found


def main(argv):
    listed = set(ROW.findall(DOC.read_text()))
    expected = python_packages()
    listed_python = {row for row in listed if ":" not in row[0]}
    missing = expected - listed_python
    extra = listed_python - expected
    if argv:
        output = pathlib.Path(argv[0]).read_text()
        android = {(name, new or old) for name, old, new in GRADLE.findall(output)}
        if not android:
            print("La salida de Gradle no tiene dependencias.")
            return 1
        listed_android = listed - listed_python
        missing |= android - listed_android
        extra |= listed_android - android
    for name, version in sorted(missing):
        print(f"falta en el documento: {name} {version}")
    for name, version in sorted(extra):
        print(f"sobra en el documento: {name} {version}")
    absent = missing_apk_notices(APK)
    for entry in absent:
        print(f"falta en los avisos del APK: {entry}")
    if missing or extra or absent:
        return 1
    print("La lista de dependencias coincide.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
