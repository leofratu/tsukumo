"""Los bloques repetidos de los paquetes del televisor siguen siendo iguales.

Lee los YAML como texto: corre solo con la biblioteca estandar y pytest.
"""

from __future__ import annotations

import pathlib
import re
from collections import Counter

PAQUETES = pathlib.Path(__file__).resolve().parents[1] / "modulos"
TELE = PAQUETES / "tele" / "asistente_tele.yaml"
COPIAS_MINIMAS = 8
GUARDAS_MINIMAS = 6

# (donde empieza, lineas sin la sangria comun)
Bloque = tuple[str, int, list[str]]


def _lineas(ruta: pathlib.Path) -> list[str]:
    return ruta.read_text(encoding="utf-8").splitlines()


def _sangria(linea: str) -> int:
    return len(linea) - len(linea.lstrip(" "))


def _fin(lineas: list[str], inicio: int, sangria: int) -> int:
    """Primera linea no vacia desde `inicio` con sangria menor o igual."""
    for i in range(inicio, len(lineas)):
        if lineas[i].strip() and _sangria(lineas[i]) <= sangria:
            return i
    return len(lineas)


def _recortar(lineas: list[str], inicio: int, fin: int, sangria: int) -> list[str]:
    bloque = [linea[sangria:].rstrip() for linea in lineas[inicio:fin]]
    while bloque and not bloque[-1]:
        bloque.pop()
    return bloque


def _copias_entidad_tv(ruta: pathlib.Path) -> list[Bloque]:
    lineas = _lineas(ruta)
    copias = []
    for i, linea in enumerate(lineas):
        if linea.strip().startswith("entidad_tv:"):
            sangria = _sangria(linea)
            fin = _fin(lineas, i + 1, sangria)
            copias.append((ruta.name, i + 1, _recortar(lineas, i, fin, sangria)))
    return copias


def _parejas_de_guardas(ruta: pathlib.Path) -> list[Bloque]:
    """Las dos primeras ramas del `choose` que sigue a cada `entidad_tv`."""
    lineas = _lineas(ruta)
    parejas = []
    for _, numero, _ in _copias_entidad_tv(ruta):
        choose = next(
            i for i in range(numero, len(lineas)) if lineas[i].strip() == "- choose:"
        )
        inicio = choose + 1
        sangria = _sangria(lineas[inicio])
        fin = _fin(lineas, _fin(lineas, inicio + 1, sangria) + 1, sangria)
        parejas.append(
            (ruta.name, inicio + 1, _recortar(lineas, inicio, fin, sangria))
        )
    return parejas


def _diferencias(bloques: list[Bloque]) -> list[str]:
    """Compara con la version mas repetida y dice la primera linea distinta."""
    versiones = Counter(tuple(lineas) for _, _, lineas in bloques)
    comun = list(versiones.most_common(1)[0][0])
    avisos = []
    for archivo, inicio, lineas in bloques:
        if lineas == comun:
            continue
        n = next(
            (i for i, (a, b) in enumerate(zip(lineas, comun)) if a != b),
            min(len(lineas), len(comun)),
        )
        hay = lineas[n].strip() if n < len(lineas) else "(fin del bloque)"
        debe = comun[n].strip() if n < len(comun) else "(fin del bloque)"
        avisos.append(
            f"{archivo}:{inicio + n} difiere (bloque de la linea {inicio}): "
            f"dice {hay!r} y las demas {debe!r}"
        )
    return avisos


def _lista_bajo(
    lineas: list[str], clave: str, desde: int = 0
) -> tuple[int, list[tuple[int, str]]]:
    """Linea de `clave` y (linea, elemento) de la lista que cuelga de ella."""
    i = next(i for i in range(desde, len(lineas)) if lineas[i].strip() == clave)
    fin = _fin(lineas, i + 1, _sangria(lineas[i]))
    elementos = [
        (n + 1, re.sub(r"^- ", "", lineas[n].strip()))
        for n in range(i + 1, fin)
        if lineas[n].strip() and not lineas[n].strip().startswith("#")
    ]
    return i + 1, elementos


def test_las_copias_de_entidad_tv_son_iguales() -> None:
    copias = [
        copia
        for ruta in sorted(PAQUETES.glob("*/*.yaml"), key=lambda r: r.name)
        for copia in _copias_entidad_tv(ruta)
    ]
    donde = ", ".join(f"{archivo}:{linea}" for archivo, linea, _ in copias)

    assert len(copias) >= COPIAS_MINIMAS, f"solo hay {len(copias)} copias: {donde}"
    avisos = _diferencias(copias)
    assert not avisos, "\n".join(avisos)


def test_las_parejas_de_guardas_de_la_tele_son_iguales() -> None:
    parejas = _parejas_de_guardas(TELE)

    assert len(parejas) >= GUARDAS_MINIMAS, f"solo hay {len(parejas)} parejas"
    avisos = _diferencias(parejas)
    assert not avisos, "\n".join(avisos)


def test_las_parejas_comparadas_son_las_guardas_del_televisor() -> None:
    texto = "\n".join(_parejas_de_guardas(TELE)[0][2])

    assert "entidad_tv is not string" in texto
    assert "entidad_tv not in integration_entities('webostv')" in texto


def test_las_opciones_del_boton_son_los_botones_permitidos() -> None:
    lineas = _lineas(TELE)
    campo = next(i for i, linea in enumerate(lineas) if linea.strip() == "boton:")
    linea_opciones, opciones = _lista_bajo(lineas, "options:", campo)
    linea_permitidos, permitidos = _lista_bajo(lineas, "botones_permitidos:")

    assert opciones, f"{TELE.name}:{linea_opciones} no tiene opciones"
    for (linea_a, a), (linea_b, b) in zip(opciones, permitidos):
        assert a == b, (
            f"{TELE.name}:{linea_a} dice {a!r} en `options` y la linea {linea_b} "
            f"dice {b!r} en `botones_permitidos`"
        )
    assert len(opciones) == len(permitidos), (
        f"{TELE.name}: `options` (linea {linea_opciones}) tiene {len(opciones)} "
        f"y `botones_permitidos` (linea {linea_permitidos}) tiene {len(permitidos)}"
    )
