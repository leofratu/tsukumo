"""Las rutas de la configuración: qué parece una y qué se muestra de ella."""

from __future__ import annotations

from pathlib import Path

import pytest

from nucleo.config import ConfigError
from nucleo.tablas import _secret

from test_config_claves import _cargar, _ejemplo

_DATOS = 'data_dir = "/var/lib/nucleo"'


def _con_datos(tmp_path: Path, valor: str) -> str:
    texto = _ejemplo(tmp_path)
    assert _DATOS in texto
    return texto.replace(_DATOS, f'data_dir = "{valor}"')


@pytest.mark.parametrize("pegado", ["clave-pegada-por-error", "clave" * 200])
def test_data_dir_que_no_parece_ruta_no_carga_ni_se_muestra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, pegado: str
) -> None:
    monkeypatch.chdir(tmp_path)

    with pytest.raises(ConfigError, match=r"^server\.data_dir: ") as caught:
        _cargar(tmp_path, _con_datos(tmp_path, pegado))

    assert "clave" not in str(caught.value)


@pytest.mark.parametrize("valor", ["datos", "./nueva", "../nueva", "."])
def test_data_dir_relativo_sigue_valiendo(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, valor: str
) -> None:
    (tmp_path / "datos").mkdir()
    monkeypatch.chdir(tmp_path)

    assert _cargar(tmp_path, _con_datos(tmp_path, valor)).data_dir == Path(valor)


def test_data_dir_de_un_usuario_que_no_existe_no_carga(tmp_path: Path) -> None:
    with pytest.raises(ConfigError, match=r"^server\.data_dir: "):
        _cargar(tmp_path, _con_datos(tmp_path, "~usuario-que-no-existe/datos"))


def _sin_data_dir(tmp_path: Path) -> str:
    texto = _ejemplo(tmp_path)
    assert _DATOS + "\n" in texto
    return texto.replace(_DATOS + "\n", "")


def test_data_dir_ausente_usa_la_carpeta_nueva(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    casa = tmp_path / "casa"
    casa.mkdir()
    monkeypatch.setenv("HOME", str(casa))

    config = _cargar(tmp_path, _sin_data_dir(tmp_path))

    assert config.data_dir == casa / ".local" / "share" / "nucleo"


def test_data_dir_ausente_no_arranca_en_blanco_si_solo_existe_la_carpeta_vieja(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    casa = tmp_path / "casa"
    vieja = casa / ".local" / "share" / "jarvis-core"
    vieja.mkdir(parents=True)
    (vieja / "devices.json").write_text("[]\n", encoding="utf-8")
    nueva = casa / ".local" / "share" / "nucleo"
    monkeypatch.setenv("HOME", str(casa))

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _sin_data_dir(tmp_path))

    mensaje = str(caught.value)
    assert str(vieja) in mensaje
    assert str(nueva) in mensaje
    assert f"mv {vieja} {nueva}" in mensaje
    assert not nueva.exists()


def test_data_dir_nueva_configurada_no_arranca_en_blanco_si_existe_la_hermana_vieja(
    tmp_path: Path,
) -> None:
    vieja = tmp_path / "jarvis-core"
    vieja.mkdir()
    nueva = tmp_path / "nucleo"

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_datos(tmp_path, str(nueva)))

    assert str(vieja) in str(caught.value)
    assert str(nueva) in str(caught.value)
    assert not nueva.exists()


def test_data_dir_ausente_con_ambas_carpetas_no_arranca_sin_migrar(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    casa = tmp_path / "casa"
    vieja = casa / ".local" / "share" / "jarvis-core"
    nueva = casa / ".local" / "share" / "nucleo"
    vieja.mkdir(parents=True)
    nueva.mkdir(parents=True)
    monkeypatch.setenv("HOME", str(casa))

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _sin_data_dir(tmp_path))

    mensaje = str(caught.value)
    assert str(vieja) in mensaje
    assert str(nueva) in mensaje
    assert f"mv {vieja} {nueva}" not in mensaje
    assert "mv " not in mensaje


def test_data_dir_que_apunta_a_la_vieja_sigue_valiendo_con_la_nueva_al_lado(
    tmp_path: Path,
) -> None:
    vieja = tmp_path / "jarvis-core"
    vieja.mkdir()
    (tmp_path / "nucleo").mkdir()

    assert _cargar(tmp_path, _con_datos(tmp_path, str(vieja))).data_dir == vieja


def test_el_freno_no_se_esquiva_con_rutas_equivalentes(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from nucleo.fsutil import revisar_migracion

    vieja = tmp_path / "jarvis-core"
    vieja.mkdir()
    nueva = tmp_path / "nucleo"
    for ruta in (nueva / "sub" / "..", Path(f"{nueva}/")):
        with pytest.raises(ValueError) as caught:
            revisar_migracion(ruta)
        assert str(vieja) in str(caught.value)
        assert str(nueva) in str(caught.value)

    nueva.mkdir()
    monkeypatch.chdir(nueva)
    with pytest.raises(ValueError) as caught:
        revisar_migracion(Path("."))
    assert str(vieja) in str(caught.value)
    assert str(nueva) in str(caught.value)
    assert "mv " not in str(caught.value)


def test_el_freno_no_se_aplica_a_una_carpeta_con_otro_nombre(tmp_path: Path) -> None:
    from nucleo.fsutil import revisar_migracion

    (tmp_path / "jarvis-core").mkdir()
    otra = tmp_path / "otra"

    revisar_migracion(otra)
    assert not otra.exists()


def test_enroll_no_esquiva_el_freno_y_no_crea_la_carpeta_nueva(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    from nucleo.devices import enroll

    casa = tmp_path / "casa"
    vieja = casa / ".local" / "share" / "jarvis-core"
    nueva = casa / ".local" / "share" / "nucleo"
    vieja.mkdir(parents=True)
    (vieja / "devices.json").write_text('{"devices": []}\n', encoding="utf-8")
    monkeypatch.setenv("HOME", str(casa))

    with pytest.raises(ValueError) as caught:
        enroll(nueva, "tablet")

    assert str(vieja) in str(caught.value)
    assert str(nueva) in str(caught.value)
    assert not nueva.exists()
    with pytest.raises(ConfigError):
        _cargar(tmp_path, _sin_data_dir(tmp_path))


_CLAVE = 'key_file = "{}"'


def _con_archivo(tmp_path: Path, clave: str, valor: object) -> str:
    texto = _ejemplo(tmp_path)
    viejo = f'{clave} = "{tmp_path / _NOMBRES[clave]}"'
    assert viejo in texto
    return texto.replace(viejo, f'{clave} = "{valor}"', 1)


_NOMBRES = {"key_file": "gemini_key", "token_file": "ha_token"}
_TABLAS = {"key_file": "gemini", "token_file": "home_assistant"}


def _malo(tmp_path: Path, que: str) -> Path:
    ruta = tmp_path / que
    if que == "carpeta":
        ruta.mkdir()
    else:
        ruta.write_text("")
        ruta.chmod(0o600)
    return ruta


@pytest.mark.parametrize("que", ["carpeta", "vacio"])
@pytest.mark.parametrize("clave", ["key_file", "token_file"])
def test_secreto_que_es_carpeta_o_vacio_dice_tabla_clave_y_ruta(
    tmp_path: Path, clave: str, que: str
) -> None:
    ruta = _malo(tmp_path, que)

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_archivo(tmp_path, clave, ruta))

    mensaje = str(caught.value)
    assert mensaje.startswith(f"{_TABLAS[clave]}.{clave}: ")
    assert mensaje.endswith(f": {ruta}")


@pytest.mark.parametrize("que", ["carpeta", "vacio"])
def test_secreto_que_es_carpeta_o_vacio_sin_forma_de_ruta_no_se_muestra(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, que: str
) -> None:
    _malo(tmp_path, que)
    monkeypatch.chdir(tmp_path)

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_archivo(tmp_path, "key_file", que))

    mensaje = str(caught.value)
    assert mensaje.startswith("gemini.key_file: ")
    assert f": {que}" not in mensaje


@pytest.mark.parametrize(
    "caso", ["no_existe", "pegada_larga", "no_utf8", "sin_permiso"]
)
def test_el_error_de_un_secreto_no_arrastra_el_original(tmp_path: Path, caso: str) -> None:
    ruta = tmp_path / "secreto"
    valor = str(ruta)
    if caso == "pegada_larga":
        valor = "clave" * 200
    elif caso in ("no_utf8", "sin_permiso"):
        ruta.write_bytes(b"clave\xff")
        ruta.chmod(0o600)
    with pytest.MonkeyPatch.context() as parche:
        if caso == "sin_permiso":
            def _negado(*_args, **_kwargs) -> str:
                raise PermissionError(13, "negado", valor)

            parche.setattr(Path, "read_text", _negado)
        with pytest.raises(ConfigError) as caught:
            _secret(valor, "gemini.key_file")

    assert caught.value.__context__ is None
    assert caught.value.__cause__ is None


def test_key_file_y_token_file_expanden_la_tilde(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("HOME", str(tmp_path))
    texto = _con_archivo(tmp_path, "key_file", "~/gemini_key")
    texto = texto.replace(f'token_file = "{tmp_path / "ha_token"}"', 'token_file = "~/ha_token"')

    config = _cargar(tmp_path, texto)

    assert config.voz.key == config.ha_token == "valor-de-prueba"


@pytest.mark.parametrize("clave", ["key_file", "token_file"])
def test_tilde_de_un_usuario_que_no_existe_da_el_error_de_siempre(
    tmp_path: Path, clave: str
) -> None:
    ruta = "~usuario-que-no-existe/secreto"

    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_archivo(tmp_path, clave, ruta))

    assert str(caught.value) == (
        f"{_TABLAS[clave]}.{clave}: no se pudo leer un archivo de secreto: {ruta}"
    )
