#!/usr/bin/env python3
"""Reporta el estado de un encargo desde el chat que lo trabaja.

Uso: encargo_cli.py estado <id> <trabajando|espera_ok|listo|fallido> --resumen "…"
"""

from __future__ import annotations

import argparse
from pathlib import Path
import re
import sys

import puente


_SUSTITUTO = re.compile(r"[\ud800-\udfff]")


def _texto_seguro(texto: str) -> str:
    """Reemplaza sustitutos Unicode sueltos: no se pueden guardar en UTF-8."""
    return _SUSTITUTO.sub("\ufffd", texto)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="encargo_cli",
        epilog=(
            "Códigos de salida: 0 aceptado o guardado en cola; "
            "1 el reporte NO quedó guardado (reintentar); "
            "2 datos inválidos o uso (corregir); "
            "3 encargo cerrado o cancelado (parar)."
        ),
    )
    parser.add_argument("comando", choices=["estado"])
    parser.add_argument("encargo_id")
    parser.add_argument("estado", choices=["trabajando", "espera_ok", "listo", "fallido"])
    parser.add_argument("--resumen", default="")
    parser.add_argument("--intento", type=int)
    parser.add_argument("--config", default="~/.config/tsukumo-puente/config.toml")
    args = parser.parse_args(argv)
    try:
        config = puente.load_config(Path(args.config).expanduser())
        if not puente.id_valido(args.encargo_id):
            sys.stderr.write(
                "el id del encargo no tiene el formato esperado (8 dígitos hexadecimales)\n"
            )
            return 2
        cliente = puente.Cliente(config)
        intento = args.intento
        if intento is None:
            datos = puente.Puente(config, cliente=cliente).intento_de(args.encargo_id)
            intento = datos
        if intento is None:
            sys.stderr.write("no sé qué intento corresponde a ese encargo; pasa --intento\n")
            return 2
        reporte = {
            "id": args.encargo_id,
            "estado": args.estado,
            "resumen": _texto_seguro(args.resumen[:500]),
            "intento": intento,
            "reportante": "chat",
        }
        try:
            ya_hay = puente.encolar_reporte(config.state_dir, reporte, si_ya_hay=True)
        except puente.EstadoSinMigrar:
            raise
        except (puente.ErrorPuente, OSError) as exc:
            return _directo_sin_cola(cliente, config, reporte, intento, exc)
        if ya_hay:
            sys.stdout.write(
                "ya había un reporte pendiente de ese encargo; este quedó detrás en la cola\n"
            )
            return 0
        return _enviar_o_guardar(cliente, config, reporte, intento)
    except (puente.ErrorPuente, OSError) as exc:
        sys.stderr.write(f"{exc}\n")
        return 1


def _reportar(cliente: puente.Cliente, reporte: dict, intento: int) -> None:
    cliente.reportar(
        reporte["id"],
        reporte["estado"],
        resumen=reporte["resumen"],
        intento=intento,
        reportante="chat",
    )


def _directo_sin_cola(
    cliente: puente.Cliente, config: puente.Config, reporte: dict, intento: int, motivo: object
) -> int:
    """La cola local falló: un intento directo; si no, el reporte no quedó guardado."""
    try:
        _reportar(cliente, reporte, intento)
    except puente.ReporteRechazado as exc:
        if exc.motivo == "intento_anterior":
            return _guardar(reporte, config, "el intento es anterior")
        sys.stderr.write(
            "el encargo ya está cerrado o cancelado; para de trabajar y no sigas\n"
        )
        return 3
    except puente.ReporteInvalido as exc:
        sys.stderr.write(
            f"el reporte es inválido ({exc.estado}); revisa el estado o el resumen\n"
        )
        return 2
    except (puente.ErrorPuente, OSError):
        sys.stderr.write(f"el reporte NO quedó guardado: {motivo}\n")
        return 1
    sys.stderr.write(
        f"la cola local falló ({motivo}); el reporte se entregó directo a Core\n"
    )
    return 0


def _enviar_o_guardar(
    cliente: puente.Cliente, config: puente.Config, reporte: dict, intento: int
) -> int:
    try:
        _reportar(cliente, reporte, intento)
    except puente.ReporteRechazado as exc:
        if exc.motivo == "intento_anterior":
            return _guardar(reporte, config, "el intento es anterior")
        sys.stderr.write(
            "el encargo ya está cerrado o cancelado; para de trabajar y no sigas\n"
        )
        return 3
    except puente.ReporteInvalido as exc:
        sys.stderr.write(
            f"el reporte es inválido ({exc.estado}); revisa el estado o el resumen\n"
        )
        return 2
    except puente.CoreNoDisponible as exc:
        return _guardar(reporte, config, f"no se pudo entregar ahora ({exc})")
    except puente.ErrorPuente as exc:
        return _guardar(reporte, config, f"Core no aceptó el reporte ahora ({exc})")
    except OSError as exc:
        return _guardar(reporte, config, f"no se pudo entregar ahora ({exc})")
    sys.stdout.write(f"encargo {reporte['id']} reportado como {reporte['estado']}\n")
    return 0


def _guardar(reporte: dict, config: puente.Config, motivo: str) -> int:
    try:
        puente.encolar_reporte(config.state_dir, reporte)
    except (puente.ErrorPuente, OSError) as exc:
        sys.stderr.write(f"el reporte NO quedó guardado: {exc}\n")
        return 1
    sys.stdout.write(f"{motivo}; el reporte quedó pendiente\n")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
