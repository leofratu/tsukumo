"""Televisores: dominio `media_player`, con un script de Home Assistant por grupo de acciones.

Otra marca llama a `tipo_tele` con los ids de sus scripts, que reciben los mismos
datos y devuelven el mismo `resultado`.
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass

from ..idiomas import textos
from .contrato import (
    Accion,
    Casa,
    Opcion,
    Resultado,
    Tipo,
    disponible,
    nombre_dicho,
    normalizar,
    numero,
    texto,
)


@dataclass(frozen=True)
class Frases:
    no_responde: str
    apagada: str
    encendida: str
    listo: Mapping[str, str]  # por acción del reproductor
    fallo: Mapping[str, str]  # por acción del reproductor
    abrir_listo: str
    abrir_fallo: str
    youtube_listo: str
    youtube_fallo: str
    sonido_listo: str
    sonido_fallo: str
    sonido_conectado: str
    sonido_conectar_fallo: str
    sonido_desconocido: str
    boton_listo: str
    boton_fallo: str
    pantalla_usa: str
    pantalla_listo: Mapping[str, str]  # por valor pedido
    pantalla_fallo: str
    volumen_rango: str
    volumen_puesto: str
    volumen_subido: str
    volumen_bajado: str
    volumen_fallo: str
    falta_valor: str
    no_puedo_accion: str


def frases() -> Frases:
    return textos().tipos["tele"]


@dataclass(frozen=True)
class _Grupo:
    acciones: tuple[str, ...]
    claves: frozenset[str]  # datos que admite su script


# En el orden en que el modelo ve las acciones.
_GRUPOS = {
    "reproductor": _Grupo(
        (
            "encender",
            "apagar",
            "play",
            "pausa",
            "detener",
            "siguiente",
            "anterior",
            "silenciar",
            "activar_sonido",
            "canal_arriba",
            "canal_abajo",
        ),
        frozenset({"accion"}),
    ),
    "abrir": _Grupo(("abrir",), frozenset({"nombre"})),
    "youtube": _Grupo(("youtube",), frozenset({"busqueda", "video", "espera_perfil"})),
    "boton": _Grupo(("boton",), frozenset({"boton"})),
    "pantalla": _Grupo(("pantalla",), frozenset({"estado"})),
    "volumen": _Grupo(("volumen", "subir_volumen", "bajar_volumen"), frozenset({"nivel", "cambio"})),
}

# La misma orden en menos de 2 s se manda una vez.
_REPETIBLES = frozenset(
    {
        "abrir",
        "youtube",
        "boton",
        "siguiente",
        "anterior",
        "canal_arriba",
        "canal_abajo",
        "subir_volumen",
        "bajar_volumen",
    }
)


def _nivel(valor: object) -> int | None:
    number = numero(valor)
    if number is None or not (0 <= number <= 100):
        return None
    return int(number)


def _error_de_valor(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    if accion == "volumen" and _nivel(valor) is None:
        return Resultado(False, frases().volumen_rango)
    if accion == "pantalla" and normalizar(valor) not in ("apagar", "encender"):
        return Resultado(False, frases().pantalla_usa)
    if accion == "sonido" and _resolver_sonido(casa.opciones, valor) is None:
        disponibles = ", ".join(altavoces_de(casa.opciones)) or "ninguno"
        pedido = texto(valor) or ""
        return Resultado(
            False,
            frases().sonido_desconocido.format(nombre=pedido, disponibles=disponibles),
        )
    if accion in ("abrir", "youtube", "boton") and texto(valor) is None:
        return Resultado(False, frases().falta_valor.format(nombre=nombre_dicho(casa)))
    return None


async def _validar(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    return _error_de_valor(casa, accion, valor)


def _respuesta(response: object, success: str, failure: str) -> Resultado:
    if not isinstance(response, dict) or response.get("resultado") != "listo":
        return Resultado(False, failure)
    return Resultado(True, success)


async def _estado(casa: Casa) -> Resultado:
    data = await casa.leer()
    if not disponible(data):
        return Resultado(False, frases().no_responde)
    if data["state"] in ("off", "standby"):
        return Resultado(True, frases().apagada)
    return Resultado(True, frases().encendida)


def _espera_perfil(valor: object) -> None:
    if type(valor) is not int or not 0 <= valor <= 20:
        raise ValueError("tiene que ser un entero de 0 a 20")


def _altavoz_valido(valor: object) -> bool:
    if not isinstance(valor, str):
        return False
    dominio, punto, objeto = valor.partition(".")
    if punto != "." or dominio != "media_player" or not objeto:
        return False
    return all(
        caracter.isascii() and (caracter.islower() or caracter.isdigit() or caracter == "_")
        for caracter in objeto
    )


def _altavoz(valor: object) -> None:
    if not _altavoz_valido(valor):
        raise ValueError(
            "tiene que ser un media_player como media_player.ejemplo_parlante"
        )


def _altavoces(valor: object) -> None:
    if not isinstance(valor, Mapping):
        raise ValueError("tiene que ser una tabla de parlantes")
    vistos: set[str] = set()
    for nombre, fila in valor.items():
        if not isinstance(nombre, str) or not nombre.strip() or not normalizar(nombre):
            raise ValueError("los nombres de los parlantes no pueden quedar vacíos")
        clave = normalizar(nombre)
        if clave in vistos:
            raise ValueError("no puede repetir un nombre de parlante")
        vistos.add(clave)
        if not isinstance(fila, Mapping) or set(fila) - {"entidad", "fuente"}:
            raise ValueError("cada parlante admite entidad y fuente")
        if not _altavoz_valido(fila.get("entidad")):
            raise ValueError(
                "cada parlante necesita una entidad media_player como "
                "media_player.ejemplo_parlante"
            )
        fuente = fila.get("fuente")
        if not isinstance(fuente, str) or not fuente.strip() or len(fuente.strip()) > 100:
            raise ValueError("cada parlante necesita una fuente de 1 a 100 caracteres")


def altavoces_de(opciones: Mapping[str, object]) -> dict[str, tuple[str, str]]:
    """Los parlantes con nombre válidos de la configuración del aparato."""
    valor = opciones.get("altavoces")
    if not isinstance(valor, Mapping):
        return {}
    parlantes: dict[str, tuple[str, str]] = {}
    for nombre, fila in valor.items():
        if not isinstance(nombre, str) or not isinstance(fila, Mapping):
            continue
        entidad = fila.get("entidad")
        fuente = fila.get("fuente")
        if (
            _altavoz_valido(entidad)
            and isinstance(fuente, str)
            and 0 < len(fuente.strip()) <= 100
        ):
            parlantes[nombre] = (entidad, fuente.strip())
    return parlantes


def _resolver_sonido(
    opciones: Mapping[str, object], valor: str | None
) -> tuple[str, str | None, tuple[str, str] | None] | None:
    pedido = normalizar(valor)
    if pedido in ("", "tele", "tv", "television", "televisor"):
        return ("volver", None, None)
    for nombre, datos in altavoces_de(opciones).items():
        if normalizar(nombre) == pedido:
            return ("conectar", nombre, datos)
    return None


def tipo_tele(
    nombre: str,
    scripts: Mapping[str, str],
    *,
    scripts_esperan: bool = False,
    sonido: str | None = None,
    conectar: str | None = None,
) -> Tipo:
    """Un tipo de tele. `scripts` dice qué script usa cada grupo de `_GRUPOS`.

    Solo ofrece las acciones de los grupos con script, además de `estado`. Otra
    marca es un módulo `tele_<marca>.py` que declara su `TIPO` con esta función.

    Con la tele `unavailable` solo se manda `encender`; lo demás responde que no
    responde. `scripts_esperan=True` manda todas las órdenes igual, y es solo para
    scripts que esperan a que la tele vuelva antes de actuar y no devuelven
    `listo` si no vuelve.
    """
    for grupo in scripts:
        if grupo not in _GRUPOS:
            raise ValueError(f"{nombre}: no existe el grupo {grupo!r}")
    ids = list(scripts.values())
    repetidos = sorted({script for script in ids if ids.count(script) > 1})
    if repetidos:
        raise ValueError(f"{nombre}: script repetido entre grupos: {', '.join(repetidos)}")
    datos = {script: _GRUPOS[grupo].claves for grupo, script in scripts.items()}
    grupo_de = {accion: clave for clave, grupo in _GRUPOS.items() if clave in scripts for accion in grupo.acciones}

    async def ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
        if accion == "estado":
            return await _estado(casa)
        if accion == "sonido":
            if sonido is None:
                return Resultado(False, frases().no_puedo_accion)
            resuelto = _resolver_sonido(casa.opciones, valor)
            if resuelto is None:
                disponibles = ", ".join(altavoces_de(casa.opciones)) or "ninguno"
                pedido = texto(valor) or ""
                return Resultado(
                    False,
                    frases().sonido_desconocido.format(
                        nombre=pedido, disponibles=disponibles
                    ),
                )
            modo, nombre_parlante, datos = resuelto
            if modo == "conectar":
                if conectar is None or datos is None:
                    return Resultado(False, frases().no_puedo_accion)
                entidad_parlante, fuente = datos
                response = await casa.script(
                    conectar,
                    altavoz=entidad_parlante,
                    altavoz_fuente=fuente,
                )
                dicho = (nombre_parlante or "").replace("_", " ")
                return _respuesta(
                    response,
                    frases().sonido_conectado.format(nombre=dicho),
                    frases().sonido_conectar_fallo.format(nombre=dicho),
                )
            altavoz = casa.opciones.get("altavoz")
            extra = {"altavoz": altavoz} if isinstance(altavoz, str) else {}
            response = await casa.script(sonido, **extra)
            return _respuesta(response, frases().sonido_listo, frases().sonido_fallo)
        grupo = grupo_de.get(accion)
        if grupo is None:
            return Resultado(False, frases().no_puedo_accion)
        error = _error_de_valor(casa, accion, valor)
        if error is not None:
            return error
        script = scripts[grupo]
        if grupo == "reproductor":
            response = await casa.script(script, accion=accion)
            return _respuesta(response, frases().listo[accion], frases().fallo[accion])
        if grupo == "abrir":
            pedido = texto(valor)
            response = await casa.script(script, nombre=pedido)
            return _respuesta(response, frases().abrir_listo.format(texto=pedido), frases().abrir_fallo)
        if grupo == "youtube":
            pedido = texto(valor)
            espera = casa.opciones.get("espera_perfil")
            extra = {} if espera is None else {"espera_perfil": espera}
            response = await casa.script(script, busqueda=pedido, video="", **extra)
            return _respuesta(response, frases().youtube_listo.format(texto=pedido), frases().youtube_fallo)
        if grupo == "boton":
            pedido = texto(valor)
            response = await casa.script(script, boton=pedido)
            return _respuesta(response, frases().boton_listo.format(texto=pedido), frases().boton_fallo)
        if grupo == "pantalla":
            pedido = normalizar(valor)
            response = await casa.script(script, estado=pedido)
            return _respuesta(response, frases().pantalla_listo[pedido], frases().pantalla_fallo)
        if accion == "volumen":
            nivel = _nivel(valor)
            data = {"nivel": nivel}
            success = frases().volumen_puesto.format(nivel=nivel)
        elif accion == "subir_volumen":
            data = {"cambio": 10}
            success = frases().volumen_subido
        else:
            data = {"cambio": -10}
            success = frases().volumen_bajado
        response = await casa.script(script, **data)
        return _respuesta(response, success, frases().volumen_fallo)

    acciones = {
        accion: Accion(repetible=accion in _REPETIBLES, sin_conexion=scripts_esperan or accion == "encender")
        for accion in grupo_de
    }
    acciones["estado"] = Accion(lectura=True)
    opciones: dict[str, Opcion] = {}
    if "youtube" in scripts:
        opciones["espera_perfil"] = Opcion(_espera_perfil)
    extras = None
    if sonido is not None:
        opciones["altavoz"] = Opcion(_altavoz)
        opciones["altavoces"] = Opcion(_altavoces)

        def extras(valores: Mapping[str, object]) -> tuple[dict[str, Accion], dict[str, frozenset[str]]]:
            tiene_altavoz = _altavoz_valido(valores.get("altavoz"))
            tiene_tabla = bool(altavoces_de(valores))
            if not (tiene_altavoz or tiene_tabla):
                return {}, {}
            scripts_extra = {sonido: frozenset({"altavoz"})}
            if tiene_tabla and conectar is not None:
                scripts_extra[conectar] = frozenset({"altavoz", "altavoz_fuente"})
            return (
                {"sonido": Accion(sin_conexion=scripts_esperan)},
                scripts_extra,
            )

    return Tipo(
        nombre=nombre,
        dominios=frozenset({"media_player"}),
        acciones=acciones,
        ejecutar=ejecutar,
        validar=_validar,
        scripts=datos,
        opciones=opciones,
        presupuesto_s=45.0,
        extras=extras,
    )


TIPO = tipo_tele(
    "tele",
    {
        "reproductor": "asistente_tele_reproductor",
        "abrir": "asistente_tele_abrir",
        "youtube": "asistente_tele_youtube",
        "boton": "asistente_tele_boton",
        "pantalla": "asistente_tele_pantalla",
        "volumen": "asistente_volumen",
    },
    scripts_esperan=True,  # los de `ha/modulos/tele` esperan a que la tele deje de estar `unavailable`
    sonido="asistente_tele_sonido",
    conectar="asistente_tele_conectar",
)
