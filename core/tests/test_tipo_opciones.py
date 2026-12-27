"""Un tipo declara sus opciones: el núcleo las valida y las entrega sin conocerlas."""

from __future__ import annotations

import shutil
import subprocess
import sys
from pathlib import Path

import pytest

PAQUETE = Path(__file__).resolve().parents[1] / "nucleo"

JUGUETE = '''from .contrato import Accion, Opcion, Resultado, Tipo


async def _ejecutar(casa, accion, valor):
    return Resultado(True, f"velocidad {casa.opciones.get('marcha_de_prueba')}")


def _velocidad(valor):
    if type(valor) is not int or not 1 <= valor <= 5:
        raise ValueError("tiene que ser un entero de 1 a 5")


TIPO = Tipo(
    nombre="juguete",
    dominios=frozenset({"fan"}),
    acciones={"estado": Accion(lectura=True)},
    opciones={"marcha_de_prueba": Opcion(_velocidad)},
    ejecutar=_ejecutar,
)
'''

GUION = '''import asyncio

from nucleo.config import ConfigError, _dispositivos
from nucleo.dispositivos import ejecutar


class Casa:
    async def read(self, entidad, *, timeout_s):
        return {"state": "on", "attributes": {}}


def mensaje(**campos):
    try:
        _dispositivos({"ventilador": campos})
    except ConfigError as error:
        print(error)


JUGUETE = {"tipo": "juguete", "entidad": "fan.ejemplo"}
mensaje(**JUGUETE, marcha_de_prueba=9)
mensaje(**JUGUETE, marcha_de_prueb=3)
mensaje(tipo="interruptor", entidad="switch.ejemplo", marcha_de_prueba=3)
for campos in ({"marcha_de_prueba": 3}, {}):
    devices = _dispositivos({"ventilador": {**JUGUETE, **campos}})
    print(asyncio.run(ejecutar(Casa(), "ventilador", "estado", devices=devices)).spoken)
'''


def _con_juguete(tmp_path: Path, modulo: str) -> None:
    paquete = tmp_path / "nucleo"
    shutil.copytree(PAQUETE, paquete, ignore=shutil.ignore_patterns("__pycache__"))
    (paquete / "tipos" / "juguete.py").write_text(modulo, encoding="utf-8")
    lista = paquete / "tipos" / "__init__.py"
    lista.write_text(
        lista.read_text(encoding="utf-8") + "from . import juguete\nTIPOS[juguete.TIPO.nombre] = juguete.TIPO\n",
        encoding="utf-8",
    )


def _correr(tmp_path: Path, guion: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [sys.executable, "-c", guion], cwd=tmp_path, capture_output=True, text=True, timeout=60
    )


def test_la_opcion_de_un_tipo_nuevo_se_configura_se_rechaza_y_se_lee(tmp_path: Path) -> None:
    _con_juguete(tmp_path, JUGUETE)
    hecho = _correr(tmp_path, GUION)
    assert hecho.returncode == 0, hecho.stderr
    assert hecho.stdout.splitlines() == [
        "dispositivos.ventilador.marcha_de_prueba tiene que ser un entero de 1 a 5",
        'dispositivos.ventilador: clave desconocida "marcha_de_prueb" (¿querías "marcha_de_prueba"?);'
        " claves válidas: confirmar, descripcion, entidad, marcha_de_prueba, tipo",
        "dispositivos.ventilador.marcha_de_prueba solo vale para juguete",
        "velocidad 3",
        "velocidad None",
    ]


@pytest.mark.parametrize("clave", ["tipo", "entidad", "descripcion", "confirmar"])
def test_una_opcion_con_nombre_de_clave_comun_falla_al_importar(tmp_path: Path, clave: str) -> None:
    _con_juguete(tmp_path, JUGUETE.replace('"marcha_de_prueba": Opcion', f'"{clave}": Opcion'))
    hecho = _correr(tmp_path, "import nucleo.dispositivos")
    assert hecho.returncode != 0
    assert f"juguete: la opción '{clave}' es una clave común" in hecho.stderr
