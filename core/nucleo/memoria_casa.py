"""Memoria: recordar, olvidar, confirmar y reintentar, viva donde viva."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
import re
import unicodedata

from .gemini_live import InteractionPreparer
from .ha import HomeAssistant, _MarcaEnvio
from .idiomas import IDIOMAS, textos
from .memoria import (
    CONFIRMAR_TIMEOUT_S,
    MAX_TEXTO,
    MIN_OLVIDAR,
    Memoria,
    coincide,
    contiene,
    es_igual,
    limpiar_texto,
    sin_fecha,
    termina_con,
)
from .memoria_local import MemoriaLocal

_MEMORIA_REINTENTO_S = 2.0
_MEMORIA_REINTENTO_MAX_S = 60.0
_MEMORIA_REINTENTO_PLAZO_S = 1200.0
_MEMORIA_PLAZO_S = 11.0
_MEMORIA_ENVIO_MIN_S = 3.0


def _secreto() -> re.Pattern[str]:
    """Lo que no se guarda, en cualquiera de los idiomas y no solo en el elegido."""
    palabras = "|".join(
        palabra for cargar in IDIOMAS.values() for palabra in cargar().memoria.secretos
    )
    return re.compile(rf"(?<!\w)({palabras})(?=\d|_|\b)", re.IGNORECASE)


class MemoriaCasa:
    """Dueña del candado de la memoria y de sus tareas de reintento."""

    def __init__(
        self,
        *,
        home_assistant: Callable[[], HomeAssistant | MemoriaLocal],
        memoria: Callable[[], Memoria | None],
        preparador: Callable[[], InteractionPreparer | None],
        detenido: Callable[[], bool],
    ) -> None:
        self._home_assistant = home_assistant
        self._memoria = memoria
        self._preparador = preparador
        self._detenido = detenido
        self.candado = asyncio.Lock()
        self.reintentos: set[asyncio.Task[None]] = set()
        self.reintento_s = _MEMORIA_REINTENTO_S
        self.reintento_max_s = _MEMORIA_REINTENTO_MAX_S
        self.reintento_plazo_s = _MEMORIA_REINTENTO_PLAZO_S
        self.plazo_s = _MEMORIA_PLAZO_S
        self.envio_min_s = _MEMORIA_ENVIO_MIN_S

    async def parar(self) -> None:
        reintentos = self.reintentos
        self.reintentos = set()
        for task in reintentos:
            task.cancel()
        if reintentos:
            await asyncio.gather(*reintentos, return_exceptions=True)

    def limite(self, deadline: float | None) -> float:
        loop = asyncio.get_running_loop()
        if deadline is not None:
            return deadline
        return loop.time() + self.plazo_s

    def _timeout_envio(self, restante: float) -> float:
        reserva = min(CONFIRMAR_TIMEOUT_S, max(0.5, restante * 0.3))
        return max(0.1, restante - reserva - 0.2)

    async def recordar(
        self,
        arguments: dict,
        deadline: float | None = None,
        permitido: Callable[[], bool] = lambda: True,
    ) -> dict | None:
        """None si al ir a escribir ya no hay permiso."""
        if set(arguments) != {"texto"}:
            return {"result": textos().memoria.no_entendi, "is_error": True}
        texto = limpiar_texto(arguments.get("texto"))
        if not texto or len(texto) > MAX_TEXTO:
            return {"result": textos().memoria.no_puedo_guardar, "is_error": True}
        if _secreto().search(unicodedata.normalize("NFC", texto)):
            return {"result": textos().memoria.no_guardo_secreto, "is_error": True}
        limite = self.limite(deadline)
        ha = self._home_assistant()
        envio = _MarcaEnvio()
        envio.permitido = permitido
        predicate = lambda actuales: any(termina_con(nota, texto) for nota in actuales)
        restante = limite - asyncio.get_running_loop().time()
        if restante < self.envio_min_s:
            return {"result": textos().memoria.no_pude_guardar, "is_error": True}
        if not permitido():
            return None
        enviado = await ha.memoria_script(
            "asistente_recordar", texto, timeout_s=self._timeout_envio(restante), envio=envio
        )
        if not enviado:
            if not envio.sent:
                if not permitido():
                    return None
                return {"result": textos().memoria.no_pude_guardar, "is_error": True}
            return await self.cerrar(
                ha,
                predicate,
                textos().memoria.anotado,
                textos().memoria.guardado_sin_confirmar,
                limite,
            )
        confirmado, notas = await self.confirmar(ha, predicate, limite)
        if not confirmado:
            return await self.cerrar(
                ha,
                predicate,
                textos().memoria.anotado,
                textos().memoria.guardado_sin_confirmar,
                limite,
            )
        self.confirmada(notas)
        return {"result": textos().memoria.anotado, "is_error": False}

    async def olvidar(
        self,
        arguments: dict,
        deadline: float | None = None,
        permitido: Callable[[], bool] = lambda: True,
    ) -> dict | None:
        """None si antes de algún borrado ya no hay permiso."""
        if set(arguments) != {"texto"}:
            return {"result": textos().memoria.no_entendi, "is_error": True}
        termino = limpiar_texto(arguments.get("texto"))
        if len(termino) < MIN_OLVIDAR or len(termino) > MAX_TEXTO:
            return {"result": textos().memoria.pide_mas, "is_error": True}
        limite = self.limite(deadline)
        loop = asyncio.get_running_loop()
        ha = self._home_assistant()
        lectura = max(0.05, min(2.0, limite - loop.time()))
        actuales = await ha.memoria(timeout_s=lectura)
        if actuales is None:
            return {"result": textos().memoria.no_pude_leer, "is_error": True}
        antes = list(actuales)
        coincidencias = [nota for nota in actuales if coincide(nota, termino)]
        if len(coincidencias) > 1:
            base = sin_fecha(coincidencias[0])
            iguales = all(es_igual(nota, base) for nota in coincidencias[1:])
            if not iguales:
                exactas = [nota for nota in coincidencias if es_igual(nota, termino)]
                if len(exactas) == 1:
                    coincidencias = exactas
                else:
                    listado = "; ".join(
                        limpiar_texto(sin_fecha(nota))[:80] for nota in coincidencias[:3]
                    )
                    return {
                        "result": textos().memoria.varias.format(notas=listado),
                        "is_error": False,
                    }
        if not coincidencias:
            return {"result": textos().memoria.sin_coincidencias, "is_error": False}
        objetivos: list[str] = []
        for nota in coincidencias:
            if nota not in objetivos:
                objetivos.append(nota)
        visible = "; ".join(limpiar_texto(sin_fecha(nota))[:120] for nota in objetivos)
        exito = textos().memoria.borrado.format(notas=visible)
        previas = set(antes)

        def predicate(restantes: list[str]) -> bool:
            if any(
                es_igual(restante, sin_fecha(objetivo))
                for restante in restantes
                for objetivo in objetivos
            ):
                return False
            return not any(
                restante not in previas
                and (
                    contiene(restante, termino)
                    or any(contiene(restante, sin_fecha(objetivo)) for objetivo in objetivos)
                )
                for restante in restantes
            )

        incierto = False
        enviados = False
        borradas = 0
        enviadas: list[str] = []

        def sigue_permitido() -> bool:
            autorizado = False
            try:
                autorizado = permitido()
            finally:
                # Si algo ya salió, las notas se releen aunque aquí se corte.
                if not autorizado and enviados:
                    self.programar_reintento(ha)
            return autorizado

        for objetivo in objetivos:
            restante = limite - loop.time()
            if restante < self.envio_min_s:
                if borradas:
                    return await self._cerrar_parcial(
                        ha, limite, borradas, enviadas, sigue_permitido
                    )
                incierto = True
                break
            envio = _MarcaEnvio()
            envio.permitido = permitido
            if not sigue_permitido():
                return None
            enviado = await ha.memoria_script(
                "asistente_olvidar_exacta",
                objetivo,
                timeout_s=self._timeout_envio(restante),
                envio=envio,
            )
            if enviado:
                enviados = True
                borradas += coincidencias.count(objetivo)
                enviadas.append(objetivo)
                continue
            if not envio.sent:
                if not sigue_permitido():
                    return None
                if borradas:
                    return await self._cerrar_parcial(
                        ha, limite, borradas, enviadas, sigue_permitido
                    )
                return {"result": textos().memoria.no_pude_borrar, "is_error": True}
            incierto = True
            break
        if incierto:
            return await self.cerrar(
                ha, predicate, exito, textos().memoria.borrado_sin_confirmar, limite
            )
        confirmado, notas = await self.confirmar(ha, predicate, limite)
        if not confirmado:
            return await self.cerrar(
                ha, predicate, exito, textos().memoria.borrado_sin_confirmar, limite
            )
        self.confirmada(notas)
        return {"result": exito, "is_error": False}

    async def _cerrar_parcial(
        self,
        ha: HomeAssistant | MemoriaLocal,
        limite: float | None,
        borradas: int,
        enviadas: list[str],
        sigue_permitido: Callable[[], bool],
    ) -> dict | None:
        """Tras un fallo con al menos un borrado enviado: confirmar lo enviado."""
        enviadas_set = set(enviadas)

        def ya_no_estan(restantes: list[str]) -> bool:
            return not any(restante in enviadas_set for restante in restantes)

        confirmado, notas = await self.confirmar(ha, ya_no_estan, limite)
        if not sigue_permitido():
            return None
        parcial = textos().memoria.borrado_parcial(borradas)
        if confirmado:
            self.confirmada(notas)
        else:
            notas = await self.leer_y_descartar(ha, limite)
            if not sigue_permitido():
                return None
            if notas is None or not ya_no_estan(notas):
                self.programar_reintento(ha)
                return {
                    "result": textos().memoria.borrado_sin_confirmar,
                    "is_error": True,
                }
        return {"result": parcial, "is_error": True}

    async def cerrar(
        self,
        ha: HomeAssistant | MemoriaLocal,
        predicate: Callable[[list[str]], bool],
        exito: str,
        fallo: str,
        limite: float | None = None,
    ) -> dict:
        """Tras un POST incierto: releer, descartar y, si no se confirma, reintentar."""
        notas = await self.leer_y_descartar(ha, limite)
        if notas is not None and predicate(notas):
            return {"result": exito, "is_error": False}
        self.programar_reintento(ha)
        return {"result": fallo, "is_error": True}

    async def leer_y_descartar(
        self, ha: HomeAssistant | MemoriaLocal, limite: float | None = None
    ) -> list[str] | None:
        loop = asyncio.get_running_loop()
        timeout = 2.0 if limite is None else max(0.05, min(2.0, limite - loop.time()))
        memoria = self._memoria()
        version = memoria.version if memoria is not None else None
        notas = await ha.memoria(timeout_s=timeout)
        if (
            notas is not None
            and (memoria := self._memoria()) is not None
            and version == memoria.version
        ):
            memoria.actualizar(notas)
        preparador = self._preparador()
        if preparador is not None:
            preparador.discard()
        return notas

    def programar_reintento(self, ha: HomeAssistant | MemoriaLocal) -> None:
        if self._detenido():
            return
        if any(not task.done() for task in self.reintentos):
            return
        task = asyncio.create_task(self.reintento(ha))
        self.reintentos.add(task)
        task.add_done_callback(self.reintentos.discard)

    async def reintento(self, ha: HomeAssistant | MemoriaLocal) -> None:
        loop = asyncio.get_running_loop()
        limite = loop.time() + self.reintento_plazo_s
        retraso = self.reintento_s
        while True:
            restante = limite - loop.time()
            if restante <= 0:
                return
            await asyncio.sleep(min(retraso, restante))
            notas = await self.leer_y_descartar(ha)
            if notas is not None:
                return
            retraso = min(retraso * 2, self.reintento_max_s)

    async def confirmar(
        self,
        ha: HomeAssistant | MemoriaLocal,
        predicate: Callable[[list[str]], bool],
        limite: float | None = None,
    ) -> tuple[bool, list[str]]:
        loop = asyncio.get_running_loop()
        deadline = loop.time() + CONFIRMAR_TIMEOUT_S
        if limite is not None:
            deadline = min(deadline, limite)
        ultimas: list[str] = []
        while True:
            restante = deadline - loop.time()
            if restante <= 0:
                return False, ultimas
            notas = await ha.memoria(timeout_s=min(0.5, restante))
            if notas is not None:
                ultimas = notas
                if predicate(notas):
                    return True, notas
            restante = deadline - loop.time()
            if restante <= 0:
                return False, ultimas
            await asyncio.sleep(min(0.1, restante))

    def confirmada(self, notas: list[str]) -> None:
        memoria = self._memoria()
        if memoria is not None:
            memoria.actualizar(notas)
        preparador = self._preparador()
        if preparador is not None:
            preparador.discard()
