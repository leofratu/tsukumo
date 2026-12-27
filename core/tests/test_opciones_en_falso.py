"""Una opción escrita en falso es lo mismo que no escribirla."""

from __future__ import annotations

import asyncio

from nucleo.catalogo import dispositivo
from nucleo.config import _dispositivos
from nucleo.dispositivos import ejecutar
from test_dispositivos import CONTROL, FakeLink

AUTO = {"tipo": "automatizacion", "entidad": "automation.ejemplo"}
CLIMA = {"tipo": "clima", "entidad": "climate.ejemplo"}


def herramienta(campos: dict):
    return dispositivo(_dispositivos({"aparato": campos}))


def correr(campos: dict, estado: str, accion: str, valor: str | None = None):
    ha = FakeLink()
    ha.data[campos["entidad"]] = {"state": estado, "attributes": {}}

    def aplicar(link, _domain, service, data):
        actual = link.data[campos["entidad"]]
        if service == "turn_on":
            actual["state"] = "on"
        if "temperature" in data:
            actual["attributes"]["temperature"] = data["temperature"]

    ha.mutate = aplicar
    devices = _dispositivos({"aparato": campos})
    resultado = asyncio.run(ejecutar(ha, "aparato", accion, valor, devices=devices, control_entity=CONTROL))
    return resultado, [call[1:3] for call in ha.calls if call[0] == "service"]


def test_solo_estado_en_falso_deja_activar() -> None:
    resultado, llamadas = correr({**AUTO, "solo_estado": False}, "off", "activar")
    assert resultado.ok
    assert llamadas == [("automation", "turn_on")]


def test_solo_envio_en_falso_usa_el_camino_normal() -> None:
    sin_clave = correr(CLIMA, "cool", "temperatura", "22")
    en_falso = correr({**CLIMA, "solo_envio": False}, "cool", "temperatura", "22")
    assert en_falso == sin_clave
    assert en_falso[0].spoken != correr({**CLIMA, "solo_envio": True}, "cool", "temperatura", "22")[0].spoken


def test_solo_envio_en_falso_revisa_como_siempre_antes_de_confirmar() -> None:
    confirmar = {**CLIMA, "confirmar": ["temperatura"]}
    sin_clave = correr(confirmar, "unknown", "temperatura", "22")
    en_falso = correr({**confirmar, "solo_envio": False}, "unknown", "temperatura", "22")
    assert en_falso == sin_clave
    assert not en_falso[0].ok
    assert en_falso[0].spoken != correr({**confirmar, "solo_envio": True}, "unknown", "temperatura", "22")[0].spoken


def test_en_falso_la_herramienta_es_la_misma_que_sin_la_clave() -> None:
    assert herramienta({**AUTO, "solo_estado": False}) == herramienta(AUTO)
    assert herramienta({**CLIMA, "solo_envio": False}) == herramienta(CLIMA)
