"""Presencia de cert.pem y key.pem, y clave cifrada: el arranque y --check, mismo veredicto."""

from __future__ import annotations

import os
import subprocess
import sys
from pathlib import Path

import pytest
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec

from nucleo.__main__ import main
from nucleo.tlsutil import load_or_create, load_pair, pin_of_certificate
from test_config_check import _config, _foto

HOST = "192.0.2.10"


def _arrancar(data: Path) -> str:
    """Lo que hace CoreServer.start con el par; devuelve el pin."""
    return pin_of_certificate(load_pair(*load_or_create(data, HOST))[1])


def _data(tmp_path: Path) -> tuple[Path, str]:
    data = tmp_path / "data"
    return data, _arrancar(data)


def _check(tmp_path: Path) -> int:
    return main(["--config", str(_config(tmp_path)), "--check"])


@pytest.mark.parametrize("modo", [0o600, 0o400])
def test_clave_sin_certificado_reemite_con_la_misma_clave(tmp_path: Path, modo: int) -> None:
    data, pin = _data(tmp_path)
    (data / "cert.pem").unlink()
    (data / "key.pem").chmod(modo)
    antes = _foto(data)

    assert _check(tmp_path) == 0
    assert _foto(data) == antes

    assert _arrancar(data) == pin
    assert _foto(data)["key.pem"] == antes["key.pem"]
    assert (data / "cert.pem").is_file()


def test_certificado_sin_clave_no_arranca_ni_escribe(tmp_path: Path, capsys) -> None:
    data, _pin = _data(tmp_path)
    (data / "key.pem").unlink()
    antes = _foto(data)

    assert _check(tmp_path) == 1
    salida = capsys.readouterr()
    with pytest.raises(ValueError) as fallo:
        _arrancar(data)

    assert salida.out == ""
    assert salida.err == f"{fallo.value}\n"
    for texto in ("falta key.pem", "respaldo", "borras cert.pem", "par nuevo", "enrolar"):
        assert texto in salida.err
    assert _foto(data) == antes


def test_sin_certificado_ni_clave_genera_un_par(tmp_path: Path) -> None:
    assert _check(tmp_path) == 0
    assert not (tmp_path / "data").exists()
    assert _arrancar(tmp_path / "data").startswith("sha256/")


def test_con_el_par_completo_no_se_toca_nada(tmp_path: Path) -> None:
    data, pin = _data(tmp_path)
    antes = _foto(data)
    assert _check(tmp_path) == 0
    assert _arrancar(data) == pin
    assert _foto(data) == antes


@pytest.mark.parametrize("modo", [0o644, 0o000])
def test_clave_sin_certificado_sigue_exigiendo_permisos(tmp_path: Path, capsys, modo: int) -> None:
    data, _pin = _data(tmp_path)
    (data / "cert.pem").unlink()
    (data / "key.pem").chmod(modo)
    antes = data.joinpath("key.pem").lstat()

    assert _check(tmp_path) == 1
    with pytest.raises(ValueError, match="0600 o 0400"):
        _arrancar(data)

    assert "0600 o 0400" in capsys.readouterr().err
    assert data.joinpath("key.pem").lstat() == antes
    assert not (data / "cert.pem").exists()


def test_clave_rota_sin_certificado_no_arranca_ni_escribe(tmp_path: Path, capsys) -> None:
    data, _pin = _data(tmp_path)
    (data / "cert.pem").unlink()
    (data / "key.pem").write_text("x", encoding="utf-8")
    antes = _foto(data)

    assert _check(tmp_path) == 1
    with pytest.raises(ValueError) as fallo:
        _arrancar(data)

    assert capsys.readouterr().err == f"{fallo.value}\n"
    assert _foto(data) == antes


_PROBAR = """
import sys
from pathlib import Path
from nucleo.__main__ import main
from nucleo.tlsutil import load_or_create, load_pair
if sys.argv[1] == "check":
    sys.exit(main(["--config", sys.argv[2], "--check"]))
try:
    load_pair(*load_or_create(Path(sys.argv[2]), "192.0.2.10"))
except ValueError as exc:
    sys.exit(str(exc))
"""


@pytest.mark.parametrize("con_certificado", [True, False])
def test_clave_cifrada_falla_sin_pedir_contrasena(tmp_path: Path, con_certificado: bool) -> None:
    data, _pin = _data(tmp_path)
    clave = data / "key.pem"
    cargada = serialization.load_pem_private_key(clave.read_bytes(), password=None)
    clave.write_bytes(
        cargada.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.BestAvailableEncryption(b"contrasena-de-prueba"),
        )
    )
    if not con_certificado:
        (data / "cert.pem").unlink()
    antes = _foto(data)

    for orden in (["check", str(_config(tmp_path))], ["arranque", str(data)]):
        # Sesión nueva: sin terminal de control, un prompt no puede quedarse esperando.
        hecho = subprocess.run(
            [sys.executable, "-c", _PROBAR, *orden],
            cwd=Path(__file__).resolve().parents[1],
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            timeout=30,
            start_new_session=True,
        )
        assert hecho.returncode == 1
        assert hecho.stderr == "key.pem de server.data_dir está cifrada; Core necesita la clave sin contraseña\n"
    assert _foto(data) == antes


def test_un_corte_al_escribir_el_certificado_no_lo_deja_a_medias(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    data, pin = _data(tmp_path)
    (data / "cert.pem").unlink()
    clave = (data / "key.pem").read_bytes()
    reemplazar = os.replace

    def cortado(origen, destino):
        if Path(destino).name == "cert.pem":
            raise OSError("corte")
        reemplazar(origen, destino)

    with monkeypatch.context() as parche:
        parche.setattr(os, "replace", cortado)
        with pytest.raises(OSError, match="corte"):
            load_or_create(data, HOST)

    assert [ruta.name for ruta in data.iterdir()] == ["key.pem"]
    assert _arrancar(data) == pin
    assert (data / "key.pem").read_bytes() == clave


def test_enlace_roto_como_clave_no_se_reemplaza(tmp_path: Path, capsys) -> None:
    data = tmp_path / "data"
    data.mkdir()
    (data / "key.pem").symlink_to(tmp_path / "no-esta.pem")

    assert _check(tmp_path) == 1
    with pytest.raises(ValueError) as fallo:
        _arrancar(data)

    assert capsys.readouterr().err == f"{fallo.value}\n"
    assert "key.pem" in str(fallo.value)
    assert "enlace" in str(fallo.value)
    assert (data / "key.pem").is_symlink()
    assert [ruta.name for ruta in data.iterdir()] == ["key.pem"]


@pytest.mark.parametrize("con_certificado", [True, False])
def test_carpeta_como_clave_lo_dice(tmp_path: Path, capsys, con_certificado: bool) -> None:
    data, _pin = _data(tmp_path)
    (data / "key.pem").unlink()
    (data / "key.pem").mkdir()
    if not con_certificado:
        (data / "cert.pem").unlink()

    assert _check(tmp_path) == 1
    with pytest.raises(ValueError) as fallo:
        _arrancar(data)

    assert str(fallo.value) == "server.data_dir: key.pem es una carpeta"
    assert capsys.readouterr().err == f"{fallo.value}\n"


def test_enlace_que_resuelve_sigue_sirviendo(tmp_path: Path) -> None:
    data, pin = _data(tmp_path)
    (data / "key.pem").rename(tmp_path / "guardada.pem")
    (data / "key.pem").symlink_to(tmp_path / "guardada.pem")
    (data / "cert.pem").unlink()

    assert _check(tmp_path) == 0
    assert _arrancar(data) == pin
    assert (data / "key.pem").is_symlink()


def test_una_clave_que_no_es_rsa_se_rechaza(tmp_path: Path, capsys) -> None:
    data = tmp_path / "data"
    data.mkdir()
    clave = data / "key.pem"
    clave.write_bytes(
        ec.generate_private_key(ec.SECP256R1()).private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    clave.chmod(0o600)
    antes = _foto(data)

    assert _check(tmp_path) == 1
    with pytest.raises(ValueError, match="no es una clave RSA"):
        _arrancar(data)

    assert "no es una clave RSA" in capsys.readouterr().err
    assert _foto(data) == antes
