"""Una clave desconocida en la configuración impide arrancar."""

from __future__ import annotations

import re
from pathlib import Path

import pytest

from nucleo.config import ConfigError, load_config

from ejemplo import con_casa

CORE = Path(__file__).resolve().parents[1]


def _ejemplo(tmp_path: Path) -> str:
    texto = con_casa((CORE / "config.example.toml").read_text(encoding="utf-8"))
    for nombre in ("gemini_key", "openai_key", "ha_token"):
        clave = tmp_path / nombre
        clave.write_text("valor-de-prueba\n", encoding="utf-8")
        clave.chmod(0o600)
        texto = texto.replace(f"/run/secrets/{nombre}", str(clave))
    return texto


def _cargar(tmp_path: Path, texto: str):
    path = tmp_path / "config.toml"
    path.write_text(texto, encoding="utf-8")
    return load_config(path)


def _error(tmp_path: Path, viejo: str, nuevo: str) -> str:
    texto = _ejemplo(tmp_path)
    assert viejo in texto
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, texto.replace(viejo, nuevo, 1))
    return str(caught.value)


@pytest.mark.parametrize("provider", ["gemini", "openai"])
def test_el_ejemplo_carga(tmp_path: Path, provider: str) -> None:
    texto = _ejemplo(tmp_path).replace('provider = "gemini"', f'provider = "{provider}"')
    assert _cargar(tmp_path, texto).live_provider == provider


def test_el_ejemplo_carga_con_los_aparatos_comentados(tmp_path: Path) -> None:
    texto = re.sub(r"(?m)^#(?=\[dispositivos\.|[a-z_]+ = )", "", _ejemplo(tmp_path))
    assert "tele" in _cargar(tmp_path, texto).dispositivos


_CLIMAS_DOCUMENTADOS = """[dispositivos.living]
tipo = "clima"
entidad = "climate.ejemplo_living"
descripcion = "Aire Wi-Fi del living"

[dispositivos.oficina]
tipo = "clima"
entidad = "climate.ejemplo_oficina"
solo_envio = true
descripcion = "Aire por infrarrojo, frío y calor, 16 a 30 grados"
"""


def test_el_ejemplo_de_climas_carga(tmp_path: Path) -> None:
    base = _ejemplo(tmp_path).split("[dispositivos.sala]")[0]
    resto = "[budget]" + _ejemplo(tmp_path).split("[budget]")[1]
    assert _cargar(tmp_path, f"{base}{_CLIMAS_DOCUMENTADOS}\n{resto}").dispositivos


def test_confirmar_mal_escrito_dice_aparato_clave_y_sugiere(tmp_path: Path) -> None:
    mensaje = _error(tmp_path, 'tipo = "interruptor"', 'tipo = "interruptor"\nconfirma = ["apagar"]')
    assert "dispositivos.sala" in mensaje
    assert '"confirma"' in mensaje
    assert '¿querías "confirmar"?' in mensaje
    assert "confirmar, descripcion, entidad, tipo" in mensaje
    assert "solo_envio" not in mensaje and "solo_estado" not in mensaje


def test_las_claves_validas_dependen_del_tipo(tmp_path: Path) -> None:
    mensaje = _error(tmp_path, 'tipo = "clima"', 'tipo = "clima"\nsolo_envi = true')
    assert '¿querías "solo_envio"?' in mensaje
    assert "solo_estado" not in mensaje


@pytest.mark.parametrize(
    ("viejo", "nuevo", "buena"),
    [('tipo = "interruptor"', 'tip = "interruptor"', "tipo"),
     ('entidad = "switch.ejemplo_sala"', 'entida = "switch.ejemplo_sala"', "entidad")],
)
def test_clave_obligatoria_mal_escrita_se_nombra(tmp_path: Path, viejo: str, nuevo: str, buena: str) -> None:
    assert f'¿querías "{buena}"?' in _error(tmp_path, viejo, nuevo)


def test_tipo_desconocido_dice_cual_es_y_cuales_hay(tmp_path: Path) -> None:
    mensaje = _error(tmp_path, 'tipo = "interruptor"', 'tipo = "enchufe"')
    assert "dispositivos.sala" in mensaje
    assert '"enchufe"' in mensaje
    assert "interruptor" in mensaje and "tele" in mensaje


@pytest.mark.parametrize(
    ("viejo", "nuevo", "tabla", "mala", "buena"),
    [
        ("google_search = true", "google_serch = false", "gemini", "google_serch", "google_search"),
        ("enabled = true", "enable = false", "recordatorios", "enable", "enabled"),
        ("por_dia = 10", "por_dias = 1", "encargos", "por_dias", "por_dia"),
        ("[recordatorios]", "[recordatorio]", "configuración", "recordatorio", "recordatorios"),
    ],
)
def test_clave_que_afloja_un_permiso_impide_arrancar(
    tmp_path: Path, viejo: str, nuevo: str, tabla: str, mala: str, buena: str
) -> None:
    mensaje = _error(tmp_path, viejo, nuevo)
    assert mensaje.startswith(f"{tabla}: ")
    assert f'"{mala}"' in mensaje
    assert f'¿querías "{buena}"?' in mensaje


@pytest.mark.parametrize(
    ("provider", "viejo", "nuevo", "tabla", "mala", "buena"),
    [
        ("gemini", "heartbeat_ms = 15000", "heartbeat_ms = 15000\nheartbeat = 1", "server", "heartbeat", "heartbeat_ms"),
        ("gemini", 'provider = "gemini"', 'provder = "openai"', "live", "provder", "provider"),
        ("openai", 'voice = "luciernaga"', 'voice = "luciernaga"\nvoise = "destello"', "openai", "voise", "voice"),
        ("gemini", "confirm_seconds = 3", "confirm_second = 3", "home_assistant", "confirm_second", "confirm_seconds"),
        ("gemini", 'day_limit_usd = "2"', 'day_limit_usd = "2"\nday_limit = "1"', "budget", "day_limit", "day_limit_usd"),
        ("gemini", "settle_ms = 400", "settle_ms = 400\nsettle = 1", "sideband", "settle", "settle_ms"),
        ("openai", "settle_ms = 400", "settle_ms = 400\nsettle = 1", "sideband", "settle", "settle_ms"),
    ],
)
def test_clave_desconocida_en_las_demas_tablas_impide_arrancar(
    tmp_path: Path, provider: str, viejo: str, nuevo: str, tabla: str, mala: str, buena: str
) -> None:
    texto = _ejemplo(tmp_path).replace('provider = "gemini"', f'provider = "{provider}"')
    assert viejo in texto
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, texto.replace(viejo, nuevo, 1))
    mensaje = str(caught.value)
    assert mensaje.startswith(f"{tabla}: ")
    assert f'"{mala}"' in mensaje
    assert f'¿querías "{buena}"?' in mensaje


def test_clave_de_otro_tipo_y_desconocida_se_nombran_por_lo_que_son(tmp_path: Path) -> None:
    mensaje = _error(tmp_path, 'tipo = "interruptor"', 'tipo = "interruptor"\nsolo_envio = true\nzzz = 1')
    assert 'clave desconocida "zzz"' in mensaje
    assert 'desconocida "solo_envio"' not in mensaje
    assert "dispositivos.sala.solo_envio solo vale para clima" in mensaje


def _con_tele(tmp_path: Path, linea: str) -> str:
    tele = f'[dispositivos.tele]\ntipo = "tele"\nentidad = "media_player.ejemplo_tele"\n{linea}\n\n'
    return _ejemplo(tmp_path).replace("[budget]", f"{tele}[budget]", 1)


@pytest.mark.parametrize(("linea", "espera"), [("", None), ("espera_perfil = 0", 0), ("espera_perfil = 20", 20)])
def test_espera_perfil_de_la_tele(tmp_path: Path, linea: str, espera: int | None) -> None:
    assert _cargar(tmp_path, _con_tele(tmp_path, linea)).dispositivos["tele"].opciones.get("espera_perfil") == espera


@pytest.mark.parametrize("valor", ["-1", "21", "5.0", '"5"', "true"])
def test_espera_perfil_fuera_de_rango_no_arranca_y_dice_el_aparato(tmp_path: Path, valor: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_tele(tmp_path, f"espera_perfil = {valor}"))
    assert str(caught.value) == "dispositivos.tele.espera_perfil tiene que ser un entero de 0 a 20"


def test_espera_perfil_solo_vale_para_la_tele(tmp_path: Path) -> None:
    mensaje = _error(tmp_path, 'tipo = "interruptor"', 'tipo = "interruptor"\nespera_perfil = 5')
    assert "dispositivos.sala.espera_perfil solo vale para tele" in mensaje


def test_altavoz_de_la_tele_se_guarda_en_las_opciones(tmp_path: Path) -> None:
    linea = 'altavoz = "media_player.ejemplo_parlante"'
    assert _cargar(tmp_path, _con_tele(tmp_path, linea)).dispositivos["tele"].opciones[
        "altavoz"
    ] == "media_player.ejemplo_parlante"


@pytest.mark.parametrize(
    "valor",
    ["1", '"parlante"', '"ventana.ejemplo"', '"media_player."', '"media_player.Mayuscula"'],
)
def test_altavoz_invalido_no_arranca_y_dice_el_aparato(tmp_path: Path, valor: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_tele(tmp_path, f"altavoz = {valor}"))
    assert str(caught.value) == (
        "dispositivos.tele.altavoz tiene que ser un media_player como "
        "media_player.ejemplo_parlante"
    )


def test_altavoz_solo_vale_para_la_tele(tmp_path: Path) -> None:
    mensaje = _error(
        tmp_path,
        'tipo = "interruptor"',
        'tipo = "interruptor"\naltavoz = "media_player.ejemplo_parlante"',
    )
    assert "dispositivos.sala.altavoz solo vale para tele" in mensaje


def test_confirmar_sonido_depende_de_tener_altavoz(tmp_path: Path) -> None:
    con_altavoz = (
        'altavoz = "media_player.ejemplo_parlante"\nconfirmar = ["sonido"]'
    )
    assert _cargar(tmp_path, _con_tele(tmp_path, con_altavoz)).dispositivos["tele"].confirmar == frozenset({"sonido"})
    with pytest.raises(ConfigError, match="no corresponde al tipo"):
        _cargar(tmp_path, _con_tele(tmp_path, 'confirmar = ["sonido"]'))


def test_altavoces_con_nombre_se_guardan_en_las_opciones(tmp_path: Path) -> None:
    linea = (
        'altavoces = { living = { entidad = "media_player.echo_living", '
        'fuente = "TV Living[Audio]" } }'
    )
    opciones = _cargar(tmp_path, _con_tele(tmp_path, linea)).dispositivos["tele"].opciones
    assert opciones["altavoces"] == {
        "living": {
            "entidad": "media_player.echo_living",
            "fuente": "TV Living[Audio]",
        }
    }


@pytest.mark.parametrize(
    ("linea", "mensaje"),
    [
        ("altavoces = 1", "dispositivos.tele.altavoces tiene que ser una tabla de parlantes"),
        (
            'altavoces = { living = "media_player.echo_living" }',
            "dispositivos.tele.altavoces cada parlante admite entidad y fuente",
        ),
        (
            'altavoces = { living = { entidad = "light.echo", fuente = "Echo" } }',
            "dispositivos.tele.altavoces cada parlante necesita una entidad media_player como media_player.ejemplo_parlante",
        ),
        (
            'altavoces = { living = { entidad = "media_player.echo_living" } }',
            "dispositivos.tele.altavoces cada parlante necesita una fuente de 1 a 100 caracteres",
        ),
        (
            'altavoces = { living = { entidad = "media_player.echo_living", fuente = " " } }',
            "dispositivos.tele.altavoces cada parlante necesita una fuente de 1 a 100 caracteres",
        ),
        (
            'altavoces = { living = { entidad = "media_player.echo_living", fuente = "Echo", otra = 1 } }',
            "dispositivos.tele.altavoces cada parlante admite entidad y fuente",
        ),
        (
            'altavoces = { Living = { entidad = "media_player.a", fuente = "Echo" }, '
            'living = { entidad = "media_player.b", fuente = "Echo" } }',
            "dispositivos.tele.altavoces no puede repetir un nombre de parlante",
        ),
    ],
)
def test_altavoces_invalidos_no_arrancan(tmp_path: Path, linea: str, mensaje: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, _con_tele(tmp_path, linea))
    assert str(caught.value) == mensaje


def test_altavoces_solo_vale_para_la_tele(tmp_path: Path) -> None:
    mensaje = _error(
        tmp_path,
        'tipo = "interruptor"',
        'tipo = "interruptor"\naltavoces = { living = { entidad = "media_player.a", fuente = "Echo" } }',
    )
    assert "dispositivos.sala.altavoces solo vale para tele" in mensaje
