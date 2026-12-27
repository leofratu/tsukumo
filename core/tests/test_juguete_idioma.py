"""El generador del idioma de juguete y su comprobación, con cada forma de texto."""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass
import re
from types import MappingProxyType

import pytest

from juguete_idioma import campos_dichos, juguete_de


@dataclass(frozen=True)
class _Area:
    frase: str
    lugares: Mapping[str, str]
    verbos: tuple[str, ...]
    negaciones: frozenset[str]
    orden: re.Pattern[str]
    donde: Callable[..., str]


@dataclass(frozen=True)
class _Textos:
    luz: _Area
    tipos: Mapping[str, _Area]


AREA = _Area(
    frase="La luz {donde} no responde.",
    lugares=MappingProxyType({"living": "del living"}),
    verbos=("apagué", "encendí"),
    negaciones=frozenset({"no", "nunca"}),
    orden=re.compile(r"^(?P<verbo>apaga) la (luz)$", re.IGNORECASE),
    donde=lambda area: f"de {area}",
)


def test_cada_forma_queda_con_su_marca_y_sin_espanol() -> None:
    zz = juguete_de(_Textos(luz=AREA, tipos=MappingProxyType({"toldo": AREA}))).luz

    assert zz.frase == "⟦luz.frase⟧ {donde}"
    assert dict(zz.lugares) == {"living": "⟦luz.lugares.living⟧"}
    assert zz.verbos == ("⟦luz.verbos.0⟧", "⟦luz.verbos.1⟧")
    assert zz.negaciones == {"⟦luz.negaciones.0⟧", "⟦luz.negaciones.1⟧"}
    assert zz.donde("living", n=2) == "⟦luz.donde⟧ living 2"


def test_el_patron_de_juguete_solo_calza_con_su_marca() -> None:
    orden = juguete_de(_Textos(luz=AREA, tipos={})).luz.orden

    assert orden.search("apaga la luz") is None
    calce = orden.search("antes ⟦luz.orden⟧ después")
    # Los grupos siguen ahí, vacíos, para el código que los pide.
    assert (calce.group("verbo"), calce.group(2)) == ("", "")
    assert orden.flags & re.IGNORECASE


def test_un_tipo_colgado_del_mapa_tambien_se_genera() -> None:
    zz = juguete_de(_Textos(luz=AREA, tipos={"toldo": AREA}))
    assert zz.tipos["toldo"].frase == "⟦tipos.toldo.frase⟧ {donde}"


def test_un_valor_que_no_es_texto_no_se_genera() -> None:
    with pytest.raises(TypeError, match="luz.frase"):
        juguete_de(_Textos(luz=_Area(3, {}, (), frozenset(), AREA.orden, AREA.donde), tipos={}))


def test_los_datos_declarados_no_cuentan_como_espanol() -> None:
    dichas = ["⟦luz.donde⟧ living", "⟦luz.frase⟧ 18:05 ⟦luz.verbos.0⟧"]
    assert campos_dichos(dichas, "luz", datos=["living"]) == {"donde", "frase", "verbos"}


@pytest.mark.parametrize(
    ("frase", "datos"),
    [("⟦luz.frase⟧ living", []), ("⟦luz.frase⟧ livingroom", ["living"]), ("apagada", [])],
)
def test_una_palabra_fuera_de_las_marcas_hace_fallar(frase: str, datos: list[str]) -> None:
    with pytest.raises(AssertionError):
        campos_dichos([frase], "luz", datos=datos)
