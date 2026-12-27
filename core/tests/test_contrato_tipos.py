"""Contrato común de los tipos de aparato de la herramienta `dispositivo`.

Las pruebas recorren la lista de tipos y acciones que publica Core, no sus
funciones internas. Un tipo o una acción nueva sin ejemplo en `EJEMPLOS` las
hace fallar.
"""

from __future__ import annotations

import asyncio
from dataclasses import dataclass

import pytest

from nucleo.catalogo import dispositivo
from nucleo.dispositivos import (
    Dispositivo,
    SessionState,
    dominios,
    ejecutar,
    scripts,
    servicios,
    _TIPOS,
)
from nucleo.gemini_live import funcion
from test_dispositivos import CONTROL, FakeLink, state
from test_tipo_cortina import EJEMPLOS as CORTINA

LECTURAS = frozenset({"estado"})
SIN_CONFIRMAR = "Lo mandé, pero no pude confirmarlo."


@dataclass(frozen=True)
class Ejemplo:
    tipo: str
    accion: str
    antes: dict
    valor: str | None = None
    despues: dict | None = None
    dominio: str = ""
    solo_envio: bool = False

    @property
    def entidad(self) -> str:
        dominio = self.dominio or sorted(dominios(self.tipo))[0]
        return f"{dominio}.ejemplo"

    def devices(self, **campos) -> dict[str, Dispositivo]:
        campos.setdefault("opciones", {"solo_envio": self.solo_envio})
        return {"aparato": Dispositivo("aparato", self.tipo, self.entidad, **campos)}

    def __str__(self) -> str:
        partes = [self.tipo, self.accion, self.dominio, self.valor or "", "solo_envio" if self.solo_envio else ""]
        return "-".join(parte.replace(" ", "_") for parte in partes if parte)


def _clima(value: str = "cool", **cambios) -> dict:
    attributes = {
        "hvac_modes": ["off", "cool", "heat"],
        "fan_modes": ["low", "high"],
        "min_temp": 16,
        "max_temp": 30,
        "temperature": 20,
        "fan_mode": "low",
    }
    return state(value, **{**attributes, **cambios})


def _ejemplos() -> list[Ejemplo]:
    off, on = state("off"), state("on")
    lista = [
        Ejemplo("interruptor", "estado", on, dominio="switch"),
        Ejemplo("interruptor", "estado", on, dominio="light"),
        Ejemplo("clima", "encender", _clima("off"), despues=_clima("cool"), dominio="climate"),
        Ejemplo("clima", "apagar", _clima(), despues=_clima("off")),
        Ejemplo("clima", "modo", _clima(), "heat", _clima("heat")),
        Ejemplo("clima", "temperatura", _clima(), "22", _clima(temperature=22)),
        Ejemplo("clima", "ventilador", _clima(), "high", _clima(fan_mode="high")),
        Ejemplo("clima", "estado", _clima()),
        Ejemplo("riego", "abrir", state("closed"), despues=state("open")),
        Ejemplo("riego", "cerrar", state("open"), despues=state("closed")),
        Ejemplo("riego", "estado", state("closed")),
        Ejemplo("opcion", "elegir", state("uno", options=["uno", "dos"]), "dos", state("dos", options=["uno", "dos"])),
        Ejemplo("opcion", "estado", state("uno", options=["uno", "dos"])),
        Ejemplo("boton", "pulsar", state("unknown")),
        Ejemplo("sensor", "estado", state("21", unit_of_measurement="°C"), dominio="sensor"),
        Ejemplo("sensor", "estado", on, dominio="binary_sensor"),
        Ejemplo(
            "parlante", "volumen", state("idle", volume_level=0.1), "30", state("idle", volume_level=0.3)
        ),
        Ejemplo("parlante", "pausa", state("playing"), despues=state("paused")),
        Ejemplo("parlante", "play", state("paused"), despues=state("playing")),
        Ejemplo("parlante", "estado", state("playing")),
        Ejemplo("automatizacion", "activar", off, despues=on),
        Ejemplo("automatizacion", "desactivar", on, despues=off),
        Ejemplo("automatizacion", "estado", on),
        Ejemplo("tele", "estado", on),
    ]
    for dominio in ("switch", "light"):
        lista.append(Ejemplo("interruptor", "encender", off, despues=on, dominio=dominio))
        lista.append(Ejemplo("interruptor", "apagar", on, despues=off, dominio=dominio))
    for accion, valor in (
        ("encender", None),
        ("encender", "frio"),
        ("encender", "frio 22"),
        ("apagar", None),
        ("modo", "frio"),
        ("modo", "frio 22"),
        ("temperatura", "22"),
        ("ventilador", "high"),
        ("estado", None),
    ):
        lista.append(Ejemplo("clima", accion, _clima(), valor, solo_envio=True))
    for accion, valor in (
        ("encender", None),
        ("apagar", None),
        ("play", None),
        ("pausa", None),
        ("detener", None),
        ("siguiente", None),
        ("anterior", None),
        ("silenciar", None),
        ("activar_sonido", None),
        ("canal_arriba", None),
        ("canal_abajo", None),
        ("abrir", "ejemplo"),
        ("youtube", "ejemplo"),
        ("boton", "inicio"),
        ("pantalla", "apagar"),
        ("volumen", "30"),
        ("subir_volumen", None),
        ("bajar_volumen", None),
    ):
        lista.append(Ejemplo("tele", accion, on, valor))
    lista += [Ejemplo("cortina", *fila) for fila in CORTINA]
    return lista


EJEMPLOS = _ejemplos()
ORDENES = [ejemplo for ejemplo in EJEMPLOS if ejemplo.accion not in LECTURAS]


class Casa(FakeLink):
    """El HA falso de las pruebas, con lo que contesta a una orden.

    `ok` la acepta, `rechazo` responde error y `sin_respuesta` se corta después
    de mandarla. Con `cambia`, el estado pasa al final del ejemplo tras la orden.
    """

    def __init__(self, ejemplo: Ejemplo, *, modo: str = "ok", cambia: bool = True, antes: dict | None = None) -> None:
        super().__init__()
        self.ejemplo = ejemplo
        self.modo = modo
        self.cambia = cambia
        self.data[ejemplo.entidad] = ejemplo.antes if antes is None else antes
        self.service_ok = modo == "ok"
        if modo in ("ok", "rechazo_del_script"):
            resultado = "listo" if modo == "ok" else "error"
            self.script_results = {nombre: {"resultado": resultado} for nombre in scripts(ejemplo.tipo)}

    def _despues(self) -> None:
        if self.cambia and self.ejemplo.despues is not None:
            self.data[self.ejemplo.entidad] = self.ejemplo.despues

    async def service(self, domain, service, data, timeout_s=None, envio=None) -> bool:
        ok = await super().service(domain, service, data, timeout_s=timeout_s, envio=envio)
        self._despues()
        if self.modo == "sin_respuesta" and envio is not None:
            envio.sin_respuesta = True
        return ok

    async def script(self, name, data, timeout_s=None, envio=None) -> dict | None:
        answer = await super().script(name, data, timeout_s=timeout_s, envio=envio)
        self._despues()
        if self.modo == "sin_respuesta" and envio is not None:
            envio.sin_respuesta = True
        return answer


def ordenes(link: FakeLink) -> list[tuple]:
    return [call for call in link.calls if call[0] != "read"]


async def correr(ejemplo: Ejemplo, link: FakeLink, devices=None, **kwargs):
    return await ejecutar(
        link,
        "aparato",
        ejemplo.accion,
        ejemplo.valor,
        devices=ejemplo.devices() if devices is None else devices,
        **kwargs,
    )


def test_hay_ejemplo_de_cada_tipo_y_accion() -> None:
    declaradas = {(tipo, accion) for tipo, lista in _TIPOS.items() for accion in lista}
    assert {(ejemplo.tipo, ejemplo.accion) for ejemplo in EJEMPLOS} == declaradas
    for tipo in _TIPOS:
        usados = {ejemplo.entidad.split(".")[0] for ejemplo in EJEMPLOS if ejemplo.tipo == tipo}
        assert usados == dominios(tipo), tipo


@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_el_ejemplo_funciona_y_solo_una_orden_manda(ejemplo: Ejemplo) -> None:
    """Base de las pruebas negativas: sin trabas, cada orden sí sale."""
    link = Casa(ejemplo)
    result = await correr(ejemplo, link)
    assert result is not None and result.ok is True, result
    assert len(ordenes(link)) == (0 if ejemplo.accion in LECTURAS else 1)


# --- 1. control, permiso y plazo ---------------------------------------------


@pytest.mark.parametrize("control", [state("off"), state("unavailable"), state("unknown"), None], ids=repr)
@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_sin_control_no_sale_ninguna_orden(ejemplo: Ejemplo, control: dict | None) -> None:
    for devices in (ejemplo.devices(), ejemplo.devices(confirmar=frozenset({ejemplo.accion}))):
        link = Casa(ejemplo)
        link.data[CONTROL] = control
        result = await correr(ejemplo, link, devices, confirmado=True)
        assert result is not None and result.ok is False
        assert ordenes(link) == []


@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_sin_permiso_no_sale_ninguna_orden(ejemplo: Ejemplo) -> None:
    preguntas = []

    async def negado() -> bool:
        preguntas.append(True)
        return False

    link = Casa(ejemplo)
    result = await correr(ejemplo, link, before_command=negado)
    assert ordenes(link) == []
    if ejemplo.accion in LECTURAS:
        assert preguntas == []
    else:
        assert result is None and preguntas == [True]


@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_con_el_plazo_vencido_no_sale_ninguna_orden(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo)
    result = await correr(ejemplo, link, deadline=asyncio.get_running_loop().time() - 1.0)
    assert result is not None and result.ok is False
    assert ordenes(link) == []


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_si_el_plazo_vence_antes_de_mandar_no_sale_la_orden(ejemplo: Ejemplo, monkeypatch) -> None:
    loop = asyncio.get_running_loop()
    reloj = loop.time
    salto = [0.0]
    monkeypatch.setattr(loop, "time", lambda: reloj() + salto[0])

    async def vence() -> bool:
        salto[0] = 3600.0
        return True

    link = Casa(ejemplo)
    result = await correr(ejemplo, link, deadline=loop.time() + 60.0, before_command=vence)
    assert result is not None and result.ok is False
    assert ordenes(link) == []


@pytest.mark.parametrize("accion", ["activar", "desactivar"])
async def test_solo_estado_no_manda(accion: str) -> None:
    ejemplo = next(item for item in EJEMPLOS if item.tipo == "automatizacion" and item.accion == accion)
    link = Casa(ejemplo)
    result = await correr(ejemplo, link, ejemplo.devices(opciones={"solo_estado": True}), confirmado=True)
    assert result is not None and result.ok is False
    assert ordenes(link) == []


# --- 2. entidad propia y listas del tipo -------------------------------------


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_la_orden_va_a_la_entidad_propia_y_a_las_listas_del_tipo(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo)
    await correr(ejemplo, link)
    enviadas = ordenes(link)
    assert enviadas
    for orden in enviadas:
        if orden[0] == "service":
            _, domain, service, data = orden
            assert (domain, service) in servicios(ejemplo.tipo)
            destino = "entity_id"
        else:
            _, name, data, _timeout = orden
            assert name in scripts(ejemplo.tipo)
            destino = "entidad"
        assert data[destino] == ejemplo.entidad
        otros = {"entity_id", "entidad", "area_id", "device_id", "floor_id", "label_id"} - {destino}
        assert not otros & set(data)


@pytest.mark.parametrize("tipo", list(_TIPOS))
async def test_todo_lo_declarado_por_el_tipo_se_usa(tipo: str) -> None:
    usados_servicios: set[tuple[str, str]] = set()
    usados_scripts: set[str] = set()
    for ejemplo in ORDENES:
        if ejemplo.tipo != tipo:
            continue
        link = Casa(ejemplo)
        await correr(ejemplo, link)
        usados_servicios |= {(call[1], call[2]) for call in ordenes(link) if call[0] == "service"}
        usados_scripts |= {call[1] for call in ordenes(link) if call[0] == "script"}
    assert usados_servicios == servicios(tipo)
    assert usados_scripts == scripts(tipo)


# --- 3. lectura y confirmación -----------------------------------------------


@pytest.mark.parametrize("ejemplo", [item for item in EJEMPLOS if item.accion in LECTURAS], ids=str)
@pytest.mark.parametrize("valor", [None, "encender", "30"])
async def test_una_lectura_nunca_manda(ejemplo: Ejemplo, valor: str | None) -> None:
    for antes in (ejemplo.antes, state("off"), state("unavailable"), state("unknown")):
        link = Casa(ejemplo, antes=antes)
        await ejecutar(link, "aparato", ejemplo.accion, valor, devices=ejemplo.devices(), confirmado=True)
        assert ordenes(link) == []


@pytest.mark.parametrize("confirmado", [False, True])
@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_con_confirmacion_no_sale_a_la_primera(ejemplo: Ejemplo, confirmado: bool) -> None:
    ahora = [100.0]
    session = SessionState()
    devices = ejemplo.devices(confirmar=frozenset({ejemplo.accion}))
    link = Casa(ejemplo)

    async def pedir(si: bool):
        return await correr(ejemplo, link, devices, state=session, confirmado=si, now=lambda: ahora[0])

    primera = await pedir(confirmado)
    assert primera is not None and "falta confirmar" in primera.spoken
    ahora[0] += 1.0
    pronto = await pedir(True)
    assert pronto is not None and "falta confirmar" in pronto.spoken
    assert ordenes(link) == []
    ahora[0] += 2.0
    final = await pedir(True)
    assert final is not None and final.ok is True
    assert len(ordenes(link)) == (0 if ejemplo.accion in LECTURAS else 1)


# --- 4. nunca «ok» sin que la orden haya resultado ----------------------------


def _vale_sin_conexion(ejemplo: Ejemplo) -> bool:
    # La tele: sus scripts esperan a que vuelva y deciden ellos.
    return ejemplo.tipo == "tele" and ejemplo.accion not in LECTURAS


def lecturas_del_aparato(link: FakeLink, ejemplo: Ejemplo) -> int:
    """Cuántas veces se leyó el aparato antes de la primera orden."""
    total = 0
    for call in link.calls:
        if call[0] != "read":
            break
        total += call[1] == ejemplo.entidad
    return total


@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_no_disponible(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, antes=state("unavailable"), cambia=False)
    result = await correr(ejemplo, link)
    assert result is not None
    if _vale_sin_conexion(ejemplo):
        assert result.ok is True and len(ordenes(link)) == 1
    else:
        assert result.ok is False and ordenes(link) == []
        assert result.spoken.endswith(" no responde.")


@pytest.mark.parametrize("ejemplo", EJEMPLOS, ids=str)
async def test_no_disponible_con_confirmacion(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, antes=state("unavailable"), cambia=False)
    result = await correr(ejemplo, link, ejemplo.devices(confirmar=frozenset({ejemplo.accion})))
    assert result is not None
    assert ordenes(link) == []
    if _vale_sin_conexion(ejemplo):
        assert result.ok is True and "falta confirmar" in result.spoken
    else:
        assert result.ok is False and result.spoken.endswith(" no responde.")


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_el_aparato_se_lee_una_sola_vez_antes_de_mandar(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo)
    await correr(ejemplo, link)
    assert lecturas_del_aparato(link, ejemplo) == (0 if _vale_sin_conexion(ejemplo) else 1)


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_si_no_se_pudo_leer_el_aparato_se_comporta_como_antes(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, cambia=False)
    del link.data[ejemplo.entidad]
    result = await correr(ejemplo, link)
    # La tele manda sin leer; los demás ya decían que no respondía. Una sola lectura en ambos.
    assert result is not None and result.ok is (ejemplo.tipo == "tele")
    assert len(ordenes(link)) == (1 if ejemplo.tipo == "tele" else 0)
    assert lecturas_del_aparato(link, ejemplo) == (0 if _vale_sin_conexion(ejemplo) else 1)


@pytest.mark.parametrize("ejemplo", [e for e in ORDENES if e.tipo in ("tele", "boton")], ids=str)
async def test_un_estado_desconocido_no_frena_la_orden(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, antes=state("unknown"), cambia=False)
    result = await correr(ejemplo, link)
    assert result is not None and result.ok is True and len(ordenes(link)) == 1


@pytest.mark.parametrize("modo", ["rechazo", "rechazo_del_script"])
@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_orden_rechazada_nunca_es_ok(ejemplo: Ejemplo, modo: str) -> None:
    # Aunque el estado cambie por otro lado, un rechazo no se cuenta como hecho.
    link = Casa(ejemplo, modo=modo)
    result = await correr(ejemplo, link)
    assert len(ordenes(link)) == 1
    assert result is not None and result.ok is False


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_orden_sin_respuesta_dice_que_no_la_pudo_confirmar(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, modo="sin_respuesta", cambia=False)
    result = await correr(ejemplo, link)
    assert len(ordenes(link)) == 1
    assert result is not None and result.ok is False
    assert result.spoken == SIN_CONFIRMAR


@pytest.mark.parametrize("ejemplo", ORDENES, ids=str)
async def test_orden_aceptada_sin_cambio_de_estado(ejemplo: Ejemplo) -> None:
    link = Casa(ejemplo, cambia=False)
    result = await correr(ejemplo, link, confirm_seconds=0.05)
    assert result is not None
    # No hay estado que releer: un botón no lo tiene, la tele contesta por su
    # script y un aparato de solo envío solo puede decir que mandó la orden.
    if ejemplo.tipo == "boton":
        assert result.ok is True and result.spoken == "Pulsé aparato."
    elif ejemplo.solo_envio:
        assert result.ok is True and result.spoken.startswith("Le mandé ")
    elif ejemplo.tipo == "tele":
        assert result.ok is True
    else:
        assert result.ok is False and result.spoken == SIN_CONFIRMAR


# --- 5. lo que ve el modelo ---------------------------------------------------


def _casa_de_ejemplo() -> dict[str, Dispositivo]:
    filas = (
        ("enchufe", "interruptor", "switch.enchufe", {"descripcion": "enchufe de ejemplo"}),
        ("aire", "clima", "climate.aire", {}),
        ("aire_ir", "clima", "climate.aire_ir", {"opciones": {"solo_envio": True}}),
        ("llave", "riego", "valve.llave", {}),
        ("perfil", "opcion", "select.perfil", {}),
        ("timbre", "boton", "button.timbre", {}),
        ("termometro", "sensor", "sensor.termometro", {}),
        ("altavoz", "parlante", "media_player.altavoz", {}),
        ("rutina", "automatizacion", "automation.rutina", {}),
        ("vigia", "automatizacion", "automation.vigia", {"descripcion": "aviso", "opciones": {"solo_estado": True}}),
        ("pantalla", "tele", "media_player.pantalla", {}),
        ("visillo", "cortina", "cover.visillo", {}),
    )
    return {nombre: Dispositivo(nombre, tipo, entidad, **campos) for nombre, tipo, entidad, campos in filas}


def test_la_declaracion_completa_no_cambia() -> None:
    devices = _casa_de_ejemplo()
    assert {disp.tipo for disp in devices.values()} == set(_TIPOS)
    tele = (
        "encender, apagar, play, pausa, detener, siguiente, anterior, silenciar, activar_sonido, "
        "canal_arriba, canal_abajo, abrir, youtube, boton, pantalla, volumen, subir_volumen, "
        "bajar_volumen, estado"
    )
    assert funcion(dispositivo(devices)) == {
        "type": "function",
        "name": "dispositivo",
        "description": (
            "Controla un dispositivo de la casa. Dispositivos y acciones disponibles: "
            "enchufe: encender, apagar, estado (enchufe de ejemplo); "
            "aire: encender, apagar, modo, temperatura, ventilador, estado; "
            "aire_ir: encender, apagar, modo, temperatura, ventilador, estado "
            "(solo envío: la orden se manda, no se confirma el resultado); "
            "llave: abrir, cerrar, estado; "
            "perfil: elegir, estado; "
            "timbre: pulsar; "
            "termometro: estado; "
            "altavoz: volumen, pausa, play, estado; "
            "rutina: activar, desactivar, estado; "
            "vigia: activar, desactivar, estado (aviso) (solo consulta); "
            f"pantalla: {tele}; "
            "visillo: abrir, cerrar, detener, estado."
            " Una automatización se activa o desactiva; no se puede ejecutar a mano."
            " Manda confirmado=true únicamente después de que el usuario responda que sí "
            "de viva voz a la confirmación, nunca por iniciativa propia."
        ),
        "parameters": {
            "type": "object",
            "properties": {
                "nombre": {
                    "type": "string",
                    "enum": list(devices),
                    "description": "Nombre del dispositivo tal como aparece en la lista.",
                },
                "accion": {
                    "type": "string",
                    "enum": [
                        "encender",
                        "apagar",
                        "estado",
                        "modo",
                        "temperatura",
                        "ventilador",
                        "abrir",
                        "cerrar",
                        "elegir",
                        "pulsar",
                        "volumen",
                        "pausa",
                        "play",
                        "activar",
                        "desactivar",
                        "detener",
                        "siguiente",
                        "anterior",
                        "silenciar",
                        "activar_sonido",
                        "canal_arriba",
                        "canal_abajo",
                        "youtube",
                        "boton",
                        "pantalla",
                        "subir_volumen",
                        "bajar_volumen",
                    ],
                    "description": "Acción a realizar; depende del tipo de dispositivo.",
                },
                "valor": {
                    "type": "string",
                    "description": "Modo, temperatura, opción, búsqueda o valor según la acción.",
                },
                "confirmado": {
                    "type": "boolean",
                    "description": (
                        "Solo se manda true después de que el usuario responda que sí de viva voz "
                        "a la confirmación que pidió Tsukumo, nunca por iniciativa propia."
                    ),
                },
            },
            "required": ["nombre", "accion"],
        },
    }
