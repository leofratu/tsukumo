"""El archivo de la memoria local: durable, privado y sin pisar lo ilegible."""

from __future__ import annotations

import asyncio
import json
import logging
import os
from pathlib import Path
import stat
import threading

import pytest

from nucleo import memoria_local
from nucleo.config import ConfigError, load_config
from nucleo.ha import _MarcaEnvio
from nucleo.memoria import MAX_NOTAS, notas_para_instruccion
from nucleo.memoria_local import MemoriaLocal

from test_sin_home_assistant import _minimo


def _guardadas(ruta: Path) -> list[str]:
    return json.loads(ruta.read_text(encoding="utf-8"))["notas"]


async def test_lo_guardado_sobrevive_a_otro_arranque_y_nace_privado(tmp_path: Path) -> None:
    local = MemoriaLocal(tmp_path, clock=lambda: 0.0)
    assert await local.memoria_script("asistente_recordar", "una nota") is True

    assert await MemoriaLocal(tmp_path).memoria() == ["1970-01-01: una nota"]
    assert stat.S_IMODE(os.stat(local.ruta).st_mode) == 0o600
    assert [ruta.name for ruta in tmp_path.iterdir()] == ["memoria.json"]


@pytest.mark.parametrize(
    "contenido",
    [
        b"{roto",
        b"\xff\xfe",
        b"[]",
        b'{"version": 1, "notas": "una"}',
        b'{"version": 1, "notas": [1]}',
        b'{"version": 2, "notas": ["a"], "archivadas": ["b"]}',
        b'{"version": "1", "notas": ["a"]}',
        b'{"version": true, "notas": ["a"]}',
        b'{"notas": ["a"]}',
    ],
)
async def test_un_archivo_ilegible_se_aparta_y_se_avisa(
    tmp_path: Path, caplog: pytest.LogCaptureFixture, contenido: bytes
) -> None:
    ruta = tmp_path / "memoria.json"
    ruta.write_bytes(contenido)
    local = MemoriaLocal(tmp_path, clock=lambda: 7.0)

    with caplog.at_level(logging.WARNING, logger="nucleo"):
        assert await local.memoria_script("asistente_recordar", "nota nueva") is True

    assert (tmp_path / "memoria.corrupto-7.json").read_bytes() == contenido
    assert "memoria.corrupto-7.json" in caplog.text
    assert _guardadas(ruta) == ["1970-01-01: nota nueva"]


async def test_repetir_una_nota_la_devuelve_a_la_instruccion(tmp_path: Path) -> None:
    ahora = [0.0]
    local = MemoriaLocal(tmp_path, clock=lambda: ahora[0])
    for numero in range(MAX_NOTAS + 1):
        assert await local.memoria_script("asistente_recordar", f"nota {numero}")
    assert "1970-01-01: nota 0" not in notas_para_instruccion(await local.memoria())

    ahora[0] = 86_400.0
    assert await local.memoria_script("asistente_recordar", "nota 0")

    notas = await local.memoria()
    assert len(notas) == MAX_NOTAS + 1
    # Conserva su fecha; solo cambia de lugar.
    assert notas[-1] == "1970-01-01: nota 0"
    assert notas_para_instruccion(notas)[-1] == "1970-01-01: nota 0"


async def test_si_no_se_puede_apartar_no_se_sobrescribe(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    ruta = tmp_path / "memoria.json"
    ruta.write_bytes(b"{roto")

    def sin_permiso(self: Path, destino: Path) -> Path:
        raise PermissionError

    monkeypatch.setattr(Path, "rename", sin_permiso)
    envio = _MarcaEnvio()
    local = MemoriaLocal(tmp_path)

    assert await local.memoria_script("asistente_recordar", "nota", envio=envio) is False
    assert await local.memoria() is None
    assert envio.sent is False
    assert ruta.read_bytes() == b"{roto"


async def test_un_error_de_lectura_no_es_una_memoria_vacia(tmp_path: Path) -> None:
    (tmp_path / "memoria.json").mkdir()

    assert await MemoriaLocal(tmp_path).memoria() is None


async def test_con_el_disco_colgado_vence_el_plazo_y_no_se_apilan_hilos(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    soltar = threading.Event()
    escrituras: list[int] = []
    escribir = memoria_local.write_private

    def colgado(ruta: Path, payload: bytes) -> None:
        escrituras.append(threading.get_ident())
        soltar.wait(5)
        escribir(ruta, payload)

    monkeypatch.setattr(memoria_local, "write_private", colgado)
    local = MemoriaLocal(tmp_path, clock=lambda: 0.0)
    primero, segundo = _MarcaEnvio(), _MarcaEnvio()
    try:
        assert not await local.memoria_script("asistente_recordar", "uno", 0.2, primero)
        assert not await local.memoria_script("asistente_recordar", "dos", 0.05, segundo)
    finally:
        soltar.set()

    # El primero ya salió hacia el disco; el segundo ni empezó.
    assert (primero.sent, segundo.sent) == (True, False)
    assert await asyncio.wait_for(local.memoria(), 5) == ["1970-01-01: uno"]
    assert escrituras != [threading.get_ident()]
    assert len(escrituras) == 1


@pytest.mark.parametrize(
    ("tabla", "esperado"),
    [("", True), ('[memoria]\ndonde = "local"\n', True)],
)
def test_sin_home_assistant_la_memoria_es_local(tmp_path: Path, tabla: str, esperado: bool) -> None:
    assert load_config(_minimo(tmp_path, extra=tabla)).memoria_local is esperado


_CASA = """
[home_assistant]
url = "http://127.0.0.1:9"
token_file = {token!r}
control_flag_entity = "input_boolean.asistente_control"
timeout_seconds = 2
"""


@pytest.mark.parametrize(
    ("tabla", "local"),
    [
        ("", False),
        ('[memoria]\ndonde = "home_assistant"\n', False),
        ('[memoria]\ndonde = "local"\n', True),
    ],
)
def test_con_home_assistant_solo_es_local_si_se_pide(
    tmp_path: Path, tabla: str, local: bool
) -> None:
    casa = _CASA.format(token=str(tmp_path / "clave"))
    config = load_config(_minimo(tmp_path, extra=casa + tabla))
    assert config.memoria_local is local
    assert config.con_memoria is True


@pytest.mark.parametrize(
    ("tabla", "error"),
    [
        ('[memoria]\ndonde = "home_assistant"\n', r"falta la tabla home_assistant.*\[memoria\]"),
        ('[memoria]\ndonde = "nube"\n', "memoria.donde"),
        ('[memoria]\ndnde = "local"\n', 'clave desconocida "dnde"'),
    ],
)
def test_memoria_mal_configurada_no_arranca(tmp_path: Path, tabla: str, error: str) -> None:
    with pytest.raises(ConfigError, match=error):
        load_config(_minimo(tmp_path, extra=tabla))


async def test_una_escritura_que_falla_pasado_el_plazo_deja_registro(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    soltar = threading.Event()

    def _falla_tarde(*_args: object) -> None:
        soltar.wait(5)
        raise PermissionError("la nota secreta")

    monkeypatch.setattr(memoria_local, "write_private", _falla_tarde)
    local = MemoriaLocal(tmp_path)
    with caplog.at_level(logging.WARNING, logger="nucleo"):
        assert await local.memoria_script("asistente_recordar", "la nota secreta", timeout_s=0.05) is False
        assert caplog.records == []
        soltar.set()
        # La lectura espera el candado: cuando vuelve, la escritura ya terminó.
        assert await local.memoria(timeout_s=5) == []

    assert [r.getMessage() for r in caplog.records] == [
        "memoria: no se pudo guardar (PermissionError)"
    ]


async def test_una_escritura_que_falla_a_tiempo_deja_una_sola_linea(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    def _falla(*_args: object) -> None:
        raise PermissionError("la nota secreta")

    monkeypatch.setattr(memoria_local, "write_private", _falla)
    local = MemoriaLocal(tmp_path)
    with caplog.at_level(logging.WARNING):
        assert await local.memoria_script("asistente_recordar", "la nota secreta") is False
        assert await local.memoria() == []

    assert [r.getMessage() for r in caplog.records] == [
        "memoria: no se pudo guardar (PermissionError)"
    ]
