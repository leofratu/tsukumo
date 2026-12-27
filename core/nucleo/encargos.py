"""Encargos dictados por voz: se guardan en disco y los recoge el puente del Mac.

El texto del pedido no se escribe en los logs: solo el id, el estado y el intento.
"""

from __future__ import annotations

from datetime import datetime
import json
import logging
from pathlib import Path
import re
import secrets
import threading
import time
from typing import Callable
from zoneinfo import ZoneInfo

from .fsutil import write_private
from .idiomas import textos
from .recordatorios import REINTENTO_BASE_S, REINTENTO_MAX_S

log = logging.getLogger("nucleo.encargos")

ACTIVOS = frozenset({"en_espera", "tomado", "trabajando"})
ESPERANDO_OK = "espera_ok"
TERMINALES = frozenset({"espera_ok", "listo", "fallido", "cancelado"})
ESTADOS = ACTIVOS | TERMINALES
REPORTABLES = frozenset({"trabajando", "espera_ok", "listo", "fallido"})
# Estados de los que se avisa al teléfono, y cada cuánto se mira si hay alguno.
AVISABLES = frozenset({"espera_ok", "listo", "fallido"})
AVISO_VUELTA_S = 30.0
PUENTE_VIEJO_S = 120.0
SIN_NOTICIAS_S = 24 * 3600.0
DEDUP_S = 120.0
RESUMEN_MAX = 500
RESUMEN_TOOL_MAX = 300
ARCHIVO = "encargos.json"
RETENCION_S = 30 * 86400
MAX_TERMINADOS = 1000
# Caracteres de control que no son salto de línea ni tabulación, más los C1 y
# los de dirección bidireccional: el texto dictado es un dato y nada de eso
# puede llegar a los archivos ni a los logs. Se reemplazan por un espacio.
_CONTROL = re.compile(
    r"[\x00-\x08\x0b-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]+"
)
_SUSTITUTO = re.compile(r"[\ud800-\udfff]")


class EncargosError(Exception):
    """Base de los errores de encargos."""


class Corrupto(EncargosError):
    """El archivo no se puede leer; no se borra ni se pisa."""


class TextoInvalido(EncargosError):
    """El texto no cumple largo o tipo."""


class LimiteDiario(EncargosError):
    """Ya se anotaron todos los encargos del día."""


class LimiteActivos(EncargosError):
    """Hay demasiados encargos en curso."""


class TransicionInvalida(EncargosError):
    """El estado no puede pasar a ese otro."""


class EstadoInvalido(EncargosError):
    """El reporte trae un estado que no existe."""


class NoExiste(EncargosError):
    """No hay encargo con ese id."""


class IntentoInvalido(EncargosError):
    """El reporte viene de un intento anterior."""


class ResumenInvalido(EncargosError):
    """El resumen no es texto o pasa de 500 caracteres."""


def buscar_archivo(data_dir: Path) -> Path:
    return Path(data_dir) / ARCHIVO


def _publico(encargo: dict) -> dict:
    return {
        "id": encargo["id"],
        "texto": encargo["texto"],
        "creado": encargo["creado"],
        "estado": encargo["estado"],
        "resumen": encargo["resumen"],
        "actualizado": encargo["actualizado"],
        "orca_session_id": encargo.get("orca_session_id"),
        "intento": encargo["intento"],
        "dudoso": bool(encargo.get("dudoso", False)),
    }


class Encargos:
    """Almacén síncrono y atómico. Usa un candado para las carreras entre hilos."""

    def __init__(
        self,
        data_dir: Path,
        *,
        clock: Callable[[], float] = time.time,
        monotonic: Callable[[], float] = time.monotonic,
        timezone: str = "UTC",
        por_dia: int = 10,
        activos: int = 3,
        texto_min: int = 3,
        texto_max: int = 2000,
        espera_s: float = 20.0,
        tomar_timeout_s: float = 300.0,
        intentos_max: int = 3,
        id_factory: Callable[[], str] | None = None,
        avisar: bool = False,
    ) -> None:
        self.data_dir = Path(data_dir)
        self._clock = clock
        self._monotonic = monotonic
        try:
            self._tz = ZoneInfo(timezone)
        except Exception:
            self._tz = ZoneInfo("UTC")
        self._por_dia = por_dia
        self._activos = activos
        self._texto_min = texto_min
        self._texto_max = texto_max
        self._espera_s = espera_s
        self._tomar_timeout_s = tomar_timeout_s
        self._intentos_max = intentos_max
        self._id_factory = id_factory or (lambda: secrets.token_hex(4))
        self._lock = threading.RLock()
        self._puente_visto: float | None = None
        self.avisar = avisar
        # Lo que no se pudo guardar de un aviso: manda sobre el archivo para no
        # repetirlo en cada vuelta mientras el disco falle.
        self._avisos_sin_guardar: dict[tuple[str, str], dict | None] = {}

    @property
    def ruta(self) -> Path:
        return buscar_archivo(self.data_dir)

    def encargar(
        self,
        texto: object,
        *,
        call_id: str | None = None,
        session_id: str = "",
        now: float | None = None,
    ) -> tuple[dict, bool]:
        limpio = self._texto(texto)
        ahora = self._ahora(now)
        with self._lock:
            estado = self._leer()
            if self._vencer(estado, ahora):
                # Antes de decidir si es repetido, un tomado vencido vale como
                # en espera o fallido: la frase tiene que decir lo que pasa ahora.
                self._guardar(estado)
            clave = self._clave(session_id, call_id)
            if clave is not None and clave in estado["call_ids"]:
                existente = self._buscar(estado, estado["call_ids"][clave])
                if existente is not None:
                    return _publico(existente), False
            normalizado = self._normalizado(limpio)
            for item in estado["encargos"]:
                if item["estado"] not in ACTIVOS and item["estado"] != ESPERANDO_OK:
                    continue
                if ahora - item["creado"] > DEDUP_S:
                    continue
                if self._normalizado(item["texto"]) == normalizado:
                    return _publico(item), False
            activos = sum(
                1
                for item in estado["encargos"]
                if item["estado"] in ACTIVOS and not self._sin_noticias(item, ahora)
            )
            if activos >= self._activos:
                raise LimiteActivos(textos().encargos.limite_activos(self._activos))
            hoy = datetime.fromtimestamp(ahora, self._tz).date()
            del_dia = 0
            for item in estado["encargos"]:
                if datetime.fromtimestamp(item["creado"], self._tz).date() == hoy:
                    del_dia += 1
            if del_dia >= self._por_dia:
                raise LimiteDiario(textos().encargos.limite_diario(self._por_dia))
            encargo = {
                "id": self._id_unico(estado),
                "texto": limpio,
                "creado": ahora,
                "estado": "en_espera",
                "resumen": "",
                "actualizado": ahora,
                "estado_desde": ahora,
                "orca_session_id": None,
                "intento": 0,
                "chat_intento": 0,
                "session_id": session_id,
            }
            estado["encargos"].append(encargo)
            if clave is not None:
                estado["call_ids"][clave] = encargo["id"]
            self._guardar(estado)
            log.info("encargo %s estado=%s intento=%d", encargo["id"], encargo["estado"], encargo["intento"])
            return _publico(encargo), True

    def tomar(
        self, now: float | None = None, *, vence: float | None = None
    ) -> dict | None:
        ahora = self._ahora(now)
        with self._lock:
            estado = self._leer()
            cambiado = self._vencer(estado, ahora)
            self._puente_visto = ahora
            elegido = None
            for item in estado["encargos"]:
                if item["estado"] != "en_espera":
                    continue
                if ahora - item["creado"] < self._espera_s:
                    continue
                if elegido is None or item["creado"] < elegido["creado"]:
                    elegido = item
            if elegido is not None:
                elegido["estado"] = "tomado"
                elegido["intento"] += 1
                elegido["actualizado"] = ahora
                elegido["estado_desde"] = ahora
                cambiado = True
            if vence is not None and self._monotonic() >= vence:
                # Llegó tarde: no se marca nada ni se guarda. El candidato
                # sigue en espera para la próxima toma que sí llegue a tiempo.
                return None
            if elegido is not None:
                log.info("encargo %s estado=%s intento=%d", elegido["id"], elegido["estado"], elegido["intento"])
            if cambiado:
                self._guardar(estado)
            return None if elegido is None else _publico(elegido)

    def reportar(
        self,
        encargo_id: str,
        estado_nuevo: str,
        *,
        resumen: str = "",
        orca_session_id: str | None = None,
        intento: int | None = None,
        now: float | None = None,
        reportante: str = "puente",
        dudoso: bool = False,
    ) -> dict:
        if estado_nuevo not in REPORTABLES:
            raise EstadoInvalido(textos().encargos.reporte_desconocido)
        if reportante not in ("puente", "chat"):
            raise EstadoInvalido(textos().encargos.reportante_desconocido)
        if not isinstance(dudoso, bool):
            raise EstadoInvalido(textos().encargos.dudoso_no_booleano)
        if not isinstance(resumen, str):
            raise ResumenInvalido(textos().encargos.resumen_no_texto)
        resumen = resumen.strip()
        if len(resumen) > RESUMEN_MAX:
            raise ResumenInvalido(textos().encargos.resumen_largo.format(maximo=RESUMEN_MAX))
        if orca_session_id is not None and not isinstance(orca_session_id, str):
            raise ResumenInvalido(textos().encargos.referencia_no_texto)
        if _SUSTITUTO.search(resumen) or _SUSTITUTO.search(orca_session_id or ""):
            raise ResumenInvalido(textos().encargos.reporte_con_invalidos)
        ahora = self._ahora(now)
        with self._lock:
            datos = self._leer()
            encargo = self._buscar(datos, encargo_id)
            if encargo is None:
                raise NoExiste(textos().encargos.no_existe)
            if intento is not None and intento != encargo["intento"]:
                raise IntentoInvalido(textos().encargos.intento_anterior)
            actual = encargo["estado"]
            if (
                estado_nuevo == "fallido"
                and dudoso
                and reportante == "puente"
                and encargo.get("chat_intento") == encargo["intento"]
            ):
                # El chat ya reportó en este intento: un fallido dudoso del
                # puente no pisa lo que el chat sabe.
                return _publico(encargo)
            falta_referencia = bool(orca_session_id) and not encargo.get("orca_session_id")
            if actual == estado_nuevo:
                guardar = False
                if falta_referencia:
                    encargo["orca_session_id"] = orca_session_id
                    guardar = True
                if estado_nuevo == "espera_ok" and resumen != encargo["resumen"]:
                    encargo["resumen"] = resumen
                    encargo["actualizado"] = ahora
                    encargo["dudoso"] = False
                    guardar = True
                    if resumen:
                        # Otra pregunta sin salir de la espera también se avisa.
                        self._marcar_aviso(encargo, ahora)
                if (
                    estado_nuevo == "fallido"
                    and reportante == "chat"
                    and encargo.get("dudoso")
                ):
                    # Un fallido del chat en el mismo intento reemplaza al
                    # fallido dudoso del puente y quita la duda.
                    encargo["resumen"] = resumen
                    encargo["actualizado"] = ahora
                    encargo["dudoso"] = False
                    guardar = True
                if estado_nuevo == "trabajando" and reportante == "chat":
                    encargo["actualizado"] = ahora
                    if resumen and resumen != encargo["resumen"]:
                        encargo["resumen"] = resumen
                    guardar = True
                if reportante == "chat" and encargo.get("chat_intento") != encargo["intento"]:
                    encargo["chat_intento"] = encargo["intento"]
                    guardar = True
                if guardar:
                    log.info(
                        "encargo %s estado=%s intento=%d",
                        encargo["id"],
                        encargo["estado"],
                        encargo["intento"],
                    )
                    self._guardar(datos)
                return _publico(encargo)
            if actual == "fallido" and encargo.get("dudoso"):
                pass
            elif estado_nuevo == "trabajando":
                if actual == "tomado":
                    pass
                elif actual == "en_espera" and encargo["intento"] > 0:
                    pass
                elif actual == "espera_ok" and reportante == "chat":
                    pass
                elif actual == "espera_ok":
                    # Un trabajando atrasado del puente no borra la pregunta.
                    if falta_referencia:
                        encargo["orca_session_id"] = orca_session_id
                        self._guardar(datos)
                    return _publico(encargo)
                else:
                    raise TransicionInvalida(
                        textos().encargos.transicion.format(actual=actual, nuevo=estado_nuevo)
                    )
            elif actual in ("tomado", "en_espera", "espera_ok", "trabajando"):
                if estado_nuevo in ("espera_ok", "listo", "fallido"):
                    pass
                else:
                    raise TransicionInvalida(
                        textos().encargos.transicion.format(actual=actual, nuevo=estado_nuevo)
                    )
            else:
                raise TransicionInvalida(
                    textos().encargos.transicion.format(actual=actual, nuevo=estado_nuevo)
                )
            encargo["estado"] = estado_nuevo
            encargo["resumen"] = resumen
            encargo["actualizado"] = ahora
            encargo["estado_desde"] = ahora
            encargo["dudoso"] = bool(dudoso) if estado_nuevo == "fallido" else False
            self._marcar_aviso(encargo, ahora)
            if reportante == "chat":
                encargo["chat_intento"] = encargo["intento"]
            if orca_session_id:
                encargo["orca_session_id"] = orca_session_id
            log.info(
                "encargo %s estado=%s intento=%d", encargo["id"], encargo["estado"], encargo["intento"]
            )
            self._guardar(datos)
            return _publico(encargo)

    def cancelar(self, encargo_id: str, *, now: float | None = None) -> dict:
        ahora = self._ahora(now)
        with self._lock:
            datos = self._leer()
            encargo = self._buscar(datos, encargo_id)
            if encargo is None:
                raise NoExiste(textos().encargos.no_existe)
            if encargo["estado"] == "cancelado":
                return _publico(encargo)
            dudoso = encargo["estado"] == "fallido" and bool(encargo.get("dudoso"))
            if encargo["estado"] not in ("en_espera", "tomado", "trabajando", "espera_ok") and not dudoso:
                raise TransicionInvalida(textos().encargos.solo_en_curso)
            encargo["estado"] = "cancelado"
            encargo["dudoso"] = False
            if encargo["intento"] == 0:
                encargo["resumen"] = textos().encargos.cancelado_antes
            else:
                encargo["resumen"] = textos().encargos.cancelado_abierto
            encargo["actualizado"] = ahora
            encargo["estado_desde"] = ahora
            self._marcar_aviso(encargo, ahora)
            log.info("encargo %s estado=%s intento=%d", encargo["id"], encargo["estado"], encargo["intento"])
            self._guardar(datos)
            return _publico(encargo)

    def consultar(self, now: float | None = None) -> dict:
        ahora = self._ahora(now)
        with self._lock:
            datos = self._leer()
            if self._vencer(datos, ahora):
                self._guardar(datos)
            activos = [
                self._recortado(item, ahora)
                for item in datos["encargos"]
                if item["estado"] in ACTIVOS or item["estado"] == ESPERANDO_OK
            ]
            corte = ahora - 24 * 3600
            terminados = [
                self._recortado(item, ahora)
                for item in datos["encargos"]
                if item["estado"] in ("listo", "fallido", "cancelado")
                and item["actualizado"] >= corte
            ][-5:]
            visto = self._puente_visto
            disponible = visto is not None and (ahora - visto) <= PUENTE_VIEJO_S
            return {
                "activos": activos,
                "terminados": terminados,
                "puente_disponible": disponible,
            }

    def obtener(self, encargo_id: str, *, now: float | None = None) -> dict:
        ahora = self._ahora(now)
        with self._lock:
            datos = self._leer()
            if self._vencer(datos, ahora):
                self._guardar(datos)
            encargo = self._buscar(datos, encargo_id)
            if encargo is None:
                raise NoExiste(textos().encargos.no_existe)
            return _publico(encargo)

    def estado_puente(self, encargo_id: str) -> dict:
        """Consulta de solo lectura para el puente: sin vencer, guardar ni exponer texto."""
        with self._lock:
            datos = self._leer()
            encargo = self._buscar(datos, encargo_id)
            if encargo is None:
                raise NoExiste(textos().encargos.no_existe)
            desde = encargo.get("estado_desde", encargo["actualizado"])
            if not isinstance(desde, (int, float)):
                desde = encargo["actualizado"]
            return {
                "id": encargo["id"],
                "estado": encargo["estado"],
                "intento": encargo["intento"],
                "estado_desde": desde,
            }

    def _vencer(self, datos: dict, ahora: float) -> bool:
        cambiado = False
        for encargo in datos["encargos"]:
            if encargo["estado"] != "tomado":
                continue
            if ahora - encargo["actualizado"] < self._tomar_timeout_s:
                continue
            if encargo["intento"] < self._intentos_max:
                encargo["estado"] = "en_espera"
                encargo["resumen"] = textos().encargos.vuelve_a_la_cola
            else:
                encargo["estado"] = "fallido"
                encargo["dudoso"] = True
                encargo["resumen"] = textos().encargos.sin_reporte
            encargo["actualizado"] = ahora
            encargo["estado_desde"] = ahora
            self._marcar_aviso(encargo, ahora)
            cambiado = True
            log.info(
                "encargo %s estado=%s intento=%d", encargo["id"], encargo["estado"], encargo["intento"]
            )
        return cambiado

    def avisos(self, now: float | None = None) -> list[dict]:
        """Vence lo que toque y devuelve los avisos que ya toca mandar."""
        ahora = self._ahora(now)
        with self._lock:
            datos = self._leer()
            if self._vencer(datos, ahora):
                self._guardar(datos)
            self._guardar_avisos_atrasados(datos)
            return [
                self._datos_aviso(encargo, aviso)
                for encargo, aviso in self._pendientes(datos)
                if aviso["proximo"] <= ahora
            ]

    def aviso_vigente(self, encargo_id: str, marca: str) -> dict | None:
        """El aviso con sus datos de ahora; None si ya lo reemplazó o quitó otro."""
        with self._lock:
            for encargo, aviso in self._pendientes(self._leer()):
                if encargo["id"] == encargo_id and aviso["marca"] == marca:
                    return self._datos_aviso(encargo, aviso)
        return None

    def confirmar_aviso(self, encargo_id: str, marca: str) -> None:
        with self._lock:
            self._anotar_aviso(encargo_id, marca, None)

    def fallar_aviso(
        self, encargo_id: str, marca: str, now: float | None = None
    ) -> None:
        ahora = self._ahora(now)
        with self._lock:
            for encargo, aviso in self._pendientes(self._leer()):
                if encargo["id"] != encargo_id or aviso["marca"] != marca:
                    continue
                intentos = int(aviso["intentos"]) + 1
                # Se reintenta sin plazo: el exponente se acota para no desbordar.
                espera = min(
                    REINTENTO_MAX_S, REINTENTO_BASE_S * 2 ** min(intentos - 1, 10)
                )
                self._anotar_aviso(
                    encargo_id,
                    marca,
                    {**aviso, "intentos": intentos, "proximo": ahora + espera},
                )

    def segundos_hasta_aviso(self, now: float | None = None) -> float:
        ahora = self._ahora(now)
        with self._lock:
            esperas = [
                max(0.0, aviso["proximo"] - ahora)
                for _encargo, aviso in self._pendientes(self._leer())
            ]
        return min(esperas, default=AVISO_VUELTA_S)

    def _marcar_aviso(self, encargo: dict, ahora: float) -> None:
        """Quita el aviso pendiente y, si toca, pone el del estado de ahora.

        `desde` es el estado que anuncia; `marca` distingue un aviso de otro
        dentro del mismo estado.
        """
        encargo.pop("aviso", None)
        if self.avisar and encargo["estado"] in AVISABLES:
            encargo["aviso"] = {
                "marca": secrets.token_hex(4),
                "desde": encargo.setdefault("estado_desde", ahora),
                "intentos": 0,
                "proximo": ahora,
            }

    def _pendientes(self, datos: dict) -> list[tuple[dict, dict]]:
        pendientes = []
        for encargo in datos["encargos"]:
            aviso = encargo.get("aviso")
            if (
                not isinstance(aviso, dict)
                or not isinstance(aviso.get("marca"), str)
                or not all(
                    isinstance(aviso.get(clave), (int, float))
                    for clave in ("desde", "intentos", "proximo")
                )
            ):
                continue
            # Una versión sin avisos cambia el estado y deja el campo como estaba.
            if (
                encargo["estado"] not in AVISABLES
                or aviso["desde"] != encargo.get("estado_desde")
            ):
                continue
            aviso = self._avisos_sin_guardar.get((encargo["id"], aviso["marca"]), aviso)
            if aviso is not None:
                pendientes.append((encargo, aviso))
        return pendientes

    def _anotar_aviso(self, encargo_id: str, marca: str, nuevo: dict | None) -> None:
        clave = (encargo_id, marca)
        self._avisos_sin_guardar[clave] = nuevo
        datos = self._leer()
        encargo = self._buscar(datos, encargo_id)
        if encargo is not None and self._aplicar_aviso(encargo, marca, nuevo):
            self._guardar(datos)
        del self._avisos_sin_guardar[clave]

    def _guardar_avisos_atrasados(self, datos: dict) -> None:
        """Vuelve a guardar lo que el disco rechazó, para que un reinicio lo sepa."""
        cambiado = False
        for (encargo_id, marca), nuevo in self._avisos_sin_guardar.items():
            encargo = self._buscar(datos, encargo_id)
            if encargo is not None and self._aplicar_aviso(encargo, marca, nuevo):
                cambiado = True
        if cambiado:
            try:
                self._guardar(datos)
            except OSError:
                # Sigue en memoria para la próxima vuelta; los demás avisos salen.
                return
        self._avisos_sin_guardar.clear()

    @staticmethod
    def _aplicar_aviso(encargo: dict, marca: str, nuevo: dict | None) -> bool:
        """Cambia o quita ese aviso; False si el encargo ya tiene otro o ninguno."""
        actual = encargo.get("aviso")
        if not isinstance(actual, dict) or actual.get("marca") != marca:
            return False
        if nuevo is None:
            del encargo["aviso"]
        else:
            encargo["aviso"] = nuevo
        return True

    @staticmethod
    def _datos_aviso(encargo: dict, aviso: dict) -> dict:
        return {**_publico(encargo), "marca": aviso["marca"]}

    @staticmethod
    def _normalizado(texto: str) -> str:
        return " ".join(texto.lower().split())

    @staticmethod
    def _sin_noticias(encargo: dict, ahora: float) -> bool:
        if encargo["estado"] in ("listo", "fallido", "cancelado"):
            return False
        return ahora - encargo["actualizado"] >= SIN_NOTICIAS_S

    def _texto(self, texto: object) -> str:
        if not isinstance(texto, str):
            raise TextoInvalido(textos().encargos.pedido_no_texto)
        if _SUSTITUTO.search(texto):
            # No se puede guardar en UTF-8; es un dato inválido, no un fallo de disco.
            raise TextoInvalido(textos().encargos.pedido_con_invalidos)
        limpio = _CONTROL.sub(" ", texto)
        limpio = re.sub(r" {2,}", " ", limpio).strip()
        if not (self._texto_min <= len(limpio) <= self._texto_max):
            frase = textos().encargos.pedido_largo
            raise TextoInvalido(frase.format(minimo=self._texto_min, maximo=self._texto_max))
        return limpio

    def _ahora(self, now: float | None) -> float:
        return self._clock() if now is None else now

    def _clave(self, session_id: str, call_id: str | None) -> str | None:
        if not call_id:
            return None
        return f"{session_id}\u0000{call_id}"

    def _id_unico(self, datos: dict) -> str:
        existentes = {item["id"] for item in datos["encargos"]}
        for _ in range(100):
            nuevo = self._id_factory()
            if nuevo not in existentes:
                return nuevo
        raise EncargosError(textos().encargos.sin_id)

    def _buscar(self, datos: dict, encargo_id: str) -> dict | None:
        if not isinstance(encargo_id, str):
            return None
        for item in datos["encargos"]:
            if item["id"] == encargo_id:
                return item
        return None

    def _recortado(self, encargo: dict, ahora: float | None = None) -> dict:
        item = _publico(encargo)
        if len(item["resumen"]) > RESUMEN_TOOL_MAX:
            item["resumen"] = item["resumen"][:RESUMEN_TOOL_MAX]
        if ahora is not None:
            item["sin_noticias"] = self._sin_noticias(encargo, ahora)
        return item

    def _leer(self) -> dict:
        if not self.ruta.is_file():
            return {"version": 1, "encargos": [], "call_ids": {}}
        try:
            datos = json.loads(self.ruta.read_text(encoding="utf-8"))
        except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise Corrupto(textos().encargos.corrupto) from exc
        if not isinstance(datos, dict) or not isinstance(datos.get("encargos"), list):
            raise Corrupto(textos().encargos.corrupto)
        encargos = datos["encargos"]
        for item in encargos:
            if not isinstance(item, dict) or not self._valido(item):
                raise Corrupto(textos().encargos.corrupto)
        call_ids = datos.get("call_ids")
        if not isinstance(call_ids, dict):
            call_ids = {}
        datos["call_ids"] = {str(k): str(v) for k, v in call_ids.items() if isinstance(k, str) and isinstance(v, str)}
        datos.setdefault("version", 1)
        return datos

    def _valido(self, item: dict) -> bool:
        return (
            isinstance(item.get("id"), str)
            and isinstance(item.get("texto"), str)
            and isinstance(item.get("creado"), (int, float))
            and item.get("estado") in ESTADOS
            and isinstance(item.get("resumen"), str)
            and isinstance(item.get("actualizado"), (int, float))
            and isinstance(item.get("intento"), int)
        )

    def _podar(self, datos: dict) -> None:
        ahora = self._clock()
        conservados = []
        for item in datos["encargos"]:
            if item["estado"] in ACTIVOS or item["estado"] == ESPERANDO_OK:
                conservados.append(item)
            elif item["estado"] in ("listo", "fallido", "cancelado"):
                if ahora - item["actualizado"] <= RETENCION_S:
                    conservados.append(item)
        terminales = [item for item in conservados if item["estado"] not in ACTIVOS and item["estado"] != ESPERANDO_OK]
        if len(terminales) > MAX_TERMINADOS:
            ordenados = sorted(terminales, key=lambda item: item["actualizado"])
            sobrantes = {item["id"] for item in ordenados[: len(terminales) - MAX_TERMINADOS]}
            conservados = [item for item in conservados if item["id"] not in sobrantes]
        ids = {item["id"] for item in conservados}
        datos["encargos"] = conservados
        datos["call_ids"] = {
            clave: valor for clave, valor in datos.get("call_ids", {}).items() if valor in ids
        }

    def _guardar(self, datos: dict) -> None:
        self._podar(datos)
        payload = (json.dumps(datos, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        write_private(self.ruta, payload)


def instrucciones(luces: bool = True, casa: bool = True) -> str:
    frases = textos().encargos
    if not casa:
        ajeno = frases.ajeno_sin_casa
    else:
        ajeno = frases.ajeno_con_luces if luces else frases.ajeno_sin_luces
    return frases.instrucciones.format(ajeno=ajeno)
