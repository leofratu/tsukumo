"""Command-line entry point for running skill_voz on loopback."""

from __future__ import annotations

import argparse
import logging
import sys

from aiohttp import web

from .config import ConfigError, load_config
from .server import create_app


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="skill_voz",
        description="Explicit-mode Alexa web-service endpoint for Home Assistant.",
    )
    parser.add_argument(
        "--config",
        default=None,
        help="Path to TOML config file (overrides SKILL_CONFIG).",
    )
    parser.add_argument(
        "--log-level",
        default="INFO",
        choices=["DEBUG", "INFO", "WARNING", "ERROR"],
        help="Logging verbosity (default: INFO).",
    )
    args = parser.parse_args(argv)

    logging.basicConfig(
        level=getattr(logging, args.log_level),
        format="%(asctime)s %(levelname)s %(name)s %(message)s",
    )

    try:
        config = load_config(args.config)
    except ConfigError as exc:
        logging.getLogger("skill_voz").error("startup_failed reason=%s", exc)
        return 2

    app = create_app(config)
    web.run_app(
        app,
        host="127.0.0.1",
        port=config.server.port,
        keepalive_timeout=15,
        access_log=None,
        print=None,
    )
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())
