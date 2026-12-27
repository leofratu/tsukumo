"""Cliente de Home Assistant para el interruptor y los dispositivos de la lista blanca."""

from __future__ import annotations

from collections.abc import Callable, Iterable
from dataclasses import dataclass
import json

import aiohttp

_NO_LLEGO = (aiohttp.ClientConnectorError, aiohttp.ConnectionTimeoutError)

MEMORIA_ENTITY = "sensor.asistente_memoria"
MEMORIA_SCRIPTS = frozenset(
    {"asistente_recordar", "asistente_olvidar", "asistente_olvidar_exacta"}
)
RECORDATORIO_SCRIPT = "asistente_recordatorio_aviso"
# Holgado: un estado o las notas de memoria pesan unos pocos KiB.
MAX_RESPUESTA = 8 * 1024 * 1024

_NO_EXISTE = object()


def _connect_timeout(total: float | None) -> float:
    """Vence siempre antes que el total, incluso con el redondeo de aiohttp."""
    if total is None:
        return 3.0
    return min(3.0, total * 0.8)


async def _leer_json(response: aiohttp.ClientResponse) -> object:
    """`response.json()` con tope; pasarlo es como un JSON roto (ValueError)."""
    cuerpo = bytearray()
    async for parte in response.content.iter_chunked(65536):
        cuerpo += parte
        if len(cuerpo) > MAX_RESPUESTA:
            raise ValueError("respuesta de Home Assistant demasiado grande")
    tipo = response.content_type
    if not (tipo.startswith("application/") and tipo.endswith("json")):
        raise ValueError("Home Assistant no respondió JSON")
    try:
        codec = response.get_encoding()
    except RuntimeError:
        # Un `+json` sin charset conocido: aiohttp miraría el cuerpo, que se leyó por partes.
        codec = "utf-8"
    try:
        texto = cuerpo.decode(codec)
    except LookupError:
        # `hex`, `rot13`: aiohttp los da por buenos y no son de texto.
        raise ValueError("charset de Home Assistant que no es de texto") from None
    return json.loads(texto)


@dataclass
class _MarcaEnvio:
    """Detalle de la llamada: si salió y si hubo respuesta legible."""

    sent: bool = False
    sin_respuesta: bool = False
    # Lo mira quien todavía tenga que esperar antes de escribir.
    permitido: Callable[[], bool] | None = None


class HomeAssistant:
    def __init__(
        self,
        session: aiohttp.ClientSession,
        base_url: str,
        token: str,
        control_entity: str,
        timeout_s: float,
        allowed: Iterable[str],
        *,
        services: Iterable[tuple[str, str]] = (),
        scripts: Iterable[str] = (),
        memoria_entity: str = MEMORIA_ENTITY,
        memoria_scripts: Iterable[str] = MEMORIA_SCRIPTS,
    ) -> None:
        self._session = session
        self._base = base_url.rstrip("/")
        self._token = token
        self._control = control_entity
        self._timeout = aiohttp.ClientTimeout(total=timeout_s, connect=_connect_timeout(timeout_s))
        self._allowed = frozenset(allowed)
        self._services = frozenset(services)
        self._scripts = frozenset(scripts)
        self._memoria_entity = memoria_entity
        self._memoria_scripts = frozenset(memoria_scripts)

    async def get_state(self, entity_id: str, timeout_s: float | None = None) -> str | None:
        data = await self.read(entity_id, timeout_s=timeout_s)
        if data is None:
            return None
        state = data.get("state")
        return state if isinstance(state, str) else None

    async def read(self, entity_id: str, timeout_s: float | None = None) -> dict | None:
        if entity_id != self._control and entity_id not in self._allowed:
            return None
        data = await self._get(entity_id, timeout_s)
        if data is _NO_EXISTE:
            # Lo que no existe no responde; no es lo mismo que no haber podido leer.
            return {"state": "unavailable", "attributes": {}}
        if not isinstance(data, dict):
            return None
        state = data.get("state")
        if not isinstance(state, str):
            return None
        attributes = data.get("attributes")
        if not isinstance(attributes, dict):
            attributes = {}
        return {"state": state, "attributes": attributes}

    async def memoria(self, timeout_s: float | None = None) -> list[str] | None:
        """Lee `attributes.notas` del sensor de memoria; None si no se pudo."""
        data = await self._get(self._memoria_entity, timeout_s)
        if not isinstance(data, dict):
            return None
        attributes = data.get("attributes")
        if not isinstance(attributes, dict):
            return None
        notas = attributes.get("notas")
        if not isinstance(notas, list):
            return None
        return [nota for nota in notas if isinstance(nota, str)]

    async def memoria_script(
        self,
        name: str,
        texto: str,
        timeout_s: float | None = None,
        envio: _MarcaEnvio | None = None,
    ) -> bool:
        """Dispara los scripts de memoria; lista blanca propia."""
        if name not in self._memoria_scripts:
            return False
        if not isinstance(texto, str) or not texto.strip():
            return False
        campo = "nota" if name == "asistente_olvidar_exacta" else "texto"
        respuesta = await self._post(f"script/{name}", {campo: texto}, timeout_s, envio)
        return respuesta is not None

    async def aviso_recordatorio(
        self,
        mensaje: str,
        timeout_s: float | None = None,
        envio: _MarcaEnvio | None = None,
    ) -> bool:
        """Dispara el script de avisos con el texto como dato.

        Solo cuenta como entregado si el script devuelve la confirmación
        explícita `{"entregado": true}`; una respuesta vacía, de otra forma o un
        código de error se tratan como no entregado para reintentar.
        """
        if not isinstance(mensaje, str) or not mensaje.strip():
            return False
        answer = await self._post(
            f"script/{RECORDATORIO_SCRIPT}",
            {"mensaje": mensaje},
            timeout_s,
            envio,
            cap=False,
            con_respuesta=True,
        )
        if answer is None:
            return False
        if answer.get("entregado") is not True:
            if envio is not None:
                envio.sin_respuesta = True
            return False
        return True

    async def turn(self, entity_id: str, on: bool, timeout_s: float | None = None) -> bool:
        domain, dot, _obj = entity_id.partition(".")
        if (
            entity_id == self._control
            or entity_id not in self._allowed
            or dot != "."
            or domain not in ("light", "switch")
        ):
            return False
        service = "turn_on" if on else "turn_off"
        respuesta = await self._post(
            f"{domain}/{service}", {"entity_id": entity_id}, timeout_s
        )
        return respuesta is not None

    async def service(
        self,
        domain: str,
        service: str,
        data: dict,
        timeout_s: float | None = None,
        envio: _MarcaEnvio | None = None,
    ) -> bool:
        if (domain, service) not in self._services:
            return False
        entity = data.get("entity_id")
        if not isinstance(entity, str) or entity == self._control or entity not in self._allowed:
            return False
        respuesta = await self._post(f"{domain}/{service}", data, timeout_s, envio)
        return respuesta is not None

    async def script(
        self,
        name: str,
        data: dict,
        timeout_s: float | None = None,
        envio: _MarcaEnvio | None = None,
    ) -> dict | None:
        if name not in self._scripts:
            return None
        entity = data.get("entidad")
        if not isinstance(entity, str) or entity == self._control or entity not in self._allowed:
            return None
        return await self._post(
            f"script/{name}",
            data,
            timeout_s,
            envio,
            cap=False,
            con_respuesta=True,
        )

    async def _get(self, entity_id: str, timeout_s: float | None) -> object:
        """JSON del estado de una entidad; None si no se pudo leer y `_NO_EXISTE` con un 404."""
        try:
            async with self._session.get(
                f"{self._base}/api/states/{entity_id}",
                headers=self._headers(),
                allow_redirects=False,
                timeout=self._call_timeout(timeout_s),
            ) as response:
                if response.status == 404:
                    return _NO_EXISTE
                if response.status != 200:
                    return None
                return await _leer_json(response)
        except (TimeoutError, aiohttp.ClientError, ValueError):
            return None

    async def _post(
        self,
        servicio: str,
        data: dict,
        timeout_s: float | None,
        envio: _MarcaEnvio | None = None,
        *,
        cap: bool = True,
        con_respuesta: bool = False,
    ) -> dict | None:
        """Llama a un servicio; None si falló.

        Con `con_respuesta` devuelve `service_response`; sin ella, `{}` y el
        cuerpo no se lee.
        """
        params = {"params": {"return_response": ""}} if con_respuesta else {}
        errores: tuple[type[Exception], ...] = (TimeoutError, aiohttp.ClientError)
        if con_respuesta:
            errores += (ValueError,)
        if envio is not None:
            envio.sent = True
        try:
            async with self._session.post(
                f"{self._base}/api/services/{servicio}",
                **params,
                headers=self._headers(),
                json=data,
                allow_redirects=False,
                timeout=self._call_timeout(timeout_s, cap=cap),
            ) as response:
                if response.status != 200:
                    return None
                if not con_respuesta:
                    return {}
                payload = await _leer_json(response)
        except _NO_LLEGO:
            if envio is not None:
                envio.sent = False
            return None
        except errores:
            if envio is not None:
                envio.sin_respuesta = True
            return None
        answer = payload.get("service_response") if isinstance(payload, dict) else None
        if not isinstance(answer, dict):
            if envio is not None:
                envio.sin_respuesta = True
            return None
        return answer

    def _call_timeout(self, timeout_s: float | None, *, cap: bool = True) -> aiohttp.ClientTimeout:
        if timeout_s is None:
            return self._timeout
        total = float(timeout_s)
        base = self._timeout.total
        if cap and base is not None:
            total = min(float(base), total)
        if total <= 0:
            total = 0.001
        return aiohttp.ClientTimeout(total=total, connect=_connect_timeout(total))

    def _headers(self) -> dict[str, str]:
        return {"Authorization": f"Bearer {self._token}"}
