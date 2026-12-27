"""`[live] nombre`, `habla` y `escucha`: cómo se llama el asistente, cómo habla y cómo oye."""

from __future__ import annotations

from dataclasses import replace
import json
from pathlib import Path
import re
import time

import pytest

from nucleo import __main__ as arranque, asistente
from nucleo.config import ConfigError, load_config
from nucleo.gemini_live import interaction_body
from nucleo.live import session_body
from nucleo.luz import frases, interpretar
from test_idioma_clave import _config

IDIOMA = 'idioma = "es"\n'
PROPIO = IDIOMA + 'nombre = "Ejemplo"\nhabla = "de Argentina"\nescucha = "de España"\n'


@pytest.fixture(autouse=True)
def _restaurar():
    yield
    asistente.usar(asistente.Asistente())


def _cargar(tmp_path: Path, lineas: str = IDIOMA, proveedor: str = "gemini"):
    cambios = [(IDIOMA, lineas)]
    if proveedor != "gemini":
        cambios.append(('provider = "gemini"', f'provider = "{proveedor}"'))
    return load_config(_config(tmp_path, *cambios))


def test_sin_las_claves_queda_lo_de_siempre(tmp_path: Path) -> None:
    config = _cargar(tmp_path)
    assert config.asistente == asistente.Asistente("Tsukumo", "", "")
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    assert prompt.startswith("Eres Tsukumo, un asistente de voz. Hablas español de México, en frases cortas. ")
    assert "El usuario habla español de Chile;" in prompt
    assert "«Oye Jarvis»" in prompt
    assert "tanto «Oye Jarvis» como «Oye Tsukumo» valen como llamarte." in prompt
    assert "no_es_para_mi" in prompt


def test_el_nombre_y_las_variantes_llegan_al_modelo(tmp_path: Path) -> None:
    config = _cargar(tmp_path, PROPIO)
    asistente.usar(config.asistente)
    cuerpo = interaction_body(config)
    prompt = cuerpo["system_instruction"]
    assert prompt.startswith("Eres Ejemplo, un asistente de voz. Hablas español de Argentina, en frases cortas. ")
    assert "El usuario habla español de España;" in prompt
    assert "México" not in prompt and "Chile" not in prompt


def test_con_otro_nombre_el_prompt_completo_sigue_reconociendo_la_activacion(tmp_path: Path) -> None:
    config = _cargar(tmp_path)
    asistente.usar(config.asistente)
    de_siempre = interaction_body(config)["system_instruction"]
    config = _cargar(tmp_path, IDIOMA + 'nombre = "Ejemplo"\n')
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    aclaracion_siempre = (
        " Te llamas Tsukumo, te activan con «Oye Jarvis», y con la sesión ya abierta "
        "tanto «Oye Jarvis» como «Oye Tsukumo» valen como llamarte."
    )
    aclaracion = (
        " Te llamas Ejemplo, te activan con «Oye Jarvis», y con la sesión ya abierta "
        "tanto «Oye Jarvis» como «Oye Ejemplo» valen como llamarte."
    )
    esperado = de_siempre
    for viejo, nuevo in (
        ("Eres Tsukumo,", "Eres Ejemplo,"),
        ("«chao Tsukumo»", "«chao Ejemplo»"),
        (aclaracion_siempre, aclaracion),
    ):
        assert esperado.count(viejo) == 1
        esperado = esperado.replace(viejo, nuevo)
    assert prompt == esperado


def test_el_nombre_y_la_activacion_se_usan_aparte(tmp_path: Path) -> None:
    config = _cargar(tmp_path, IDIOMA + 'nombre = "Marca"\nactivacion = "Frase"\n')
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    assert prompt.startswith("Eres Marca, un asistente de voz. ")
    assert "«Oye Frase», quizás cortado «ye Frase», «Frase»" in prompt
    assert "«ya po, oye Frase, qué hora es»" in prompt
    assert "«le pregunté a Frase»" in prompt
    assert "«ye Marca»" not in prompt
    assert "«le pregunté a Marca»" not in prompt
    aclaracion = (
        " Te llamas Marca, te activan con «Oye Frase», y con la sesión ya abierta "
        "tanto «Oye Frase» como «Oye Marca» valen como llamarte."
    )
    assert prompt.count(aclaracion) == 1
    assert prompt.count("Oye Marca") == 1
    assert "Jarvis" not in prompt


def test_la_activacion_propia_llega_al_prompt_y_a_otro_asistente(tmp_path: Path) -> None:
    config = _cargar(tmp_path, IDIOMA + 'activacion = "Frase"\n')
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    assert "«Oye Frase», quizás cortado «ye Frase», «Frase»" in prompt
    assert "«ya po, oye Frase, qué hora es»" in prompt
    assert "«le pregunté a Frase»" in prompt
    assert "«Alexa, dile a Frase que…»" in prompt
    assert "Jarvis" not in prompt


def test_la_activacion_ausente_es_jarvis(tmp_path: Path) -> None:
    assert _cargar(tmp_path).asistente.activacion == "Jarvis"


@pytest.mark.parametrize(
    ("nombre", "activacion"),
    [("Tsukumo", "Tsukumo"), ("Tsukumo", "tsukúmo")],
)
def test_si_la_activacion_igual_al_nombre_no_hay_aclaracion(
    tmp_path: Path, nombre: str, activacion: str
) -> None:
    config = _cargar(tmp_path, IDIOMA + f'nombre = "{nombre}"\nactivacion = "{activacion}"\n')
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    assert f"«Oye {activacion}», quizás cortado «ye {activacion}», «{activacion}»" in prompt
    assert "tanto «Oye" not in prompt
    assert "te activan con" not in prompt


@pytest.mark.parametrize("valor", ["3", '""', '"  "', '"a\\nb"', '"a\\u2028b"', '"a\\u2029b"', '"a\\u0085b"', '"' + "a" * 81 + '"'])
def test_una_activacion_invalida_no_arranca(tmp_path: Path, valor: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, f"{IDIOMA}activacion = {valor}\n")
    assert str(caught.value).startswith("live.activacion ")


@pytest.mark.parametrize("frase", ["Oye Tsukumo", "oye Tsukumo", "  Oye Tsukumo  ", "Hey Tsukumo"])
def test_la_activacion_no_lleva_el_saludo(tmp_path: Path, frase: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, IDIOMA + f'activacion = "{frase}"\n')
    assert str(caught.value).startswith("live.activacion ")
    assert "palabra" in str(caught.value)


def test_lo_dirigido_a_otro_asistente_no_es_para_ti(tmp_path: Path) -> None:
    config = _cargar(tmp_path)
    asistente.usar(config.asistente)
    prompt = interaction_body(config)["system_instruction"]
    assert "va dirigido a otro asistente de voz" in prompt
    assert "«Alexa, …», «Ok Google, …», «Oye Siri, …»" in prompt
    assert "aunque diga tu nombre o tu palabra de activación" in prompt
    assert "«Alexa, dile a Jarvis que…»" in prompt
    assert "no ejecutes nada y llama a no_es_para_mi sin decir nada" in prompt
    assert "Una pregunta sobre Alexa («¿qué es Alexa?») sí se contesta" in prompt


def test_la_luz_acepta_la_activacion_y_el_nombre(tmp_path: Path) -> None:
    config = _cargar(tmp_path, IDIOMA + 'nombre = "Marca"\nactivacion = "Frase"\n')
    asistente.usar(config.asistente)
    assert interpretar("oye Frase, apaga la luz del living") == ("living", "off")
    assert interpretar("oye Marca, enciende la luz de la cocina") == ("cocina", "on")
    assert interpretar("oye Jarvis, apaga la luz del living") is None
    config = _cargar(tmp_path, IDIOMA + 'nombre = "M[a]rca Dos"\nactivacion = "Frase"\n')
    asistente.usar(config.asistente)
    assert interpretar("oye m[a]rca dos, apaga la luz del living") == ("living", "off")
    assert interpretar("oye marca dos, apaga la luz del living") is None
    config = _cargar(tmp_path, IDIOMA + 'nombre = "Marca"\nactivacion = "Fr[a]se Dos"\n')
    asistente.usar(config.asistente)
    assert interpretar("oye fr[a]se dos, enciende la luz de la cocina") == ("cocina", "on")
    assert interpretar("oye frase dos, enciende la luz de la cocina") is None


def test_el_patron_de_la_luz_no_se_recompila_si_el_nombre_no_cambia(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    orden = frases().orden
    primero = orden(("frase", "marca"))
    llamadas: list[tuple] = []
    real = re.compile

    def contar(*args, **kwargs):
        llamadas.append(args)
        return real(*args, **kwargs)

    monkeypatch.setattr(re, "compile", contar)
    assert orden(("frase", "marca")) is primero
    assert llamadas == []
    assert orden(("frase", "otra")) is not primero
    assert len(llamadas) == 1


def test_el_saludo_de_la_luz_solo_admite_los_nombres_validos() -> None:
    orden = frases().orden(("frase", "marca"))
    valido = orden.match("oye marca, apaga la luz del living")
    assert valido is not None
    assert valido.group("saludo") == "marca"
    assert orden.match("oye otro, apaga la luz del living") is None
    assert re.escape("frase") in orden.pattern
    assert re.escape("marca") in orden.pattern


def test_la_luz_no_se_traga_miles_de_espacios() -> None:
    asistente.usar(asistente.Asistente("Marca"))

    def medir(espacios: int) -> float:
        inicio = time.perf_counter()
        assert interpretar("oye a" + " " * espacios + "x") is None
        return time.perf_counter() - inicio

    corto = min(medir(50) for _ in range(3))
    largo = min(medir(800) for _ in range(3))
    assert largo < max(corto * 10, 0.25)


@pytest.mark.parametrize("nombre", ["Tsukumo", "Ejemplo"])
def test_con_casa_y_un_aparato_el_nombre_llega_a_la_presentacion_y_a_la_confirmacion(
    tmp_path: Path, nombre: str
) -> None:
    casa = "".join(
        f"{linea}\n"
        for linea in (
            "[home_assistant]",
            'url = "http://127.0.0.1:8123"',
            'token_file = "/run/secrets/ha_token"',
            'control_flag_entity = "input_boolean.asistente_control"',
            "timeout_seconds = 5",
            "[dispositivos.sala]",
            'tipo = "interruptor"',
            'entidad = "switch.ejemplo_sala"',
        )
    ).replace("/run/secrets/ha_token", str(tmp_path / "ha_token"))
    config = load_config(
        _config(
            tmp_path,
            (IDIOMA, f'{IDIOMA}nombre = "{nombre}"\n'),
            ("[budget]", casa + "[budget]"),
        )
    )
    asistente.usar(config.asistente)
    cuerpo = interaction_body(config)
    assert cuerpo["system_instruction"].startswith(f"Eres {nombre}, el asistente de la casa. ")
    (dispositivo,) = [tool for tool in cuerpo["tools"] if tool.get("name") == "dispositivo"]
    confirmado = dispositivo["parameters"]["properties"]["confirmado"]["description"]
    assert f"la confirmación que pidió {nombre}," in confirmado


def test_los_valores_se_recortan(tmp_path: Path) -> None:
    lineas = IDIOMA + 'nombre = "  Ejemplo "\nhabla = " de Argentina  "\nescucha = "  de España "\n'
    assert _cargar(tmp_path, lineas).asistente == asistente.Asistente("Ejemplo", "de Argentina", "de España")


@pytest.mark.parametrize("clave", ["nombre", "habla", "escucha"])
def test_ochenta_caracteres_sirven(tmp_path: Path, clave: str) -> None:
    config = _cargar(tmp_path, f'{IDIOMA}{clave} = " {"a" * 80} "\n')
    assert getattr(config.asistente, clave) == "a" * 80


def test_el_nombre_y_como_habla_llegan_a_openai(tmp_path: Path) -> None:
    config = _cargar(tmp_path, PROPIO, proveedor="openai")
    asistente.usar(config.asistente)
    cuerpo = json.dumps(session_body(config, "v=0"), ensure_ascii=False)
    assert "Eres Ejemplo" in cuerpo and "español de Argentina" in cuerpo


@pytest.mark.parametrize("clave", ["nombre", "habla", "escucha"])
@pytest.mark.parametrize("valor", ["3", '""', '"  "', '"a\\nb"', '"a\\u2028b"', '"a\\u2029b"', '"a\\u0085b"', '"' + "a" * 81 + '"'])
def test_un_valor_que_no_sirve_no_arranca(tmp_path: Path, clave: str, valor: str) -> None:
    with pytest.raises(ConfigError) as caught:
        _cargar(tmp_path, f"{IDIOMA}{clave} = {valor}\n")
    assert str(caught.value).startswith(f"live.{clave} ")


def test_se_aplican_antes_de_construir_el_servidor(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    visto = []

    def servidor(config):
        visto.append(asistente.actual())
        raise RuntimeError("basta")

    monkeypatch.setattr(arranque, "CoreServer", servidor)
    monkeypatch.setattr(arranque, "_configure_logging", lambda secrets: None)
    assert arranque.main(["--config", str(_config(tmp_path, (IDIOMA, PROPIO)))]) == 1
    assert visto == [asistente.Asistente("Ejemplo", "de Argentina", "de España")]
