"""Cada error de un aparato dice cuál es, sin repetir lo que se escribió mal."""

from __future__ import annotations

import pytest

from nucleo.config import ConfigError, _dispositivos

SALA = {"tipo": "interruptor", "entidad": "switch.sala"}
AIRE = {"tipo": "clima", "entidad": "climate.aire"}
AVISO = {"tipo": "automatizacion", "entidad": "automation.aviso"}
TELE = {"tipo": "tele", "entidad": "media_player.tele"}
SECRETO = "valor-que-no-se-muestra"


def _mensaje(tabla: dict) -> str:
    with pytest.raises(ConfigError) as caught:
        _dispositivos(tabla)
    return str(caught.value)


@pytest.mark.parametrize(
    ("aparato", "mensaje"),
    [
        (SECRETO, "dispositivos.otro no es una tabla"),
        ({**SALA, "entidad": SECRETO}, "dispositivos.otro tiene un id que no corresponde al tipo"),
        ({**SALA, "entidad": 3}, "dispositivos.otro tiene un id que no corresponde al tipo"),
        (SALA, "dispositivos.otro repite un id"),
        ({**AIRE, "descripcion": 3}, "dispositivos.otro.descripcion tiene que ser texto"),
        ({**AIRE, "confirmar": SECRETO}, "dispositivos.otro.confirmar tiene que ser una lista de acciones"),
        ({**AIRE, "confirmar": [3]}, "dispositivos.otro.confirmar tiene que ser una lista de acciones"),
        (
            {**AIRE, "confirmar": ["encender", "abrir"]},
            "dispositivos.otro.confirmar tiene una acción que no corresponde al tipo: abrir",
        ),
        (
            {**AIRE, "confirmar": ["encender", SECRETO]},
            "dispositivos.otro.confirmar tiene una acción que no corresponde al tipo: la número 2",
        ),
        ({**AVISO, "solo_estado": SECRETO}, "dispositivos.otro.solo_estado tiene que ser verdadero o falso"),
        ({**AIRE, "solo_estado": True}, "dispositivos.otro.solo_estado solo vale para automatizacion"),
        (
            {**AVISO, "solo_estado": False, "confirmar": []},
            "dispositivos.otro.solo_estado no va junto con confirmar",
        ),
        ({**AIRE, "solo_envio": 1}, "dispositivos.otro.solo_envio tiene que ser verdadero o falso"),
        ({**AVISO, "solo_envio": True}, "dispositivos.otro.solo_envio solo vale para clima"),
        ({**TELE, "espera_perfil": 21}, "dispositivos.otro.espera_perfil tiene que ser un entero de 0 a 20"),
        ({**AIRE, "espera_perfil": 5}, "dispositivos.otro.espera_perfil solo vale para tele"),
    ],
)
def test_el_error_nombra_el_aparato_y_no_repite_el_valor(aparato: object, mensaje: str) -> None:
    obtenido = _mensaje({"sala": SALA, "otro": aparato})
    assert obtenido == mensaje
    assert SECRETO not in obtenido
