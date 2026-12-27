"""Restos de cobertura de dispositivos: guardas que no dependen de `ejecutar`."""

from __future__ import annotations

import asyncio

from nucleo.tipos import tele
from nucleo.dispositivos import (
    Casa,
    Dispositivo,
    Resultado,
    _Envio,
    _marcar,
)
from nucleo.tipos.clima import _ejecutar as _clima
from nucleo.tipos.parlante import _ejecutar as _parlante
from test_dispositivos import FakeLink, sensors, state


def _deadline() -> float:
    return asyncio.get_running_loop().time() + 5.0


def _casa(link: FakeLink, disp: Dispositivo, accion: str) -> Casa:
    return Casa(link, disp, accion, confirm_seconds=1.0, deadline=_deadline(), envio=_Envio())


async def test_marcar_deja_intacto_un_resultado_que_ya_se_dio_por_enviado() -> None:
    ya_enviado = Resultado(True, "Listo.", enviada=True)
    assert _marcar(ya_enviado, _Envio(sent=True)) is ya_enviado


async def test_clima_desconocida_por_el_controlador_no_finge_la_accion() -> None:
    link = FakeLink()
    link.data["climate.clima"] = state("cool")
    result = await _clima(_casa(link, sensors()["clima"], "barrer"), "barrer", None)
    assert result == Resultado(False, "No puedo hacer esa acción con clima.")


async def test_clima_solo_envio_desconocida_no_finge_la_orden() -> None:
    link = FakeLink()
    link.data["climate.clima"] = state("cool")
    disp = Dispositivo("clima", "clima", "climate.clima", opciones={"solo_envio": True})
    result = await _clima(_casa(link, disp, "barrer"), "barrer", None)
    assert result == Resultado(False, "No puedo hacer esa acción con clima.")


async def test_parlante_desconocida_por_el_controlador_no_finge_la_accion() -> None:
    link = FakeLink()
    link.data["media_player.parlante"] = state("idle")
    result = await _parlante(_casa(link, sensors()["parlante"], "grabar"), "grabar", None)
    assert result == Resultado(False, "No puedo hacer esa acción con parlante.")


async def test_tele_desconocida_por_el_controlador_no_finge_la_accion() -> None:
    link = FakeLink()
    result = await tele.TIPO.ejecutar(_casa(link, sensors()["tele"], "rebobinar"), "rebobinar", None)
    assert result == Resultado(False, "No puedo hacer esa acción con la tele.")
