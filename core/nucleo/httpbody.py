"""Lectura de cuerpos HTTP por trozos hasta EOF, con un tope."""

from __future__ import annotations

import aiohttp
from aiohttp import web

DEFAULT_MAX_BODY = 1_000_000


async def read_body(
    response: aiohttp.ClientResponse,
    limit: int = DEFAULT_MAX_BODY,
) -> bytes:
    """Lee hasta EOF o hasta `limit`; el llamador puede mirar `at_eof`."""
    chunks: list[bytes] = []
    total = 0
    while total < limit:
        chunk = await response.content.read(limit - total)
        if not chunk:
            break
        chunks.append(chunk)
        total += len(chunk)
    return b"".join(chunks)


async def leer_json(request: web.Request) -> object:
    """`request.json()`; un cuerpo que no se puede leer es como un JSON roto (ValueError)."""
    try:
        return await request.json()
    except (LookupError, RecursionError):
        # Charset inexistente o que no es de texto, o anidamiento que `json` no recorre.
        raise ValueError("cuerpo de la petición ilegible") from None
