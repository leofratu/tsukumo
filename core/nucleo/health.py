"""Cliente mínimo de /v1/health para el healthcheck de Core y Docker."""

from __future__ import annotations

import http.client
import json
import ssl
from typing import Any


def check(config: Any) -> str:
    cert_path = config.data_dir / "cert.pem"
    if not cert_path.is_file():
        raise ValueError(f"falta el certificado de server.data_dir: {cert_path.name} no existe")
    try:
        context = ssl.create_default_context(cafile=str(cert_path))
    except (OSError, ssl.SSLError) as exc:
        raise ValueError("no se pudo leer el certificado de server.data_dir") from exc
    conn = http.client.HTTPSConnection(str(config.host), int(config.port), context=context, timeout=5)
    try:
        conn.request("GET", "/v1/health", headers={"Accept": "application/json"})
        response = conn.getresponse()
        raw = response.read()
    except ssl.SSLError as exc:
        raise ValueError("el certificado del servidor no coincide con el de server.data_dir") from exc
    except OSError as exc:
        raise ValueError(f"no se pudo conectar con https://{config.host}:{config.port}/v1/health") from exc
    finally:
        conn.close()
    if response.status != 200:
        raise ValueError(f"/v1/health respondió HTTP {response.status}")
    try:
        body = json.loads(raw)
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ValueError("/v1/health no respondió JSON válido") from exc
    if not isinstance(body, dict) or body.get("ok") is not True:
        raise ValueError("/v1/health no respondió ok=true")
    return str(body.get("version", "?"))
