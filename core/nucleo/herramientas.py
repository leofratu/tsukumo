"""Las herramientas que puede llamar el modelo: su tabla y su despacho."""

from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from datetime import datetime
import logging
import re
from typing import TYPE_CHECKING
from zoneinfo import ZoneInfo

from aiohttp import web

from .config import Config
from .dispositivos import (
    acciones_de as acciones_de_dispositivo,
    ejecutar as ejecutar_dispositivo,
    presupuesto as presupuesto_dispositivo,
)
from .encargos import (
    Corrupto,
    Encargos,
    IntentoInvalido,
    LimiteActivos,
    LimiteDiario,
    NoExiste,
    ResumenInvalido,
    TextoInvalido,
    TransicionInvalida,
    EstadoInvalido,
)
from .ha import HomeAssistant
from .idiomas import textos
from .luz import aplicar_luz
from .memoria import MAX_TEXTO, limpiar_texto
from .memoria_casa import MemoriaCasa
from .recordatorios import (
    FechaInvalida,
    HoraInvalida,
    LimiteActivos as RecordatoriosLimiteActivos,
    NecesitaPrecision,
    NoExiste as RecordatorioNoExiste,
    Pasado,
    Recordatorios,
    RecordatoriosError,
    TextoInvalido as RecordatorioTextoInvalido,
    TipoInvalido as RecordatorioTipoInvalido,
)
from .respuestas import _ejecutar_con_candado, _json
from .tipos.contrato import sin_tiempo

if TYPE_CHECKING:
    from .server import _Slot

log = logging.getLogger("nucleo")

_TOOL_BUDGET_S = 10.0
_ENCARGOS_BUDGET_S = 10.0
_RECORDATORIOS_BUDGET_S = 10.0
_CONTROL_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]+")
_MAX_TOOL_CALLS = 64
# Encargos y nombres desconocidos comparten este candado de sesión.
_CANDADO_SIN_NOMBRE = "herramienta:invalida"


def _sin_registro(_herramientas: Herramientas, _arguments: dict) -> tuple[str, str]:
    return "?", "?"


@dataclass(frozen=True)
class _Herramienta:
    """Lo propio de una herramienta, declarado una sola vez."""

    valida: Callable[[Herramientas, dict], bool]
    correr: Callable[..., Awaitable[dict | None]]
    # Clave del candado en la sesión, según los argumentos y los aparatos.
    candado: Callable[[dict, dict], str]
    # Candado que no es de la sesión; reemplaza al anterior.
    candado_comun: Callable[[Herramientas], asyncio.Lock] | None = None
    # Segundos contados desde que llega el pedido, antes de esperar el candado.
    plazo: Callable[[Herramientas, dict], float] | None = None
    # Pieza y estado para el log: solo valores conocidos.
    registro: Callable[[Herramientas, dict], tuple[str, str]] = _sin_registro
    # La espera del candado también respeta el plazo; sus frases de fallo están en
    # `herramientas.fallos`, por nombre.
    respeta_plazo: bool = False


def _valida_memoria(_herramientas: Herramientas, arguments: dict) -> bool:
    if set(arguments) != {"texto"}:
        return False
    texto = arguments.get("texto")
    if not isinstance(texto, str):
        return False
    limpio = limpiar_texto(texto)
    return bool(limpio) and len(limpio) <= MAX_TEXTO


def _valida_crear_recordatorio(arguments: dict) -> bool:
    if not set(arguments) <= {
        "tipo", "texto", "en_minutos", "hora", "fecha", "dia", "ambigua",
        "repeticion", "dias",
    }:
        return False
    if not isinstance(arguments.get("tipo"), str):
        return False
    for campo in ("texto", "hora", "fecha", "dia", "repeticion"):
        if campo in arguments and not isinstance(arguments[campo], str):
            return False
    if "en_minutos" in arguments and (
        isinstance(arguments["en_minutos"], bool)
        or not isinstance(arguments["en_minutos"], int)
    ):
        return False
    if "ambigua" in arguments and not isinstance(arguments["ambigua"], bool):
        return False
    if "dias" in arguments:
        dias = arguments["dias"]
        if not isinstance(dias, list) or any(
            isinstance(dia, bool) or not isinstance(dia, int) for dia in dias
        ):
            return False
    return True


def _valida_cancelar_recordatorio(arguments: dict) -> bool:
    if not arguments or not set(arguments) <= {"id", "texto", "hora", "ambigua"}:
        return False
    for campo in ("id", "texto", "hora"):
        if campo in arguments and not isinstance(arguments[campo], str):
            return False
    if "ambigua" in arguments and not isinstance(arguments["ambigua"], bool):
        return False
    return True


def _valida_dispositivo(herramientas: Herramientas, arguments: dict) -> bool:
    if not set(arguments) <= {"nombre", "accion", "valor", "confirmado"}:
        return False
    nombre = arguments.get("nombre")
    accion = arguments.get("accion")
    valor = arguments.get("valor")
    confirmado = arguments.get("confirmado", False)
    if not isinstance(nombre, str) or not isinstance(accion, str):
        return False
    if valor is not None and not isinstance(valor, str):
        return False
    if not isinstance(confirmado, bool):
        return False
    device = herramientas.config.dispositivos.get(nombre)
    return device is not None and accion in acciones_de_dispositivo(device)


def _valida_luz(herramientas: Herramientas, arguments: dict) -> bool:
    if set(arguments) != {"area", "estado"}:
        return False
    area = arguments.get("area")
    room = area.strip().lower() if isinstance(area, str) else ""
    return room in herramientas.config.lights and arguments.get("estado") in ("on", "off")


def _candado_dispositivo(arguments: dict, devices: dict) -> str:
    device_name = arguments.get("nombre")
    if isinstance(device_name, str) and device_name in devices:
        return f"dispositivo:{device_name}"
    return "dispositivo:invalido"


def _plazo_dispositivo(herramientas: Herramientas, arguments: dict) -> float:
    device_name = arguments.get("nombre")
    device = herramientas.config.dispositivos.get(device_name) if isinstance(device_name, str) else None
    return presupuesto_dispositivo(device.tipo) if device is not None else _TOOL_BUDGET_S


def _registro_dispositivo(herramientas: Herramientas, arguments: dict) -> tuple[str, str]:
    device_name = arguments.get("nombre")
    device_action = arguments.get("accion")
    device = (
        herramientas.config.dispositivos.get(device_name)
        if isinstance(device_name, str)
        else None
    )
    if (
        device is not None
        and isinstance(device_action, str)
        and device_action in acciones_de_dispositivo(device)
    ):
        return device_name, device_action
    return "?", "?"


def _registro_luz(herramientas: Herramientas, arguments: dict) -> tuple[str, str]:
    area = arguments.get("area")
    estado = arguments.get("estado")
    room = area.strip().lower() if isinstance(area, str) else "?"
    if room not in herramientas.config.lights:
        room = "?"
    return room, estado if isinstance(estado, str) and estado in ("on", "off") else "?"


def _memoria(correr: Callable[..., Awaitable[dict | None]]) -> _Herramienta:
    # La memoria es del servidor, no de la sesión: un solo candado común que no
    # bloquea otras herramientas ni la apertura.
    async def con_memoria(herramientas, slot, name, arguments, loop, deadline, call_id):
        if not herramientas.config.con_memoria:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        return await correr(herramientas, slot, name, arguments, loop, deadline, call_id)

    return _Herramienta(
        valida=lambda herramientas, arguments: (
            herramientas.config.con_memoria and _valida_memoria(herramientas, arguments)
        ),
        correr=con_memoria,
        candado=lambda _arguments, _devices: "memoria",
        candado_comun=lambda herramientas: herramientas._memoria_casa.candado,
        plazo=lambda herramientas, _arguments: herramientas._memoria_casa.plazo_s,
    )


def _encargo(valida: Callable[[dict], bool]) -> _Herramienta:
    return _Herramienta(
        valida=lambda herramientas, arguments: herramientas._encargos is not None and valida(arguments),
        correr=lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._run_encargo_tool_async(slot, name, arguments, call_id, deadline)
        ),
        candado=lambda _arguments, _devices: _CANDADO_SIN_NOMBRE,
        plazo=lambda _herramientas, _arguments: _ENCARGOS_BUDGET_S,
        respeta_plazo=True,
    )


def _recordatorio(valida: Callable[[dict], bool]) -> _Herramienta:
    return _Herramienta(
        valida=lambda herramientas, arguments: (
            herramientas._recordatorios is not None and valida(arguments)
        ),
        correr=lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._run_recordatorio_tool_async(
                name, arguments, deadline, lambda: herramientas._tool_allowed(slot)
            )
        ),
        candado=lambda _arguments, _devices: "recordatorios",
        plazo=lambda _herramientas, _arguments: _RECORDATORIOS_BUDGET_S,
        respeta_plazo=True,
    )


_HERRAMIENTAS: dict[str, _Herramienta] = {
    "luz": _Herramienta(
        valida=_valida_luz,
        correr=lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._run_luz(slot, arguments, loop)
        ),
        candado=lambda _arguments, _devices: "luz",
        registro=_registro_luz,
    ),
    "dispositivo": _Herramienta(
        valida=_valida_dispositivo,
        correr=lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._run_dispositivo(slot, arguments, loop, deadline)
        ),
        candado=_candado_dispositivo,
        plazo=_plazo_dispositivo,
        registro=_registro_dispositivo,
    ),
    "recordar": _memoria(
        lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._memoria_casa.recordar(
                arguments, deadline, lambda: herramientas._tool_allowed(slot)
            )
        )
    ),
    "olvidar": _memoria(
        lambda herramientas, slot, name, arguments, loop, deadline, call_id: (
            herramientas._memoria_casa.olvidar(
                arguments, deadline, lambda: herramientas._tool_allowed(slot)
            )
        )
    ),
    "encargar": _encargo(lambda a: set(a) == {"texto"} and isinstance(a.get("texto"), str)),
    "consultar_encargos": _encargo(lambda a: not a),
    "cancelar_encargo": _encargo(lambda a: set(a) == {"id"} and isinstance(a.get("id"), str)),
    "crear_recordatorio": _recordatorio(_valida_crear_recordatorio),
    "consultar_recordatorios": _recordatorio(lambda a: not a),
    "cancelar_recordatorio": _recordatorio(_valida_cancelar_recordatorio),
}


class Herramientas:
    """Despacha cada llamada; dueña de los candados de los almacenes."""

    def __init__(
        self,
        config: Callable[[], Config],
        *,
        encargos: Callable[[], Encargos | None],
        recordatorios: Callable[[], Recordatorios | None],
        memoria_casa: MemoriaCasa,
        casa: Callable[[], HomeAssistant],
        permitido: Callable[[_Slot], bool],
    ) -> None:
        self._config_vigente = config
        self._almacen_encargos = encargos
        self._almacen_recordatorios = recordatorios
        self._memoria_casa = memoria_casa
        self._home_assistant = casa
        self._tool_allowed = permitido
        self._encargos_lock: asyncio.Lock | None = None
        self._recordatorios_lock: asyncio.Lock | None = None

    @property
    def config(self) -> Config:
        return self._config_vigente()

    @property
    def _encargos(self) -> Encargos | None:
        return self._almacen_encargos()

    @property
    def _recordatorios(self) -> Recordatorios | None:
        return self._almacen_recordatorios()

    def candado_recordatorios(self) -> asyncio.Lock:
        """Uno solo para la voz y para las rutas de la app."""
        if self._recordatorios_lock is None:
            self._recordatorios_lock = asyncio.Lock()
        return self._recordatorios_lock

    async def ejecutar(
        self, slot: _Slot, call_id: str, name: str, arguments: dict
    ) -> web.Response:
        loop = asyncio.get_running_loop()
        herramienta = _HERRAMIENTAS.get(name)
        # Un solo plazo desde que llega el pedido: cubre los candados y el
        # trabajo.
        deadline = None
        if herramienta is not None and herramienta.plazo is not None:
            deadline = loop.time() + herramienta.plazo(self, arguments)
        if herramienta is not None and herramienta.candado_comun is not None:
            lock = herramienta.candado_comun(self)
        else:
            lock_key = _lock_key(name, arguments, self.config.dispositivos)
            lock = slot.tool_locks.setdefault(lock_key, asyncio.Lock())
        if herramienta is not None and herramienta.respeta_plazo:
            no_empezo = {"result": textos().herramientas.fallos[name].no_empezo, "is_error": True}
            restante = deadline - loop.time()
            if restante <= 0:
                return _json(no_empezo)
            try:
                await asyncio.wait_for(lock.acquire(), timeout=restante)
            except asyncio.TimeoutError:
                return _json(no_empezo)
            try:
                return await self._tool_bajo_candado(
                    slot, name, arguments, deadline, call_id
                )
            finally:
                lock.release()
        async with lock:
            return await self._tool_bajo_candado(
                slot, name, arguments, deadline, call_id
            )

    async def _tool_bajo_candado(
        self,
        slot: _Slot,
        name: str,
        arguments: dict,
        deadline: float | None,
        call_id: str | None,
    ) -> web.Response:
        if not self._tool_allowed(slot):
            return _json({"error": "expired"}, status=409)
        cached = slot.tool_results.get(call_id)
        if cached is not None:
            slot.tool_results.move_to_end(call_id)
            return _json(cached)
        payload = await self._run_tool(slot, name, arguments, deadline, call_id)
        if payload is None:
            if self._tool_allowed(slot):
                return _json({"result": sin_tiempo(), "is_error": True})
            return _json({"error": "expired"}, status=409)
        if self._tool_call_valid(name, arguments):
            slot.tool_results[call_id] = payload
            # Cola acotada: una conversación larga sigue funcionando y solo
            # se pierde la deduplicación de los call_id más viejos. Las
            # llamadas inválidas no gastan cupo porque no tienen efecto.
            while len(slot.tool_results) > _MAX_TOOL_CALLS:
                slot.tool_results.popitem(last=False)
        return _json(payload)

    async def _run_encargo_tool_async(
        self,
        slot: _Slot,
        name: str,
        arguments: dict,
        call_id: str | None,
        deadline: float | None = None,
    ) -> dict | None:
        if self._encargos is None:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        if self._encargos_lock is None:
            self._encargos_lock = asyncio.Lock()
        loop = asyncio.get_running_loop()
        limite = deadline if deadline is not None else loop.time() + _ENCARGOS_BUDGET_S
        estado, resultado = await _ejecutar_con_candado(
            self._encargos_lock,
            limite,
            lambda: self._run_encargo_tool(slot, name, arguments, call_id),
            None,
            lambda: self._tool_allowed(slot),
        )
        if estado == "sin_permiso":
            return None
        if estado == "no_empezo":
            return {"result": textos().herramientas.fallos[name].no_empezo, "is_error": True}
        if estado == "no_termino":
            return {"result": textos().herramientas.fallos[name].no_termino, "is_error": True}
        return resultado

    async def _run_recordatorio_tool_async(
        self,
        name: str,
        arguments: dict,
        deadline: float | None = None,
        permitido: Callable[[], bool] | None = None,
    ) -> dict | None:
        if self._recordatorios is None:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        loop = asyncio.get_running_loop()
        limite = deadline if deadline is not None else loop.time() + _RECORDATORIOS_BUDGET_S
        estado, resultado = await _ejecutar_con_candado(
            self.candado_recordatorios(),
            limite,
            lambda: self._run_recordatorio_tool(name, arguments),
            None,
            permitido,
        )
        if estado == "sin_permiso":
            return None
        if estado == "no_empezo":
            return {"result": textos().herramientas.fallos[name].no_empezo, "is_error": True}
        if estado == "no_termino":
            return {"result": textos().herramientas.fallos[name].no_termino, "is_error": True}
        return resultado

    def _run_recordatorio_tool(self, name: str, arguments: dict) -> dict:
        store = self._recordatorios
        if store is None:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        frases = textos().herramientas
        tipos = textos().recordatorios.nombres
        try:
            if name == "crear_recordatorio":
                item, creado = store.crear(
                    arguments.get("tipo"),
                    texto=arguments.get("texto"),
                    en_minutos=arguments.get("en_minutos"),
                    hora=arguments.get("hora"),
                    fecha=arguments.get("fecha"),
                    dia=arguments.get("dia"),
                    ambigua=arguments.get("ambigua", False),
                    repeticion=arguments.get("repeticion"),
                    dias=arguments.get("dias"),
                )
                frase = frases.quedo_para if creado else frases.ya_estaba_puesto
                return {"result": frase.format(cuando=item["proxima_texto"]), "is_error": False}
            if name == "consultar_recordatorios":
                items = store.consultar()
                if not items:
                    return {"result": frases.sin_recordatorios, "is_error": False}
                partes = []
                for item in items[:10]:
                    partes.append(
                        f"{item['id']}: {tipos[item['tipo']]} «{self._dato(item['texto'], 80)}» — "
                        f"{item['proxima_texto']}"
                    )
                resumen = frases.recordatorios_activos.format(lista="; ".join(partes))
                if len(items) > 10:
                    resumen += frases.mas_sin_listar.format(cuantos=len(items) - 10)
                return {"result": resumen, "is_error": False}
            if "id" in arguments:
                item = store.cancelar(id=str(arguments["id"]))
            else:
                item = store.cancelar(
                    texto=arguments.get("texto"),
                    hora=arguments.get("hora"),
                    ambigua=arguments.get("ambigua", False),
                )
            if item.get("agotada"):
                texto = frases.cancelado_agotado[item["tipo"]].format(
                    texto=self._dato(item["texto"], 80)
                )
                otras = [
                    otra
                    for otra in item.get("otras_activas") or ()
                    if isinstance(otra, dict)
                ]
                if otras:
                    nombres = "; ".join(
                        f"{tipos[otra['tipo']]} «{self._dato(otra['texto'], 60)}» "
                        f"{otra.get('proxima_texto') or '?'}"
                        for otra in otras[:5]
                    )
                    texto += frases.quedan_activas.format(lista=nombres)
                    if len(otras) > 5:
                        texto += frases.y_mas.format(cuantos=len(otras) - 5)
                return {"result": texto, "is_error": False}
            return {
                "result": frases.cancele_recordatorio[item["tipo"]].format(
                    texto=self._dato(item["texto"], 80),
                    cuando=item.get("cuando") or "?",
                ),
                "is_error": False,
            }
        except NecesitaPrecision as exc:
            listado = "; ".join(
                f"{item['id']}: {self._dato(item['texto'], 60)} — {item['proxima_texto']}"
                for item in exc.candidatos[:5]
            )
            return {
                "result": frases.varios_calzan.format(lista=listado),
                "is_error": False,
            }
        except RecordatorioNoExiste as exc:
            # Solo la primera letra: el mensaje puede traer lo que dictó la persona.
            mensaje = str(exc)
            return {"result": mensaje[:1].upper() + mensaje[1:] + ".", "is_error": True}
        except RecordatorioTipoInvalido:
            return {"result": frases.tipo_invalido, "is_error": True}
        except (HoraInvalida, FechaInvalida, Pasado) as exc:
            return {"result": str(exc) + ".", "is_error": True}
        except RecordatorioTextoInvalido:
            return {
                "result": frases.texto_largo.format(maximo=self.config.recordatorios_texto_max),
                "is_error": True,
            }
        except RecordatoriosLimiteActivos:
            return {
                "result": frases.limite_recordatorios(self.config.recordatorios_max_activos),
                "is_error": True,
            }
        except (RecordatoriosError, OSError, UnicodeEncodeError) as exc:
            if isinstance(exc, OSError):
                log.warning(
                    "recordatorios: falló %s (%s: %s)", name, type(exc).__name__, exc
                )
            return {"result": textos().herramientas.fallos[name].sin_disco, "is_error": True}

    def _run_encargo_tool(
        self, slot: _Slot, name: str, arguments: dict, call_id: str | None
    ) -> dict:
        store = self._encargos
        if store is None:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        frases = textos().herramientas
        try:
            if name == "encargar":
                encargo, creado = store.encargar(
                    arguments.get("texto"),
                    call_id=call_id,
                    session_id=slot.session_id or slot.device,
                )
                if creado:
                    texto = frases.quedo_anotado.format(id=encargo["id"])
                else:
                    texto = self._texto_repetido(encargo)
                return {"result": texto, "is_error": False}
            if name == "consultar_encargos":
                return {"result": self._texto_encargos(store.consultar()), "is_error": False}
            encargo = store.cancelar(str(arguments.get("id", "")))
            texto = frases.cancele_encargo.format(id=encargo["id"])
            if encargo.get("intento", 0) > 0:
                texto += frases.chat_abierto
            return {"result": texto, "is_error": False}
        except NoExiste:
            return {"result": frases.encargo_no_encontrado, "is_error": True}
        except LimiteDiario:
            return {
                "result": frases.limite_diario(self.config.encargos_por_dia),
                "is_error": True,
            }
        except LimiteActivos:
            return {
                "result": frases.limite_encargos(self.config.encargos_activos),
                "is_error": True,
            }
        except TextoInvalido:
            return {
                "result": frases.pedido_largo.format(
                    minimo=self.config.encargos_texto_min, maximo=self.config.encargos_texto_max
                ),
                "is_error": True,
            }
        except TransicionInvalida:
            return {"result": frases.no_cancelable, "is_error": True}
        except (EstadoInvalido, IntentoInvalido, ResumenInvalido):
            return {"result": frases.cambio_no_anotado, "is_error": True}
        except Corrupto:
            return {"result": frases.encargos_ilegibles, "is_error": True}
        except (OSError, UnicodeEncodeError):
            # Disco lleno o texto que no se puede codificar: no se afirma nada
            # y no se registra el pedido en el log.
            return {"result": textos().herramientas.fallos[name].sin_disco, "is_error": True}

    def _texto_repetido(self, encargo: dict) -> str:
        """La frase depende del estado real: no promete lo que ya no aplica."""
        repetido = textos().herramientas.repetido
        estado = encargo.get("estado")
        if estado in ("tomado", "trabajando"):
            clave = "en_curso"
        elif estado == "fallido" and encargo.get("dudoso"):
            clave = "dudoso"
        elif estado in ("espera_ok", "listo", "fallido", "cancelado"):
            clave = estado
        else:
            clave = "en_espera"
        return repetido[clave].format(id=encargo["id"])

    def _extracto(self, texto: object) -> str:
        palabras = str(texto or "").split()
        extracto = " ".join(palabras[:8])
        if len(palabras) > 8:
            extracto = extracto.rstrip(".…") + "…"
        return extracto or textos().herramientas.sin_extracto

    @staticmethod
    def _dato(texto: object, maximo: int = 300) -> str:
        limpio = _CONTROL_RE.sub(" ", str(texto or ""))
        limpio = " ".join(limpio.split())
        if len(limpio) > maximo:
            limpio = limpio[:maximo].rstrip(" .…") + "…"
        return limpio

    def _linea_encargo(self, item: dict) -> str:
        frases = textos().herramientas
        natural = frases.estados.get(item.get("estado"), str(item.get("estado")))
        linea = f"{item['id']}: {self._extracto(item.get('texto'))} — {natural}"
        if item.get("resumen") and item.get("estado") in ("espera_ok", "listo", "fallido"):
            resumen = self._dato(item["resumen"])
            # El punto lo pone la línea; los suspensivos se respetan.
            if resumen.endswith(".") and not resumen.endswith(".."):
                resumen = resumen[:-1]
            linea += frases.resumen.format(resumen=resumen)
        if item.get("sin_noticias"):
            desde = datetime.fromtimestamp(
                item["actualizado"], ZoneInfo(self.config.timezone)
            ).strftime("%Y-%m-%d %H:%M")
            linea += frases.sin_noticias.format(desde=desde)
        return linea + "."

    def _lista_encargos(self, items: list[dict]) -> str:
        # Sin el punto de cada línea: el de cierre lo pone la frase de la lista.
        return "; ".join(self._linea_encargo(item).removesuffix(".") for item in items)

    def _texto_encargos(self, datos: dict) -> str:
        frases = textos().herramientas
        activos = datos.get("activos") or []
        terminados = datos.get("terminados") or []
        if not activos and not terminados:
            texto = frases.sin_encargos
        else:
            partes: list[str] = []
            if activos:
                lista = self._lista_encargos(activos)
                partes.append(frases.encargos_activos.format(lista=lista))
            if terminados:
                lista = self._lista_encargos(terminados)
                frase = frases.encargo_terminado if len(terminados) == 1 else frases.encargos_terminados
                partes.append(frase.format(lista=lista))
            texto = " ".join(partes)
        if not datos.get("puente_disponible"):
            texto += frases.sin_puente
        return texto

    def _tool_call_valid(self, name: str, arguments: dict) -> bool:
        herramienta = _HERRAMIENTAS.get(name)
        return herramienta is not None and herramienta.valida(self, arguments)

    async def _run_tool(
        self,
        slot: _Slot,
        name: str,
        arguments: dict,
        deadline: float | None = None,
        call_id: str | None = None,
    ) -> dict | None:
        loop = asyncio.get_running_loop()
        started = loop.time()
        herramienta = _HERRAMIENTAS.get(name)
        # Solo valores conocidos en el log: ni saltos de linea ni texto libre
        # que manda el modelo.
        name_log = name if herramienta is not None else "?"
        registro = herramienta.registro if herramienta is not None else _sin_registro
        room_log, state_log = registro(self, arguments)
        payload = await self._run_tool_inner(slot, name, arguments, loop, deadline, call_id)
        if payload is None:
            log.info(
                "tool %s pieza=%s estado=%s resultado=expirada duracion_ms=%.0f",
                name_log,
                room_log,
                state_log,
                (loop.time() - started) * 1000,
            )
            return None
        log.info(
            "tool %s pieza=%s estado=%s resultado=%s duracion_ms=%.0f",
            name_log,
            room_log,
            state_log,
            "ok" if not payload.get("is_error") else "error",
            (loop.time() - started) * 1000,
        )
        return payload

    async def _run_tool_inner(
        self,
        slot: _Slot,
        name: str,
        arguments: dict,
        loop: asyncio.AbstractEventLoop,
        deadline: float | None = None,
        call_id: str | None = None,
    ) -> dict | None:
        herramienta = _HERRAMIENTAS.get(name)
        if herramienta is None:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        return await herramienta.correr(
            self, slot, name, arguments, loop, deadline, call_id
        )

    async def _run_luz(
        self,
        slot: _Slot,
        arguments: dict,
        loop: asyncio.AbstractEventLoop,
    ) -> dict | None:
        if not self.config.lights or set(arguments) != {"area", "estado"}:
            return {"result": textos().herramientas.no_tengo, "is_error": True}
        area = arguments.get("area")
        estado = arguments.get("estado")
        room = area.strip().lower() if isinstance(area, str) else ""
        if room not in self.config.lights or estado not in ("on", "off"):
            return {"result": textos().herramientas.luz_no_permitida, "is_error": True}
        ha = self._home_assistant()
        deadline = loop.time() + _TOOL_BUDGET_S

        async def still_allowed() -> bool:
            return self._tool_allowed(slot)

        result = await aplicar_luz(
            ha,
            room,
            estado,
            lights=self.config.lights,
            control_entity=self.config.control_flag_entity,
            confirm_seconds=self.config.confirm_seconds,
            deadline=deadline,
            before_command=still_allowed,
        )
        if result is None:
            return None
        return {"result": result.spoken, "is_error": not result.ok}

    async def _run_dispositivo(
        self,
        slot: _Slot,
        arguments: dict,
        loop: asyncio.AbstractEventLoop,
        deadline: float | None = None,
    ) -> dict | None:
        if not set(arguments) <= {"nombre", "accion", "valor", "confirmado"}:
            return {"result": textos().herramientas.no_entendi, "is_error": True}
        nombre = arguments.get("nombre")
        accion = arguments.get("accion")
        valor = arguments.get("valor")
        confirmado = arguments.get("confirmado", False)
        if (
            not isinstance(nombre, str)
            or not isinstance(accion, str)
            or (valor is not None and not isinstance(valor, str))
            or not isinstance(confirmado, bool)
        ):
            return {"result": textos().herramientas.no_entendi, "is_error": True}
        device = self.config.dispositivos.get(nombre)
        if device is None:
            return {"result": textos().herramientas.dispositivo_fuera_de_lista, "is_error": True}
        if deadline is None:
            deadline = loop.time() + presupuesto_dispositivo(device.tipo)
        elif deadline <= loop.time():
            return {"result": textos().herramientas.dispositivo_ocupado, "is_error": True}

        async def still_allowed() -> bool:
            return self._tool_allowed(slot)

        result = await ejecutar_dispositivo(
            self._home_assistant(),
            nombre,
            accion,
            valor,
            devices=self.config.dispositivos,
            state=slot.device_state,
            confirmado=confirmado,
            control_entity=self.config.control_flag_entity,
            confirm_seconds=self.config.confirm_seconds,
            deadline=deadline,
            before_command=still_allowed,
        )
        if result is None:
            return None
        return {"result": result.spoken, "is_error": not result.ok}


def _lock_key(name: str, arguments: dict, devices: dict) -> str:
    herramienta = _HERRAMIENTAS.get(name)
    if herramienta is None:
        return _CANDADO_SIN_NOMBRE
    return herramienta.candado(arguments, devices)
