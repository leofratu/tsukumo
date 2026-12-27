"""El paquete `tipos/`: un módulo roto se ve, y cada módulo importa lo justo."""

from __future__ import annotations

import ast
from pathlib import Path
import shutil
import subprocess
import sys

import pytest

from nucleo.dispositivos import (
    acciones,
    dominios,
    opciones,
    presupuesto,
    scripts,
    servicios,
    tipos,
    _TIPOS,
)
from nucleo.tipos import TIPOS

_SOLO_TIPO = {"solo_estado": "automatizacion", "solo_envio": "clima", "espera_perfil": "tele"}
PAQUETE = Path(__file__).resolve().parents[1] / "nucleo"
MODULOS = sorted(
    ruta for ruta in (PAQUETE / "tipos").glob("*.py") if ruta.name not in ("__init__.py", "contrato.py")
)
# Por nivel relativo: lo único que puede importar un tipo, y además el contrato.
DE_UN_TIPO = {
    (0, "__future__"),
    (0, "collections.abc"),
    (0, "dataclasses"),
    (1, "contrato"),
    (2, "idiomas"),
}
DEL_CONTRATO = DE_UN_TIPO - {(1, "contrato")} | {(0, "math"), (0, "types"), (0, "typing"), (0, "unicodedata")}


def _importados(ruta: Path) -> set[tuple[int, str]]:
    vistos: set[tuple[int, str]] = set()
    for nodo in ast.walk(ast.parse(ruta.read_text(encoding="utf-8"))):
        if isinstance(nodo, ast.Import):
            vistos.update((0, alias.name) for alias in nodo.names)
        elif isinstance(nodo, ast.ImportFrom):
            vistos.add((nodo.level, nodo.module or ""))
        elif isinstance(nodo, ast.Name):
            assert nodo.id not in {"__import__", "eval", "exec"}, ruta.name
    return vistos


def _permitidos(ruta: Path) -> set[tuple[int, str]]:
    # `tele_<marca>` puede importar `.tele`: el tipo cuyo nombre más "_" empieza el suyo.
    return DE_UN_TIPO | {(1, base.stem) for base in MODULOS if ruta.stem.startswith(f"{base.stem}_")}


def test_la_lista_nombra_cada_modulo_y_va_en_orden() -> None:
    assert list(TIPOS) == [ruta.stem for ruta in MODULOS]


def test_el_mensaje_de_clave_ajena_nombra_al_tipo_que_la_tiene() -> None:
    assert {clave: {t for t in tipos() if clave in opciones(t)} for clave in _SOLO_TIPO} == {
        clave: {tipo} for clave, tipo in _SOLO_TIPO.items()
    }


@pytest.mark.parametrize("ruta", MODULOS, ids=lambda ruta: ruta.stem)
def test_un_tipo_solo_importa_lo_permitido(ruta: Path) -> None:
    assert _importados(ruta) <= _permitidos(ruta)


def test_el_contrato_solo_importa_lo_permitido() -> None:
    assert _importados(PAQUETE / "tipos" / "contrato.py") <= DEL_CONTRATO


@pytest.mark.parametrize(
    ("roto", "porque"),
    [
        ("def mal(:\n", "SyntaxError"),
        ("import no_existe_ese_modulo\n", "No module named 'no_existe_ese_modulo'"),
        ("from .contrato import Tipo\nTIPO = Tipo(nombre='riego')\n", "missing 3 required positional arguments"),
    ],
    ids=["sintaxis", "import", "declaracion"],
)
def test_un_modulo_roto_dice_cual_y_por_que(tmp_path: Path, roto: str, porque: str) -> None:
    paquete = tmp_path / "nucleo"
    shutil.copytree(PAQUETE, paquete, ignore=shutil.ignore_patterns("__pycache__"))
    (paquete / "tipos" / "riego.py").write_text(roto, encoding="utf-8")
    hecho = subprocess.run(
        [sys.executable, "-c", "import nucleo.dispositivos"],
        cwd=tmp_path, capture_output=True, text=True, timeout=60,
    )
    assert hecho.returncode != 0
    assert str(Path("nucleo", "tipos", "riego.py")) in hecho.stderr
    assert porque in hecho.stderr


def _copia(tmp_path: Path) -> Path:
    paquete = tmp_path / "nucleo"
    shutil.copytree(PAQUETE, paquete, ignore=shutil.ignore_patterns("__pycache__"))
    return paquete


def test_otra_marca_de_tele_es_un_modulo_que_se_registra_con_sus_acciones(tmp_path: Path) -> None:
    paquete = _copia(tmp_path)
    marca = paquete / "tipos" / "tele_marca.py"
    marca.write_text(
        "from .tele import tipo_tele\n"
        "TIPO = tipo_tele('tele_marca', {'boton': 'asistente_marca_boton'})\n",
        encoding="utf-8",
    )
    lista = paquete / "tipos" / "__init__.py"
    lista.write_text(
        lista.read_text(encoding="utf-8")
        + "from . import tele_marca\nTIPOS[tele_marca.TIPO.nombre] = tele_marca.TIPO\n",
        encoding="utf-8",
    )
    hecho = subprocess.run(
        [sys.executable, "-c", "from nucleo.dispositivos import acciones; print(*acciones('tele_marca'))"],
        cwd=tmp_path, capture_output=True, text=True, timeout=60,
    )
    assert hecho.stdout.split() == ["boton", "estado"], hecho.stderr
    assert _importados(marca) <= _permitidos(marca)


def test_un_tipo_que_no_es_una_marca_de_tele_no_puede_importarla(tmp_path: Path) -> None:
    riego = _copia(tmp_path) / "tipos" / "riego.py"
    riego.write_text(riego.read_text(encoding="utf-8") + "from .tele import tipo_tele\n", encoding="utf-8")
    assert _importados(riego) - _permitidos(riego) == {(1, "tele")}


def test_el_orden_que_ve_el_modelo_y_lo_que_vale_un_tipo_desconocido() -> None:
    vistos = list(_TIPOS)
    # Los de siempre primero y en este orden; un tipo nuevo entra detrás sin tocar esta prueba.
    assert vistos[:9] == [
        "interruptor", "clima", "riego", "opcion", "boton", "sensor", "parlante", "automatizacion", "tele",
    ]
    assert "cortina" in vistos[9:]
    assert set(vistos) == set(TIPOS)
    for nombre, tipo in TIPOS.items():
        assert acciones(nombre) == tuple(tipo.acciones)
    assert (acciones("nada"), presupuesto("nada")) == ((), 10.0)
    assert opciones("nada") == servicios("nada") == scripts("nada") == frozenset()
    with pytest.raises(KeyError):
        dominios("nada")
