"""Límites de gasto y direcciones imposibles: se rechazan al arrancar y el error nombra la clave."""

from __future__ import annotations

from decimal import Decimal
from pathlib import Path

import pytest

from nucleo.budget import Budget
from nucleo.config import ConfigError, load_config

from test_core import write_config

# Lo más alto que la contabilidad puede redondear a seis decimales.
MAXIMO = "9999999999999999999999.999999"


@pytest.mark.parametrize("clave", ["day_limit_usd", "total_limit_usd"])
@pytest.mark.parametrize(
    "escrito",
    ["inf", "-inf", "nan", "snan", "1e30", "1e22", "9999999999999999999999.9999999"],
)
def test_un_limite_que_la_contabilidad_no_maneja_no_arranca(
    tmp_path: Path, clave: str, escrito: str
) -> None:
    ruta = write_config(tmp_path, **{clave: escrito})
    with pytest.raises(ConfigError) as error:
        load_config(ruta)
    assert str(error.value) == (
        f"budget.{clave} tiene que ser un número de hasta {MAXIMO} (no vale inf ni nan); "
        'para un tope alto escribe una cifra grande, por ejemplo "1000000"'
    )


async def test_el_limite_mas_alto_se_puede_contabilizar(tmp_path: Path) -> None:
    config = load_config(write_config(tmp_path, day_limit_usd=MAXIMO, total_limit_usd=MAXIMO))
    libro = Budget(config.budget_path, config.day_limit_usd, config.total_limit_usd, config.timezone)
    assert await libro.remaining() == Decimal(MAXIMO)
    assert await libro.reserve(Decimal("0.000001")) is not None
    assert await libro.remaining() == Decimal(MAXIMO) - Decimal("0.000001")
