"""`ha/armar.py` junta los módulos en la carpeta plana que carga Home Assistant."""

from __future__ import annotations

import pathlib
import shutil
import subprocess
import sys

import pytest
from paquetes import EJEMPLO, HA_DIR, MODULOS

ARMAR = HA_DIR / "armar.py"

def _armar(destino, *modulos, secretos=EJEMPLO, script=ARMAR, opciones=()):
    return subprocess.run(
        [sys.executable, "-I", str(script), str(destino), *modulos]
        + ["--secretos", str(secretos), *opciones],
        capture_output=True,
        text=True,
        timeout=60,
    )


def _arbol(tmp_path, modulos: dict[str, dict[str, str]]) -> pathlib.Path:
    """Copia armar.py junto a unos módulos inventados."""
    for modulo, archivos in modulos.items():
        carpeta = tmp_path / "ha" / "modulos" / modulo
        carpeta.mkdir(parents=True)
        for nombre, texto in archivos.items():
            (carpeta / nombre).write_text(texto, encoding="utf-8")
    return pathlib.Path(shutil.copy(ARMAR, tmp_path / "ha" / "armar.py"))


def test_con_todos_los_modulos_queda_cada_yaml_y_nada_mas(tmp_path) -> None:
    resultado = _armar(tmp_path / "packages")

    assert resultado.returncode == 0, resultado.stderr
    esperado = {
        ruta.name: ruta.read_bytes()
        for ruta in MODULOS.glob("*/*.yaml")
        if ruta.name != "secrets.yaml"
    }
    assert esperado, "no hay módulos"
    armado = (tmp_path / "packages").iterdir()
    assert {ruta.name: ruta.read_bytes() for ruta in armado} == esperado


def test_se_pueden_nombrar_solo_algunos_modulos(tmp_path) -> None:
    resultado = _armar(tmp_path / "packages", "volumen", "tele")

    assert resultado.returncode == 0, resultado.stderr
    assert {r.name for r in (tmp_path / "packages").iterdir()} == {
        "asistente_tele.yaml",
        "asistente_volumen.yaml",
    }


def test_un_modulo_desconocido_detiene_todo(tmp_path) -> None:
    resultado = _armar(tmp_path / "packages", "tele", "no_existe")

    assert resultado.returncode != 0
    assert "no_existe" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_dos_modulos_con_el_mismo_archivo_chocan(tmp_path) -> None:
    script = _arbol(tmp_path, {"uno": {"a.yaml": "x: 1\n"}, "dos": {"a.yaml": "x: 2\n"}})

    resultado = _armar(tmp_path / "packages", script=script)

    assert resultado.returncode != 0
    assert "a.yaml" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_si_falta_un_secreto_no_arma_nada(tmp_path) -> None:
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text("# asistente_telefono: comentado\n", encoding="utf-8")

    resultado = _armar(tmp_path / "packages", "vigia", secretos=secretos)

    assert resultado.returncode != 0
    assert "asistente_telefono" in resultado.stderr
    assert "asistente_core_salud_url" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_un_secreto_nombrado_en_un_comentario_no_se_pide(tmp_path) -> None:
    script = _arbol(tmp_path, {"uno": {"a.yaml": "x: 1  # !secret no_usado\n"}})
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text("", encoding="utf-8")

    resultado = _armar(tmp_path / "packages", secretos=secretos, script=script)

    assert resultado.returncode == 0, resultado.stderr


def test_un_secrets_yaml_dentro_de_un_modulo_no_se_copia(tmp_path) -> None:
    script = _arbol(tmp_path, {"uno": {"a.yaml": "x: 1\n", "secrets.yaml": "c: 1\n"}})

    resultado = _armar(tmp_path / "packages", script=script)

    assert resultado.returncode == 0, resultado.stderr
    assert [r.name for r in (tmp_path / "packages").iterdir()] == ["a.yaml"]


def test_no_escribe_sobre_una_carpeta_con_archivos(tmp_path) -> None:
    destino = tmp_path / "packages"
    destino.mkdir()
    (destino / "viejo.yaml").write_text("x: 1\n", encoding="utf-8")

    resultado = _armar(destino)

    assert resultado.returncode != 0
    assert [r.name for r in destino.iterdir()] == ["viejo.yaml"]


def _extra(tmp_path, modulos: dict[str, dict[str, str]]) -> pathlib.Path:
    """Una carpeta de módulos fuera del repo."""
    raiz = tmp_path / "propios"
    for modulo, archivos in modulos.items():
        (raiz / modulo).mkdir(parents=True)
        for nombre, texto in archivos.items():
            (raiz / modulo / nombre).write_text(texto, encoding="utf-8")
    return raiz


def _armar_con_extra(tmp_path, extra, *modulos):
    return _armar(
        tmp_path / "packages",
        *modulos,
        opciones=["--modulos-extra", str(extra)],
    )


def test_los_modulos_de_otra_carpeta_se_suman_a_los_del_repo(tmp_path) -> None:
    extra = _extra(tmp_path, {"propio": {"propio.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, extra)

    assert resultado.returncode == 0, resultado.stderr
    armados = {r.name for r in (tmp_path / "packages").iterdir()}
    assert {"propio.yaml", "asistente_tele.yaml"} <= armados


def test_se_puede_nombrar_un_modulo_de_otra_carpeta(tmp_path) -> None:
    extra = _extra(tmp_path, {"propio": {"propio.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, extra, "propio", "volumen")

    assert resultado.returncode == 0, resultado.stderr
    assert {r.name for r in (tmp_path / "packages").iterdir()} == {
        "propio.yaml",
        "asistente_volumen.yaml",
    }


def test_un_modulo_repetido_en_otra_carpeta_detiene_todo(tmp_path) -> None:
    extra = _extra(tmp_path, {"tele": {"propio.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, extra)

    assert resultado.returncode != 0
    assert "Módulo repetido: tele" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_un_archivo_repetido_en_otra_carpeta_choca(tmp_path) -> None:
    extra = _extra(tmp_path, {"propio": {"asistente_tele.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, extra)

    assert resultado.returncode != 0
    assert "asistente_tele.yaml" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_un_secreto_que_falta_en_otra_carpeta_detiene_todo(tmp_path) -> None:
    extra = _extra(tmp_path, {"propio": {"propio.yaml": "x: !secret clave_propia\n"}})

    resultado = _armar_con_extra(tmp_path, extra)

    assert resultado.returncode != 0
    assert "clave_propia" in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_una_carpeta_extra_que_no_existe_detiene_todo(tmp_path) -> None:
    resultado = _armar_con_extra(tmp_path, tmp_path / "no_hay")

    assert resultado.returncode != 0
    assert "No existe la carpeta de módulos" in resultado.stderr
    assert not (tmp_path / "packages").exists()


@pytest.mark.parametrize(
    "texto",
    [
        'x: !secret "clave-propia"\n',
        "x: !secret 'clave-propia'\n",
        "x: !secret\n  clave-propia\n",
        "x: !secret clave-propia\n",
    ],
    ids=["comillas_dobles", "comillas_simples", "linea_siguiente", "guion"],
)
def test_cada_forma_de_pedir_un_secreto_cuenta(tmp_path, texto) -> None:
    script = _arbol(tmp_path, {"uno": {"a.yaml": texto}})
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text("clave: 1\n", encoding="utf-8")

    resultado = _armar(tmp_path / "packages", secretos=secretos, script=script)

    assert resultado.returncode != 0
    assert f"Faltan en {secretos}: clave-propia." in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_un_secreto_con_guion_definido_se_reconoce(tmp_path) -> None:
    script = _arbol(tmp_path, {"uno": {"a.yaml": "x: !secret clave-propia\n"}})
    secretos = tmp_path / "secrets.yaml"
    secretos.write_text("clave-propia: 1\n", encoding="utf-8")

    resultado = _armar(tmp_path / "packages", secretos=secretos, script=script)

    assert resultado.returncode == 0, resultado.stderr


def test_una_carpeta_extra_sin_modulos_detiene_todo(tmp_path) -> None:
    """La carpeta de arriba de la correcta: sus subcarpetas no traen .yaml."""
    _extra(tmp_path / "arriba", {"propio": {"propio.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, tmp_path / "arriba")

    assert resultado.returncode != 0
    assert f"{tmp_path / 'arriba'} no tiene ningún módulo" in resultado.stderr
    assert not (tmp_path / "packages").exists()


@pytest.mark.parametrize(
    "archivos",
    [{"README.md": "x\n"}, {"secrets.yaml": "c: 1\n"}],
    ids=["solo_readme", "solo_secrets"],
)
def test_un_modulo_sin_yaml_elegido_a_mano_detiene_todo(tmp_path, archivos) -> None:
    extra = _extra(tmp_path, {"vacio": archivos, "propio": {"propio.yaml": "x: 1\n"}})

    resultado = _armar_con_extra(tmp_path, extra, "vacio", "volumen")

    assert resultado.returncode != 0
    assert f"Sin ningún .yaml: {extra / 'vacio'}." in resultado.stderr
    assert not (tmp_path / "packages").exists()


@pytest.mark.parametrize(
    "romper",
    [lambda ruta: ruta.symlink_to(ruta.parent / "no_hay"), pathlib.Path.mkdir],
    ids=["enlace_roto", "carpeta"],
)
def test_un_yaml_que_no_es_un_archivo_detiene_todo(tmp_path, romper) -> None:
    extra = _extra(tmp_path, {"propio": {"a.yaml": "x: 1\n"}})
    roto = extra / "propio" / "b.yaml"
    romper(roto)

    resultado = _armar_con_extra(tmp_path, extra)

    assert resultado.returncode != 0
    assert f"No es un archivo legible: {roto}." in resultado.stderr
    assert "Traceback" not in resultado.stderr
    assert not (tmp_path / "packages").exists()


def test_dos_carpetas_extra_se_suman_las_dos(tmp_path) -> None:
    primera = _extra(tmp_path / "a", {"uno": {"uno.yaml": "x: 1\n"}})
    segunda = _extra(tmp_path / "b", {"dos": {"dos.yaml": "x: 2\n"}})

    resultado = _armar(
        tmp_path / "packages",
        opciones=["--modulos-extra", str(primera), "--modulos-extra", str(segunda)],
    )

    assert resultado.returncode == 0, resultado.stderr
    armados = {r.name for r in (tmp_path / "packages").iterdir()}
    assert {"uno.yaml", "dos.yaml"} <= armados
