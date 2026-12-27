"""Orca CLI del puente: respuestas, ejecución acotada y comprobación de salud."""

from __future__ import annotations

from collections import deque
from dataclasses import dataclass
import json
import os
import selectors
import signal
import subprocess
import time

from core_cliente import Config
from frases import ES, Frases


def _extraer(datos: object, claves: tuple[str, ...]) -> str | None:
    if isinstance(datos, dict):
        for clave in claves:
            valor = datos.get(clave)
            if isinstance(valor, str) and valor:
                return valor
        for valor in datos.values():
            encontrado = _extraer(valor, claves)
            if encontrado is not None:
                return encontrado
    elif isinstance(datos, list):
        for valor in datos:
            encontrado = _extraer(valor, claves)
            if encontrado is not None:
                return encontrado
    return None


INTENTOS_JSON = 32
_CLAVE_AMBIGUO = "_ambiguo"
_CLAVES_SESION = ("sessionId", "session_id", "orca_session_id")
_CLAVES_OPERACION = ("operationId", "operation_id")


def _es_salud(datos: dict) -> bool:
    return isinstance(datos.get("ok"), bool) and ("result" in datos or "error" in datos)


def _es_lanzamiento(datos: dict) -> bool:
    if any(clave in datos for clave in ("ok", "error", "result", "outcome")):
        return True
    return (
        _extraer(datos, _CLAVES_SESION) is not None
        or _extraer(datos, _CLAVES_OPERACION) is not None
    )


def _candidatos_json(texto: str) -> list[int]:
    """Posiciones de '{' al inicio de una línea, quedándose con las últimas."""
    ultimos: deque[int] = deque(maxlen=INTENTOS_JSON)
    inicio = 0
    while True:
        posicion = texto.find("{", inicio)
        if posicion < 0:
            return list(ultimos)
        if posicion == 0 or texto[posicion - 1] == "\n":
            ultimos.append(posicion)
        inicio = posicion + 1


def _ids_operacion(datos: object) -> set[str]:
    """Todos los operationId a cualquier profundidad, sin elegir el primero."""
    ids: set[str] = set()
    if isinstance(datos, dict):
        for clave in _CLAVES_OPERACION:
            valor = datos.get(clave)
            if isinstance(valor, str) and valor:
                ids.add(valor)
        for valor in datos.values():
            ids |= _ids_operacion(valor)
    elif isinstance(datos, list):
        for valor in datos:
            ids |= _ids_operacion(valor)
    return ids


def _extraer_lanzamiento(datos: dict | None) -> tuple[str | None, str | None, str | None]:
    """Saca el id del espacio, la sesión y la ruta del JSON de `worktree create`.

    También acepta la forma plana de `agent launch` (solo sesión) para no
    romper respuestas viejas o pruebas existentes.
    """
    if not isinstance(datos, dict):
        return None, None, None
    worktree_id: str | None = None
    sesion: str | None = None
    ruta: str | None = None
    cuerpo = datos.get("result")
    if isinstance(cuerpo, dict):
        espacio = cuerpo.get("worktree")
        if isinstance(espacio, dict):
            valor = espacio.get("id")
            if isinstance(valor, str) and valor:
                worktree_id = valor
            valor = espacio.get("path")
            if isinstance(valor, str) and valor:
                ruta = valor
        lanzamiento = cuerpo.get("launch")
        if isinstance(lanzamiento, dict):
            if worktree_id is None:
                valor = lanzamiento.get("worktreeId")
                if isinstance(valor, str) and valor:
                    worktree_id = valor
            resultado = lanzamiento.get("outcome")
            if isinstance(resultado, dict):
                valor = resultado.get("sessionId")
                if isinstance(valor, str) and valor:
                    sesion = valor
    if sesion is None:
        sesion = _extraer(datos, _CLAVES_SESION)
    return worktree_id, sesion, ruta


def _es_id_raiz(worktree_id: str, carpeta: str) -> bool:
    sufijo = "::" + str(carpeta).rstrip("/")
    return worktree_id.endswith(sufijo)


def _json_de(datos: bytes | str, tipo: str = "salud") -> dict | None:
    """Elige por forma la respuesta de Orca, tolerando avisos alrededor."""
    if isinstance(datos, bytes):
        texto = datos.decode("utf-8", "replace")
    elif isinstance(datos, str):
        texto = datos
    else:
        return None
    despierto = texto.strip()
    if despierto.startswith("{"):
        try:
            entero = json.loads(despierto)
        except (ValueError, RecursionError):
            entero = None
        if isinstance(entero, dict):
            return entero
    valido = _es_salud if tipo == "salud" else _es_lanzamiento
    decodificador = json.JSONDecoder()
    encontrados: list[dict] = []
    cubierto_hasta = -1
    for inicio in _candidatos_json(texto):
        # Dentro de un objeto ya leído no se vuelve a intentar.
        if inicio < cubierto_hasta:
            continue
        try:
            valor, fin = decodificador.raw_decode(texto, inicio)
        except (ValueError, RecursionError):
            continue
        if isinstance(valor, dict):
            cubierto_hasta = fin
            if valido(valor):
                encontrados.append(valor)
    if not encontrados:
        return None
    primero = encontrados[0]
    if all(encontrado == primero for encontrado in encontrados[1:]):
        return primero
    if tipo == "salud":
        return {"ok": False}
    combinado: dict = {_CLAVE_AMBIGUO: True}
    ids: set[str] = set()
    for encontrado in encontrados:
        ids |= _ids_operacion(encontrado)
    # Solo se reintenta si todas las respuestas apuntan a la misma operación.
    if len(ids) == 1:
        combinado[_CLAVES_OPERACION[0]] = ids.pop()
    return combinado


def _codigo_error(datos: dict | None) -> str | None:
    if not isinstance(datos, dict):
        return None
    error = datos.get("error")
    if isinstance(error, dict):
        codigo = error.get("code")
        if isinstance(codigo, str) and codigo:
            return codigo
    return None


def _abierto_dudoso(datos: dict | None) -> bool:
    """Orca pudo abrir el chat aunque no entregue un operationId."""
    if not isinstance(datos, dict):
        return False
    if _codigo_error(datos) == "agent_session_operation_unknown":
        return True
    return _extraer(datos, ("launchOutcome",)) == "unknown"


def _motivo_de_fallo(
    resultado: "_SalidaOrca", datos: dict | None, frases: Frases = ES
) -> str:
    """Motivo armado solo por el puente: código de salida y un código de error acotado."""
    codigo = resultado.returncode
    codigo_error = _codigo_error(datos)
    if codigo_error:
        conocido = frases.motivos.get(codigo_error)
        if conocido is not None:
            return frases.motivo_conocido.format(motivo=conocido, codigo=codigo)
        return frases.motivo_no_reconocido.format(codigo=codigo)
    return frases.sin_motivo.format(codigo=codigo)


LIMITE_SALIDA = 1024 * 1024


@dataclass(frozen=True)
class _SalidaOrca:
    returncode: int
    stdout: bytes
    stderr: bytes
    excedida: bool = False


def _matar_grupo(proceso: subprocess.Popen[bytes]) -> None:
    # start_new_session hace que el pid del líder sea el del grupo; no se usa
    # getpgid porque falla si el líder ya salió y deja vivo al nieto.
    try:
        os.killpg(proceso.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError, OSError):
        try:
            proceso.kill()
        except OSError:
            pass


def _recoger(proceso: subprocess.Popen[bytes]) -> None:
    """Espera acotada tras matar el grupo, sin poder colgarse."""
    for _ in range(2):
        try:
            proceso.wait(timeout=5)
            return
        except subprocess.TimeoutExpired:
            _matar_grupo(proceso)


def _ejecutar(argumentos: list[str], plazo: float) -> _SalidaOrca:
    """Corre el proceso con un tope de salida y sin dejar nietos vivos."""
    proceso = subprocess.Popen(
        argumentos,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        shell=False,
        start_new_session=True,
    )
    assert proceso.stdout is not None and proceso.stderr is not None
    selector = selectors.DefaultSelector()
    selector.register(proceso.stdout, selectors.EVENT_READ)
    selector.register(proceso.stderr, selectors.EVENT_READ)
    salidas: dict[object, bytearray] = {
        proceso.stdout: bytearray(),
        proceso.stderr: bytearray(),
    }
    fin = time.monotonic() + plazo
    excedida = False
    total = 0
    try:
        while selector.get_map():
            restante = fin - time.monotonic()
            if restante <= 0:
                _matar_grupo(proceso)
                _recoger(proceso)
                raise subprocess.TimeoutExpired(argumentos[0], plazo)
            for clave, _evento in selector.select(restante):
                flujo = clave.fileobj
                try:
                    trozo = os.read(flujo.fileno(), 65536)
                except OSError:
                    trozo = b""
                if not trozo:
                    selector.unregister(flujo)
                    continue
                espacio = LIMITE_SALIDA - total
                if len(trozo) > espacio:
                    salidas[flujo].extend(trozo[: max(0, espacio)])
                    excedida = True
                    _matar_grupo(proceso)
                    break
                salidas[flujo].extend(trozo)
                total += len(trozo)
            if excedida:
                break
        # El líder pudo cerrar sus tuberías y seguir vivo: la espera usa lo
        # que queda del plazo y, al vencer, mata el grupo y se recoge.
        restante = fin - time.monotonic()
        if restante <= 0:
            _matar_grupo(proceso)
            _recoger(proceso)
            raise subprocess.TimeoutExpired(argumentos[0], plazo)
        try:
            proceso.wait(timeout=restante)
        except subprocess.TimeoutExpired:
            _matar_grupo(proceso)
            _recoger(proceso)
            raise subprocess.TimeoutExpired(argumentos[0], plazo) from None
    finally:
        selector.close()
        for flujo in (proceso.stdout, proceso.stderr):
            try:
                flujo.close()
            except OSError:
                pass

    codigo = proceso.returncode if proceso.returncode is not None else -1
    return _SalidaOrca(
        returncode=codigo,
        stdout=bytes(salidas[proceso.stdout]),
        stderr=bytes(salidas[proceso.stderr]),
        excedida=excedida,
    )


class SaludOrca:
    """Pregunta a Orca, sin shell y con plazo corto, si puede abrir chats."""

    def __init__(self, config: Config) -> None:
        self.config = config

    def comprobar(self) -> tuple[bool, str]:
        try:
            resultado = _ejecutar(
                [self.config.orca_bin, "status", "--json"],
                self.config.health_timeout,
            )
        except subprocess.TimeoutExpired:
            return False, "Orca no respondió a tiempo al preguntar su estado."
        except OSError as exc:
            return False, f"no se pudo ejecutar Orca ({exc.__class__.__name__})."
        if resultado.excedida:
            return False, "Orca escribió demasiada salida al preguntar su estado."
        datos = _json_de(resultado.stdout, "salud")
        if resultado.returncode != 0 or datos is None:
            if resultado.returncode == 0:
                return False, "Orca no devolvió un estado que se entienda."
            return False, _motivo_de_fallo(resultado, datos)
        cuerpo = datos.get("result")
        runtime = cuerpo.get("runtime") if isinstance(cuerpo, dict) else None
        if datos.get("ok") is not True:
            codigo = _codigo_error(datos)
            conocido = ES.motivos.get(codigo) if codigo else None
            if conocido is not None:
                return False, f"{conocido}."
            if codigo:
                return False, "Orca dijo que no está operativo (código no reconocido)."
            if isinstance(runtime, dict) and runtime.get("reachable") is not True:
                return False, "Orca responde pero su runtime no está alcanzable."
            return False, "Orca dijo que no está operativo."
        if not isinstance(runtime, dict) or runtime.get("reachable") is not True:
            estado = runtime.get("state") if isinstance(runtime, dict) else None
            if estado in ("not_running", "stale_bootstrap"):
                return False, "Orca no está abierto."
            if estado == "graph_not_ready":
                return False, "Orca responde pero su grafo no está listo."
            return False, "Orca responde pero su runtime no está alcanzable."
        return True, ""
