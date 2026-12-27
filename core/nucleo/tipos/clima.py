"""Aire acondicionado y calefacción: dominio `climate`.

Con `solo_envio` el aparato no confirma (infrarrojo): la orden se manda y las
frases dicen que no se pudo confirmar.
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
    booleano,
    disponible,
    elegir_opcion,
    formato_numero,
    no_pude_cambiar,
    no_puedo_accion,
    no_responde,
    nombre_dicho,
    normalizar,
    numero,
    sin_confirmar,
)


@dataclass(frozen=True)
class Frases:
    etiquetas: Mapping[str, str]  # cómo se dice cada modo de HA
    modos_oidos: Mapping[str, frozenset[str]]  # por modo de HA, además de su nombre
    relleno: frozenset[str]  # palabras que no dicen ni modo ni temperatura
    ya_encendido: str
    encendido: str
    apagado: str
    sin_modo: str
    sin_modo_conocido: str
    modo_puesto: str
    falta_temperatura: str
    temperatura_rango: str
    temperatura_puesta: str
    sin_ventilador: str
    ventilador_puesto: str
    no_entendi: str
    esta_apagado: str
    esta_en_modo: str
    esta_en_modo_grados: str
    fue_apagar: str
    fue_modo: str
    fue_modo_grados: str
    no_pude_mandar: str
    mande_encender: str
    mande_apagar: str
    mande_encender_modo: str
    mande_encender_modo_grados: str
    mande_modo: str
    mande_modo_grados: str
    mande_grados: str
    mande_ventilador: str


def frases() -> Frases:
    return textos().tipos["clima"]


_MODOS_REALES = frozenset({"cool", "heat", "dry", "fan_only", "auto", "heat_cool"})


def _modo_dicho(mode: str) -> str:
    return frases().etiquetas.get(mode, str(mode).replace("_", " "))


def _valor_dicho(accion: str, valor: str) -> str:
    """El valor con los nombres de modo de HA dichos como en el idioma."""
    if accion == "ventilador":  # un `auto` de ventilador no es el modo del clima
        return valor
    etiquetas = frases().etiquetas
    return " ".join(etiquetas.get(normalizar(palabra), palabra) for palabra in valor.split())


def _modo_oido(palabra: str) -> str | None:
    """El modo de HA que nombra `palabra`: el propio nombre o un sinónimo del idioma."""
    if palabra in _MODOS_REALES:
        return palabra
    for modo, palabras in frases().modos_oidos.items():
        if palabra in palabras:
            return modo
    return None


def _modo_ofrecido(valor: object, modos: list[str]) -> str | None:
    """El de `modos` que nombra `valor`, por su nombre de HA o como se dice."""
    return elegir_opcion(valor, modos) or elegir_opcion(_modo_oido(normalizar(valor)), modos)


def _clima_pedido(valor: object) -> tuple[str | None, float | None, bool]:
    mode: str | None = None
    number: float | None = None
    sobra = False
    dicho = f" {normalizar(valor)} "
    for modo, palabras in frases().modos_oidos.items():
        for frase in palabras:
            if " " in frase:  # «frío y calor» es un solo modo, no dos
                dicho = dicho.replace(f" {frase} ", f" {modo} ")
    for token in dicho.split():
        if token in frases().relleno:
            continue
        mapped = _modo_oido(token)
        if mapped is not None:
            if mode is not None and mode != mapped:
                sobra = True
            mode = mapped
            continue
        parsed = numero(token.rstrip("°ºcC"))
        if parsed is not None:
            if number is not None and parsed != number:
                sobra = True
            number = parsed
            continue
        sobra = True
    return mode, number, sobra


def _temperatura_rango(attributes: dict) -> tuple[float, float]:
    low = numero(attributes.get("min_temp"))
    high = numero(attributes.get("max_temp"))
    if low is None:
        low = 10.0
    if high is None:
        high = 35.0
    if high < low:
        low, high = high, low
    return low, high


def _temperatura_error(casa: Casa, valor: object, attributes: dict) -> Resultado | None:
    number = numero(valor)
    if number is None:
        return Resultado(False, frases().falta_temperatura.format(nombre=nombre_dicho(casa)))
    low, high = _temperatura_rango(attributes)
    if not (low <= number <= high):
        return Resultado(
            False,
            frases().temperatura_rango.format(
                nombre=nombre_dicho(casa), minimo=formato_numero(low), maximo=formato_numero(high)
            ),
        )
    return None


def _clima_solo_envio_validar(
    casa: Casa, accion: str, valor: str | None, data: dict
) -> Resultado | None:
    attributes = data["attributes"]
    if accion == "ventilador":
        modes = [item for item in attributes.get("fan_modes", []) if isinstance(item, str)]
        if elegir_opcion(valor, modes) is None:
            return Resultado(False, frases().sin_ventilador.format(nombre=nombre_dicho(casa)))
        return None
    mode, number, sobra = _clima_pedido(valor)
    if sobra:
        return Resultado(False, frases().no_entendi.format(nombre=nombre_dicho(casa)))
    if accion == "temperatura":
        if number is None:
            return Resultado(False, frases().falta_temperatura.format(nombre=nombre_dicho(casa)))
        problem = _temperatura_error(casa, number, attributes)
        if problem is not None:
            return problem
        if mode is not None:
            if _clima_modo_canonico(mode, attributes) is None:
                return Resultado(False, frases().sin_modo.format(nombre=nombre_dicho(casa)))
        elif normalizar(data.get("state")) not in _MODOS_REALES:
            return Resultado(False, frases().sin_modo_conocido.format(nombre=nombre_dicho(casa)))
        return None
    canonical = _clima_modo_canonico(mode, attributes) if mode is not None else None
    if canonical is None:
        return Resultado(False, frases().sin_modo.format(nombre=nombre_dicho(casa)))
    if number is not None:
        return _temperatura_error(casa, number, attributes)
    return None


def _clima_modo_canonico(mode: str, attributes: dict) -> str | None:
    modes = [item for item in attributes.get("hvac_modes", []) if isinstance(item, str)]
    if not modes:
        return mode
    if mode in modes:
        return mode
    return elegir_opcion(mode, modes)


def _modo_asumido(state: object, attributes: dict) -> str | None:
    norm = normalizar(state)
    if norm not in _MODOS_REALES:
        return None
    return _clima_modo_canonico(norm, attributes)


def _estado_clima_solo_envio(casa: Casa, value: str, attributes: dict) -> Resultado:
    if value in ("off", "standby"):
        return Resultado(True, frases().fue_apagar.format(nombre=nombre_dicho(casa)))
    modo = _modo_dicho(value)
    temperature = numero(attributes.get("temperature"))
    if temperature is None:
        return Resultado(True, frases().fue_modo.format(nombre=nombre_dicho(casa), modo=modo))
    return Resultado(
        True,
        frases().fue_modo_grados.format(
            nombre=nombre_dicho(casa), modo=modo, grados=formato_numero(temperature)
        ),
    )


async def _clima_solo_envio(casa: Casa, accion: str, valor: str | None) -> Resultado:
    data = await casa.leer()
    attributes = data["attributes"] if data is not None else {}
    if accion in ("encender", "apagar"):
        if not isinstance(data, dict) or data.get("state") in (None, "unavailable"):
            return no_responde(casa)
        if accion == "encender":
            mode, number, sobra = _clima_pedido(valor)
            if sobra:
                return Resultado(False, frases().no_entendi.format(nombre=nombre_dicho(casa)))
            if mode is None and number is not None:
                assumed = _modo_asumido(data["state"], attributes)
                if assumed is None:
                    return Resultado(False, frases().sin_modo_conocido.format(nombre=nombre_dicho(casa)))
                mode = assumed
            if mode is not None:
                canonical = _clima_modo_canonico(mode, attributes)
                if canonical is None:
                    return Resultado(False, frases().sin_modo.format(nombre=nombre_dicho(casa)))
                if number is not None:
                    problem = _temperatura_error(casa, number, attributes)
                    if problem is not None:
                        return problem
                    ok = await casa.servicio("climate", "set_temperature", hvac_mode=canonical, temperature=number)
                    if not ok:
                        return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
                    return Resultado(
                        True,
                        frases().mande_encender_modo_grados.format(
                            nombre=nombre_dicho(casa),
                            modo=_modo_dicho(canonical),
                            grados=formato_numero(number),
                        ),
                    )
                ok = await casa.servicio("climate", "set_hvac_mode", hvac_mode=canonical)
                if not ok:
                    return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
                return Resultado(
                    True,
                    frases().mande_encender_modo.format(
                        nombre=nombre_dicho(casa), modo=_modo_dicho(canonical)
                    ),
                )
        target = "on" if accion == "encender" else "off"
        ok = await casa.servicio("climate", f"turn_{target}")
        if not ok:
            return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
        frase = frases().mande_encender if accion == "encender" else frases().mande_apagar
        return Resultado(True, frase.format(nombre=nombre_dicho(casa)))
    if accion == "estado":
        if not disponible(data):
            return no_responde(casa)
        return _estado_clima_solo_envio(casa, data["state"], attributes)
    if not isinstance(data, dict) or data.get("state") in (None, "unavailable"):
        return no_responde(casa)
    if accion == "modo":
        problem = _clima_solo_envio_validar(casa, accion, valor, data)
        if problem is not None:
            return problem
        mode, number, _sobra = _clima_pedido(valor)
        canonical = _clima_modo_canonico(mode, attributes)
        if number is not None:
            ok = await casa.servicio("climate", "set_temperature", hvac_mode=canonical, temperature=number)
            if not ok:
                return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
            return Resultado(
                True,
                frases().mande_modo_grados.format(
                    nombre=nombre_dicho(casa),
                    modo=_modo_dicho(canonical),
                    grados=formato_numero(number),
                ),
            )
        ok = await casa.servicio("climate", "set_hvac_mode", hvac_mode=canonical)
        if not ok:
            return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
        return Resultado(
            True, frases().mande_modo.format(nombre=nombre_dicho(casa), modo=_modo_dicho(canonical))
        )
    if accion == "temperatura":
        problem = _clima_solo_envio_validar(casa, accion, valor, data)
        if problem is not None:
            return problem
        mode, number, _sobra = _clima_pedido(valor)
        canonical: str | None = _clima_modo_canonico(mode, attributes) if mode is not None else None
        payload = {"temperature": number}
        if canonical is not None:
            payload["hvac_mode"] = canonical
        ok = await casa.servicio("climate", "set_temperature", **payload)
        if not ok:
            return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
        if canonical is not None:
            return Resultado(
                True,
                frases().mande_modo_grados.format(
                    nombre=nombre_dicho(casa),
                    modo=_modo_dicho(canonical),
                    grados=formato_numero(number),
                ),
            )
        return Resultado(
            True, frases().mande_grados.format(nombre=nombre_dicho(casa), grados=formato_numero(number))
        )
    if accion == "ventilador":
        modes = [item for item in attributes.get("fan_modes", []) if isinstance(item, str)]
        canonical = elegir_opcion(valor, modes)
        if canonical is None:
            return Resultado(False, frases().sin_ventilador.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("climate", "set_fan_mode", fan_mode=canonical)
        if not ok:
            return Resultado(False, frases().no_pude_mandar.format(nombre=nombre_dicho(casa)))
        return Resultado(
            True, frases().mande_ventilador.format(nombre=nombre_dicho(casa), ventilador=canonical)
        )
    return no_puedo_accion(casa)


def _estado_clima(casa: Casa, value: str, attributes: dict) -> Resultado:
    if value in ("off", "standby"):
        return Resultado(True, frases().esta_apagado.format(nombre=nombre_dicho(casa)))
    temperature = numero(attributes.get("temperature"))
    if temperature is None:
        return Resultado(True, frases().esta_en_modo.format(nombre=nombre_dicho(casa), modo=_modo_dicho(value)))
    return Resultado(
        True,
        frases().esta_en_modo_grados.format(
            nombre=nombre_dicho(casa), modo=_modo_dicho(value), grados=formato_numero(temperature)
        ),
    )


async def _ejecutar(casa: Casa, accion: str, valor: str | None) -> Resultado:
    if casa.opciones.get("solo_envio"):
        return await _clima_solo_envio(casa, accion, valor)
    data = await casa.leer()
    if not disponible(data):
        return no_responde(casa)
    attributes = data["attributes"]
    if accion == "estado":
        return _estado_clima(casa, data["state"], attributes)
    if accion == "encender" or accion == "apagar":
        target = "on" if accion == "encender" else "off"
        if accion == "encender" and data["state"] not in ("off", "unknown", "unavailable"):
            return Resultado(True, frases().ya_encendido.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("climate", f"turn_{target}")
        if not ok:
            return no_pude_cambiar(casa)
        if accion == "encender":
            predicate = lambda item: item["state"] not in ("off", "unavailable", "unknown")
            success = frases().encendido.format(nombre=nombre_dicho(casa))
        else:
            predicate = lambda item: item["state"] == "off"
            success = frases().apagado.format(nombre=nombre_dicho(casa))
        confirmed = await casa.esperar(predicate)
        if confirmed is not None and predicate(confirmed):
            return Resultado(True, success)
        if confirmed is not None and confirmed["state"] == "unavailable":
            return no_responde(casa)
        return Resultado(False, sin_confirmar())
    if accion == "modo":
        modes = [m for m in attributes.get("hvac_modes", []) if isinstance(m, str)]
        canonical = _modo_ofrecido(valor, modes)
        if canonical is None:
            return Resultado(False, frases().sin_modo.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("climate", "set_hvac_mode", hvac_mode=canonical)
        if not ok:
            return no_pude_cambiar(casa)
        confirmed = await casa.esperar(lambda item: normalizar(item["state"]) == normalizar(canonical))
        if confirmed is not None and normalizar(confirmed["state"]) == normalizar(canonical):
            return Resultado(
                True, frases().modo_puesto.format(nombre=nombre_dicho(casa), modo=_modo_dicho(canonical))
            )
        return Resultado(False, sin_confirmar())
    if accion == "temperatura":
        problem = _temperatura_error(casa, valor, attributes)
        if problem is not None:
            return problem
        number = numero(valor)
        ok = await casa.servicio("climate", "set_temperature", temperature=number)
        if not ok:
            return no_pude_cambiar(casa)

        def matches(item: dict) -> bool:
            current = numero(item["attributes"].get("temperature"))
            return current is not None and abs(current - number) < 0.5

        confirmed = await casa.esperar(matches)
        if confirmed is not None and matches(confirmed):
            return Resultado(
                True,
                frases().temperatura_puesta.format(
                    nombre=nombre_dicho(casa), grados=formato_numero(number)
                ),
            )
        return Resultado(False, sin_confirmar())
    if accion == "ventilador":
        modes = [m for m in attributes.get("fan_modes", []) if isinstance(m, str)]
        canonical = elegir_opcion(valor, modes)
        if canonical is None:
            return Resultado(False, frases().sin_ventilador.format(nombre=nombre_dicho(casa)))
        ok = await casa.servicio("climate", "set_fan_mode", fan_mode=canonical)
        if not ok:
            return no_pude_cambiar(casa)
        confirmed = await casa.esperar(
            lambda item: normalizar(item["attributes"].get("fan_mode")) == normalizar(canonical)
        )
        if (
            confirmed is not None
            and normalizar(confirmed["attributes"].get("fan_mode")) == normalizar(canonical)
        ):
            return Resultado(
                True,
                frases().ventilador_puesto.format(nombre=nombre_dicho(casa), ventilador=canonical),
            )
        return Resultado(False, sin_confirmar())
    return no_puedo_accion(casa)


async def _validar(casa: Casa, accion: str, valor: str | None) -> Resultado | None:
    if casa.opciones.get("solo_envio") and accion in ("temperatura", "modo", "ventilador"):
        data = await casa.leer()
        if not isinstance(data, dict) or data.get("state") in (None, "unavailable"):
            return no_responde(casa)
        return _clima_solo_envio_validar(casa, accion, valor, data)
    if accion == "temperatura":
        data = await casa.leer()
        if not disponible(data):
            return no_responde(casa)
        return _temperatura_error(casa, valor, data["attributes"])
    if accion in ("modo", "ventilador"):
        data = await casa.leer()
        if not disponible(data):
            return no_responde(casa)
        key = "hvac_modes" if accion == "modo" else "fan_modes"
        modes = [item for item in data["attributes"].get(key, []) if isinstance(item, str)]
        elegir = _modo_ofrecido if accion == "modo" else elegir_opcion
        if elegir(valor, modes) is None:
            frase = frases().sin_modo if accion == "modo" else frases().sin_ventilador
            return Resultado(False, frase.format(nombre=nombre_dicho(casa)))
    return None


TIPO = Tipo(
    nombre="clima",
    dominios=frozenset({"climate"}),
    acciones={
        "encender": Accion(),
        "apagar": Accion(),
        "modo": Accion(),
        "temperatura": Accion(),
        "ventilador": Accion(),
        "estado": Accion(lectura=True),
    },
    servicios={
        ("climate", "turn_on"): frozenset(),
        ("climate", "turn_off"): frozenset(),
        ("climate", "set_hvac_mode"): frozenset({"hvac_mode"}),
        ("climate", "set_temperature"): frozenset({"temperature", "hvac_mode"}),
        ("climate", "set_fan_mode"): frozenset({"fan_mode"}),
    },
    opciones={"solo_envio": Opcion(booleano, no_junto_con=("solo_estado",))},
    presupuesto_s=15.0,
    ejecutar=_ejecutar,
    validar=_validar,
    decir_valor=_valor_dicho,
)
