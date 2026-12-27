"""Recordatorios, alarmas y temporizadores dictados por voz.

El texto es un dato: se guarda tal cual y nunca se escribe en los logs ni se
interpreta como plantilla. Las horas se resuelven en `calendario`, en la zona horaria de
la configuración, y la hora de pared manda al cruzar un cambio de horario.
"""

from __future__ import annotations

import copy
from contextlib import contextmanager
from datetime import date, datetime
import json
import logging
from pathlib import Path
import re
import secrets
import threading
import time
from typing import Callable, Iterator
from zoneinfo import ZoneInfo

from .calendario import (
    REPETICIONES,
    FechaInvalida,
    HoraInvalida,
    Pasado,
    RecordatoriosError,
    _DIAS_VALIDOS,
    _dias,
    _fecha,
    _hora,
    _hora_simple,
    _repeticion,
    _resolver_dia,
    _resolver_hora,
    _resolver_repeticion,
    _siguiente,
)
from .fsutil import write_private
from .idiomas import textos

log = logging.getLogger("nucleo.recordatorios")

ARCHIVO = "recordatorios.json"
TIPOS = frozenset({"recordatorio", "alarma", "temporizador"})
FINALES = frozenset({"enviado", "visto", "perdido", "cancelado"})
MOTIVOS_CIERRE = frozenset({"visto", "cancelado", "agotado", "perdido"})
ACTIVAS = frozenset({"pendiente", "enviando", "sonando"})
DEDUP_S = 120.0
RETENCION_S = 30 * 86400.0
MAX_ACTIVOS = 50
TEXTO_MAX = 200
POSPONER_MAX_MIN = 60
EN_MINUTOS_MAX = 525600
VENTANA_S = 24 * 3600.0
SONANDO_S = 600.0
VENCIDO_S = 120.0
ATRASADO_S = 60.0
PERDIDO_S = 3600.0
REINTENTO_BASE_S = 10.0
REINTENTO_MAX_S = 300.0
REINTENTO_TOTAL_S = 900.0
MAX_OCURRENCIAS = 600
CONTRATO = 2
CIERRE_PUBLICO_S = 70 * 60.0
MAX_CERRADOS = 200
MARGEN_RELOJ_S = 60.0
AGOTADO_RECIENTE_S = 10 * 60.0

_CONTROL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]+")
_SUSTITUTO = re.compile(r"[\ud800-\udfff]")



class TipoInvalido(RecordatoriosError):
    """El tipo no es recordatorio, alarma ni temporizador."""


class TextoInvalido(RecordatoriosError):
    """El texto no cumple el largo o el tipo."""


class LimiteActivos(RecordatoriosError):
    """Ya hay demasiados recordatorios activos."""


class NoExiste(RecordatoriosError):
    """No hay recordatorio con ese id, texto u hora."""


class OcurrenciaNoExiste(RecordatoriosError):
    """No hay un vencimiento con ese id."""


class YaCancelado(RecordatoriosError):
    """El recordatorio está cancelado y no admite posponer."""


class NecesitaPrecision(RecordatoriosError):
    """Más de un recordatorio calza; no se cancela ninguno."""

    def __init__(self, candidatos: list[dict]) -> None:
        super().__init__(textos().recordatorios.varios)
        self.candidatos = candidatos


class Desactualizado(RecordatoriosError):
    """El vencimiento cambió desde que la tablet lo vio."""

    def __init__(self, vencimiento: int, revision: int) -> None:
        super().__init__(textos().recordatorios.desactualizado)
        self.vencimiento = int(vencimiento)
        self.revision = int(revision)


def buscar_archivo(data_dir: Path) -> Path:
    return Path(data_dir) / ARCHIVO


def _normalizado(texto: str) -> str:
    return " ".join(texto.lower().split())


class Recordatorios:
    """Almacén síncrono, atómico y con candado para las carreras entre hilos."""

    def __init__(
        self,
        data_dir: Path,
        *,
        clock: Callable[[], float] = time.time,
        timezone: str = "UTC",
        max_activos: int = MAX_ACTIVOS,
        texto_max: int = TEXTO_MAX,
        id_factory: Callable[[], str] | None = None,
    ) -> None:
        self.data_dir = Path(data_dir)
        self._clock = clock
        try:
            self._tz = ZoneInfo(timezone)
        except Exception:
            self._tz = ZoneInfo("UTC")
        self._max_activos = max_activos
        self._texto_max = texto_max
        self._id_factory = id_factory or (lambda: secrets.token_hex(4))
        self._lock = threading.RLock()
        self._intentados: set[str] = set()
        self._cache: dict | None = None

    @property
    def ruta(self) -> Path:
        return buscar_archivo(self.data_dir)

    def crear(
        self,
        tipo: str,
        *,
        texto: object = None,
        en_minutos: object = None,
        hora: object = None,
        fecha: object = None,
        dia: object = None,
        ambigua: object = False,
        repeticion: object = None,
        dias: object = None,
        now: float | None = None,
    ) -> tuple[dict, bool]:
        if tipo not in TIPOS:
            raise TipoInvalido(textos().recordatorios.tipo_invalido)
        limpio = self._texto(texto, tipo)
        if dia is not None:
            if not isinstance(dia, str) or dia not in _DIAS_VALIDOS:
                raise HoraInvalida(textos().recordatorios.dia_invalido)
            if en_minutos is not None:
                raise HoraInvalida(textos().recordatorios.dia_con_en_minutos)
        if not isinstance(ambigua, bool):
            raise HoraInvalida(textos().recordatorios.ambigua_booleano)
        ahora = int(self._clock() if now is None else now)
        if en_minutos is not None:
            if hora is not None or fecha is not None or repeticion is not None or dias is not None:
                raise HoraInvalida(textos().recordatorios.en_minutos_mezclado)
            minutos = self._entero(en_minutos)
            if not 1 <= minutos <= EN_MINUTOS_MAX:
                raise HoraInvalida(
                    textos().recordatorios.en_minutos_rango.format(maximo=EN_MINUTOS_MAX)
                )
            vence = ahora + minutos * 60
            rep = None
            hora_guardada = None
            dias_guardados: list[int] = []
            clave = f"{tipo}|min|{minutos}|{_normalizado(limpio)}"
        else:
            if hora is None:
                raise HoraInvalida(textos().recordatorios.falta_hora)
            if dia is not None:
                if fecha is not None:
                    raise HoraInvalida(textos().recordatorios.dia_con_fecha)
                if repeticion is not None or dias is not None:
                    raise HoraInvalida(textos().recordatorios.dia_con_repeticion)
                if not isinstance(dia, str) or dia not in _DIAS_VALIDOS:
                    raise HoraInvalida(textos().recordatorios.dia_invalido)
            hh, mm = _hora(hora, ambigua)
            rep = _repeticion(repeticion)
            if rep is None and dias is not None:
                rep = "dias"
            dias_guardados = _dias(dias, rep)
            fecha_pedida = _fecha(fecha, ahora, self._tz)
            if fecha_pedida is not None and rep is not None:
                raise FechaInvalida(textos().recordatorios.fecha_con_repeticion)
            if rep is not None:
                vence, hora_guardada = _resolver_repeticion(
                    hh, mm, bool(ambigua), rep, dias_guardados, ahora, self._tz
                )
            elif dia is not None:
                vence = _resolver_dia(dia, hh, mm, bool(ambigua), ahora, self._tz)
                hora_guardada = [hh, mm]
            else:
                vence = _resolver_hora(hh, mm, fecha_pedida, bool(ambigua), ahora, self._tz)
                hora_guardada = [hh, mm]
            firma_dias = ",".join(str(dia_semana) for dia_semana in dias_guardados)
            if rep is not None:
                # La repetición ya lleva sus días: el vencimiento concreto
                # cambia con el reloj y no debe entrar en la firma.
                clave = (
                    f"{tipo}|hora|{hh:02d}:{mm:02d}|{ambigua}|{rep}|"
                    f"{fecha_pedida.isoformat() if fecha_pedida else ''}|{firma_dias}|"
                    f"{_normalizado(limpio)}"
                )
            else:
                # El vencimiento resuelto distingue «el lunes» de «el martes»
                # y también «mañana» de «pasado mañana».
                clave = f"{tipo}|{vence}|{_normalizado(limpio)}"
        with self._lock:
            datos = self._leer()
            cambiado = self._actualizar(datos, ahora)
            for item in datos["items"]:
                if item.get("cancelado") or item.get("terminado"):
                    continue
                if item.get("clave") != clave:
                    continue
                if ahora - item["creado"] > DEDUP_S:
                    continue
                if not self._sigue_pendiente(item, ahora):
                    continue
                if cambiado:
                    with self._cache_intacta_si_falla():
                        self._guardar(datos)
                return self._publico(item, ahora), False
            activos = sum(
                1 for item in datos["items"] if not item.get("cancelado") and not item.get("terminado")
            )
            if activos >= self._max_activos:
                raise LimiteActivos(textos().recordatorios.limite_activos(self._max_activos))
            item = {
                "id": self._id_unico(datos),
                "tipo": tipo,
                "texto": limpio,
                "creado": ahora,
                "actualizado": ahora,
                "repeticion": rep,
                "dias": dias_guardados,
                "hora": hora_guardada,
                "due": vence if rep is None else None,
                "cancelado": False,
                "terminado": False,
                "ultimo_procesado": ahora,
                "clave": clave,
                "saltar": [],
                "ocurrencias": [],
            }
            if rep is None:
                item["ocurrencias"].append(self._ocurrencia(item, vence))
            datos["items"].append(item)
            log.info("recordatorio %s tipo=%s alta", item["id"], tipo)
            # Si no se puede guardar, el alta no existe: ni en disco ni en
            # memoria, para no avisar algo que se dijo que no quedó puesto.
            with self._cache_intacta_si_falla():
                self._guardar(datos)
            return self._publico(item, ahora), True

    def consultar(self, now: float | None = None) -> list[dict]:
        ahora = int(self._clock() if now is None else now)
        with self._lock:
            datos = self._leer()
            cambiado = self._actualizar(datos, ahora)
            if cambiado:
                self._guardar(datos)
            publicos = [
                self._publico(item, ahora)
                for item in datos["items"]
                if not item.get("cancelado") and not item.get("terminado")
            ]
            publicos.sort(key=lambda item: item["proxima"])
            return publicos

    def cancelar(
        self,
        *,
        id: str | None = None,
        texto: object = None,
        hora: object = None,
        ambigua: object = False,
        now: float | None = None,
    ) -> dict:
        ahora = int(self._clock() if now is None else now)
        if not isinstance(ambigua, bool):
            raise HoraInvalida(textos().recordatorios.ambigua_booleano)
        with self._lock:
            datos = self._leer()
            with self._cache_intacta_si_falla():
                if self._registrar_vencidos(datos, ahora):
                    self._guardar(datos)
                self._actualizar(datos, ahora)
                activos = [
                    item for item in datos["items"] if not item.get("cancelado") and not item.get("terminado")
                ]
                elegido = None
                agotado: tuple[dict, dict] | None = None
                if id is not None:
                    elegido = next((item for item in activos if item["id"] == id), None)
                    if elegido is None:
                        recientes = [
                            par
                            for par in self._agotados_recientes(datos, ahora)
                            if par[0]["id"] == id
                        ]
                        if not recientes:
                            raise NoExiste(textos().recordatorios.no_existe)
                        if len(recientes) > 1:
                            raise NecesitaPrecision(
                                [
                                    self._publico_agotado(item, oc, ahora)
                                    for item, oc in recientes
                                ]
                            )
                        agotado = recientes[0]
                        elegido = agotado[0]
                else:
                    if texto is None and hora is None:
                        raise NoExiste(textos().recordatorios.falta_criterio)
                    termino = _normalizado(self._texto(texto, "recordatorio")) if texto is not None else None
                    hora_pedida = _hora_simple(hora) if hora is not None else None

                    def _texto_calza(item: dict) -> bool:
                        return termino is None or termino in _normalizado(item["texto"])

                    if hora_pedida is None:
                        candidatos = [item for item in activos if _texto_calza(item)]
                    else:
                        exactos = [
                            item
                            for item in activos
                            if _texto_calza(item)
                            and hora_pedida in self._horas_de_item(item, ahora)
                        ]
                        if ambigua:
                            alternativas = self._alternativas(hora_pedida)
                            alternos = [
                                item
                                for item in activos
                                if _texto_calza(item)
                                and item not in exactos
                                and self._horas_de_item(item, ahora) & alternativas
                            ]
                            candidatos = exactos + alternos
                        else:
                            candidatos = exactos
                    if candidatos:
                        if len(candidatos) > 1:
                            raise NecesitaPrecision([self._publico(item, ahora) for item in candidatos])
                        elegido = candidatos[0]
                    else:
                        recientes = [
                            par
                            for par in self._agotados_recientes(datos, ahora)
                            if _texto_calza(par[0])
                            and (
                                hora_pedida is None
                                or self._hora_calza_ocurrencia(
                                    par[1], hora_pedida, ambigua
                                )
                            )
                        ]
                        if not recientes:
                            raise NoExiste(self._mensaje_sin_candidatos(activos, hora_pedida, ahora))
                        if len(recientes) > 1:
                            raise NecesitaPrecision(
                                [
                                    self._publico_agotado(item, oc, ahora)
                                    for item, oc in recientes
                                ]
                            )
                        agotado = recientes[0]
                        elegido = agotado[0]
                if agotado is not None:
                    _item, ocurrencia_agotada = agotado
                    hora_cancelada = int(ocurrencia_agotada["due"])
                else:
                    hora_cancelada = self._hora_de_item(elegido, ahora)
                elegido["cancelado"] = True
                elegido["actualizado"] = ahora
                for ocurrencia in elegido["ocurrencias"]:
                    if ocurrencia["estado"] not in FINALES:
                        ocurrencia["estado"] = "cancelado"
                        ocurrencia["motivo_cierre"] = "cancelado"
                        ocurrencia["actualizado"] = ahora
                        self._registrar_cierre(datos, ocurrencia, "cancelado", ahora)
                    else:
                        motivo = self._motivo_cierre(ocurrencia)
                        if motivo in ("agotado", "perdido"):
                            cuando = int(ocurrencia.get("actualizado", ocurrencia["due"]))
                            if ahora - cuando <= CIERRE_PUBLICO_S:
                                if motivo == "agotado":
                                    ocurrencia["estado"] = "cancelado"
                                ocurrencia["motivo_cierre"] = "cancelado"
                                ocurrencia["actualizado"] = ahora
                                self._registrar_cierre(
                                    datos, ocurrencia, "cancelado", ahora
                                )
                if elegido["repeticion"] is not None:
                    self._cerrar_virtuales_canceladas(datos, elegido, ahora)
                log.info("recordatorio %s tipo=%s cancelado", elegido["id"], elegido["tipo"])
                self._guardar(datos)
            respuesta = self._publico(elegido, ahora)
            respuesta["hora"] = (
                datetime.fromtimestamp(hora_cancelada, self._tz).strftime("%H:%M")
                if hora_cancelada is not None
                else ""
            )
            respuesta["cuando"] = (
                describir(hora_cancelada, ahora, self._tz)
                if hora_cancelada is not None
                else ""
            )
            respuesta["agotada"] = agotado is not None
            if agotado is not None:
                respuesta["otras_activas"] = [
                    self._publico(item, ahora)
                    for item in activos
                    if item["id"] != elegido["id"]
                    and item["tipo"] in ("alarma", "temporizador")
                ]
            return respuesta

    @staticmethod
    def _revision(ocurrencia: dict) -> int:
        valor = ocurrencia.get("revision", 0)
        if isinstance(valor, bool) or not isinstance(valor, int) or valor < 0:
            return 0
        return valor

    @staticmethod
    def _motivo_cierre(ocurrencia: dict) -> str | None:
        estado = ocurrencia.get("estado")
        motivo = ocurrencia.get("motivo_cierre")
        if estado not in FINALES or not isinstance(motivo, str):
            return None
        if motivo not in MOTIVOS_CIERRE:
            return None
        if motivo == "agotado" and estado != "visto":
            return None
        if motivo == "perdido" and estado != "perdido":
            return None
        if motivo == "cancelado" and estado not in ("cancelado", "visto", "perdido"):
            return None
        if motivo == "visto" and estado not in ("visto", "perdido"):
            return None
        return motivo

    def _subir_revision(self, ocurrencia: dict) -> int:
        nueva = self._revision(ocurrencia) + 1
        ocurrencia["revision"] = nueva
        return nueva

    def _registrar_cierre(
        self,
        datos: dict,
        ocurrencia: dict,
        motivo: str,
        cuando: int,
    ) -> int:
        revision = self._subir_revision(ocurrencia)
        self._guardar_cierre(
            datos,
            ocurrencia["id"],
            int(ocurrencia["due"]),
            revision,
            motivo,
            cuando,
        )
        return revision

    def _guardar_cierre(
        self,
        datos: dict,
        ocurrencia_id: str,
        vencimiento: int,
        revision: int,
        motivo: str,
        cuando: int,
    ) -> None:
        lista = datos["cerrados"]
        lista[:] = [
            entrada
            for entrada in lista
            if entrada["ocurrencia"] != ocurrencia_id
        ]
        lista.append(
            {
                "ocurrencia": ocurrencia_id,
                "vencimiento": int(vencimiento),
                "revision": int(revision),
                "motivo": motivo,
                "cerrado_at": int(cuando),
            }
        )
        if len(lista) > MAX_CERRADOS:
            lista.sort(key=lambda entrada: entrada["cerrado_at"])
            datos["cerrados"] = lista[-MAX_CERRADOS:]

    def _quitar_cierre(self, datos: dict, ocurrencia_id: str) -> None:
        datos["cerrados"] = [
            entrada
            for entrada in datos["cerrados"]
            if entrada["ocurrencia"] != ocurrencia_id
        ]

    def _agotados_recientes(self, datos: dict, ahora: int) -> list[tuple[dict, dict]]:
        salida: list[tuple[dict, dict]] = []
        for item in datos["items"]:
            if item.get("cancelado"):
                continue
            for ocurrencia in item["ocurrencias"]:
                if self._motivo_cierre(ocurrencia) != "agotado":
                    continue
                cuando = int(ocurrencia.get("actualizado", ocurrencia["due"]))
                if 0 <= ahora - cuando <= AGOTADO_RECIENTE_S:
                    salida.append((item, ocurrencia))
        return salida

    def _hora_calza_ocurrencia(
        self, ocurrencia: dict, hora_pedida: str, ambigua: bool
    ) -> bool:
        horas = {
            datetime.fromtimestamp(int(base), self._tz).strftime("%H:%M")
            for base in (
                ocurrencia["due"],
                ocurrencia.get("base_due", ocurrencia["due"]),
            )
        }
        if hora_pedida in horas:
            return True
        return bool(ambigua and horas & self._alternativas(hora_pedida))

    def _cerrar_virtuales_canceladas(self, datos: dict, item: dict, ahora: int) -> None:
        limite = ahora + VENTANA_S
        bases = {
            int(ocurrencia.get("base_due", ocurrencia["due"]))
            for ocurrencia in item["ocurrencias"]
        }
        cursor = ahora
        for _ in range(100):
            siguiente = _siguiente(item, cursor, self._tz)
            if siguiente is None or siguiente > limite:
                break
            cursor = siguiente
            if siguiente in bases:
                continue
            self._guardar_cierre(
                datos,
                f"{item['id']}:{siguiente}",
                siguiente,
                1,
                "cancelado",
                ahora,
            )

    def _mensaje_sin_candidatos(
        self, activos: list[dict], hora_pedida: str | None, ahora: int
    ) -> str:
        if hora_pedida is None:
            return textos().recordatorios.no_encontrado
        disponibles: list[str] = []
        for item in activos:
            horas = sorted(self._horas_de_item(item, ahora))
            if horas:
                disponibles.append(
                    textos().recordatorios.disponible.format(
                        tipo=textos().recordatorios.nombres[item["tipo"]],
                        texto=item["texto"][:60],
                        hora=horas[0],
                    )
                )
        if not disponibles:
            return textos().recordatorios.nada_a_las.format(hora=hora_pedida)
        return textos().recordatorios.nada_a_las_pero_hay(hora_pedida, disponibles[:5])

    def avisos(self, now: float | None = None) -> list[dict]:
        """Vencimientos listos para avisar. Marca cada uno como enviando."""
        ahora = int(self._clock() if now is None else now)
        with self._lock:
            datos = self._leer()
            salida: list[dict] = []
            perdidos: list[tuple[dict, dict]] = []
            cambiado = self._actualizar(datos, ahora)
            for item in datos["items"]:
                if item.get("cancelado") or item.get("terminado"):
                    continue
                if item["repeticion"] is not None:
                    cambiado = self._materializar(item, ahora) or cambiado
                for ocurrencia in item["ocurrencias"]:
                    estado = ocurrencia["estado"]
                    if estado in FINALES or estado == "sonando" or ocurrencia["due"] > ahora:
                        continue
                    edad = ahora - ocurrencia["due"]
                    if edad > PERDIDO_S:
                        ocurrencia["estado"] = "perdido"
                        ocurrencia["motivo_cierre"] = "perdido"
                        ocurrencia["actualizado"] = ahora
                        self._registrar_cierre(datos, ocurrencia, "perdido", ahora)
                        perdidos.append((item, ocurrencia))
                        cambiado = True
                        continue
                    if estado == "enviando":
                        if ocurrencia["id"] not in self._intentados:
                            # Quedó a medias en otra corrida: se reintenta ya,
                            # con una ventana de reintentos nueva.
                            ocurrencia["primer_intento"] = None
                            ocurrencia["proximo"] = ocurrencia["due"]
                            ocurrencia["intentos"] = 0
                        elif ocurrencia.get("proximo", ocurrencia["due"]) > ahora:
                            continue
                    elif ocurrencia.get("proximo", ocurrencia["due"]) > ahora:
                        continue
                    ocurrencia["estado"] = "enviando"
                    ocurrencia["intentos"] = int(ocurrencia.get("intentos", 0)) + 1
                    if ocurrencia.get("primer_intento") is None:
                        ocurrencia["primer_intento"] = ahora
                    ocurrencia["atrasado"] = edad > ATRASADO_S
                    ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
                    ocurrencia["proximo"] = ahora + REINTENTO_BASE_S
                    ocurrencia["actualizado"] = ahora
                    self._intentados.add(ocurrencia["id"])
                    salida.append(
                        dict(
                            ocurrencia,
                            ocurrencia=ocurrencia["id"],
                            vencimiento=ocurrencia["due"],
                            tipo=item["tipo"],
                            texto=item["texto"],
                        )
                    )
                    cambiado = True
            if perdidos:
                self._nuevo_perdido(datos, perdidos, ahora)
                cambiado = True
            for perdido in datos.get("perdidos", []):
                if int(perdido.get("proximo", 0)) > ahora:
                    continue
                salida.append(
                    {
                        "perdido": True,
                        "perdido_id": perdido["id"],
                        "cuantos": int(perdido.get("cuantos") or 1),
                        "ocurrencia": None,
                        "tipo": "perdido",
                        "texto": (perdido.get("textos") or [""])[0],
                        "textos": list(perdido.get("textos") or ()),
                        "vencimiento": perdido.get("vencimiento", ahora),
                    }
                )
                # Si el proceso muere entre el envío y su confirmación, se
                # reintenta en 10 s, no en cada vuelta del bucle.
                perdido["proximo"] = ahora + REINTENTO_BASE_S
                cambiado = True
            if cambiado:
                try:
                    self._guardar(datos)
                except OSError:
                    # Disco lleno o similar: se avisa igual y el estado queda en
                    # memoria hasta que se pueda escribir, sin repetir el aviso.
                    log.warning(
                        "recordatorios: no se pudo guardar el estado; se avisa igual"
                    )
            return salida

    def _nuevo_perdido(
        self, datos: dict, pares: list[tuple[dict, dict]], ahora: int
    ) -> None:
        textos = [item["texto"] for item, _ocurrencia in pares]
        base_id = max(int(ocurrencia["due"]) for _item, ocurrencia in pares)
        datos.setdefault("perdidos", []).append(
            {
                "id": f"perdido-{base_id}-{len(datos['perdidos'])}",
                "textos": textos,
                "cuantos": len(pares),
                "vencimiento": base_id,
                "creado": ahora,
                "intentos": 0,
                "proximo": 0,
                "ocurrencias": [ocurrencia["id"] for _item, ocurrencia in pares],
            }
        )
        # Se registra al decidirlo, no al confirmar el aviso, y sin el texto.
        for _item, ocurrencia in pares:
            tocaba = int(ocurrencia["due"])
            try:
                hora = datetime.fromtimestamp(tocaba, self._tz).isoformat()
            except (OverflowError, ValueError, OSError):
                # Una hora dañada no puede impedir que el perdido se guarde.
                hora = str(tocaba)
            log.warning(
                "recordatorios: aviso perdido %s, tocaba %s", ocurrencia["id"], hora
            )

    def vigente(self, aviso: dict) -> bool:
        """True si el aviso todavía corresponde a algo que hay que enviar."""
        with self._lock:
            datos = self._leer()
            if aviso.get("perdido"):
                return any(
                    perdido["id"] == aviso.get("perdido_id")
                    for perdido in datos.get("perdidos", [])
                )
            item, ocurrencia = self._buscar_ocurrencia(datos, aviso.get("ocurrencia"))
            if item is None or ocurrencia is None:
                return False
            if item.get("cancelado"):
                return False
            if ocurrencia["estado"] not in ("enviando", "pendiente", "sonando"):
                return False
            if aviso.get("envio") is not None and ocurrencia.get("envio") != aviso["envio"]:
                return False
            return True

    def confirmar(
        self,
        ocurrencia_id: str | None = None,
        now: float | None = None,
        envio: int | None = None,
        perdido_id: str | None = None,
    ) -> dict:
        ahora = int(self._clock() if now is None else now)
        with self._lock:
            datos = self._leer()
            if perdido_id is not None:
                for perdido in list(datos.get("perdidos", [])):
                    if perdido["id"] == perdido_id:
                        datos["perdidos"].remove(perdido)
                        self._guardar(datos)
                        return {"perdido": True, "perdido_id": perdido_id}
                raise OcurrenciaNoExiste(textos().recordatorios.aviso_perdido_no_existe)
            item, ocurrencia = self._buscar_ocurrencia(datos, ocurrencia_id)
            if item is None or ocurrencia is None:
                raise OcurrenciaNoExiste(textos().recordatorios.vencimiento_no_existe)
            if envio is not None and ocurrencia.get("envio") != envio:
                # Llegó tarde: la persona ya vio, pospuso o canceló esto.
                return dict(ocurrencia, ocurrencia=ocurrencia["id"], vencimiento=ocurrencia["due"], tipo=item["tipo"], texto=item["texto"])
            if item.get("cancelado"):
                ocurrencia["estado"] = "cancelado"
            elif item["tipo"] == "recordatorio":
                ocurrencia["estado"] = "enviado"
                ocurrencia["enviado_at"] = ahora
            else:
                ocurrencia["estado"] = "sonando"
                ocurrencia["enviado_at"] = ahora
                # Los 10 minutos de sonido cuentan desde que Core la registra
                # como sonando, no desde el vencimiento original: una alarma
                # entregada atrasada tiene que sonar igual.
                ocurrencia["sonando_hasta"] = ahora + SONANDO_S
            ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
            ocurrencia["actualizado"] = ahora
            item["actualizado"] = ahora
            if item["repeticion"] is None and ocurrencia["estado"] in FINALES:
                item["terminado"] = True
            self._guardar(datos)
            return dict(ocurrencia, ocurrencia=ocurrencia["id"], vencimiento=ocurrencia["due"], tipo=item["tipo"], texto=item["texto"])

    def fallar(
        self,
        ocurrencia_id: str | None = None,
        now: float | None = None,
        envio: int | None = None,
        perdido_id: str | None = None,
    ) -> dict:
        ahora = int(self._clock() if now is None else now)
        with self._lock:
            datos = self._leer()
            if perdido_id is not None:
                for perdido in datos.get("perdidos", []):
                    if perdido["id"] == perdido_id:
                        intentos = int(perdido.get("intentos", 0)) + 1
                        perdido["intentos"] = intentos
                        # El tope del exponente: un perdido no vence y, sin él,
                        # hacia el intento 1025 la potencia no cabe en un float.
                        espera = min(REINTENTO_MAX_S, REINTENTO_BASE_S * (2 ** min(intentos - 1, 10)))
                        perdido["proximo"] = ahora + espera
                        self._guardar(datos)
                        return {"perdido": True, "perdido_id": perdido_id, "vencimiento": perdido.get("vencimiento", ahora)}
                raise OcurrenciaNoExiste(textos().recordatorios.aviso_perdido_no_existe)
            item, ocurrencia = self._buscar_ocurrencia(datos, ocurrencia_id)
            if item is None or ocurrencia is None:
                raise OcurrenciaNoExiste(textos().recordatorios.vencimiento_no_existe)
            if envio is not None and ocurrencia.get("envio") != envio:
                return dict(ocurrencia, ocurrencia=ocurrencia["id"], vencimiento=ocurrencia["due"], tipo=item["tipo"], texto=item["texto"])
            if item.get("cancelado"):
                ocurrencia["estado"] = "cancelado"
            else:
                intentos = max(1, int(ocurrencia.get("intentos", 1)))
                if ahora - ocurrencia["due"] > PERDIDO_S:
                    ocurrencia["estado"] = "perdido"
                    ocurrencia["motivo_cierre"] = "perdido"
                    self._registrar_cierre(datos, ocurrencia, "perdido", ahora)
                    self._nuevo_perdido(datos, [(item, ocurrencia)], ahora)
                else:
                    ocurrencia["estado"] = "pendiente"
                    primer = ocurrencia.get("primer_intento")
                    if primer is not None and ahora - primer >= REINTENTO_TOTAL_S:
                        espera = REINTENTO_MAX_S
                    else:
                        espera = min(REINTENTO_MAX_S, REINTENTO_BASE_S * (2 ** (intentos - 1)))
                    ocurrencia["proximo"] = ahora + espera
            ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
            ocurrencia["actualizado"] = ahora
            item["actualizado"] = ahora
            self._guardar(datos)
            return dict(ocurrencia, ocurrencia=ocurrencia["id"], vencimiento=ocurrencia["due"], tipo=item["tipo"], texto=item["texto"])

    def visto(
        self,
        ocurrencia_id: str,
        now: float | None = None,
        *,
        vencimiento: object = None,
    ) -> dict:
        ahora = int(self._clock() if now is None else now)
        pedido = self._entero(vencimiento) if vencimiento is not None else None
        with self._lock:
            datos = self._leer()
            with self._cache_intacta_si_falla():
                if self._registrar_vencidos(datos, ahora):
                    self._guardar(datos)
                item, ocurrencia = self._buscar_ocurrencia(datos, ocurrencia_id)
                if item is None or ocurrencia is None:
                    raise OcurrenciaNoExiste(textos().recordatorios.vencimiento_no_existe)
                if pedido is not None and int(ocurrencia["due"]) != pedido:
                    raise Desactualizado(
                        int(ocurrencia["due"]), self._revision(ocurrencia)
                    )
                estado = ocurrencia["estado"]
                if estado in ("visto", "perdido"):
                    if self._motivo_cierre(ocurrencia) not in ("visto", "cancelado"):
                        ocurrencia["motivo_cierre"] = "visto"
                        ocurrencia["visto_at"] = ahora
                        ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
                        ocurrencia["actualizado"] = ahora
                        self._registrar_cierre(datos, ocurrencia, "visto", ahora)
                        item["actualizado"] = ahora
                        if item["repeticion"] is None:
                            item["terminado"] = True
                        self._guardar(datos)
                elif estado != "cancelado":
                    ocurrencia["estado"] = "visto"
                    ocurrencia["motivo_cierre"] = "visto"
                    ocurrencia["visto_at"] = ahora
                    ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
                    ocurrencia["actualizado"] = ahora
                    self._registrar_cierre(datos, ocurrencia, "visto", ahora)
                    item["actualizado"] = ahora
                    if item["repeticion"] is None:
                        item["terminado"] = True
                    self._guardar(datos)
            return dict(
                ocurrencia,
                ocurrencia=ocurrencia["id"],
                vencimiento=ocurrencia["due"],
                tipo=item["tipo"],
                texto=item["texto"],
                revision=self._revision(ocurrencia),
            )

    def posponer(
        self,
        ocurrencia_id: str,
        minutos: object = None,
        now: float | None = None,
        *,
        vencimiento: object = None,
        hasta: object = None,
    ) -> dict:
        ahora = int(self._clock() if now is None else now)
        ordenado = vencimiento is not None or hasta is not None
        if ordenado:
            if vencimiento is None or hasta is None:
                raise HoraInvalida(textos().recordatorios.vencimiento_y_hasta)
            visto_vencimiento = self._entero(vencimiento)
            nuevo = self._entero(hasta)
            if nuevo <= visto_vencimiento:
                raise HoraInvalida(textos().recordatorios.hasta_anterior)
            if nuevo > ahora + POSPONER_MAX_MIN * 60 + MARGEN_RELOJ_S:
                raise HoraInvalida(
                    textos().recordatorios.hasta_lejos.format(maximo=POSPONER_MAX_MIN)
                )
            cantidad = None
        else:
            cantidad = self._entero(minutos)
            if not 1 <= cantidad <= POSPONER_MAX_MIN:
                raise HoraInvalida(
                    textos().recordatorios.posponer_rango.format(maximo=POSPONER_MAX_MIN)
                )
            visto_vencimiento = None
            nuevo = ahora + cantidad * 60
        with self._lock:
            datos = self._leer()
            with self._cache_intacta_si_falla():
                if self._registrar_vencidos(datos, ahora):
                    self._guardar(datos)
                item, ocurrencia = self._buscar_ocurrencia(datos, ocurrencia_id)
                if item is None or ocurrencia is None:
                    raise OcurrenciaNoExiste(textos().recordatorios.vencimiento_no_existe)
                if item.get("cancelado"):
                    raise YaCancelado(textos().recordatorios.cancelado)
                actual = int(ocurrencia["due"])
                if ordenado:
                    if self._motivo_cierre(ocurrencia) == "visto":
                        raise Desactualizado(actual, self._revision(ocurrencia))
                    if actual == nuevo:
                        return dict(
                            ocurrencia,
                            ocurrencia=ocurrencia["id"],
                            vencimiento=ocurrencia["due"],
                            tipo=item["tipo"],
                            texto=item["texto"],
                            revision=self._revision(ocurrencia),
                        )
                    if actual != visto_vencimiento:
                        raise Desactualizado(actual, self._revision(ocurrencia))
                base = ocurrencia.get("base_due", ocurrencia["due"])
                if base not in item["saltar"]:
                    item["saltar"].append(int(base))
                    if len(item["saltar"]) > 100:
                        item["saltar"] = item["saltar"][-100:]
                ocurrencia["due"] = nuevo
                ocurrencia["proximo"] = nuevo
                ocurrencia["estado"] = "pendiente"
                ocurrencia["intentos"] = 0
                ocurrencia["primer_intento"] = None
                ocurrencia["envio"] = int(ocurrencia.get("envio", 0)) + 1
                ocurrencia["atrasado"] = False
                ocurrencia["enviado_at"] = None
                ocurrencia["visto_at"] = None
                ocurrencia.pop("sonando_hasta", None)
                ocurrencia.pop("motivo_cierre", None)
                self._subir_revision(ocurrencia)
                self._quitar_cierre(datos, ocurrencia_id)
                ocurrencia["actualizado"] = ahora
                item["terminado"] = False
                item["actualizado"] = ahora
                self._guardar(datos)
            return dict(
                ocurrencia,
                ocurrencia=ocurrencia["id"],
                vencimiento=ocurrencia["due"],
                tipo=item["tipo"],
                texto=item["texto"],
                revision=self._revision(ocurrencia),
            )

    def proximas(self, now: float | None = None) -> dict:
        """Lo que consulta la tablet: próximas 24 h y lo que está sonando."""
        ahora = int(self._clock() if now is None else now)
        limite = ahora + VENTANA_S
        with self._lock:
            datos = self._leer()
            cambiado = self._actualizar(datos, ahora)
            cambiado = self._registrar_vencidos(datos, ahora) or cambiado
            if cambiado:
                try:
                    self._guardar(datos)
                except OSError:
                    log.warning(
                        "recordatorios: no se pudo guardar la consulta de la tablet"
                    )
            vistas: dict[str, dict] = {}
            for item in datos["items"]:
                if item.get("cancelado"):
                    continue
                for ocurrencia in item["ocurrencias"]:
                    publica = self._ocurrencia_publica(item, ocurrencia, ahora)
                    if publica is not None:
                        vistas[publica["ocurrencia"]] = publica
                if item["repeticion"] is not None:
                    vistas.update(self._virtuales(item, ahora, limite, vistas))
            lista = sorted(vistas.values(), key=lambda ocurrencia: ocurrencia["vencimiento"])
            cerrados: list[dict] = []
            for entrada in datos["cerrados"]:
                if entrada["ocurrencia"] in vistas:
                    continue
                cuando = entrada["cerrado_at"]
                if ahora - cuando > CIERRE_PUBLICO_S:
                    continue
                motivo = entrada["motivo"]
                if motivo == "perdido":
                    motivo = "agotado"
                cerrados.append(
                    {
                        "ocurrencia": entrada["ocurrencia"],
                        "vencimiento": entrada["vencimiento"],
                        "revision": entrada["revision"],
                        "motivo": motivo,
                    }
                )
            return {
                "contrato": CONTRATO,
                "servidor": ahora,
                "recordatorios": lista,
                "cerrados": cerrados,
            }

    def _registrar_vencidos(self, datos: dict, ahora: int) -> bool:
        """Materializa los vencimientos que ya pasaron, también los de repetición.

        Así el GET, `visto` y `posponer` ven la ocurrencia vencida aunque el
        bucle de disparo todavía no la haya registrado.
        """
        cambiado = False
        for item in datos["items"]:
            if item.get("cancelado"):
                continue
            if item["repeticion"] is not None:
                cambiado = self._materializar(item, ahora) or cambiado
        return cambiado

    def segundos_hasta_proximo(self, now: float | None = None) -> float:
        ahora = int(self._clock() if now is None else now)
        with self._lock:
            datos = self._leer()
            self._actualizar(datos, ahora)
            siguientes: list[float] = []
            for item in datos["items"]:
                if item.get("cancelado") or item.get("terminado"):
                    continue
                for ocurrencia in item["ocurrencias"]:
                    if ocurrencia["estado"] in FINALES:
                        continue
                    if ocurrencia["estado"] == "sonando":
                        fin = ocurrencia.get("sonando_hasta", ocurrencia["due"] + SONANDO_S)
                        siguientes.append(max(0.0, fin - ahora))
                        continue
                    siguientes.append(max(0.0, ocurrencia.get("proximo", ocurrencia["due"]) - ahora))
                if item["repeticion"] is not None:
                    siguiente = _siguiente(item, ahora, self._tz)
                    if siguiente is not None:
                        siguientes.append(max(0.0, siguiente - ahora))
            for perdido in datos.get("perdidos", []):
                siguientes.append(max(0.0, int(perdido.get("proximo", 0)) - ahora))
            return min(siguientes) if siguientes else 3600.0

    @staticmethod
    def _ocurrencia(item: dict, due: int) -> dict:
        return {
            "id": f"{item['id']}:{int(due)}",
            "base_due": int(due),
            "due": int(due),
            "estado": "pendiente",
            "intentos": 0,
            "proximo": int(due),
            "atrasado": False,
            "envio": 0,
            "revision": 0,
            "primer_intento": None,
            "enviado_at": None,
            "visto_at": None,
            "actualizado": item["creado"],
        }

    def _materializar(self, item: dict, hasta: int) -> bool:
        cursor = int(item.get("ultimo_procesado", item["creado"]))
        cambiado = False
        for _ in range(1000):
            siguiente = _siguiente(item, cursor, self._tz)
            if siguiente is None or siguiente > hasta:
                break
            if not any(
                int(ocurrencia.get("base_due", ocurrencia["due"])) == siguiente
                for ocurrencia in item["ocurrencias"]
            ):
                item["ocurrencias"].append(self._ocurrencia(item, siguiente))
                cambiado = True
            cursor = siguiente
        # El cursor avanza en memoria, pero solo se persiste cuando de verdad
        # apareció una ocurrencia nueva; si no, el archivo se reescribiría en
        # cada vuelta sin motivo.
        item["ultimo_procesado"] = hasta
        return cambiado

    def _virtuales(
        self, item: dict, ahora: int, limite: int, vistas: dict[str, dict]
    ) -> dict[str, dict]:
        salida: dict[str, dict] = {}
        bases = {
            int(ocurrencia.get("base_due", ocurrencia["due"])): ocurrencia
            for ocurrencia in item["ocurrencias"]
        }
        cursor = ahora
        for _ in range(100):
            siguiente = _siguiente(item, cursor, self._tz)
            if siguiente is None or siguiente > limite:
                break
            cursor = siguiente
            if siguiente in item.get("saltar", ()):
                continue
            if siguiente in bases:
                publica = self._ocurrencia_publica(item, bases[siguiente], ahora)
                if publica is not None:
                    salida[publica["ocurrencia"]] = publica
                continue
            ocurrencia = self._ocurrencia(item, siguiente)
            publica = self._ocurrencia_publica(item, ocurrencia, ahora)
            if publica is not None:
                salida[publica["ocurrencia"]] = publica
        salida.pop(None, None)
        return {
            clave: valor for clave, valor in salida.items() if clave not in vistas
        }

    def _ocurrencia_publica(self, item: dict, ocurrencia: dict, ahora: int) -> dict | None:
        estado = ocurrencia["estado"]
        due = int(ocurrencia["due"])
        if estado in ("visto", "perdido", "cancelado"):
            return None
        if item["tipo"] == "recordatorio":
            if estado == "enviado":
                if ocurrencia.get("visto_at") or ahora >= due + VENCIDO_S:
                    return None
                estado_salida = "vencido"
            elif due > ahora:
                if due > ahora + VENTANA_S:
                    return None
                estado_salida = "pendiente"
            else:
                if ocurrencia.get("visto_at") or ahora >= due + VENCIDO_S:
                    return None
                estado_salida = "vencido"
        elif estado == "sonando":
            fin = int(ocurrencia.get("sonando_hasta", due + SONANDO_S))
            if ahora >= fin:
                return None
            estado_salida = "sonando"
        elif due > ahora:
            if due > ahora + VENTANA_S:
                return None
            estado_salida = "pendiente"
        else:
            # Vencida y todavía sin confirmar por HA. La tablet la hace sonar
            # igual: el plazo de 10 min solo aplica cuando ya está sonando de
            # verdad; mientras HA no confirme, sigue disponible hasta el mismo
            # plazo en que Core la daría por perdida (60 min).
            if estado in ("pendiente", "enviando"):
                if ahora >= due + PERDIDO_S:
                    return None
                estado_salida = "sonando"
            elif ahora < due + SONANDO_S:
                estado_salida = "sonando"
            else:
                return None
        return {
            "ocurrencia": ocurrencia["id"],
            "tipo": item["tipo"],
            "texto": item["texto"],
            "vencimiento": due,
            "estado": estado_salida,
            "pospuesto": int(ocurrencia.get("base_due", due)) != due,
            "revision": self._revision(ocurrencia),
        }

    def _actualizar(self, datos: dict, ahora: int) -> bool:
        cambiado = False
        for item in datos["items"]:
            for ocurrencia in item["ocurrencias"]:
                if ocurrencia["estado"] == "sonando":
                    fin = int(
                        ocurrencia.get("sonando_hasta", ocurrencia["due"] + SONANDO_S)
                    )
                    if fin <= ahora:
                        ocurrencia["estado"] = "visto"
                        ocurrencia["motivo_cierre"] = "agotado"
                        ocurrencia["visto_at"] = fin
                        ocurrencia["actualizado"] = fin
                        self._registrar_cierre(datos, ocurrencia, "agotado", fin)
                        cambiado = True
            if item["repeticion"] is None and not item.get("terminado"):
                if all(ocurrencia["estado"] in FINALES for ocurrencia in item["ocurrencias"]):
                    item["terminado"] = True
                    cambiado = True
        return cambiado


    def _publico(self, item: dict, ahora: int) -> dict:
        proxima = self._proxima(item, ahora)
        return {
            "id": item["id"],
            "tipo": item["tipo"],
            "texto": item["texto"],
            "repeticion": item["repeticion"],
            "dias": list(item.get("dias") or ()),
            "proxima": proxima,
            "proxima_texto": describir(proxima, ahora, self._tz) if proxima is not None else "",
            "estado": "cancelado" if item.get("cancelado") else "activo",
        }

    def _publico_agotado(self, item: dict, ocurrencia: dict, ahora: int) -> dict:
        publico = self._publico(item, ahora)
        due = int(ocurrencia["due"])
        publico["proxima"] = due
        publico["proxima_texto"] = describir(due, ahora, self._tz)
        return publico

    def _proxima(self, item: dict, ahora: int) -> int | None:
        if item["repeticion"] is not None:
            return _siguiente(item, ahora, self._tz)
        for ocurrencia in item["ocurrencias"]:
            if ocurrencia["estado"] not in FINALES:
                return int(ocurrencia["due"])
        return None

    def _hora_de_item(self, item: dict, ahora: int) -> int | None:
        candidatos = [
            int(ocurrencia["due"])
            for ocurrencia in item["ocurrencias"]
            if ocurrencia["estado"] not in FINALES
        ]
        if item["repeticion"] is not None:
            siguiente = _siguiente(item, ahora, self._tz)
            if siguiente is not None:
                candidatos.append(siguiente)
        if not candidatos:
            return None
        return min(candidatos)

    def _sigue_pendiente(self, item: dict, ahora: int) -> bool:
        """True si el pedido todavía tiene un vencimiento futuro por delante.

        La deduplicación no debe absorber un temporizador que ya venció y sigue
        sonando: solo cuenta lo que todavía no llegó a su hora.
        """
        if item["repeticion"] is not None:
            return True
        return any(
            ocurrencia["estado"] not in FINALES and int(ocurrencia["due"]) > ahora
            for ocurrencia in item["ocurrencias"]
        )

    def _horas_de_item(self, item: dict, ahora: int) -> set[str]:
        horas: set[str] = set()
        for ocurrencia in item["ocurrencias"]:
            if ocurrencia["estado"] in FINALES:
                continue
            for base in (
                ocurrencia["due"],
                ocurrencia.get("base_due", ocurrencia["due"]),
            ):
                horas.add(
                    datetime.fromtimestamp(int(base), self._tz).strftime("%H:%M")
                )
        if item["repeticion"] is not None:
            siguiente = _siguiente(item, ahora, self._tz)
            if siguiente is not None:
                horas.add(datetime.fromtimestamp(siguiente, self._tz).strftime("%H:%M"))
        return horas

    @staticmethod
    def _alternativas(hora: str) -> set[str]:
        hh, mm = (int(parte) for parte in hora.split(":"))
        doce = hh % 12
        return {
            f"{doce:02d}:{mm:02d}",
            f"{doce + 12:02d}:{mm:02d}",
        } - {hora}

    def _buscar_ocurrencia(self, datos: dict, ocurrencia_id: str) -> tuple[dict | None, dict | None]:
        if not isinstance(ocurrencia_id, str):
            return None, None
        for item in datos["items"]:
            for ocurrencia in item["ocurrencias"]:
                if ocurrencia["id"] == ocurrencia_id:
                    return item, ocurrencia
        return None, None

    def _texto(self, texto: object, tipo: str) -> str:
        if texto is None:
            return textos().recordatorios.titulos[tipo]
        if not isinstance(texto, str):
            raise TextoInvalido(textos().recordatorios.texto_no_es_texto)
        if _SUSTITUTO.search(texto):
            raise TextoInvalido(textos().recordatorios.texto_caracteres)
        limpio = _CONTROL.sub(" ", texto).strip()
        if not limpio:
            raise TextoInvalido(textos().recordatorios.texto_vacio)
        if len(limpio) > self._texto_max:
            raise TextoInvalido(textos().recordatorios.texto_largo.format(maximo=self._texto_max))
        return limpio

    @staticmethod
    def _entero(valor: object) -> int:
        if isinstance(valor, bool) or not isinstance(valor, int):
            raise HoraInvalida(textos().recordatorios.falta_entero)
        return valor


    def _id_unico(self, datos: dict) -> str:
        existentes = {item["id"] for item in datos["items"]}
        for _ in range(100):
            nuevo = self._id_factory()
            if nuevo not in existentes:
                return nuevo
        raise RecordatoriosError(textos().recordatorios.sin_id)

    def _leer(self) -> dict:
        if self._cache is not None:
            datos = self._cache
            try:
                self._escribir(datos)
            except OSError:
                return copy.deepcopy(datos)
            self._cache = None
            return copy.deepcopy(datos)
        if not self.ruta.is_file():
            return {"version": 1, "items": [], "perdidos": [], "cerrados": []}
        try:
            datos = json.loads(self.ruta.read_text(encoding="utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return self._respaldar_corrupto()
        except OSError:
            # Un error pasajero de lectura no es corrupción: se propaga para no
            # arrancar con la lista vacía ni pisar lo que había en disco.
            raise
        if not isinstance(datos, dict) or not isinstance(datos.get("items"), list):
            return self._respaldar_corrupto()
        for item in datos["items"]:
            if not isinstance(item, dict) or not self._valido(item):
                return self._respaldar_corrupto()
        datos.setdefault("version", 1)
        if not isinstance(datos.get("perdidos"), list):
            datos["perdidos"] = []
        cerrados = datos.get("cerrados")
        if not isinstance(cerrados, list):
            datos["cerrados"] = []
        else:
            validos = []
            descartados = 0
            for entrada in cerrados:
                if self._cierre_valido(entrada):
                    validos.append(entrada)
                else:
                    descartados += 1
            if descartados:
                log.warning(
                    "recordatorios: descarté %d cierre(s) con formato inválido",
                    descartados,
                )
            datos["cerrados"] = validos
        for item in datos["items"]:
            for ocurrencia in item["ocurrencias"]:
                if "revision" in ocurrencia:
                    ocurrencia["revision"] = self._revision(ocurrencia)
                motivo = ocurrencia.get("motivo_cierre")
                if motivo is not None and (
                    not isinstance(motivo, str) or motivo not in MOTIVOS_CIERRE
                ):
                    ocurrencia.pop("motivo_cierre", None)
        return datos

    def _respaldar_corrupto(self) -> dict:
        """Aparta el archivo ilegible y parte de cero.

        Si no se puede apartar, lanza `OSError`: seguir con la lista vacía
        haría que la siguiente escritura borrara lo que había.
        """
        for intento in range(100):
            nombre = f"recordatorios.corrupto-{int(self._clock())}"
            if intento:
                nombre += f"-{intento}"
            respaldo = self.data_dir / f"{nombre}.json"
            if not respaldo.exists():
                break
        else:
            raise OSError("no quedan nombres para respaldar el archivo corrupto")
        try:
            self.ruta.replace(respaldo)
        except OSError as exc:
            # El mensaje de `replace` trae el nombre con la hora; sin él, el
            # fallo es el mismo de una vez a otra.
            raise OSError(
                exc.errno, f"no se pudo respaldar el archivo corrupto: {exc.strerror}"
            ) from exc
        log.warning("recordatorios: archivo corrupto respaldado en %s", respaldo.name)
        return {"version": 1, "items": [], "perdidos": [], "cerrados": []}

    @staticmethod
    def _cierre_valido(entrada: object) -> bool:
        if not isinstance(entrada, dict):
            return False
        ocurrencia = entrada.get("ocurrencia")
        if not isinstance(ocurrencia, str) or not ocurrencia.strip():
            return False
        for campo in ("vencimiento", "revision", "cerrado_at"):
            valor = entrada.get(campo)
            if isinstance(valor, bool) or not isinstance(valor, int):
                return False
        if entrada["revision"] < 0:
            return False
        motivo = entrada.get("motivo")
        return isinstance(motivo, str) and motivo in MOTIVOS_CIERRE

    @staticmethod
    def _valido(item: dict) -> bool:
        if not isinstance(item.get("id"), str) or not isinstance(item.get("tipo"), str):
            return False
        if item.get("tipo") not in TIPOS:
            return False
        if not isinstance(item.get("texto"), str) or not isinstance(item.get("creado"), (int, float)):
            return False
        if item.get("repeticion") is not None and item.get("repeticion") not in REPETICIONES:
            return False
        if not isinstance(item.get("ocurrencias"), list):
            return False
        for ocurrencia in item["ocurrencias"]:
            if not isinstance(ocurrencia, dict):
                return False
            if not isinstance(ocurrencia.get("id"), str):
                return False
            if not isinstance(ocurrencia.get("due"), (int, float)):
                return False
            if ocurrencia.get("estado") not in ACTIVAS | FINALES | {"enviando"}:
                return False
        return True

    def _podar(self, datos: dict) -> None:
        ahora = self._clock()
        conservados: list[dict] = []
        for item in datos["items"]:
            if not item.get("cancelado") and not item.get("terminado"):
                conservados.append(item)
                continue
            if ahora - item.get("actualizado", item.get("creado", ahora)) <= RETENCION_S:
                conservados.append(item)
        for item in conservados:
            item["ocurrencias"] = [
                ocurrencia
                for ocurrencia in item["ocurrencias"]
                if ocurrencia["estado"] not in FINALES
                or ahora - ocurrencia.get("actualizado", ocurrencia["due"]) <= RETENCION_S
            ]
        total = sum(len(item["ocurrencias"]) for item in conservados)
        if total > MAX_OCURRENCIAS:
            sobrante = total - MAX_OCURRENCIAS
            for item in sorted(conservados, key=lambda valor: valor.get("creado", 0)):
                for ocurrencia in list(item["ocurrencias"]):
                    if sobrante <= 0:
                        break
                    if ocurrencia["estado"] in FINALES:
                        item["ocurrencias"].remove(ocurrencia)
                        sobrante -= 1
        datos["items"] = conservados
        vivos = [
            entrada
            for entrada in datos.get("cerrados", [])
            if ahora - entrada["cerrado_at"] <= CIERRE_PUBLICO_S
        ]
        if len(vivos) > MAX_CERRADOS:
            vivos.sort(key=lambda entrada: entrada["cerrado_at"])
            vivos = vivos[-MAX_CERRADOS:]
        datos["cerrados"] = vivos

    def _escribir(self, datos: dict) -> None:
        payload = (json.dumps(datos, ensure_ascii=False, separators=(",", ":")) + "\n").encode("utf-8")
        write_private(self.ruta, payload)

    @contextmanager
    def _cache_intacta_si_falla(self) -> Iterator[None]:
        """Si el disco falla dentro del bloque, la caché vuelve a como entró.

        Para lo que no puede darse por hecho sin quedar escrito. Se entra con el
        candado tomado y justo después de `_leer`.
        """
        cache_antes = self._cache
        try:
            yield
        except OSError:
            self._cache = cache_antes
            raise

    def _guardar(self, datos: dict) -> None:
        self._podar(datos)
        try:
            self._escribir(datos)
        except OSError:
            # Se conserva el estado en memoria para poder avisar y reintentar
            # la escritura cuando haya espacio; nunca se pierde lo ya leído.
            self._cache = copy.deepcopy(datos)
            raise
        self._cache = None


def _proxima_vez(fecha: date, hoy: date) -> date:
    """La primera vez, desde hoy, que cae el día y mes de `fecha`."""
    for ano in range(hoy.year, fecha.year):
        try:
            candidata = fecha.replace(year=ano)
        except ValueError:  # 29 de febrero en un año que no lo tiene
            continue
        if candidata >= hoy:
            return candidata
    return fecha


def describir(epoch: float, ahora: float, tz: ZoneInfo) -> str:
    momento = datetime.fromtimestamp(epoch, tz)
    hoy = datetime.fromtimestamp(ahora, tz).date()
    dias = (momento.date() - hoy).days
    frases = textos().calendario
    if dias == 0:
        dia = frases.hoy
    elif dias == 1:
        dia = frases.manana
    elif dias > 0 and momento.date() != _proxima_vez(momento.date(), hoy):
        dia = frases.fecha_con_ano(momento.date())
    else:
        dia = frases.fecha(momento.date())
    return frases.momento(dia, f"{momento:%H:%M}")


def instrucciones() -> str:
    return textos().recordatorios.instrucciones
