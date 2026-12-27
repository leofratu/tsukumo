"""Reloj fijo para el libro de gastos en todas las pruebas de Core."""

from __future__ import annotations

from datetime import datetime
from zoneinfo import ZoneInfo

import pytest

_SANTIAGO = ZoneInfo("America/Santiago")
_AHORA = datetime(2026, 12, 22, 12, 0, tzinfo=_SANTIAGO)


class _Fijo(datetime):
    @classmethod
    def now(cls, tz=None):
        if tz is None:
            return _AHORA.replace(tzinfo=None)
        return _AHORA.astimezone(tz)


@pytest.fixture(autouse=True)
def _reloj_fijo_del_libro(monkeypatch: pytest.MonkeyPatch) -> None:
    """Evita que un cambio de día en mitad de una prueba resetee `day_spent_usd`."""
    monkeypatch.setattr("nucleo.budget.datetime", _Fijo)
