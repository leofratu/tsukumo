"""Cierre de los chats de encargos terminados, con lo que recuerda entre vueltas."""

from __future__ import annotations

import logging
from pathlib import Path
from typing import NamedTuple
import subprocess
import time

from core_cliente import (
    Cliente,
    ColaIlegible,
    Config,
    ErrorPuente,
    EstadoIlegible,
    NoExiste,
)
from orca_cli import (
    _codigo_error,
    _ejecutar,
    _es_id_raiz,
    _json_de,
    _motivo_de_fallo,
    _SalidaOrca,
)
from estado import (
    anotar_espacio,
    leer_espacios,
    leer_reportes,
    marcar_espacio_vio_agente,
    olvidar_espacio,
)

log = logging.getLogger("puente")

CIERRE_FALLIDO = 86400.0
CONSULTA_ESTADO_ESPERA = 60.0
CIERRE_SIN_AGENTES = 86400.0
_NO_EXISTE = object()


class Plazo(NamedTuple):
    """Lo que Core dice de un encargo cuyo chat se puede cerrar, y cuánto esperar."""

    estado: str
    intento: int
    desde: float
    umbral: float
    anterior: bool


def decidir_por_core(
    estado_core: object, registro_intento: object, close_idle: float
) -> Plazo | None:
    """None: Core no permite cerrar este chat."""
    estado = estado_core.get("estado") if isinstance(estado_core, dict) else None
    intento_vigente = estado_core.get("intento") if isinstance(estado_core, dict) else None
    estado_desde = estado_core.get("estado_desde") if isinstance(estado_core, dict) else None
    if (
        estado
        not in ("en_espera", "tomado", "trabajando", "espera_ok", "listo", "fallido", "cancelado")
        or isinstance(intento_vigente, bool)
        or not isinstance(intento_vigente, int)
        or isinstance(registro_intento, bool)
        or not isinstance(registro_intento, int)
        or isinstance(estado_desde, bool)
        or not isinstance(estado_desde, (int, float))
    ):
        return None
    if registro_intento == intento_vigente:
        if estado in ("listo", "cancelado"):
            umbral = close_idle
            anterior = False
        elif estado == "fallido":
            umbral = CIERRE_FALLIDO
            anterior = False
        else:
            return None
    elif registro_intento < intento_vigente:
        if estado in ("espera_ok", "tomado", "en_espera", "trabajando"):
            return None
        umbral = close_idle
        anterior = True
    else:
        return None
    return Plazo(estado, intento_vigente, estado_desde, umbral, anterior)


def decidir_por_agentes(
    plazo: Plazo,
    categoria: str,
    ultima: float | None,
    *,
    vio_agente: object,
    previo: tuple[tuple, float] | None,
    ahora: float,
    ahora_m: float,
    close_idle: float,
) -> tuple[str, tuple[tuple, float] | None]:
    """Con los chats sin agentes o terminados: qué hacer y qué observación recordar.

    `categoria` es "sin_agentes" u "ok" y `previo` es lo observado antes en esa
    misma categoría. La acción es "cerrar", "esperar" o "nunca_visto".
    """
    if categoria == "sin_agentes":
        if not vio_agente:
            return "nunca_visto", None
        clave = ("sin_agentes", plazo.estado, plazo.intento)
        if previo is None or previo[0] != clave:
            previo = (clave, ahora_m)
        if ahora_m - previo[1] < CIERRE_SIN_AGENTES:
            return "esperar", previo
        return "cerrar", previo
    if ultima is None:
        return "esperar", None
    clave = ("agentes", plazo.estado, plazo.intento, ultima)
    if previo is None or previo[0] != clave:
        previo = (clave, ahora_m)
    if ahora - ultima < close_idle:
        return "esperar", previo
    if not plazo.anterior and plazo.estado == "fallido" and ahora - plazo.desde < CIERRE_FALLIDO:
        return "esperar", previo
    if ahora_m - previo[1] < plazo.umbral:
        return "esperar", previo
    return "cerrar", previo


def decidir_tras_releer(
    categoria: str,
    ultima: float | None,
    categoria2: str,
    ultima2: float | None,
    *,
    ahora: float,
    close_idle: float,
) -> str:
    """Segunda mirada a los agentes: "cerrar", "esperar", "olvidar" o "error"."""
    if categoria2 == "inexistente":
        return "olvidar"
    if categoria2 == "error":
        return "error"
    if categoria == "sin_agentes":
        return "cerrar" if categoria2 == "sin_agentes" else "esperar"
    if categoria2 != "ok":
        return "esperar"
    if ultima2 != ultima or ultima2 is None or ahora - ultima2 < close_idle:
        return "esperar"
    return "cerrar"


class Cierre:
    def __init__(
        self,
        config: Config,
        cliente: Cliente,
        *,
        clock=time.time,
        monotonic=time.monotonic,
    ) -> None:
        self.config = config
        self.cliente = cliente
        self._ahora = clock
        self._monotono = monotonic
        self._core_cache: dict[str, tuple[float, object]] = {}
        self._observado: dict[str, tuple[tuple, float]] = {}
        self._sin_agentes: dict[str, tuple[tuple, float]] = {}
        self._sin_encargo: dict[str, tuple[int, float]] = {}
        self._fallos_cierre: dict[str, tuple[int, float]] = {}
        self._avisados: dict[str, set[str]] = {}
        self._vacios: set[str] = set()
        self._turno = 0

    def olvidar_estados_core(self) -> None:
        self._core_cache.clear()

    def anotar_espacio(
        self,
        encargo_id: str,
        intento: int,
        worktree_id: str,
        sesion: str | None,
        ruta: str | None,
    ) -> None:
        if _es_id_raiz(worktree_id, self.config.worktree):
            log.warning("no se anota el espacio del encargo %s: su id es el de la raíz", encargo_id)
            return
        try:
            anotar_espacio(
                self.config.state_dir, encargo_id, intento, worktree_id, sesion, ruta
            )
        except (EstadoIlegible, OSError) as exc:
            log.warning(
                "no se pudo anotar el espacio del encargo %s para cerrarlo después: %s",
                encargo_id,
                exc,
            )

    def _avisar(self, wid: str, clave: str, mensaje: str, *argumentos) -> None:
        vistos = self._avisados.setdefault(wid, set())
        if clave in vistos:
            return
        vistos.add(clave)
        log.warning(mensaje, *argumentos)

    def _agentes_orca(self) -> tuple[dict[str, list[dict]], bool] | None:
        try:
            resultado = _ejecutar(
                [self.config.orca_bin, "agent", "list", "--json"], self.config.close_timeout
            )
        except (subprocess.TimeoutExpired, OSError):
            return None
        if resultado.excedida or resultado.returncode != 0:
            return None
        datos = _json_de(resultado.stdout, "salud")
        if not isinstance(datos, dict) or datos.get("ok") is not True:
            return None
        cuerpo = datos.get("result")
        if not isinstance(cuerpo, dict):
            return None
        agentes = cuerpo.get("agents")
        if not isinstance(agentes, list):
            return None
        truncada = cuerpo.get("truncated") is not False
        mapa: dict[str, list[dict]] = {}
        for agente in agentes:
            if not isinstance(agente, dict):
                continue
            wid = agente.get("worktreeId")
            if isinstance(wid, str) and wid:
                mapa.setdefault(wid, []).append(agente)
        return mapa, truncada

    def _worktrees_orca(self) -> set[str] | None:
        try:
            resultado = _ejecutar(
                [self.config.orca_bin, "worktree", "list", "--json"], self.config.close_timeout
            )
        except (subprocess.TimeoutExpired, OSError):
            return None
        if resultado.excedida or resultado.returncode != 0:
            return None
        datos = _json_de(resultado.stdout, "salud")
        if not isinstance(datos, dict) or datos.get("ok") is not True:
            return None
        cuerpo = datos.get("result")
        if not isinstance(cuerpo, dict) or cuerpo.get("truncated") is not False:
            return None
        worktrees = cuerpo.get("worktrees")
        if not isinstance(worktrees, list):
            return None
        return {
            item["id"]
            for item in worktrees
            if isinstance(item, dict) and isinstance(item.get("id"), str)
        }

    def _agentes_del_espacio(self, wid: str) -> tuple[str, float | None, str]:
        consulta = self._agentes_orca()
        if consulta is None:
            return "error", None, "No se pudieron consultar los chats de Orca"
        mapa, truncada = consulta
        if truncada:
            return "error", None, "La lista de chats de Orca viene truncada"
        filas = mapa.get(wid, [])
        if not filas:
            worktrees = self._worktrees_orca()
            if worktrees is None:
                return "error", None, "No se pudo confirmar si el espacio existe"
            if wid in worktrees:
                self._vacios.discard(wid)
                return "sin_agentes", None, ""
            if self._ausencia_confirmada(wid, worktrees):
                return "inexistente", None, ""
            return "error", None, "No se pudo confirmar si el espacio existe"
        self._vacios.discard(wid)
        ultima: float | None = None
        for fila in filas:
            if not isinstance(fila, dict) or fila.get("state") != "done":
                return "no", None, ""
            actualizado = fila.get("updatedAt")
            if (
                isinstance(actualizado, bool)
                or not isinstance(actualizado, (int, float))
                or actualizado <= 0
            ):
                return "no", None, ""
            valor = float(actualizado) / 1000.0
            ultima = valor if ultima is None else max(ultima, valor)
        return "ok", ultima, ""

    def _ausencia_confirmada(self, wid: str, worktrees: set[str]) -> bool:
        if wid in worktrees:
            self._vacios.discard(wid)
            return False
        if worktrees:
            self._vacios.discard(wid)
            return True
        if wid in self._vacios:
            return True
        self._vacios.add(wid)
        return False

    def _git_bloquea_cierre(self, ruta: object) -> tuple[bool, str]:
        if not isinstance(ruta, str) or not ruta.strip():
            if (Path(self.config.worktree) / ".git").exists():
                return True, "no se conoce la ruta del espacio para comprobar git"
            return False, ""
        carpeta = Path(ruta)
        if not (carpeta / ".git").exists():
            return False, ""

        def correr(argumentos: list[str]) -> _SalidaOrca:
            return _ejecutar(
                ["git", "-C", str(carpeta), *argumentos], self.config.close_timeout
            )

        try:
            estado = correr(
                ["status", "--porcelain", "--ignored", "--untracked-files=all"]
            )
        except (subprocess.TimeoutExpired, OSError):
            return True, "no se pudo comprobar el estado de git"
        if estado.excedida or estado.returncode != 0:
            return True, "no se pudo comprobar el estado de git"
        if estado.stdout.strip():
            return True, "el repo git tiene cambios sin guardar"
        try:
            cabeza = correr(["rev-parse", "--verify", "--quiet", "HEAD"])
        except (subprocess.TimeoutExpired, OSError):
            return True, "no se pudo comprobar el estado de git"
        if cabeza.excedida:
            return True, "no se pudo comprobar el estado de git"
        if cabeza.returncode != 0 and cabeza.stderr.strip():
            return True, "no se pudo comprobar el estado de git"
        if cabeza.returncode == 0:
            try:
                sin_subir = correr(["rev-list", "--count", "HEAD", "--not", "--remotes"])
            except (subprocess.TimeoutExpired, OSError):
                return True, "no se pudo comprobar el estado de git"
            if sin_subir.excedida or sin_subir.returncode != 0:
                return True, "no se pudo comprobar el estado de git"
            try:
                cuantos = int(sin_subir.stdout.strip() or b"0")
            except ValueError:
                return True, "no se pudo comprobar el estado de git"
            if cuantos > 0:
                return True, "el repo git tiene commits sin subir"
        return False, ""

    def _quitar_espacio(self, worktree_id: str) -> tuple[bool, str]:
        argumentos = [
            self.config.orca_bin,
            "worktree",
            "rm",
            "--worktree",
            f"id:{worktree_id}",
            "--json",
        ]
        try:
            resultado = _ejecutar(argumentos, self.config.close_timeout)
        except subprocess.TimeoutExpired:
            return False, "Orca no respondió a tiempo al cerrar (código de salida -1)."
        except OSError as exc:
            return False, f"no se pudo ejecutar orca al cerrar ({exc.__class__.__name__})."
        if resultado.excedida:
            return False, "Orca escribió demasiada salida al cerrar."
        datos = _json_de(resultado.stdout, "lanzamiento")
        if isinstance(datos, dict):
            if datos.get("ok") is True:
                cuerpo = datos.get("result")
                if (
                    resultado.returncode == 0
                    and isinstance(cuerpo, dict)
                    and cuerpo.get("removed") is True
                ):
                    return True, ""
                return False, (
                    f"Orca no confirmó el cierre (código de salida {resultado.returncode})."
                )
            if _codigo_error(datos) == "selector_not_found":
                return True, ""
        return False, _motivo_de_fallo(resultado, datos)

    def _estado_core(
        self, encargo_id: str, wid: str, ahora_m: float
    ) -> dict | None | object:
        cache = self._core_cache.get(wid)
        if cache is not None and ahora_m - cache[0] < CONSULTA_ESTADO_ESPERA:
            return cache[1]
        try:
            estado = self.cliente.estado(encargo_id)
        except NoExiste:
            self._core_cache.pop(wid, None)
            return _NO_EXISTE
        except (ErrorPuente, OSError, ValueError) as exc:
            self._avisar(
                wid,
                "core:" + exc.__class__.__name__,
                "no se pudo consultar el estado del encargo %s en Core; no se cierra: %s",
                encargo_id,
                exc.__class__.__name__,
            )
            estado = None
        self._core_cache[wid] = (ahora_m, estado)
        return estado

    def _limpiar_espacio(self, encargo_id: str, wid: str, *, olvidar: bool) -> None:
        if olvidar:
            try:
                olvidar_espacio(self.config.state_dir, encargo_id, wid)
            except (EstadoIlegible, OSError) as exc:
                log.warning(
                    "se cerró el chat del encargo %s pero no se pudo quitar su constancia: %s",
                    encargo_id,
                    exc,
                )
        self._observado.pop(wid, None)
        self._sin_agentes.pop(wid, None)
        self._sin_encargo.pop(wid, None)
        self._vacios.discard(wid)
        if olvidar:
            self._fallos_cierre.pop(wid, None)
            self._avisados.pop(wid, None)
            self._core_cache.pop(wid, None)

    def _marcar_vio_agente(self, encargo_id: str, wid: str, registro: dict) -> None:
        if registro.get("vio_agente"):
            return
        try:
            marcar_espacio_vio_agente(self.config.state_dir, encargo_id, wid)
            registro["vio_agente"] = True
        except (EstadoIlegible, OSError) as exc:
            log.warning(
                "no se pudo anotar que el espacio del encargo %s tuvo un agente: %s",
                encargo_id,
                exc,
            )

    def _revisar_no_existe(self, encargo_id: str, wid: str) -> None:
        ahora_m = self._monotono()
        worktrees = self._worktrees_orca()
        if worktrees is None:
            self._avisar(
                wid,
                "no_existe:error",
                "Core no conoce el encargo %s y no se pudo confirmar si su espacio sigue en Orca",
                encargo_id,
            )
        elif wid in worktrees:
            self._vacios.discard(wid)
            self._avisar(
                wid,
                "core:encargo_not_found",
                "Core no conoce el encargo %s y su espacio sigue en Orca; no se cierra ni se olvida",
                encargo_id,
            )
        elif self._ausencia_confirmada(wid, worktrees):
            self._limpiar_espacio(encargo_id, wid, olvidar=True)
            log.info(
                "Core ya no conoce el encargo %s y su espacio no existe en Orca; se olvida",
                encargo_id,
            )
            return
        else:
            self._avisar(
                wid,
                "no_existe:vacio",
                "Core no conoce el encargo %s y no se pudo confirmar si su espacio sigue en Orca",
                encargo_id,
            )
        intentos = self._sin_encargo.get(wid, (0, ahora_m))[0] + 1
        self._sin_encargo[wid] = (intentos, ahora_m)

    def _revisar_espacio(self, encargo_id: str, registro: dict) -> None:
        ahora = self._ahora()
        ahora_m = self._monotono()
        wid = registro.get("worktree_id")
        if not isinstance(wid, str) or not wid.strip():
            return
        wid = wid.strip()
        if _es_id_raiz(wid, self.config.worktree):
            self._avisar(
                wid,
                "raiz",
                "no se cierra el chat del encargo %s: su espacio es la raíz",
                encargo_id,
            )
            return
        try:
            pendientes = leer_reportes(self.config.state_dir)
        except (ColaIlegible, EstadoIlegible, OSError):
            self._avisar(
                wid,
                "cola:cierre",
                "no se cierra el chat del encargo %s: no se pudo leer la cola de reportes",
                encargo_id,
            )
            return
        if any(item.get("id") == encargo_id for item in pendientes):
            return
        fallo = self._fallos_cierre.get(wid)
        if fallo is not None:
            intentos, ultimo = fallo
            espera = min(3600.0, max(self.config.interval, 1.0) * (2 ** min(intentos, 10)))
            if ahora_m - ultimo < espera:
                return
        sin_encargo = self._sin_encargo.get(wid)
        if sin_encargo is not None:
            intentos, ultimo = sin_encargo
            espera = min(3600.0, max(self.config.interval, 1.0) * (2 ** min(intentos, 10)))
            if ahora_m - ultimo < espera:
                return
        estado_core = self._estado_core(encargo_id, wid, ahora_m)
        if estado_core is _NO_EXISTE:
            self._revisar_no_existe(encargo_id, wid)
            return
        if estado_core is None:
            return
        self._sin_encargo.pop(wid, None)
        plazo = decidir_por_core(estado_core, registro.get("intento"), self.config.close_idle)
        if plazo is None:
            self._limpiar_espacio(encargo_id, wid, olvidar=False)
            return
        categoria, ultima, detalle = self._agentes_del_espacio(wid)
        if categoria in ("ok", "no"):
            self._marcar_vio_agente(encargo_id, wid, registro)
        if categoria == "inexistente":
            self._limpiar_espacio(encargo_id, wid, olvidar=True)
            log.info("el espacio del encargo %s ya no existe en Orca; se olvida", encargo_id)
            return
        if categoria == "error":
            self._avisar(
                wid,
                "agentes:" + detalle,
                "no se cierra el chat del encargo %s: %s",
                encargo_id,
                detalle,
            )
            return
        if categoria == "no":
            self._limpiar_espacio(encargo_id, wid, olvidar=False)
            return
        sin_agentes = categoria == "sin_agentes"
        memoria, otra = (
            (self._sin_agentes, self._observado)
            if sin_agentes
            else (self._observado, self._sin_agentes)
        )
        accion, observado = decidir_por_agentes(
            plazo,
            categoria,
            ultima,
            vio_agente=registro.get("vio_agente"),
            previo=memoria.get(wid),
            ahora=ahora,
            ahora_m=ahora_m,
            close_idle=self.config.close_idle,
        )
        otra.pop(wid, None)
        if observado is not None:
            memoria[wid] = observado
        elif sin_agentes:
            memoria.pop(wid, None)
        if accion == "nunca_visto":
            self._avisar(
                wid,
                "sin_agentes:nunca",
                "no se cierra el chat del encargo %s: nunca se vio un agente de su espacio",
                encargo_id,
            )
        if accion != "cerrar":
            return
        ruta = registro.get("ruta", registro.get("path"))
        bloquea, motivo = self._git_bloquea_cierre(ruta)
        if bloquea:
            self._avisar(
                wid, "git:" + motivo, "no se cierra el chat del encargo %s: %s", encargo_id, motivo
            )
            return
        categoria2, ultima2, detalle2 = self._agentes_del_espacio(wid)
        accion = decidir_tras_releer(
            categoria,
            ultima,
            categoria2,
            ultima2,
            ahora=ahora,
            close_idle=self.config.close_idle,
        )
        if accion == "olvidar":
            self._limpiar_espacio(encargo_id, wid, olvidar=True)
            log.info("el espacio del encargo %s ya no existe en Orca; se olvida", encargo_id)
            return
        if accion == "error":
            self._avisar(
                wid,
                "agentes:" + detalle2,
                "no se cierra el chat del encargo %s: %s",
                encargo_id,
                detalle2,
            )
        if accion != "cerrar":
            return
        cerrado, motivo = self._quitar_espacio(wid)
        if cerrado:
            self._limpiar_espacio(encargo_id, wid, olvidar=True)
            log.info("se cerró el chat del encargo %s", encargo_id)
        else:
            intentos = self._fallos_cierre.get(wid, (0, ahora_m))[0] + 1
            self._fallos_cierre[wid] = (intentos, ahora_m)
            self._avisar(
                wid,
                "rm:" + motivo,
                "no se pudo cerrar el chat del encargo %s; se reintenta: %s",
                encargo_id,
                motivo,
            )

    def cerrar_espacios(self) -> None:
        try:
            espacios = leer_espacios(self.config.state_dir)
        except (EstadoIlegible, ColaIlegible) as exc:
            log.error("no se pueden revisar los chats para cerrar: %s", exc)
            return
        items: list[tuple[str, dict]] = []
        for encargo_id in sorted(espacios):
            for registro in espacios[encargo_id]:
                items.append((encargo_id, registro))
        if not items:
            return
        indice = self._turno % len(items)
        self._turno += 1
        encargo_id, registro = items[indice]
        try:
            self._revisar_espacio(encargo_id, registro)
        except (ErrorPuente, OSError) as exc:
            self._avisar(
                "_cierre",
                exc.__class__.__name__,
                "falló la revisión de un chat para cerrar (%s): %s",
                encargo_id,
                exc.__class__.__name__,
            )
