#!/usr/bin/env python3
"""Puente del Mac: recoge encargos de Core y abre un chat de Orca que los trabaja.

Solo usa la biblioteca estándar. El token de Core nunca va en argumentos, entorno ni logs.
"""

from __future__ import annotations

import argparse
import json
import logging
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import time

from cierre import Cierre
from core_cliente import (
    Cliente,
    ColaIlegible,
    Config,
    CoreNoDisponible,
    ErrorPuente,
    EstadoIlegible,
    EstadoSinMigrar,
    load_config,
    ReporteInvalido,
    ReporteRechazado,
    YaHayPuente,
)
from orca_cli import (
    _abierto_dudoso,
    _CLAVE_AMBIGUO,
    _CLAVES_OPERACION,
    _CLAVES_SESION,
    _codigo_error,
    _ejecutar,
    _extraer,
    _extraer_lanzamiento,
    _ids_operacion,
    _json_de,
    _motivo_de_fallo,
    _SalidaOrca,
    SaludOrca,
)
from frases import ES, Frases, IDIOMAS
from estado import (
    _apartar_ilegible,
    _candado_corto,
    _escribir_json,
    _preparar_estado,
    archivar_rechazado,
    bloquear_estado,
    encolar_reporte,  # noqa: F401  (lo usa encargo_cli.py)
    fijar_intento_espacio,
    fijar_sesion_espacio,
    id_valido,
    leer_espacios,
    leer_reportes,
    quitar_reportes,
)

log = logging.getLogger("puente")

BRIEF = Path(__file__).with_name("brief.md")
HISTORIAL = "abiertos.json"
HISTORIAL_MAX = 200
HISTORIAL_DIAS = 30


def _plantilla(idioma: str) -> Path:
    return BRIEF if idioma == "es" else BRIEF.with_name(f"brief.{idioma}.md")


def _idioma(codigo: object) -> str:
    """El idioma pedido, o `es` si no tiene frases o plantilla."""
    if codigo is None or codigo == "es":
        return "es"
    if isinstance(codigo, str) and codigo in IDIOMAS:
        try:
            _plantilla(codigo).read_text(encoding="utf-8")
            return codigo
        except FileNotFoundError:
            pass
        except (OSError, UnicodeError) as exc:
            log.warning(
                "la plantilla del idioma %r no se puede leer (%s); se usa es",
                codigo,
                exc.__class__.__name__,
            )
            return "es"
    log.warning("no hay textos para el idioma %r; se usa es", codigo)
    return "es"


def _frases(datos: dict) -> Frases:
    return IDIOMAS.get(datos.get("idioma"), ES)


class Puente:
    def __init__(
        self,
        config: Config,
        cliente: Cliente | None = None,
        salud: SaludOrca | None = None,
        *,
        clock=time.time,
        monotonic=time.monotonic,
    ) -> None:
        self.config = config
        self.cliente = cliente if cliente is not None else Cliente(config)
        self.salud = salud if salud is not None else SaludOrca(config)
        self._salud_ok: bool | None = None
        self._fallo_retenido = False
        self.cierre = Cierre(config, self.cliente, clock=clock, monotonic=monotonic)
        try:
            _preparar_estado(self.config.state_dir)
        except OSError as exc:
            raise ErrorPuente(
                f"no se pudo crear el directorio de estado {self.config.state_dir}: {exc}"
            ) from exc
        self.state_file = self.config.state_dir / "lanzamiento.json"
        self.intentos_file = self.config.state_dir / "intentos.json"

    def _escribir(self, ruta: Path, datos: dict) -> None:
        _escribir_json(ruta, datos)

    def _leer(self, ruta: Path) -> dict | None:
        """Para archivos auxiliares: ausente o ilegible se tratan como vacío."""
        try:
            datos = json.loads(ruta.read_text(encoding="utf-8"))
        except (OSError, UnicodeDecodeError, json.JSONDecodeError):
            return None
        return datos if isinstance(datos, dict) else None

    def _leer_estricto(self, ruta: Path) -> dict | None:
        """Para el estado: ausente es None; existente e ilegible es un error."""
        if not ruta.exists():
            return None
        try:
            datos = json.loads(ruta.read_text(encoding="utf-8"))
        except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise EstadoIlegible(f"no se entiende {ruta.name}") from exc
        if not isinstance(datos, dict):
            raise EstadoIlegible(f"no se entiende {ruta.name}")
        return datos

    @property
    def historial_file(self) -> Path:
        return self.config.state_dir / HISTORIAL

    def _podar_abiertos(self, datos: dict, pendiente_id: str | None) -> dict:
        ahora = time.time()
        conservados = {}
        for encargo_id, registro in datos.items():
            if not isinstance(encargo_id, str) or not isinstance(registro, dict):
                continue
            cuando = registro.get("cuando")
            if not isinstance(cuando, (int, float)):
                continue
            if encargo_id == pendiente_id or ahora - cuando <= HISTORIAL_DIAS * 86400:
                conservados[encargo_id] = registro
        if len(conservados) > HISTORIAL_MAX:
            ordenados = sorted(
                conservados.items(), key=lambda par: par[1].get("cuando", 0), reverse=True
            )[:HISTORIAL_MAX]
            conservados = dict(ordenados)
            if pendiente_id and pendiente_id not in conservados and pendiente_id in datos:
                conservados[pendiente_id] = datos[pendiente_id]
        return conservados

    def _abiertos(self) -> dict:
        pendiente = self._leer_estricto(self.state_file) or {}
        pendiente_id = pendiente.get("encargo_id")
        if not isinstance(pendiente_id, str):
            pendiente_id = None
        original = self._leer_estricto(self.historial_file) or {}
        conservados = self._podar_abiertos(original, pendiente_id)
        if conservados != original:
            self._guardar_abiertos(conservados)
        return conservados

    def _guardar_abiertos(self, datos: dict) -> None:
        self._escribir(self.historial_file, datos)

    def _recordar_abierto(
        self, encargo_id: str, estado: str, intento: int, sesion: str | None
    ) -> None:
        datos = self._abiertos()
        datos[encargo_id] = {
            "estado": estado,
            "intento": intento,
            "orca_session_id": sesion,
            "cuando": time.time(),
        }
        self._guardar_abiertos(datos)

    def _olvidar(self, encargo_id: str) -> None:
        datos = self._abiertos()
        if encargo_id in datos:
            del datos[encargo_id]
            self._guardar_abiertos(datos)

    def _intentos_para_anotar(self) -> dict | None:
        """Aparta un intentos.json ilegible. None: no se pudo y no hay que pisarlo."""
        try:
            return self._leer_estricto(self.intentos_file) or {}
        except EstadoIlegible:
            try:
                _apartar_ilegible(self.intentos_file)
            except OSError as exc:
                log.warning(
                    "no se pudo apartar %s; queda como está: %s", self.intentos_file.name, exc
                )
                return None
        return {}

    def _recordar_intento(self, encargo_id: str, intento: int) -> None:
        datos = self._intentos_para_anotar()
        if datos is None:
            return
        ahora = time.time()
        # El formato anterior guardaba solo el número: la fecha corre desde ahora.
        for clave, valor in datos.items():
            if isinstance(valor, int):
                datos[clave] = {"intento": valor, "cuando": ahora}
        datos[encargo_id] = {"intento": intento, "cuando": ahora}
        self._escribir(self.intentos_file, self._podar_abiertos(datos, encargo_id))

    def intento_de(self, encargo_id: str) -> int | None:
        datos = self._leer(self.intentos_file) or {}
        valor = datos.get(encargo_id)
        if isinstance(valor, dict):
            valor = valor.get("intento")
        return valor if isinstance(valor, int) else None

    def _pendiente(self) -> dict | None:
        pendiente = self._leer_estricto(self.state_file)
        if not pendiente:
            return None
        encargo_id = pendiente.get("encargo_id")
        intento = pendiente.get("intento")
        if not id_valido(encargo_id) or not isinstance(intento, int):
            raise EstadoIlegible("el lanzamiento pendiente no tiene un id válido o intento")
        return pendiente

    def recuperar(self) -> bool:
        """Concilia el pendiente en cada vuelta. False: la vuelta se corta aquí.

        Si Core no aceptó un fallo o un «trabajando» y todavía puede aceptarlo,
        deja seguir la vuelta pero marca ``_fallo_retenido`` para no tomar otro
        encargo.
        """
        self._fallo_retenido = False
        try:
            pendiente = self._pendiente()
            if pendiente is None:
                return True
            fase = pendiente.get("phase")
            encargo_id = pendiente["encargo_id"]
            intento = pendiente["intento"]
            frases = _frases({"idioma": _idioma(pendiente.get("idioma"))})
            self._recordar_intento(encargo_id, intento)
            if fase == "lanzando":
                registro = self._abiertos().get(encargo_id)
                if (
                    isinstance(registro, dict)
                    and registro.get("estado") == "abierto"
                    and registro.get("intento") == intento
                ):
                    # El chat abrió y el puente murió antes de anotar "reportando".
                    fase = "reportando"
                    pendiente = {
                        "phase": fase,
                        "encargo_id": encargo_id,
                        "intento": intento,
                        "orca_session_id": registro.get("orca_session_id"),
                    }
                    self._escribir(self.state_file, pendiente)
            if fase == "reportando":
                sesion = pendiente.get("orca_session_id")
                try:
                    log.warning("encargo %s quedó sin reportar; se reintenta", encargo_id)
                    self.cliente.reportar(
                        encargo_id,
                        "trabajando",
                        intento=intento,
                        orca_session_id=sesion if isinstance(sesion, str) else None,
                    )
                except CoreNoDisponible as exc:
                    log.warning("Core no está disponible; se reintenta: %s", exc)
                    return False
                except ReporteRechazado as exc:
                    log.warning(
                        "Core ya no acepta el reporte pendiente (%s): %s", exc.motivo, exc
                    )
                except ReporteInvalido as exc:
                    log.warning("no se pudo reportar el encargo pendiente: %s", exc)
                except ErrorPuente as exc:
                    self._fallo_retenido = True
                    log.warning(
                        "Core no aceptó el reporte pendiente del encargo %s; se conserva"
                        " y mientras tanto no se toman encargos nuevos: %s",
                        encargo_id,
                        exc,
                    )
                    return True
                self._borrar_estado()
                try:
                    self._recordar_abierto(
                        encargo_id, "abierto", intento, sesion if isinstance(sesion, str) else None
                    )
                except EstadoIlegible as exc:
                    log.error("no se pudo recordar el encargo abierto: %s", exc)
                    return False
                return True
            if fase == "fallando":
                resumen = pendiente.get("resumen")
                if not isinstance(resumen, str):
                    resumen = frases.no_pude_abrir
                dudoso = pendiente.get("dudoso")
                log.warning("encargo %s quedó sin reportar su fallo; se reintenta", encargo_id)
                return self._reintentar_fallo(
                    encargo_id, intento, resumen, dudoso if isinstance(dudoso, bool) else True
                )
            if fase != "lanzando":
                raise EstadoIlegible("el lanzamiento pendiente tiene una fase desconocida")
            try:
                self._recordar_abierto(encargo_id, "pudo", intento, None)
            except EstadoIlegible as exc:
                log.error("no se pudo recordar que pudo abrirse: %s", exc)
                return False
            log.warning("encargo %s quedó a medias; se reporta fallido", encargo_id)
            return self._reintentar_fallo(
                encargo_id,
                intento,
                frases.sin_saber_tras_reiniciar,
                True,
            )
        except EstadoIlegible as exc:
            log.error(
                "hay un archivo de estado ilegible (%s); no tomo trabajo ni lanzo nada", exc
            )
            return False

    def _reintentar_fallo(
        self, encargo_id: str, intento: int, resumen: str, dudoso: bool
    ) -> bool:
        """Reenvía un fallo pendiente y lo suelta si Core ya respondió en firme.

        False: la vuelta se corta aquí.
        """
        try:
            self.cliente.reportar(
                encargo_id, "fallido", resumen=resumen, intento=intento, dudoso=dudoso
            )
        except CoreNoDisponible as exc:
            log.warning("Core no está disponible; se reintenta: %s", exc)
            return False
        except ReporteRechazado as exc:
            log.warning(
                "Core ya no acepta el fallo pendiente del encargo %s (%s)",
                encargo_id,
                exc.motivo,
            )
            self._borrar_estado()
            return True
        except ReporteInvalido as exc:
            log.warning(
                "Core respondió %s al fallo pendiente del encargo %s; no lo aceptará"
                " nunca y se suelta",
                exc.estado,
                encargo_id,
            )
            self._borrar_estado()
            return True
        except ErrorPuente as exc:
            self._fallo_retenido = True
            log.warning(
                "Core no aceptó el fallo pendiente del encargo %s; se conserva y"
                " mientras tanto no se toman encargos nuevos: %s",
                encargo_id,
                exc,
            )
            return True
        self._borrar_estado()
        try:
            self._olvidar(encargo_id)
        except EstadoIlegible as exc:
            log.error("no se pudo limpiar el historial: %s", exc)
            return False
        return True

    def _borrar_estado(self) -> None:
        try:
            self.state_file.unlink()
        except OSError:
            pass

    def _brief(self, encargo: dict) -> str:
        plantilla = _plantilla(encargo.get("idioma", "es")).read_text(encoding="utf-8")
        frases = _frases(encargo)
        texto = str(encargo.get("texto", ""))
        nonce = secrets.token_hex(8)
        pedido = (
            f"{frases.pedido_inicio.format(nonce=nonce)}\n"
            f"{texto}\n"
            f"{frases.pedido_fin.format(nonce=nonce)}"
        )
        comando = (
            f"{shlex.quote(sys.executable)} "
            f"{shlex.quote(str(Path(__file__).resolve().with_name('encargo_cli.py')))}"
        )
        argumento_config = ""
        if self.config.config_path is not None:
            argumento_config = f"--config {shlex.quote(str(self.config.config_path))}"
        reemplazos = {
            "{{ID}}": str(encargo.get("id", "")),
            "{{INTENTO}}": str(encargo.get("intento", 0)),
            "{{PEDIDO}}": pedido,
            "{{COMANDO}}": comando,
            "{{CONFIG_ARG}}": argumento_config,
        }
        patron = re.compile("|".join(re.escape(marca) for marca in reemplazos))
        return patron.sub(lambda encontrado: reemplazos[encontrado.group(0)], plantilla)

    def _argumentos(self, encargo: dict) -> list[str]:
        prompt = self._brief(encargo)
        return [
            self.config.orca_bin,
            "worktree",
            "create",
            "--repo",
            f"path:{self.config.worktree}",
            "--name",
            f"encargo-{encargo.get('id', '')}",
            "--no-parent",
            "--setup",
            "skip",
            "--agent",
            self.config.agent,
            "--surface",
            self.config.surface,
            "--prompt",
            prompt,
            "--json",
        ]

    def _correr(self, argumentos: list[str]) -> _SalidaOrca:
        return _ejecutar(argumentos, self.config.launch_timeout)

    def _reportar_y_soltar(
        self, encargo_id: str, intento: int, resumen: str, dudoso: bool, *, olvidar: bool
    ) -> None:
        """Anota el fallo antes de mandarlo; solo un 200 lo suelta."""
        self._escribir(
            self.state_file,
            {
                "phase": "fallando",
                "encargo_id": encargo_id,
                "intento": intento,
                "resumen": resumen,
                "dudoso": dudoso,
            },
        )
        try:
            self.cliente.reportar(
                encargo_id, "fallido", resumen=resumen, intento=intento, dudoso=dudoso
            )
        except CoreNoDisponible as exc:
            log.warning(
                "el fallo del encargo %s no se pudo entregar; queda pendiente: %s",
                encargo_id,
                exc,
            )
            return
        except ErrorPuente as exc:
            log.warning(
                "Core no aceptó el fallo del encargo %s; se conserva la constancia: %s",
                encargo_id,
                exc,
            )
            return
        self._borrar_estado()
        if not olvidar:
            return
        try:
            self._olvidar(encargo_id)
        except EstadoIlegible as exc:
            log.error("no se pudo limpiar el historial del encargo %s: %s", encargo_id, exc)

    def _fallar(self, encargo: dict, motivo: str, *, abierto: bool) -> None:
        resumen = _frases(encargo).no_pude_abrir_por.format(motivo=motivo)[:500]
        if abierto:
            try:
                self._recordar_abierto(encargo["id"], "pudo", encargo["intento"], None)
            except EstadoIlegible as exc:
                log.error("no se pudo recordar el fallo del encargo %s: %s", encargo["id"], exc)
                return
        self._reportar_y_soltar(
            encargo["id"], encargo["intento"], resumen, abierto, olvidar=True
        )

    def _lanzar(self, encargo: dict) -> bool:
        self._recordar_intento(encargo["id"], encargo["intento"])
        frases = _frases(encargo)
        # Antes de anotar "lanzando": si esto falla, Orca no se llamó y no hay duda.
        try:
            argumentos = self._argumentos(encargo)
        except (OSError, UnicodeError) as exc:
            log.warning(
                "no se pudo preparar el lanzamiento del encargo %s (%s)",
                encargo["id"],
                exc.__class__.__name__,
            )
            self._fallar(encargo, frases.sin_plantilla, abierto=False)
            return False
        self._escribir(
            self.state_file,
            {
                "phase": "lanzando",
                "encargo_id": encargo["id"],
                "intento": encargo["intento"],
                "started": time.time(),
                **({"idioma": encargo["idioma"]} if encargo.get("idioma", "es") != "es" else {}),
            },
        )
        reenvio = False
        while True:
            try:
                resultado = self._correr(argumentos)
            except subprocess.TimeoutExpired:
                log.warning(
                    "el lanzamiento del encargo %s venció el plazo sin código de salida",
                    encargo["id"],
                )
                self._fallar(
                    encargo,
                    frases.plazo_vencido,
                    abierto=True,
                )
                return False
            except OSError as exc:
                log.warning(
                    "el lanzamiento del encargo %s no pudo ejecutarse (%s), sin código de salida",
                    encargo["id"],
                    exc.__class__.__name__,
                )
                self._fallar(
                    encargo,
                    frases.no_ejecuto.format(error=exc.__class__.__name__),
                    abierto=reenvio,
                )
                return False
            if resultado.excedida:
                log.warning(
                    "el lanzamiento del encargo %s escribió demasiada salida y se detuvo",
                    encargo["id"],
                )
                self._fallar(
                    encargo,
                    frases.salida_excesiva,
                    abierto=True,
                )
                return False
            datos = _json_de(resultado.stdout, "lanzamiento")
            worktree_id, sesion_respuesta, ruta_respuesta = _extraer_lanzamiento(datos)
            if worktree_id is not None:
                self.cierre.anotar_espacio(
                    encargo["id"],
                    encargo["intento"],
                    worktree_id,
                    sesion_respuesta,
                    ruta_respuesta,
                )
            if datos is not None and datos.get(_CLAVE_AMBIGUO):
                operacion = _extraer(datos, _CLAVES_OPERACION)
                if operacion and not reenvio:
                    reenvio = True
                    log.warning(
                        "se reenvía el lanzamiento ambiguo del encargo %s con --retry-launch",
                        encargo["id"],
                    )
                    argumentos = argumentos + ["--retry-launch", operacion]
                    continue
                motivo = frases.respuestas_discordes
                log.warning(
                    "el lanzamiento del encargo %s falló con código de salida %s: %s",
                    encargo["id"],
                    resultado.returncode,
                    motivo,
                )
                self._fallar(encargo, motivo, abierto=True)
                return False
            if resultado.returncode == 0 and not (isinstance(datos, dict) and datos.get("ok") is False):
                if datos is None:
                    motivo = frases.respuesta_ilegible
                    log.warning(
                        "el lanzamiento del encargo %s falló con código de salida %s: %s",
                        encargo["id"],
                        resultado.returncode,
                        motivo,
                    )
                    self._fallar(encargo, motivo, abierto=True)
                    return False
                sesion = sesion_respuesta
                if worktree_id is None and sesion is not None:
                    try:
                        fijar_sesion_espacio(self.config.state_dir, encargo["id"], sesion)
                    except (EstadoIlegible, OSError):
                        pass
                try:
                    self._recordar_abierto(encargo["id"], "abierto", encargo["intento"], sesion)
                except EstadoIlegible as exc:
                    log.error("no se pudo recordar el chat del encargo %s: %s", encargo["id"], exc)
                    return False
                self._escribir(
                    self.state_file,
                    {
                        "phase": "reportando",
                        "encargo_id": encargo["id"],
                        "intento": encargo["intento"],
                        "orca_session_id": sesion,
                    },
                )
                try:
                    self.cliente.reportar(
                        encargo["id"],
                        "trabajando",
                        intento=encargo["intento"],
                        orca_session_id=sesion,
                    )
                except CoreNoDisponible as exc:
                    # El chat ya abrió: se guarda y se reintenta cuando vuelva el túnel.
                    log.warning(
                        "el encargo %s abrió pero Core no está disponible; se reintenta: %s",
                        encargo["id"],
                        exc,
                    )
                    return False
                except (ReporteRechazado, ReporteInvalido) as exc:
                    log.warning(
                        "no se pudo reportar trabajando el encargo %s: %s", encargo["id"], exc
                    )
                    self._borrar_estado()
                    return False
                except ErrorPuente as exc:
                    log.warning(
                        "Core no aceptó el trabajando del encargo %s; se reintenta: %s",
                        encargo["id"],
                        exc,
                    )
                    return False
                self._borrar_estado()
                return True
            ids = _ids_operacion(datos) if datos else set()
            sesion = _extraer(datos, _CLAVES_SESION) if datos else None
            if len(ids) == 1 and sesion is None and not reenvio:
                reenvio = True
                operacion = next(iter(ids))
                log.warning("se reenvía el lanzamiento del encargo %s con --retry-launch", encargo["id"])
                argumentos = argumentos + ["--retry-launch", operacion]
                continue
            motivo = _motivo_de_fallo(resultado, datos, frases)
            if _codigo_error(datos) == "selector_not_found":
                log.warning(
                    "la carpeta configurada %s no es la raíz registrada en Orca; "
                    "el encargo %s se reporta fallido para no perderlo",
                    self.config.worktree,
                    encargo["id"],
                )
            log.warning(
                "el lanzamiento del encargo %s falló con código de salida %s: %s",
                encargo["id"],
                resultado.returncode,
                motivo,
            )
            self._fallar(
                encargo,
                motivo,
                abierto=(
                    bool(ids)
                    or reenvio
                    or resultado.returncode < 0
                    or sesion is not None
                    or _abierto_dudoso(datos)
                ),
            )
            return False

    def _reentregado(self, encargo: dict) -> bool:
        try:
            abiertos = self._abiertos()
        except EstadoIlegible as exc:
            log.error("el historial de chats abiertos está ilegible; no lanzo: %s", exc)
            return True
        registro = abiertos.get(encargo["id"])
        intento_nuevo = encargo["intento"]
        if not isinstance(registro, dict):
            if intento_nuevo <= 1:
                return False
            resumen = _frases(encargo).sin_constancia
            self._recordar_intento(encargo["id"], intento_nuevo)
            self._reportar_y_soltar(
                encargo["id"], intento_nuevo, resumen, True, olvidar=False
            )
            return True
        if registro.get("estado") == "abierto":
            sesion = registro.get("orca_session_id")
            self._recordar_intento(encargo["id"], intento_nuevo)
            try:
                fijar_intento_espacio(
                    self.config.state_dir,
                    encargo["id"],
                    intento_nuevo,
                    sesion if isinstance(sesion, str) else None,
                )
            except (EstadoIlegible, OSError) as exc:
                log.warning(
                    "no se pudo pasar al intento nuevo el espacio del encargo %s: %s",
                    encargo["id"],
                    exc,
                )
            # En disco antes de reportar: si el puente muere, se reenvía.
            self._escribir(
                self.state_file,
                {
                    "phase": "reportando",
                    "encargo_id": encargo["id"],
                    "intento": intento_nuevo,
                    "orca_session_id": sesion if isinstance(sesion, str) else None,
                },
            )
            try:
                self.cliente.reportar(
                    encargo["id"],
                    "trabajando",
                    intento=intento_nuevo,
                    orca_session_id=sesion if isinstance(sesion, str) else None,
                )
            except CoreNoDisponible as exc:
                log.warning("Core no está disponible para el reentregado: %s", exc)
                return True
            except (ReporteRechazado, ReporteInvalido) as exc:
                # El chat sigue abierto: se anota igual el intento nuevo.
                log.warning("no se pudo reportar el reentregado %s: %s", encargo["id"], exc)
            except ErrorPuente as exc:
                log.warning(
                    "Core no aceptó el trabajando del reentregado %s; se reintenta: %s",
                    encargo["id"],
                    exc,
                )
                return True
            else:
                log.warning(
                    "el encargo %s ya tenía un chat abierto; se reporta trabajando sin abrir otro",
                    encargo["id"],
                )
            try:
                self._recordar_abierto(
                    encargo["id"],
                    "abierto",
                    intento_nuevo,
                    sesion if isinstance(sesion, str) else None,
                )
            except EstadoIlegible as exc:
                log.error("no se pudo actualizar el historial: %s", exc)
            self._borrar_estado()
            return True
        resumen = _frases(encargo).intento_anterior_dudoso
        self._recordar_intento(encargo["id"], intento_nuevo)
        self._reportar_y_soltar(encargo["id"], intento_nuevo, resumen, True, olvidar=True)
        return True

    def _leer_pendientes(self) -> list[dict]:
        """Lee la cola bajo el candado corto; soltarlo antes de la red."""
        try:
            fd = _candado_corto(self.config.state_dir)
        except OSError as exc:
            raise ColaIlegible(f"no se pudo abrir la cola: {exc}") from exc
        try:
            return leer_reportes(self.config.state_dir)
        finally:
            try:
                os.close(fd)
            except OSError:
                pass

    def _archivar_rechazado(self, item: dict, codigo: int, encargo_id: str) -> None:
        try:
            archivar_rechazado(self.config.state_dir, item, codigo)
        except (OSError, EstadoIlegible) as exc:
            log.warning(
                "no se pudo archivar el reporte rechazado del encargo %s: %s",
                encargo_id,
                exc,
            )

    def _decidir_por_abiertos(
        self,
        encargo_id: str,
        estado: dict,
        viejo: int,
        vigente: int,
        *,
        hay_espacio: bool,
    ) -> tuple[int | None, bool]:
        try:
            abiertos = self._abiertos()
        except EstadoIlegible:
            return None, False
        registro = abiertos.get(encargo_id)
        if (
            isinstance(registro, dict)
            and registro.get("estado") == "abierto"
            and vigente > viejo
        ):
            if estado.get("estado") in ("tomado", "en_espera"):
                return None, False
            return vigente, True
        if not hay_espacio:
            if estado.get("estado") in ("listo", "fallido", "cancelado"):
                return None, True
            return None, False
        return None, True

    def _intento_mismo_chat(
        self, encargo_id: str, viejo: int
    ) -> tuple[int | None, bool]:
        """(intento vigente, seguro) si un reporte viejo es del chat reentregado.

        Seguro es False cuando no se pudo confirmar; entonces el reporte no se
        descarta y se reintenta en otra vuelta.
        """
        try:
            estado = self.cliente.estado(encargo_id)
        except (ErrorPuente, OSError, ValueError):
            return None, False
        if not isinstance(estado, dict):
            return None, False
        vigente = estado.get("intento")
        if isinstance(vigente, bool) or not isinstance(vigente, int):
            return None, False
        try:
            espacios = leer_espacios(self.config.state_dir)
        except (EstadoIlegible, ColaIlegible, OSError):
            return None, False
        registros = espacios.get(encargo_id, [])
        if any(r.get("intento") == viejo for r in registros):
            if estado.get("estado") in ("tomado", "en_espera"):
                return None, False
            return self._decidir_por_abiertos(
                encargo_id, estado, viejo, vigente, hay_espacio=True
            )
        if vigente > viejo and any(r.get("intento") == vigente for r in registros):
            return vigente, True
        return self._decidir_por_abiertos(
            encargo_id, estado, viejo, vigente, hay_espacio=bool(registros)
        )

    def _entregar_reporte(
        self, item: dict, intento: int
    ) -> tuple[str, ErrorPuente | None]:
        encargo_id = item["id"]
        try:
            self.cliente.reportar(
                encargo_id,
                item["estado"],
                resumen=item.get("resumen", ""),
                intento=intento,
                reportante="chat",
                dudoso=bool(item.get("dudoso", False)),
            )
        except ReporteRechazado as exc:
            if exc.motivo == "intento_anterior":
                return "intento_anterior", exc
            log.warning(
                "se descarta un reporte pendiente del encargo %s: Core respondió %s (%s)",
                encargo_id,
                exc.estado,
                exc.motivo,
            )
            self._archivar_rechazado(item, exc.estado, encargo_id)
            return "entregado", exc
        except ReporteInvalido as exc:
            log.warning(
                "se aparta un reporte pendiente inválido del encargo %s: Core respondió %s",
                encargo_id,
                exc.estado,
            )
            self._archivar_rechazado(item, exc.estado, encargo_id)
            return "entregado", exc
        except CoreNoDisponible as exc:
            log.warning("no se pudo entregar un reporte pendiente: %s", exc)
            return "parar", exc
        except ErrorPuente as exc:
            log.warning(
                "Core no aceptó un reporte pendiente del encargo %s; se conserva: %s",
                encargo_id,
                exc,
            )
            return "bloquear", exc
        return "entregado", None

    def _entregar_pendientes(self) -> None:
        try:
            pendientes = self._leer_pendientes()
        except ColaIlegible as exc:
            log.error(
                "no se pudo leer la cola de reportes; no entrego ni la toco: %s", exc
            )
            return
        if not pendientes:
            return
        entregados: list[dict] = []
        bloqueados: set[str] = set()
        for item in pendientes:
            encargo_id = item["id"]
            if not id_valido(encargo_id):
                log.warning("se aparta un reporte pendiente con id inválido")
                self._archivar_rechazado(item, 0, encargo_id)
                entregados.append(item)
                continue
            if encargo_id in bloqueados:
                continue
            resultado, rechazo = self._entregar_reporte(item, item["intento"])
            if resultado == "intento_anterior":
                vigente, seguro = self._intento_mismo_chat(
                    encargo_id, item["intento"]
                )
                if vigente is not None:
                    resultado, rechazo = self._entregar_reporte(item, vigente)
                elif seguro:
                    resultado = "descartar"
                else:
                    bloqueados.add(encargo_id)
                    continue
            if resultado == "intento_anterior":
                log.warning(
                    "Core sigue rechazando por intento_anterior el reporte del encargo %s; se conserva y se reintenta",
                    encargo_id,
                )
                bloqueados.add(encargo_id)
                continue
            if resultado == "entregado":
                entregados.append(item)
                continue
            if resultado == "bloquear":
                bloqueados.add(encargo_id)
                continue
            if resultado == "parar":
                break
            log.warning(
                "se descarta un reporte pendiente del encargo %s: Core respondió %s (%s)",
                encargo_id,
                rechazo.estado if isinstance(rechazo, ReporteRechazado) else None,
                rechazo.motivo if isinstance(rechazo, ReporteRechazado) else None,
            )
            if isinstance(rechazo, ReporteRechazado):
                self._archivar_rechazado(item, rechazo.estado, encargo_id)
            entregados.append(item)
        if entregados:
            self.cierre.olvidar_estados_core()
        try:
            quitar_reportes(self.config.state_dir, entregados)
        except ColaIlegible as exc:
            log.error(
                "no se pudo releer la cola para quitar los entregados; no la toco: %s",
                exc,
            )
        except OSError as exc:
            log.error(
                "no se pudo guardar la cola al quitar los entregados; se conserva: %s",
                exc,
            )

    def _orca_responde(self) -> bool:
        ok, motivo = self.salud.comprobar()
        if ok:
            if self._salud_ok is False:
                log.info("Orca volvió a responder; el puente reanuda la toma de encargos")
            self._salud_ok = True
            return True
        if self._salud_ok is not False:
            log.warning(
                "Orca no responde; no se toman encargos y siguen en espera en Core: %s",
                motivo,
            )
        self._salud_ok = False
        return False

    def una_vez(self) -> bool:
        if not self.recuperar():
            return False
        try:
            self._abiertos()
        except EstadoIlegible as exc:
            log.error(
                "el historial de chats abiertos está ilegible (%s); no tomo trabajo", exc
            )
            return False
        self._entregar_pendientes()
        try:
            self.cierre.cerrar_espacios()
        except Exception as exc:  # cerrar nunca frena la toma ni el reporte
            log.warning("falló la revisión de chats para cerrar: %s", exc.__class__.__name__)
        # El encargo siguiente pisaría lanzamiento.json y ese fallo se perdería.
        if self._fallo_retenido:
            return False
        # Se comprueba justo antes de la única toma de la vuelta: es el punto
        # más barato que garantiza no tomar trabajo con Orca caído. Core no
        # ofrece una consulta sin tomar, así que cualquier otro punto dejaría
        # el encargo ya marcado como tomado.
        if not self._orca_responde():
            return False
        try:
            encargo = self.cliente.tomar()
        except ErrorPuente as exc:
            log.warning("no se pudo tomar un encargo: %s", exc)
            return False
        if encargo is None:
            log.info("Core respondió: no hay encargos pendientes")
            return False
        log.info("encargo %s tomado con intento %s", encargo.get("id"), encargo.get("intento"))
        encargo["idioma"] = _idioma(encargo.get("idioma"))
        if self._reentregado(encargo):
            return True
        return self._lanzar(encargo)

    def correr(self) -> None:
        self.recuperar()
        while True:
            try:
                self.una_vez()
            except Exception as exc:  # el bucle no debe morir por un encargo raro
                log.warning("error inesperado en el puente: %s", exc.__class__.__name__)
            time.sleep(self.config.interval)


def verificar_entorno(config: Config) -> None:
    if sys.version_info < (3, 11):
        raise ErrorPuente("el puente necesita Python 3.11 o posterior")
    if shutil.which(config.orca_bin) is None:
        raise ErrorPuente(f"no se encontró orca.binary: {config.orca_bin}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="puente")
    parser.add_argument("--config", required=True)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format="%(levelname)s %(name)s %(message)s")
    try:
        config = load_config(Path(args.config))
        verificar_entorno(config)
        candado = bloquear_estado(config.state_dir)
        try:
            puente = Puente(config)
            if args.once:
                puente.una_vez()
            else:
                puente.correr()
        finally:
            os.close(candado)
        return 0
    except YaHayPuente as exc:
        sys.stderr.write(f"{exc}\n")
        return 2
    except CoreNoDisponible as exc:
        sys.stderr.write(f"Core no está disponible; se reintenta en la próxima vuelta: {exc}\n")
        return 0
    except ErrorPuente as exc:
        sys.stderr.write(f"{exc}\n")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
