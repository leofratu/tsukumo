"""Errores de configuración: ni muestran contenido ni se callan."""

from __future__ import annotations

from pathlib import Path
import traceback

import pytest

from nucleo.__main__ import main
from nucleo.config import ConfigError, load_config
from nucleo.tlsutil import load_or_create

from test_config_check import _config, _foto


def _falla(path: Path, capsys) -> str:
    """El mismo error al cargar y con `--check`."""
    with pytest.raises(ConfigError) as caught:
        load_config(path)
    mensaje = str(caught.value)
    assert main(["--config", str(path), "--check"]) == 1
    salida = capsys.readouterr()
    assert salida.err == f"{mensaje}\n"
    assert salida.out == ""
    return mensaje


CLAVE_DE = {"gemini_key": "gemini.key_file", "ha_token": "home_assistant.token_file"}


@pytest.mark.parametrize("secreto", ["gemini_key", "ha_token"])
def test_secreto_que_no_es_utf8_nombra_el_archivo_sin_mostrarlo(tmp_path: Path, capsys, secreto: str) -> None:
    path = _config(tmp_path)
    (tmp_path / secreto).write_bytes(b"abc\xffdef\n")
    assert _falla(path, capsys) == f"{CLAVE_DE[secreto]}: el archivo de secreto {tmp_path / secreto} no es UTF-8"


def test_configuracion_que_no_es_utf8_no_muestra_el_byte(tmp_path: Path, capsys) -> None:
    path = _config(tmp_path)
    path.write_bytes(path.read_bytes() + b"# \xff\n")
    assert _falla(path, capsys) == "no se pudo leer la configuración"


@pytest.mark.parametrize("control", ["\x00", "\t", "\x1b", "\x7f", "\x85"])
def test_secreto_con_caracter_de_control_no_carga(tmp_path: Path, capsys, control: str) -> None:
    path = _config(tmp_path)
    # \x85 parte la línea para str.splitlines, pero aquí queda en medio del token.
    (tmp_path / "ha_token").write_text(f"abc{control}def\n", encoding="utf-8")
    assert _falla(path, capsys) == f"{CLAVE_DE['ha_token']}: el archivo de secreto {tmp_path / 'ha_token'} tiene un carácter de control"


@pytest.mark.parametrize(
    ("provider", "tabla", "valor"),
    [
        ("gemini", "sideband", 'sideband = "x"'),
        ("gemini", "sideband", "[[sideband]]"),
        ("gemini", "openai", 'openai = "x"'),
        ("gemini", "openai", "[[openai]]"),
        ("openai", "gemini", 'gemini = "x"'),
        ("openai", "gemini", "[[gemini]]"),
    ],
)
def test_tabla_que_no_es_tabla_no_se_ignora(
    tmp_path: Path, capsys, provider: str, tabla: str, valor: str
) -> None:
    path = _config(tmp_path, 'provider = "gemini"', f'provider = "{provider}"')
    antes, resto = path.read_text(encoding="utf-8").split(f"[{tabla}]\n")
    resto = resto[resto.index("\n[") :] if "\n[" in resto else ""
    texto = antes + resto
    # Una clave suelta solo puede ir antes de la primera tabla.
    texto = f"{texto}\n{valor}\n" if valor.startswith("[[") else f"{valor}\n{texto}"
    path.write_text(texto, encoding="utf-8")
    assert _falla(path, capsys) == f"{tabla} tiene que ser una tabla"


CLAVES_DE_SECRETO = [
    ("gemini", "gemini.key_file", "gemini_key"),
    ("openai", "openai.key_file", "openai_key"),
    ("gemini", "home_assistant.token_file", "ha_token"),
]


@pytest.mark.parametrize(("provider", "clave", "archivo"), CLAVES_DE_SECRETO)
@pytest.mark.parametrize("falla", ["falta", "no_se_lee", "abierto"])
def test_secreto_inaccesible_dice_tabla_clave_y_ruta_sin_el_contenido(
    tmp_path: Path, capsys, monkeypatch: pytest.MonkeyPatch, provider: str, clave: str, archivo: str, falla: str
) -> None:
    path = _config(tmp_path, 'provider = "gemini"', f'provider = "{provider}"')
    secreto = tmp_path / archivo
    contenido = secreto.read_text(encoding="utf-8").strip()
    motivo = "no se pudo leer un archivo de secreto"
    if falla == "falta":
        secreto.unlink()
    elif falla == "abierto":
        secreto.chmod(0o644)
        motivo = "un archivo de secreto tiene que ser 0600 o 0400"
    else:
        real = Path.read_text

        def negado(self, *args, **kwargs):
            if self == secreto:
                raise PermissionError("sin lectura")
            return real(self, *args, **kwargs)

        monkeypatch.setattr(Path, "read_text", negado)
    mensaje = _falla(path, capsys)
    assert mensaje == f"{clave}: {motivo}: {secreto}"
    assert contenido not in mensaje


SIN_RUTA = "el valor no parece una ruta: ahí va la ruta de un archivo, no la clave misma"
PEGADA = "sk-ficticia-de-prueba"


def _con_la_clave_pegada(tmp_path: Path, provider: str, archivo: str, valor: str) -> Path:
    path = _config(tmp_path, 'provider = "gemini"', f'provider = "{provider}"')
    texto = path.read_text(encoding="utf-8")
    ruta = str(tmp_path / archivo)
    assert texto.count(ruta) == 1
    path.write_text(texto.replace(ruta, valor), encoding="utf-8")
    return path


@pytest.mark.parametrize(("provider", "clave", "archivo"), CLAVES_DE_SECRETO)
@pytest.mark.parametrize(
    ("falla", "motivo"),
    [
        ("falta", "no se pudo leer un archivo de secreto"),
        ("largo", "no se pudo leer un archivo de secreto"),
        ("no_se_lee", "no se pudo leer un archivo de secreto"),
        ("abierto", "un archivo de secreto tiene que ser 0600 o 0400"),
        ("no_utf8", "el archivo de secreto no es UTF-8"),
        ("control", "el archivo de secreto tiene un carácter de control"),
    ],
)
def test_una_clave_pegada_en_lugar_de_la_ruta_no_se_muestra(
    tmp_path: Path, capsys, monkeypatch: pytest.MonkeyPatch,
    provider: str, clave: str, archivo: str, falla: str, motivo: str,
) -> None:
    # "largo" pasa el límite de un nombre de archivo: stat falla con otro error.
    valor = PEGADA * 20 if falla == "largo" else PEGADA
    path = _con_la_clave_pegada(tmp_path, provider, archivo, valor)
    monkeypatch.chdir(tmp_path)
    if falla not in ("falta", "largo"):
        secreto = Path(valor)
        secreto.write_bytes({"no_utf8": b"abc\xffdef\n", "control": b"abc\tdef\n"}.get(falla, b"valor\n"))
        secreto.chmod(0o644 if falla == "abierto" else 0o600)
    if falla == "no_se_lee":
        real = Path.read_text

        def negado(self, *args, **kwargs):
            if str(self) == valor:
                raise PermissionError(13, "sin lectura", str(self))
            return real(self, *args, **kwargs)

        monkeypatch.setattr(Path, "read_text", negado)
    assert _falla(path, capsys) == f"{clave}: {motivo}; {SIN_RUTA}"
    with pytest.raises(ConfigError) as caught:
        load_config(path)
    assert caught.value.__cause__ is None
    assert PEGADA[:8] not in "".join(traceback.format_exception(caught.value))


@pytest.mark.parametrize(("provider", "clave", "archivo"), CLAVES_DE_SECRETO)
@pytest.mark.parametrize("prefijo", ["./", "../", "~/"])
def test_una_ruta_relativa_con_prefijo_se_muestra_como_se_escribio(
    tmp_path: Path, capsys, provider: str, clave: str, archivo: str, prefijo: str
) -> None:
    valor = f"{prefijo}no-existe"
    path = _con_la_clave_pegada(tmp_path, provider, archivo, valor)
    # Path quita el "./" inicial; lo que decide es lo que está escrito.
    assert _falla(path, capsys) == f"{clave}: no se pudo leer un archivo de secreto: {Path(valor)}"


@pytest.mark.parametrize(("provider", "clave", "archivo"), CLAVES_DE_SECRETO)
def test_una_ruta_relativa_sin_prefijo_que_existe_se_lee(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, provider: str, clave: str, archivo: str
) -> None:
    path = _con_la_clave_pegada(tmp_path, provider, archivo, archivo)
    monkeypatch.chdir(tmp_path)
    load_config(path)


def _data_real(tmp_path: Path) -> Path:
    data = tmp_path / "data"
    load_or_create(data, "192.0.2.10")
    return data


def _falla_check(tmp_path: Path, capsys, mensaje: str) -> None:
    data = tmp_path / "data"
    antes = _foto(data)
    assert main(["--config", str(_config(tmp_path)), "--check"]) == 1
    salida = capsys.readouterr()
    assert salida.err == f"{mensaje}\n"
    assert salida.out == ""
    assert _foto(data) == antes


@pytest.mark.parametrize("archivo", ["cert.pem", "key.pem"])
def test_check_rechaza_un_certificado_o_clave_corruptos(tmp_path: Path, capsys, archivo: str) -> None:
    (_data_real(tmp_path) / archivo).write_text("corrupto", encoding="utf-8")
    _falla_check(tmp_path, capsys, "cert.pem y key.pem de server.data_dir no se pueden cargar como par")


def test_check_rechaza_una_clave_que_no_es_del_certificado(tmp_path: Path, capsys) -> None:
    data = _data_real(tmp_path)
    load_or_create(tmp_path / "otro", "192.0.2.10")
    (data / "key.pem").write_bytes((tmp_path / "otro" / "key.pem").read_bytes())
    _falla_check(tmp_path, capsys, "cert.pem y key.pem de server.data_dir no se pueden cargar como par")


@pytest.mark.parametrize("archivo", ["cert.pem", "key.pem"])
@pytest.mark.parametrize("con_pareja", [True, False])
def test_check_rechaza_una_carpeta_en_lugar_del_archivo(
    tmp_path: Path, capsys, archivo: str, con_pareja: bool
) -> None:
    data = _data_real(tmp_path)
    (data / archivo).unlink()
    (data / archivo).mkdir()
    if not con_pareja:
        (data / ("key.pem" if archivo == "cert.pem" else "cert.pem")).unlink()
    _falla_check(tmp_path, capsys, f"server.data_dir: {archivo} es una carpeta")


@pytest.mark.parametrize(
    ("provider", "clave", "archivo"),
    [*CLAVES_DE_SECRETO, ("gemini", "server.data_dir", "data")],
)
@pytest.mark.parametrize("escrito", ["/ficticia\\u0000ruta", "~ficticia\\u0000/ruta", "ficticia\\u0000ruta"])
def test_una_ruta_con_nul_es_error_de_configuracion_sin_el_valor(
    tmp_path: Path, capsys, provider: str, clave: str, archivo: str, escrito: str
) -> None:
    path = _config(tmp_path, 'provider = "gemini"', f'provider = "{provider}"')
    texto = path.read_text(encoding="utf-8")
    # El TOML puede citar con comillas simples, que no interpretan \u0000.
    ruta = str(tmp_path / archivo)
    citada = next(c for c in (f'"{ruta}"', f"'{ruta}'") if c in texto)
    path.write_text(texto.replace(citada, f'"{escrito}"'), encoding="utf-8")

    with pytest.raises(ConfigError) as caught:
        load_config(path)

    assert str(caught.value) == f"{clave}: la ruta tiene un carácter NUL"
    assert caught.value.__context__ is None
    assert caught.value.__cause__ is None
    assert _falla(path, capsys) == str(caught.value)
