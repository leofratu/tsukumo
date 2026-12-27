"""Avisos al teléfono de recordatorios y encargos: los bucles y sus frases."""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from datetime import datetime
import logging
from zoneinfo import ZoneInfo

from .config import Config
from .encargos import Corrupto, Encargos
from .ha import HomeAssistant, _MarcaEnvio
from .idiomas import textos
from .recordatorios import OcurrenciaNoExiste, Recordatorios, RecordatoriosError

log = logging.getLogger("nucleo")

_NOMBRE_MAX = 60


class Avisos:
    def __init__(
        self,
        config: Config,
        almacen: Callable[[], Recordatorios | None],
        casa: Callable[[], HomeAssistant],
        *,
        encargos: Callable[[], Encargos | None] = lambda: None,
    ) -> None:
        self.config = config
        self._almacen = almacen
        self._casa = casa
        self._detenido = False
        self.tarea: asyncio.Task[None] | None = None
        self._encargos = encargos
        self.tarea_encargos: asyncio.Task[None] | None = None

    def arrancar(self) -> None:
        if self._almacen() is not None:
            self.tarea = asyncio.create_task(self.correr())
        encargos = self._encargos()
        if encargos is not None and encargos.avisar:
            self.tarea_encargos = asyncio.create_task(self.correr_encargos(encargos))

    async def parar(self) -> None:
        self._detenido = True
        if self.tarea is not None:
            task, self.tarea = self.tarea, None
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
        if self.tarea_encargos is not None:
            task, self.tarea_encargos = self.tarea_encargos, None
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)

    async def correr(self) -> None:
        store = self._almacen()
        if store is None:
            return
        # El fallo vigente: repetirlo cada vuelta llenaría el registro.
        fallo: tuple[type[Exception], str] | None = None
        # Los avisos cuyo envío lanzó y que todavía no salen: mientras quede
        # alguno, una vuelta sin errores (a la espera del reintento) no es recuperarse.
        fallando: dict[str, dict] = {}
        while not self._detenido:
            try:
                avisos = await asyncio.to_thread(store.avisos)
                primero: Exception | None = None
                for aviso in avisos:
                    if self._detenido:
                        break
                    clave = aviso.get("perdido_id") or aviso.get("ocurrencia")
                    try:
                        await self.enviar(aviso)
                    except Exception as exc:
                        # Los demás de la pasada salen igual.
                        primero = primero or exc
                        fallando[clave] = aviso
                    else:
                        fallando.pop(clave, None)
                if primero is not None:
                    raise primero
                for clave, aviso in list(fallando.items()):
                    # Cancelado, visto o dado por perdido: ya no hay qué recuperar.
                    if not await asyncio.to_thread(
                        store.vigente, {**aviso, "envio": None}
                    ):
                        del fallando[clave]
                espera = await asyncio.to_thread(store.segundos_hasta_proximo)
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                if (type(exc), str(exc)) != fallo:
                    fallo = (type(exc), str(exc))
                    log.exception("recordatorios: falló el bucle; se reintenta")
                espera = 5.0
            else:
                if fallo is not None and not fallando:
                    fallo = None
                    log.info("recordatorios: el bucle se recuperó")
            try:
                await asyncio.sleep(min(max(espera, 0.5), 30.0))
            except asyncio.CancelledError:
                raise

    async def enviar(self, aviso: dict) -> None:
        store = self._almacen()
        if store is None:
            return
        try:
            # La lista se tomó antes; pudo cancelarse, verse o posponerse
            # mientras esperaba su turno.
            if not await asyncio.to_thread(store.vigente, aviso):
                return
        except (OSError, RecordatoriosError):
            return
        if not self.config.con_casa:
            await self._dar_por_avisado(store, aviso)
            return
        ha = self._casa()
        if aviso.get("perdido"):
            mensaje = self._mensaje_perdido(aviso)
            try:
                enviado = await ha.aviso_recordatorio(
                    mensaje, timeout_s=self.config.ha_timeout_s
                )
            except Exception:
                enviado = False
            try:
                if enviado:
                    await asyncio.to_thread(
                        store.confirmar, perdido_id=aviso["perdido_id"]
                    )
                else:
                    await asyncio.to_thread(
                        store.fallar, perdido_id=aviso["perdido_id"]
                    )
            except OcurrenciaNoExiste:
                pass
            except OSError:
                log.warning("recordatorios: no se pudo guardar el aviso de perdido")
            return
        ocurrencia = aviso["ocurrencia"]
        envio = aviso.get("envio")
        try:
            enviado = await ha.aviso_recordatorio(
                self._mensaje_recordatorio(aviso),
                timeout_s=self.config.ha_timeout_s,
                envio=_MarcaEnvio(),
            )
        except Exception:
            enviado = False
        try:
            if enviado:
                await asyncio.to_thread(store.confirmar, ocurrencia, envio=envio)
            else:
                await asyncio.to_thread(store.fallar, ocurrencia, envio=envio)
        except OcurrenciaNoExiste:
            pass
        except OSError:
            log.warning(
                "recordatorios: no se pudo guardar el estado del aviso; se repite"
            )

    async def correr_encargos(self, store: Encargos) -> None:
        while not self._detenido:
            try:
                for aviso in await asyncio.to_thread(store.avisos):
                    if self._detenido:
                        break
                    await self.enviar_encargo(store, aviso)
                espera = await asyncio.to_thread(store.segundos_hasta_aviso)
            except asyncio.CancelledError:
                raise
            except Corrupto:
                log.warning("encargos: archivo ilegible; no salen avisos")
                espera = 30.0
            except Exception:
                log.exception("encargos: falló el bucle de avisos; se reintenta")
                espera = 5.0
            await asyncio.sleep(min(max(espera, 0.5), 30.0))

    async def enviar_encargo(self, store: Encargos, aviso: dict) -> None:
        # La lista se tomó antes; el encargo pudo cambiar mientras esperaba turno.
        vigente = await asyncio.to_thread(
            store.aviso_vigente, aviso["id"], aviso["marca"]
        )
        if vigente is None:
            return
        mensaje = self._mensaje_encargo(vigente)
        if mensaje is None:
            return
        try:
            enviado = await self._casa().aviso_recordatorio(
                mensaje, timeout_s=self.config.ha_timeout_s
            )
        except Exception:
            enviado = False
        anotar = store.confirmar_aviso if enviado else store.fallar_aviso
        try:
            await asyncio.to_thread(anotar, vigente["id"], vigente["marca"])
        except OSError:
            log.warning("encargos: no se pudo guardar el estado del aviso")

    @staticmethod
    def _mensaje_encargo(aviso: dict) -> str | None:
        nombre = " ".join(aviso["texto"].split())
        if len(nombre) > _NOMBRE_MAX:
            nombre = nombre[: _NOMBRE_MAX - 1].rstrip(" .…") + "…"
        if aviso["estado"] == "espera_ok":
            if aviso["resumen"]:
                return textos().avisos.encargo_pregunta.format(
                    nombre=nombre, resumen=aviso["resumen"]
                )
            return textos().avisos.encargo_espera.format(nombre=nombre)
        if aviso["estado"] == "listo":
            return textos().avisos.encargo_listo.format(nombre=nombre)
        if aviso["estado"] == "fallido":
            if aviso["dudoso"]:
                return textos().avisos.encargo_dudoso.format(nombre=nombre)
            return textos().avisos.encargo_fallido.format(nombre=nombre)
        return None

    async def _dar_por_avisado(self, store: Recordatorios, aviso: dict) -> None:
        """Sin Home Assistant suena solo la tablet: queda como entregado."""
        try:
            if aviso.get("perdido"):
                await asyncio.to_thread(store.confirmar, perdido_id=aviso["perdido_id"])
            else:
                await asyncio.to_thread(
                    store.confirmar, aviso["ocurrencia"], envio=aviso.get("envio")
                )
        except OcurrenciaNoExiste:
            pass
        except OSError:
            log.warning("recordatorios: no se pudo guardar el estado del aviso; se repite")

    def _mensaje_recordatorio(self, aviso: dict) -> str:
        clave = str(aviso.get("tipo") or "recordatorio")
        tipo = textos().recordatorios.titulos.get(clave, clave.capitalize())
        texto = str(aviso.get("texto") or tipo)
        hora = datetime.fromtimestamp(
            aviso["vencimiento"], ZoneInfo(self.config.timezone)
        ).strftime("%H:%M")
        if aviso.get("atrasado"):
            return textos().avisos.atrasado.format(tipo=tipo, texto=texto, hora=hora)
        return textos().avisos.recordatorio.format(tipo=tipo, texto=texto, hora=hora)

    @staticmethod
    def _mensaje_perdido(aviso: dict) -> str:
        cuantos = int(aviso.get("cuantos") or 1)
        texto = str(aviso.get("texto") or textos().recordatorios.nombres["recordatorio"])
        if cuantos == 1:
            return textos().avisos.perdido.format(texto=texto)
        return textos().avisos.perdidos.format(cuantos=cuantos, texto=texto)
