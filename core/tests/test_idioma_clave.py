"""`[live] idioma`: se valida al cargar, se informa con --check y se elige al arrancar."""

from __future__ import annotations

from dataclasses import replace
from pathlib import Path

import pytest

from nucleo import __main__ as arranque, idiomas
from nucleo.config import ConfigError, load_config

CORE = Path(__file__).resolve().parents[1]
SIN_IDIOMA = ('idioma = "es"\n', "")


def _config(tmp_path: Path, *cambios: tuple[str, str]) -> Path:
    texto = (CORE / "config.example.toml").read_text(encoding="utf-8")
    for nombre in ("gemini_key", "openai_key", "ha_token"):
        clave = tmp_path / nombre
        clave.write_text("valor-de-prueba\n", encoding="utf-8")
        clave.chmod(0o600)
        texto = texto.replace(f"/run/secrets/{nombre}", str(clave))
    texto = texto.replace("/var/lib/nucleo", str(tmp_path / "data"))
    for viejo, nuevo in cambios:
        assert viejo in texto
        texto = texto.replace(viejo, nuevo, 1)
    path = tmp_path / "config.toml"
    path.write_text(texto, encoding="utf-8")
    return path


@pytest.mark.parametrize(
    "cambios",
    [(), (SIN_IDIOMA,), (("[live]\nprovider = \"gemini\"\n", ""), SIN_IDIOMA)],
)
def test_el_idioma_ausente_es_es(tmp_path: Path, cambios) -> None:
    assert load_config(_config(tmp_path, *cambios)).idioma == "es"


@pytest.mark.parametrize(
    ("valor", "mensaje"),
    [('"xx"', "idioma «xx» desconocido; hay: es"), ("3", "live.idioma tiene que ser texto")],
)
def test_un_idioma_que_no_hay_no_arranca(tmp_path: Path, valor: str, mensaje: str) -> None:
    with pytest.raises(ConfigError) as caught:
        load_config(_config(tmp_path, ('idioma = "es"', f"idioma = {valor}")))
    assert str(caught.value) == mensaje


@pytest.mark.parametrize("language", ["es", "ES", "ES-mx", "es-419"])
def test_con_gemini_vale_el_idioma_a_secas_o_con_region(tmp_path: Path, language: str) -> None:
    config = load_config(_config(tmp_path, ('language = "es-MX"', f'language = "{language}"')))
    assert config.voz.language == language


@pytest.mark.parametrize("language", ["en-US", "es_MX", "spa-ES", "esp-ES"])
def test_con_gemini_el_language_tiene_que_ser_del_idioma(tmp_path: Path, language: str) -> None:
    with pytest.raises(ConfigError) as caught:
        load_config(_config(tmp_path, ('language = "es-MX"', f'language = "{language}"')))
    assert str(caught.value) == (
        "gemini.language tiene que ser es o empezar con es- porque live.idioma es es"
    )


def test_openai_no_arranca_con_un_idioma_que_no_admite(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", idiomas.IDIOMAS["es"])
    cambios = (('provider = "gemini"', 'provider = "openai"'), ('idioma = "es"', 'idioma = "zz"'))
    with pytest.raises(ConfigError) as caught:
        load_config(_config(tmp_path, *cambios))
    assert str(caught.value) == "live.provider openai solo admite live.idioma es"


def test_check_informa_el_idioma(tmp_path: Path, capsys) -> None:
    assert arranque.main(["--config", str(_config(tmp_path)), "--check"]) == 0
    assert capsys.readouterr().out == "configuración válida (idioma: es)\n"


def test_el_idioma_se_elige_antes_de_construir_el_servidor(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    otro = replace(idiomas.buscar("es")())
    monkeypatch.setitem(idiomas.IDIOMAS, "zz", lambda: otro)
    visto = []

    def servidor(config):
        visto.append(idiomas.textos())
        raise RuntimeError("basta")

    monkeypatch.setattr(arranque, "CoreServer", servidor)
    monkeypatch.setattr(arranque, "_configure_logging", lambda secrets: None)
    path = _config(tmp_path, ('idioma = "es"', 'idioma = "zz"'), ('language = "es-MX"', 'language = "zz-ZZ"'))
    try:
        assert arranque.main(["--config", str(path)]) == 1
    finally:
        idiomas.usar("es")
    assert len(visto) == 1 and visto[0] is otro
