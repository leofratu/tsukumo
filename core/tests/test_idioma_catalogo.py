"""Área `catalogo`: lo que el modelo lee de cada herramienta de la casa.

Las frases en español byte a byte ya las fijan las doradas de `test_idioma_dorado.py`.
"""

from __future__ import annotations

from collections.abc import Iterator
from dataclasses import fields
from types import SimpleNamespace

from nucleo import asistente, catalogo
from nucleo.dispositivos import Dispositivo
from juguete_idioma import campos_dichos, juguete  # noqa: F401  (fixture)

APARATOS = {
    "sala": Dispositivo("sala", "clima", "climate.ejemplo", opciones={"solo_envio": True}),
    "rutina": Dispositivo("rutina", "automatizacion", "automation.ejemplo", opciones={"solo_estado": True}),
    "tele": Dispositivo(
        "tele",
        "tele",
        "media_player.ejemplo",
        opciones={
            "altavoces": {
                "living": {"entidad": "media_player.echo_living", "fuente": "TV Living[Audio]"}
            }
        },
    ),
}


def _descripciones(valor: object) -> Iterator[str]:
    if isinstance(valor, dict):
        for clave, item in valor.items():
            if clave == "description":
                yield item
            else:
                yield from _descripciones(item)


def test_con_el_idioma_de_juguete_no_queda_nada_en_espanol(juguete) -> None:
    dicho = []
    for casa, luces in ((True, True), (True, False), (False, False)):
        config = SimpleNamespace(
            lights={"living": "switch.ejemplo"} if luces else {},
            con_casa=casa,
            dispositivos=APARATOS if casa else {},
            encargos_enabled=True,
            recordatorios_enabled=True,
            con_memoria=True,
        )
        for herramienta in catalogo.herramientas(config):
            dicho.append(herramienta.descripcion)
            dicho.extend(_descripciones(herramienta.parametros))

    # Nombres de aparatos y de sus acciones: configuración y protocolo.
    datos = [*APARATOS, asistente.actual().nombre, "living", "parlantes"]
    for parte in dicho:
        for nombre in APARATOS:
            if f"{nombre}: " in parte:
                datos.extend(("encender", "apagar", "modo", "temperatura", "ventilador",
                              "activar", "desactivar", "estado", "play", "pausa",
                              "detener", "siguiente", "anterior", "silenciar",
                              "activar_sonido", "canal_arriba", "canal_abajo", "abrir",
                              "youtube", "boton", "pantalla", "volumen",
                              "subir_volumen", "bajar_volumen", "sonido"))
    campos = {campo.name for campo in fields(juguete.catalogo)}
    assert campos_dichos(dicho, "catalogo", datos) == campos
