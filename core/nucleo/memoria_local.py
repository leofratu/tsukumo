"""Notas de memoria guardadas en `data_dir`, para cuando no viven en Home Assistant.

Responde a lo mismo que Core le pide a Home Assistant (leer las notas, recordar
y olvidar una exacta), así `Memoria` y `MemoriaCasa` no distinguen una de otra.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from datetime import datetime
from functools import partial
import json
import logging
from pathlib import Path
import time
from zoneinfo import ZoneInfo

from .fsutil import write_private
from .ha import _MarcaEnvio
from .memoria import MAX_TEXTO
from .respuestas import _ejecutar_con_candado

ARCHIVO = "memoria.json"
_PLAZO_DISCO_S = 2.0
_VERSION = 1

log = logging.getLogger("nucleo")


def _no_se_guardo(exc: BaseException) -> None:
    # Solo la clase: el mensaje puede traer el texto de la nota.
    log.warning("memoria: no se pudo guardar (%s)", type(exc).__name__)


class MemoriaLocal:
    def __init__(
        self,
        data_dir: Path,
        *,
        timezone: str = "UTC",
        clock: Callable[[], float] = time.time,
    ) -> None:
        self.ruta = Path(data_dir) / ARCHIVO
        self._tz = ZoneInfo(timezone)
        self._clock = clock
        # Un solo hilo en disco a la vez; con el disco colgado no se apilan.
        self._candado = asyncio.Lock()

    async def memoria(self, timeout_s: float | None = None) -> list[str] | None:
        """Las notas guardadas; None si no se pudieron leer a tiempo."""
        try:
            estado, notas = await self._en_disco(self._leer, timeout_s)
        except OSError as exc:
            log.warning("memoria: no se pudo leer (%s)", type(exc).__name__)
            return None
        return notas if estado == "ok" else None

    async def memoria_script(
        self,
        name: str,
        texto: str,
        timeout_s: float | None = None,
        envio: _MarcaEnvio | None = None,
    ) -> bool:
        cambios = {
            "asistente_recordar": self._recordar,
            "asistente_olvidar_exacta": self._olvidar_exacta,
        }
        cambio = cambios.get(name)
        if cambio is None or not isinstance(texto, str) or not texto.strip():
            return False
        try:
            estado, _ = await self._en_disco(
                partial(cambio, texto),
                timeout_s,
                _no_se_guardo,
                envio.permitido if envio is not None else None,
            )
        except OSError as exc:
            _no_se_guardo(exc)
            return False
        # Si el hilo sigue en el disco, la escritura todavía puede ocurrir.
        if envio is not None:
            envio.sent = estado not in ("no_empezo", "sin_permiso")
        return estado == "ok"

    async def _en_disco(
        self,
        llamada: Callable[[], object],
        timeout_s: float | None,
        al_fallar_tarde: Callable[[BaseException], None] | None = None,
        antes: Callable[[], bool] | None = None,
    ) -> tuple[str, object]:
        plazo = _PLAZO_DISCO_S if timeout_s is None else timeout_s
        limite = asyncio.get_running_loop().time() + plazo
        return await _ejecutar_con_candado(
            self._candado, limite, llamada, al_fallar_tarde, antes
        )

    def _leer(self) -> list[str]:
        try:
            crudo = self.ruta.read_bytes()
        except FileNotFoundError:
            return []
        try:
            datos = json.loads(crudo.decode("utf-8"))
        except (ValueError, RecursionError):
            datos = None
        notas = None
        # Una versión que no se conoce tampoco se reescribe encima.
        if isinstance(datos, dict):
            version = datos.get("version")
            if type(version) is int and version == _VERSION:
                notas = datos.get("notas")
        if not isinstance(notas, list) or not all(isinstance(nota, str) for nota in notas):
            self._apartar()
            return []
        return notas

    def _apartar(self) -> None:
        """Deja el archivo ilegible a un lado; si no puede, falla sin tocarlo."""
        base = f"memoria.corrupto-{int(self._clock())}"
        for intento in range(100):
            sufijo = f"-{intento}" if intento else ""
            respaldo = self.ruta.with_name(f"{base}{sufijo}.json")
            if not respaldo.exists():
                self.ruta.rename(respaldo)
                log.warning("memoria: archivo ilegible apartado en %s", respaldo.name)
                return
        raise FileExistsError("no quedan nombres para apartar la memoria")

    def _escribir(self, notas: list[str]) -> None:
        payload = json.dumps({"version": _VERSION, "notas": notas}, ensure_ascii=False) + "\n"
        write_private(self.ruta, payload.encode("utf-8"))

    def _recordar(self, texto: str) -> None:
        texto = texto[:MAX_TEXTO].strip()
        notas = self._leer()
        repetidas = [nota for nota in notas if nota.split(": ", 1)[-1].strip() == texto]
        if repetidas:
            # Al final vuelve a ser de las que viajan en la instrucción.
            nuevas = [nota for nota in notas if nota not in repetidas] + repetidas
        else:
            fecha = datetime.fromtimestamp(self._clock(), self._tz).date().isoformat()
            nuevas = [*notas, f"{fecha}: {texto}"]
        if nuevas != notas:
            self._escribir(nuevas)

    def _olvidar_exacta(self, objetivo: str) -> None:
        notas = self._leer()
        quedan = [nota for nota in notas if nota.strip() != objetivo.strip()]
        if len(quedan) != len(notas):
            self._escribir(quedan)
