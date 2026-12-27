"""El cuerpo de las respuestas falsas de Home Assistant, leído por partes."""

from __future__ import annotations

from collections.abc import AsyncIterator
import json


class CuerpoEnPartes:
    """Sirve por `content` lo mismo que el doble devuelve en `json()`."""

    content_type = "application/json"

    def get_encoding(self) -> str:
        return "utf-8"

    @property
    def content(self) -> CuerpoEnPartes:
        return self

    async def iter_chunked(self, _tamano: int) -> AsyncIterator[bytes]:
        yield json.dumps(await self.json()).encode()
