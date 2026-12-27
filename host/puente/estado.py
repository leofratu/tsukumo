"""Estado en disco del puente: JSON atómico, candados, espacios y colas de reportes."""

from __future__ import annotations

import fcntl
import json
import os
import logging
from pathlib import Path
import re
import time

from core_cliente import (
    ColaIlegible,
    ErrorPuente,
    EstadoIlegible,
    EstadoSinMigrar,
    NoSePudoGuardar,
    YaHayPuente,
)

log = logging.getLogger("puente")


REPORTES = "reportes-pendientes.json"
RECHAZADOS = "reportes-rechazados.json"
RECHAZADOS_MAX = 50
CANDADO = "puente.lock"
REPORTES_LOCK = "reportes.lock"
ESPACIOS = "espacios.json"
ESPACIOS_LOCK = "espacios.lock"
_ID_ENCARGO = re.compile(r"^[0-9a-f]{8}$")


def _revisar_estado_viejo(state_dir: Path) -> None:
    """Freno temporal de migración: se borra cuando no queden carpetas viejas."""
    carpeta = Path(state_dir)
    if carpeta.name != "tsukumo-puente":
        return
    viejo = carpeta.with_name("jarvis-puente")
    if not viejo.is_dir():
        return
    raise EstadoSinMigrar(
        f"existe la carpeta de estado anterior {viejo} junto a la nueva {carpeta}: "
        "mueve o retira la vieja antes de crear o usar la nueva "
        "(ver README, migración a tsukumo-puente)"
    )


def _preparar_estado(state_dir: Path) -> None:
    _revisar_estado_viejo(state_dir)
    Path(state_dir).mkdir(parents=True, exist_ok=True)


def _escribir_json(ruta: Path, datos: dict) -> None:
    _preparar_estado(ruta.parent)
    temporal = ruta.with_name(ruta.name + ".tmp")
    banderas = os.O_WRONLY | os.O_CREAT | os.O_TRUNC
    fd = os.open(temporal, banderas, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as archivo:
            json.dump(datos, archivo, ensure_ascii=False)
            archivo.flush()
            os.fsync(archivo.fileno())
        os.replace(temporal, ruta)
    except Exception:
        try:
            os.unlink(temporal)
        except OSError:
            pass
        raise


def bloquear_estado(state_dir: Path) -> int:
    """Candado exclusivo del directorio de estado durante toda la vida del proceso."""
    try:
        _preparar_estado(state_dir)
        ruta = state_dir / CANDADO
        fd = os.open(ruta, os.O_WRONLY | os.O_CREAT, 0o600)
    except OSError as exc:
        raise ErrorPuente(
            f"no se pudo crear o abrir el directorio de estado {state_dir}: {exc}"
        ) from exc
    try:
        fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError as exc:
        os.close(fd)
        raise YaHayPuente(
            f"ya hay otro puente usando {state_dir}; este proceso no toca nada"
        ) from exc
    return fd


def _candado_corto(state_dir: Path) -> int:
    _preparar_estado(state_dir)
    ruta = state_dir / REPORTES_LOCK
    fd = os.open(ruta, os.O_WRONLY | os.O_CREAT, 0o600)
    fcntl.flock(fd, fcntl.LOCK_EX)
    return fd


def _apartar_ilegible(ruta: Path) -> None:
    marca = time.strftime("%Y%m%dT%H%M%SZ", time.gmtime())
    destino = ruta.with_name(f"{ruta.name}.ilegible-{marca}")
    intento = 1
    while destino.exists():
        destino = ruta.with_name(f"{ruta.name}.ilegible-{marca}-{intento}")
        intento += 1
    try:
        ruta.rename(destino)
    except FileNotFoundError:
        # Otro proceso ya la movió: no hay nada que apartar.
        return
    os.chmod(destino, 0o600)
    log.warning(
        "el archivo %s estaba ilegible; se apartó como %s y se sigue con un archivo nuevo",
        ruta.name,
        destino.name,
    )


def _apartar(ruta: Path) -> None:
    """Aparta un archivo ilegible; si el disco no deja, no se sigue como si nada."""
    try:
        _apartar_ilegible(ruta)
    except OSError as exc:
        raise ColaIlegible(f"no se pudo apartar {ruta.name}: {exc}") from exc


def _candado_espacios(state_dir: Path) -> int:
    _preparar_estado(state_dir)
    ruta = state_dir / ESPACIOS_LOCK
    fd = os.open(ruta, os.O_WRONLY | os.O_CREAT, 0o600)
    fcntl.flock(fd, fcntl.LOCK_EX)
    return fd


def leer_espacios(state_dir: Path) -> dict:
    """Lee los espacios que abrió el puente; un archivo ilegible se aparta."""
    ruta = Path(state_dir) / ESPACIOS
    try:
        texto = ruta.read_text(encoding="utf-8")
    except FileNotFoundError:
        return {}
    except UnicodeDecodeError:
        try:
            _apartar_ilegible(ruta)
        except OSError as exc:
            raise EstadoIlegible(f"no se pudo leer {ruta.name}: {exc}") from exc
        return {}
    except OSError as exc:
        raise EstadoIlegible(f"no se pudo leer {ruta.name}: {exc}") from exc
    try:
        datos = json.loads(texto)
    except json.JSONDecodeError:
        try:
            _apartar_ilegible(ruta)
        except OSError as exc:
            raise EstadoIlegible(f"no se pudo apartar {ruta.name}: {exc}") from exc
        return {}
    if not isinstance(datos, dict) or not isinstance(datos.get("espacios"), dict):
        try:
            _apartar_ilegible(ruta)
        except OSError as exc:
            raise EstadoIlegible(f"no se pudo apartar {ruta.name}: {exc}") from exc
        return {}
    resultado: dict[str, list[dict]] = {}
    for clave, valor in datos["espacios"].items():
        if not id_valido(clave):
            log.warning("se ignora en %s un encargo con id inválido", ruta.name)
            continue
        items = valor if isinstance(valor, list) else [valor]
        validos = [item for item in items if isinstance(item, dict)]
        if validos:
            resultado[clave] = validos
    return resultado


def _con_espacios(state_dir: Path, cambio) -> None:
    fd = _candado_espacios(state_dir)
    try:
        espacios = leer_espacios(state_dir)
        antes = json.dumps(espacios, sort_keys=True, ensure_ascii=False)
        cambio(espacios)
        despues = json.dumps(espacios, sort_keys=True, ensure_ascii=False)
        if despues != antes:
            _escribir_json(Path(state_dir) / ESPACIOS, {"espacios": espacios})
    finally:
        try:
            os.close(fd)
        except OSError:
            pass


def anotar_espacio(
    state_dir: Path,
    encargo_id: str,
    intento: int,
    worktree_id: str,
    sesion: str | None,
    ruta: str | None,
) -> None:
    """Guarda de forma durable el espacio que abrió el puente para un encargo."""

    def cambio(espacios: dict) -> None:
        registros = espacios.setdefault(encargo_id, [])
        for previo in registros:
            if previo.get("worktree_id") == worktree_id:
                previo["intento"] = intento
                if isinstance(sesion, str) and sesion:
                    previo["orca_session_id"] = sesion
                if isinstance(ruta, str) and ruta:
                    previo["ruta"] = ruta
                return
        registros.append(
            {
                "encargo_id": encargo_id,
                "intento": intento,
                "worktree_id": worktree_id,
                "orca_session_id": sesion,
                "ruta": ruta if isinstance(ruta, str) and ruta else None,
                "abierto": time.time(),
            }
        )

    _con_espacios(state_dir, cambio)


def fijar_sesion_espacio(state_dir: Path, encargo_id: str, sesion: str) -> None:
    def cambio(espacios: dict) -> None:
        registros = espacios.get(encargo_id)
        if isinstance(registros, list) and registros:
            registros[-1]["orca_session_id"] = sesion

    _con_espacios(state_dir, cambio)


def olvidar_espacio(state_dir: Path, encargo_id: str, worktree_id: str) -> None:
    def cambio(espacios: dict) -> None:
        registros = espacios.get(encargo_id)
        if not isinstance(registros, list):
            return
        quedan = [r for r in registros if r.get("worktree_id") != worktree_id]
        if quedan:
            espacios[encargo_id] = quedan
        else:
            espacios.pop(encargo_id, None)

    _con_espacios(state_dir, cambio)


def fijar_intento_espacio(
    state_dir: Path, encargo_id: str, intento: int, sesion: str | None
) -> None:
    """Pasa al intento nuevo el espacio del chat que ya estaba abierto."""

    def cambio(espacios: dict) -> None:
        registros = espacios.get(encargo_id)
        if not isinstance(registros, list):
            return
        elegidos = [
            r for r in registros if sesion and r.get("orca_session_id") == sesion
        ]
        if not elegidos and (not sesion or len(registros) == 1):
            elegidos = registros[-1:]
        for registro in elegidos:
            registro["intento"] = intento

    _con_espacios(state_dir, cambio)


def marcar_espacio_vio_agente(
    state_dir: Path, encargo_id: str, worktree_id: str
) -> None:
    def cambio(espacios: dict) -> None:
        for registro in espacios.get(encargo_id, []):
            if registro.get("worktree_id") == worktree_id and not registro.get("vio_agente"):
                registro["vio_agente"] = True

    _con_espacios(state_dir, cambio)


def leer_reportes(state_dir: Path) -> list[dict]:
    """Lee la cola de reportes pendientes.

    El archivo ausente es una cola vacía. Un OSError de lectura no aparta ni
    pisa nada: se propaga como ``ColaIlegible`` para que el llamador decida.
    Solo se aparta lo que está mal por su contenido (codificación, JSON o forma).
    """
    ruta = Path(state_dir) / REPORTES
    try:
        texto = ruta.read_text(encoding="utf-8")
    except FileNotFoundError:
        return []
    except UnicodeDecodeError:
        _apartar(ruta)
        return []
    except OSError as exc:
        raise ColaIlegible(f"no se pudo leer {ruta.name}: {exc}") from exc
    try:
        datos = json.loads(texto)
    except json.JSONDecodeError:
        _apartar(ruta)
        return []
    items = datos.get("reportes") if isinstance(datos, dict) else None
    if not isinstance(items, list):
        _apartar(ruta)
        return []
    return [item for item in items if _reporte_valido(item)]


def _reporte_valido(item: object) -> bool:
    return (
        isinstance(item, dict)
        and isinstance(item.get("id"), str)
        and isinstance(item.get("estado"), str)
        and isinstance(item.get("intento"), int)
        and isinstance(item.get("resumen", ""), str)
    )


def _clave_reporte(item: dict) -> tuple:
    return (
        item.get("id"),
        item.get("estado"),
        item.get("intento"),
        item.get("resumen", ""),
    )


def id_valido(encargo_id: object) -> bool:
    """El mismo formato que genera Core: 8 dígitos hexadecimales en minúscula."""
    return isinstance(encargo_id, str) and _ID_ENCARGO.fullmatch(encargo_id) is not None


def leer_rechazados(state_dir: Path) -> list[dict]:
    """Lee ``reportes-rechazados.json``.

    Ausente es vacío. Un error de lectura no se toma como vacío: se propaga
    como ``EstadoIlegible`` para no reescribir el archivo y perder lo que tenía.
    """
    ruta = Path(state_dir) / RECHAZADOS
    try:
        texto = ruta.read_text(encoding="utf-8")
    except FileNotFoundError:
        return []
    except UnicodeDecodeError as exc:
        raise EstadoIlegible(f"no se pudo leer {ruta.name}: {exc}") from exc
    except OSError as exc:
        raise EstadoIlegible(f"no se pudo leer {ruta.name}: {exc}") from exc
    try:
        datos = json.loads(texto)
    except json.JSONDecodeError:
        return []
    items = datos.get("reportes") if isinstance(datos, dict) else None
    if not isinstance(items, list):
        return []
    return [item for item in items if isinstance(item, dict)]


def archivar_rechazado(state_dir: Path, item: dict, codigo: int) -> None:
    """Guarda el reporte rechazado sin su resumen, con el código que dio Core."""
    archivo = dict(item)
    archivo.pop("resumen", None)
    archivo["codigo"] = codigo
    items = leer_rechazados(state_dir)
    items.append(archivo)
    if len(items) > RECHAZADOS_MAX:
        items = items[-RECHAZADOS_MAX:]
    _escribir_json(Path(state_dir) / RECHAZADOS, {"reportes": items})


def encolar_reporte(state_dir: Path, reporte: dict, *, si_ya_hay: bool = False) -> bool:
    """Encola el reporte bajo el candado de la cola.

    Con ``si_ya_hay`` solo encola si ya había un reporte del mismo encargo; en
    ese caso devuelve True. Así el CLI no adelanta un reporte nuevo a uno viejo
    del mismo encargo que todavía está esperando.

    Un error de E/S (disco lleno, EACCES, EMFILE…) sale como ``NoSePudoGuardar``:
    el llamador debe decir que el reporte NO quedó guardado, sin traceback.
    """
    if not _reporte_valido(reporte):
        raise ErrorPuente("el reporte pendiente no es válido")
    try:
        fd = _candado_corto(state_dir)
    except OSError as exc:
        raise NoSePudoGuardar(f"no se pudo abrir la cola: {exc}") from exc
    try:
        items = leer_reportes(state_dir)
        if si_ya_hay and not any(item["id"] == reporte["id"] for item in items):
            return False
        items.append(reporte)
        _escribir_json(Path(state_dir) / REPORTES, {"reportes": items})
        return True
    except OSError as exc:
        raise NoSePudoGuardar(f"no se pudo guardar la cola: {exc}") from exc
    finally:
        try:
            os.close(fd)
        except OSError:
            pass


def quitar_reportes(state_dir: Path, entregados: list[dict]) -> None:
    if not entregados:
        return
    pendientes: dict[tuple, int] = {}
    for item in entregados:
        clave = _clave_reporte(item)
        pendientes[clave] = pendientes.get(clave, 0) + 1
    fd = _candado_corto(state_dir)
    try:
        items = leer_reportes(state_dir)
        quedan = []
        for item in items:
            clave = _clave_reporte(item)
            if pendientes.get(clave, 0) > 0:
                pendientes[clave] -= 1
            else:
                quedan.append(item)
        _escribir_json(Path(state_dir) / REPORTES, {"reportes": quedan})
    finally:
        os.close(fd)
