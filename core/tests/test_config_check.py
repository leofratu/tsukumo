"""`--check` valida la configuración y sale, sin arrancar nada."""

from __future__ import annotations

import socket
from pathlib import Path

import pytest

from nucleo import idiomas
from nucleo.__main__ import main
from nucleo.tlsutil import load_or_create

from ejemplo import con_casa

CORE = Path(__file__).resolve().parents[1]
SECRETOS = {"gemini_key": "secreto-gemini", "openai_key": "secreto-openai", "ha_token": "secreto-ha"}


def _config(tmp_path: Path, viejo: str = "", nuevo: str = "") -> Path:
    texto = con_casa((CORE / "config.example.toml").read_text(encoding="utf-8"))
    for nombre, valor in SECRETOS.items():
        clave = tmp_path / nombre
        clave.write_text(f"{valor}\n", encoding="utf-8")
        clave.chmod(0o600)
        texto = texto.replace(f"/run/secrets/{nombre}", str(clave))
    texto = texto.replace("/var/lib/nucleo", str(tmp_path / "data"))
    assert viejo in texto
    path = tmp_path / "config.toml"
    path.write_text(texto.replace(viejo, nuevo, 1), encoding="utf-8")
    return path


@pytest.fixture(autouse=True)
def _sin_red(monkeypatch: pytest.MonkeyPatch) -> None:
    def prohibido(*args, **kwargs):
        raise AssertionError("--check no abre sockets")

    monkeypatch.setattr(socket.socket, "bind", prohibido)
    monkeypatch.setattr(socket.socket, "connect", prohibido)
    monkeypatch.setattr(socket, "getaddrinfo", prohibido)


def test_check_con_configuracion_buena_sale_con_0_sin_tocar_data_dir(tmp_path: Path, capsys) -> None:
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 0
    salida = capsys.readouterr()
    assert salida.out == "configuración válida (idioma: es)\n"
    assert not (tmp_path / "data").exists()
    assert not any(valor in salida.out + salida.err for valor in SECRETOS.values())


@pytest.mark.parametrize(
    ("viejo", "nuevo", "mensaje"),
    [
        ("por_dia = 10", "por_dias = 1", '"por_dias"'),
        ('host = "192.0.2.10"', 'host = "0.0.0.0"', "todas las interfaces"),
        ('timezone = "America/Santiago"', 'timezone = "Zona/Inexistente"', "budget.timezone"),
    ],
)
def test_check_con_configuracion_mala_falla_con_el_mensaje(
    tmp_path: Path, capsys, viejo: str, nuevo: str, mensaje: str
) -> None:
    assert main(["--config", str(_config(tmp_path, viejo, nuevo)), "--check"]) == 1
    salida = capsys.readouterr()
    assert mensaje in salida.err
    assert salida.out == ""
    assert not (tmp_path / "data").exists()
    assert not any(valor in salida.err for valor in SECRETOS.values())


def _foto(raiz: Path) -> dict[str, tuple]:
    return {
        str(ruta.relative_to(raiz)): (
            ruta.lstat().st_mode,
            ruta.lstat().st_mtime_ns,
            ruta.read_bytes() if ruta.is_file() else None,
        )
        for ruta in [raiz, *raiz.rglob("*")]
    }


def _data_con_certificado(tmp_path: Path, modo_clave: int) -> Path:
    data = tmp_path / "data"
    load_or_create(data, "192.0.2.10")  # --check carga el par: tiene que ser real
    (data / "devices.json").write_text("devices.json", encoding="utf-8")
    (data / "key.pem").chmod(modo_clave)
    return data


@pytest.mark.parametrize("modo", [0o600, 0o400])
def test_check_no_modifica_nada_en_data_dir(tmp_path: Path, modo: int) -> None:
    data = _data_con_certificado(tmp_path, modo)
    antes = _foto(data)
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 0
    assert _foto(data) == antes


def test_check_rechaza_la_clave_privada_con_permisos_abiertos(tmp_path: Path, capsys) -> None:
    data = _data_con_certificado(tmp_path, 0o644)
    antes = _foto(data)
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 1
    assert capsys.readouterr().err == "la clave privada tiene que ser 0600 o 0400\n"
    assert _foto(data) == antes


@pytest.mark.parametrize("sufijo", ["", "/sub/data"])
def test_check_rechaza_un_data_dir_que_choca_con_un_archivo(tmp_path: Path, capsys, sufijo: str) -> None:
    (tmp_path / "ocupado").write_text("x", encoding="utf-8")
    path = _config(tmp_path, f'{tmp_path / "data"}"', f'{tmp_path / "ocupado"}{sufijo}"')
    assert main(["--config", str(path), "--check"]) == 1
    assert capsys.readouterr().err == "server.data_dir no es un directorio\n"


def test_check_rechaza_un_data_dir_que_es_un_enlace_roto(tmp_path: Path, capsys) -> None:
    (tmp_path / "data").symlink_to(tmp_path / "no-existe")
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 1
    assert capsys.readouterr().err == "server.data_dir no es un directorio\n"
    assert not (tmp_path / "no-existe").exists()


@pytest.mark.parametrize("sufijo", ["", "/sub/data"])
def test_check_rechaza_un_data_dir_sin_permiso_de_escritura(tmp_path: Path, capsys, sufijo: str) -> None:
    cerrado = tmp_path / "cerrado"
    cerrado.mkdir(mode=0o500)
    path = _config(tmp_path, f'{tmp_path / "data"}"', f'{cerrado}{sufijo}"')
    assert main(["--config", str(path), "--check"]) == 1
    assert capsys.readouterr().err == "server.data_dir no se puede escribir\n"
    assert not any(cerrado.iterdir())


@pytest.mark.parametrize("puerto", ["70000", "-1"])
@pytest.mark.parametrize("origen", ["toml", "argumento"])
def test_check_rechaza_un_puerto_fuera_de_rango(tmp_path: Path, capsys, origen: str, puerto: str) -> None:
    if origen == "toml":
        argumentos = ["--config", str(_config(tmp_path, "port = 8443", f"port = {puerto}"))]
    else:
        argumentos = ["--config", str(_config(tmp_path)), f"--port={puerto}"]
    assert main([*argumentos, "--check"]) == 1
    assert capsys.readouterr().err == "server.port tiene que ser un puerto\n"


@pytest.mark.parametrize("orden", [["--enroll", "tablet"], ["--enroll"], ["--revoke", "tablet"], ["--revoke"]])
def test_check_no_se_combina_con_enroll_ni_revoke(tmp_path: Path, capsys, orden: list[str]) -> None:
    data = tmp_path / "data"
    assert main(["--enroll", "tablet", "--data", str(data)]) == 0
    capsys.readouterr()
    antes = _foto(data)
    assert main(["--config", str(_config(tmp_path)), "--check", *orden, "--data", str(data)]) == 1
    salida = capsys.readouterr()
    assert salida.err == "--check no se combina con --enroll ni --revoke\n"
    assert salida.out == ""
    assert _foto(data) == antes


def test_check_falla_si_el_idioma_elegido_no_carga(
    tmp_path: Path, capsys, monkeypatch: pytest.MonkeyPatch
) -> None:
    def incompleto():
        raise TypeError("falta un texto del idioma")

    monkeypatch.setitem(idiomas.IDIOMAS, "es", incompleto)
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 1
    salida = capsys.readouterr()
    assert "falta un texto del idioma" in salida.err
    assert salida.out == ""
    assert not (tmp_path / "data").exists()
