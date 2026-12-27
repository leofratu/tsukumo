"""Cliente de Core del puente: excepciones, pin del certificado y configuración."""

from __future__ import annotations

import base64
from dataclasses import dataclass
import hashlib
import http.client
import json
import math
from pathlib import Path
import re
import ssl
import stat
import sys
try:
    import tomllib
except ModuleNotFoundError:  # Python < 3.11
    sys.stderr.write("El puente necesita Python 3.11 o posterior (falta tomllib).\n")
    raise SystemExit(1)
from urllib.parse import urlsplit


PLAZO_MAXIMO = 86400
CIERRE_ESPERA = 600.0
CIERRE_TIMEOUT = 10.0
_TOKEN_HEX = re.compile(r"^[0-9a-f]{64}$")


class ErrorPuente(Exception):
    """Error de configuración o de protocolo con Core."""


class EstadoSinMigrar(ErrorPuente):
    """Queda la carpeta de estado anterior junto a la nueva: hay que migrar."""


class YaHayPuente(ErrorPuente):
    """Otro puente ya tiene el directorio de estado."""


class ReporteRechazado(ErrorPuente):
    """Core respondió con un código que deja el reporte definitivamente cerrado."""

    def __init__(self, estado: int, motivo: str | None = None) -> None:
        self.estado = estado
        self.motivo = motivo
        super().__init__(f"Core respondió {estado} al reportar")


class ReporteInvalido(ErrorPuente):
    """Core rechazó el reporte por su forma, no porque el encargo esté cerrado."""

    def __init__(self, estado: int = 400) -> None:
        self.estado = estado
        super().__init__(f"Core respondió {estado} porque el reporte no es válido")


class PinIncorrecto(ErrorPuente):
    """El certificado de Core no coincide con el pin: no se manda el token."""


class CoreNoDisponible(ErrorPuente):
    """No hay conexión con Core (por ejemplo, el túnel ssh está caído). Es reintentable."""


class EstadoIlegible(ErrorPuente):
    """Un archivo de estado existe pero no se entiende: no se lanza nada."""


class ColaIlegible(ErrorPuente):
    """La cola existe pero no se pudo leer (E/S): no se entrega ni se pisa."""


class NoSePudoGuardar(ErrorPuente):
    """El reporte no se pudo escribir en la cola (E/S): no quedó guardado."""


class NoExiste(ErrorPuente):
    """Core no conoce ese encargo."""


def _tlv(datos: bytes, inicio: int) -> tuple[int, int, int]:
    if inicio + 2 > len(datos):
        raise ValueError("DER truncado")
    etiqueta = datos[inicio]
    largo = datos[inicio + 1]
    posicion = inicio + 2
    if largo & 0x80:
        cuantos = largo & 0x7F
        if cuantos == 0 or posicion + cuantos > len(datos):
            raise ValueError("DER truncado")
        largo = int.from_bytes(datos[posicion : posicion + cuantos], "big")
        posicion += cuantos
    fin = posicion + largo
    if fin > len(datos):
        raise ValueError("DER truncado")
    return etiqueta, posicion, fin


def spki_pin(certificado_der: bytes) -> str:
    """Pin sha256/base64 del SubjectPublicKeyInfo, igual que imprime Core."""
    etiqueta, inicio, fin = _tlv(certificado_der, 0)
    if etiqueta != 0x30:
        raise ValueError("certificado inválido")
    etiqueta, tbs_inicio, tbs_fin = _tlv(certificado_der, inicio)
    if etiqueta != 0x30:
        raise ValueError("certificado inválido")
    elementos: list[tuple[int, int, int]] = []
    posicion = tbs_inicio
    while posicion < tbs_fin:
        etiqueta, cuerpo, siguiente = _tlv(certificado_der, posicion)
        elementos.append((etiqueta, posicion, siguiente))
        posicion = siguiente
    indice = 1 if elementos and elementos[0][0] == 0xA0 else 0
    if len(elementos) < indice + 6:
        raise ValueError("certificado inválido")
    etiqueta, spki_inicio, spki_fin = elementos[indice + 5]
    if etiqueta != 0x30:
        raise ValueError("certificado inválido")
    spki = certificado_der[spki_inicio:spki_fin]
    digest = hashlib.sha256(spki).digest()
    return "sha256/" + base64.b64encode(digest).decode("ascii")


@dataclass(frozen=True)
class Config:
    core_url: str
    pin: str
    token_file: Path
    worktree: str
    state_dir: Path
    orca_bin: str = "orca"
    agent: str = "claude"
    surface: str = "chat"
    interval: float = 15.0
    launch_timeout: float = 120.0
    health_timeout: float = 5.0
    close_idle: float = CIERRE_ESPERA
    close_timeout: float = CIERRE_TIMEOUT
    config_path: Path | None = None


def _modo_privado(ruta: Path) -> bool:
    try:
        info = ruta.stat()
    except OSError as exc:
        raise ErrorPuente("no se pudo leer el token de Core") from exc
    if not stat.S_ISREG(info.st_mode):
        raise ErrorPuente("el token de Core tiene que ser un archivo regular")
    return (info.st_mode & 0o777) in (0o600, 0o400)


def validar_token(texto: str) -> str:
    """Solo se acepta el valor de 64 hexadecimales; nunca se muestra el valor."""
    valor = texto.strip()
    if not _TOKEN_HEX.match(valor):
        raise ErrorPuente(
            "el token de Core no es válido: tiene que ser el valor de 64 dígitos hexadecimales"
        )
    return valor


def leer_token(ruta: Path) -> str:
    try:
        texto = ruta.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError) as exc:
        raise ErrorPuente("no se pudo leer el token de Core") from exc
    return validar_token(texto)


def _plazo_valido(valor: object) -> bool:
    if isinstance(valor, bool) or not isinstance(valor, (int, float)):
        return False
    if isinstance(valor, int):
        return 0 < valor <= PLAZO_MAXIMO
    return math.isfinite(valor) and 0 < valor <= PLAZO_MAXIMO


def load_config(ruta: Path) -> Config:
    ruta = Path(ruta).expanduser().resolve()
    try:
        raw = tomllib.loads(Path(ruta).read_text(encoding="utf-8"))
    except (OSError, tomllib.TOMLDecodeError, ValueError) as exc:
        raise ErrorPuente("no se pudo leer la configuración del puente") from exc
    core = raw.get("core")
    orca = raw.get("orca")
    puente = raw.get("puente")
    if not isinstance(core, dict) or not isinstance(orca, dict) or not isinstance(puente, dict):
        raise ErrorPuente("faltan las tablas core, orca o puente")
    url = core.get("url")
    pin = core.get("pin")
    token_file = core.get("token_file")
    if not isinstance(url, str) or not isinstance(pin, str) or not isinstance(token_file, str):
        raise ErrorPuente("core necesita url, pin y token_file")
    partes = urlsplit(url)
    if partes.scheme != "https" or not partes.hostname:
        raise ErrorPuente("core.url tiene que ser https")
    if not pin.startswith("sha256/"):
        raise ErrorPuente("core.pin tiene que empezar con sha256/")
    try:
        digest = base64.b64decode(pin[len("sha256/") :], validate=True)
    except Exception as exc:
        raise ErrorPuente("core.pin no es base64 válido") from exc
    if len(digest) != 32:
        raise ErrorPuente("core.pin tiene que ser sha256")
    token = Path(token_file).expanduser()
    if not _modo_privado(token):
        raise ErrorPuente("el token de Core tiene que estar en 0600 o 0400")
    leer_token(token)
    worktree = orca.get("worktree")
    if not isinstance(worktree, str) or not worktree.strip():
        raise ErrorPuente("orca.worktree tiene que ser una carpeta")
    binary = orca.get("binary", "orca")
    agent = orca.get("agent", "claude")
    surface = orca.get("surface", "chat")
    if not isinstance(binary, str) or not isinstance(agent, str) or not isinstance(surface, str):
        raise ErrorPuente("orca.binary, orca.agent y orca.surface tienen que ser texto")
    state_dir = puente.get("state_dir")
    if not isinstance(state_dir, str) or not state_dir.strip():
        raise ErrorPuente("puente.state_dir tiene que ser una carpeta")
    intervalo = puente.get("interval_seconds", 15)
    if not _plazo_valido(intervalo):
        raise ErrorPuente("puente.interval_seconds tiene que ser un plazo positivo y finito")
    timeout = puente.get("launch_timeout_seconds", 120)
    if not _plazo_valido(timeout):
        raise ErrorPuente("puente.launch_timeout_seconds tiene que ser un plazo positivo y finito")
    salud = puente.get("health_timeout_seconds", 5)
    if not _plazo_valido(salud):
        raise ErrorPuente("puente.health_timeout_seconds tiene que ser un plazo positivo y finito")
    cierre = puente.get("close_idle_seconds", CIERRE_ESPERA)
    if not _plazo_valido(cierre):
        raise ErrorPuente("puente.close_idle_seconds tiene que ser un plazo positivo y finito")
    cierre_timeout = puente.get("close_timeout_seconds", CIERRE_TIMEOUT)
    if not _plazo_valido(cierre_timeout):
        raise ErrorPuente("puente.close_timeout_seconds tiene que ser un plazo positivo y finito")
    return Config(
        core_url=url.rstrip("/"),
        pin=pin,
        token_file=token,
        worktree=worktree,
        state_dir=Path(state_dir).expanduser(),
        orca_bin=binary,
        agent=agent,
        surface=surface,
        interval=float(intervalo),
        launch_timeout=float(timeout),
        health_timeout=float(salud),
        close_idle=float(cierre),
        close_timeout=float(cierre_timeout),
        config_path=Path(ruta),
    )


class Cliente:
    """Cliente HTTPS que verifica el pin antes de mandar la cabecera con el token."""

    def __init__(self, config: Config) -> None:
        self.config = config
        self._token = leer_token(config.token_file)
        partes = urlsplit(config.core_url)
        self._host = partes.hostname or ""
        self._puerto = partes.port or 443
        self._base = partes.path.rstrip("/")

    def _conectar(self) -> http.client.HTTPSConnection:
        contexto = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        contexto.check_hostname = False
        contexto.verify_mode = ssl.CERT_NONE
        conexion = http.client.HTTPSConnection(
            self._host, self._puerto, timeout=10, context=contexto
        )
        conexion.connect()
        try:
            der = conexion.sock.getpeercert(binary_form=True) if conexion.sock else None
            if not der or spki_pin(der) != self.config.pin:
                raise PinIncorrecto("el certificado de Core no coincide con el pin")
        except Exception:
            conexion.close()
            raise
        return conexion

    def _pedir(self, metodo: str, ruta: str, cuerpo: dict | None = None) -> tuple[int, bytes]:
        try:
            conexion = self._conectar()
        except PinIncorrecto:
            raise
        except (OSError, ssl.SSLError, http.client.HTTPException) as exc:
            raise CoreNoDisponible("no se pudo conectar con Core") from exc
        try:
            datos = None if cuerpo is None else json.dumps(cuerpo).encode("utf-8")
            cabeceras = {"Authorization": f"Bearer {self._token}"}
            if datos is not None:
                cabeceras["Content-Type"] = "application/json"
            conexion.request(metodo, self._base + ruta, body=datos, headers=cabeceras)
            respuesta = conexion.getresponse()
            return respuesta.status, respuesta.read()
        except (OSError, ssl.SSLError, http.client.HTTPException) as exc:
            raise CoreNoDisponible("se cortó la conexión con Core") from exc
        finally:
            conexion.close()

    def tomar(self) -> dict | None:
        estado, cuerpo = self._pedir("POST", "/v1/puente/tomar")
        if estado == 204:
            return None
        if estado != 200:
            raise ErrorPuente(f"Core respondió {estado} al tomar")
        try:
            datos = json.loads(cuerpo.decode("utf-8"))
        except ValueError as exc:  # JSON, UTF-8 o un número desmesurado
            raise ErrorPuente("Core devolvió un encargo ilegible") from exc
        if not _encargo_valido(datos):
            raise ErrorPuente("Core devolvió un encargo ilegible")
        return datos

    def estado(self, encargo_id: str) -> dict:
        estado_http, respuesta = self._pedir(
            "GET", f"/v1/puente/encargos/{encargo_id}"
        )
        if estado_http == 404:
            if _error_de(respuesta) == "encargo_not_found":
                raise NoExiste("Core no conoce ese encargo")
            raise CoreNoDisponible("Core no tiene la ruta de consulta")
        if estado_http == 401:
            raise CoreNoDisponible("Core rechazó la credencial del puente (401)")
        if estado_http != 200:
            raise ErrorPuente(f"Core respondió {estado_http} al consultar")
        try:
            datos = json.loads(respuesta.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise ErrorPuente("Core devolvió un estado ilegible") from exc
        if not isinstance(datos, dict) or not isinstance(datos.get("estado"), str) or not isinstance(datos.get("intento"), int):
            raise ErrorPuente("Core devolvió un estado ilegible")
        return datos

    def reportar(
        self,
        encargo_id: str,
        estado: str,
        *,
        resumen: str = "",
        intento: int,
        orca_session_id: str | None = None,
        reportante: str = "puente",
        dudoso: bool = False,
    ) -> dict | None:
        cuerpo: dict[str, object] = {
            "estado": estado,
            "resumen": resumen,
            "intento": intento,
            "reportante": reportante,
            "dudoso": bool(dudoso),
        }
        if orca_session_id is not None:
            cuerpo["orca_session_id"] = orca_session_id
        estado_http, respuesta = self._pedir(
            "POST", f"/v1/puente/encargos/{encargo_id}", cuerpo
        )
        if estado_http == 400:
            raise ReporteInvalido(estado_http)
        if estado_http == 404:
            # Solo este cuerpo es definitivo. Con encargos apagados, o con
            # una Core vieja que no conoce la ruta, el 404 no dice que el
            # encargo no exista: se trata como Core no disponible.
            if _error_de(respuesta) == "encargo_not_found":
                raise ReporteRechazado(estado_http, "encargo_not_found")
            raise CoreNoDisponible("Core respondió 404 sin encargo_not_found")
        if estado_http == 409:
            raise ReporteRechazado(estado_http, _error_de(respuesta) or "conflict")
        if estado_http == 401:
            raise CoreNoDisponible("Core rechazó la credencial del puente (401)")
        if estado_http != 200:
            raise ErrorPuente(f"Core respondió {estado_http} al reportar")
        try:
            devuelto = json.loads(respuesta.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError):
            return None
        return devuelto if isinstance(devuelto, dict) else None


def _encargo_valido(datos: object) -> bool:
    """El id llega sin comillas a los comandos del agente: solo el formato de Core."""
    # estado importa este módulo: arriba sería un import circular.
    from estado import id_valido

    if not isinstance(datos, dict):
        return False
    intento = datos.get("intento")
    texto = datos.get("texto")
    return (
        id_valido(datos.get("id"))
        and type(intento) is int
        and intento >= 1
        and isinstance(texto, str)
    )


def _error_de(respuesta: bytes) -> str | None:
    try:
        datos = json.loads(respuesta.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return None
    if not isinstance(datos, dict):
        return None
    error = datos.get("error")
    return error if isinstance(error, str) else None
