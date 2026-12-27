#!/usr/bin/env python3
"""Lanzador de compatibilidad para chats abiertos con la ruta anterior.

Ejecuta `encargo_cli` con los mismos argumentos, entrada, salida y código de
salida. Se puede borrar cuando no queden encargos abiertos cuyo brief use
`jarvis_encargo.py` (por ejemplo, cuando no haya chats abiertos anteriores al
cambio o todos los encargos en curso hayan terminado), y en ese momento se
quita también su prueba y la mención en `README.md`.
"""

from __future__ import annotations

from encargo_cli import main


if __name__ == "__main__":
    raise SystemExit(main())
