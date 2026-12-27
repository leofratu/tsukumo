"""El registro de idiomas no carga ninguno al importarse.

Así un tipo de aparato o un proveedor de voz declara su dataclass `Frases` en su
propio módulo, y su archivo de textos la importa, sin ciclo.
"""

from __future__ import annotations

from pathlib import Path
import shutil
import subprocess
import sys

import pytest

PAQUETE = Path(__file__).resolve().parents[1] / "nucleo"

TIPO = '''
from dataclasses import dataclass

from .idiomas import textos


@dataclass(frozen=True)
class Frases:
    abierta: str


def frases() -> Frases:
    return textos().tipos["juguete"]
'''
TEXTOS_DEL_TIPO = '''
from ....juguete_tipo import Frases

TEXTOS = Frases(abierta="abierta")
'''
REGISTRO_DEL_TIPO = '''
from dataclasses import replace as _replace

from .tipos import juguete as _juguete

TEXTOS = _replace(TEXTOS, tipos={"juguete": _juguete.TEXTOS})
'''


def _python(raiz: Path, codigo: str) -> None:
    hecho = subprocess.run(
        [sys.executable, "-c", codigo], cwd=raiz, capture_output=True, text=True, timeout=60
    )
    assert hecho.returncode == 0, hecho.stderr


@pytest.fixture
def con_un_tipo(tmp_path: Path) -> Path:
    """Copia del paquete con un tipo de juguete, puesto como dice el README."""
    paquete = tmp_path / "nucleo"
    shutil.copytree(PAQUETE, paquete, ignore=shutil.ignore_patterns("__pycache__"))
    (paquete / "juguete_tipo.py").write_text(TIPO, encoding="utf-8")
    tipos = paquete / "idiomas" / "es" / "tipos"
    tipos.mkdir(exist_ok=True)
    (tipos / "__init__.py").touch()
    (tipos / "juguete.py").write_text(TEXTOS_DEL_TIPO, encoding="utf-8")
    with (paquete / "idiomas" / "es" / "__init__.py").open("a", encoding="utf-8") as es:
        es.write(REGISTRO_DEL_TIPO)
    return tmp_path


@pytest.mark.parametrize(
    "importaciones",
    [
        "from nucleo import juguete_tipo\nfrom nucleo import idiomas",
        "from nucleo import idiomas\nidiomas.usar('es')\nfrom nucleo import juguete_tipo",
    ],
    ids=["primero-el-tipo", "primero-el-idioma"],
)
def test_un_tipo_y_sus_textos_cargan_en_los_dos_ordenes(con_un_tipo: Path, importaciones: str) -> None:
    _python(con_un_tipo, f"{importaciones}\nassert juguete_tipo.frases().abierta == 'abierta'")


def test_importar_el_registro_no_carga_ningun_idioma() -> None:
    _python(
        PAQUETE.parent,
        "import sys\nimport nucleo.idiomas\n"
        "assert 'nucleo.idiomas.es' not in sys.modules",
    )
