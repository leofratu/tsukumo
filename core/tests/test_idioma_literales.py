"""Ninguna frase hablada en español vive fuera de `idiomas/`.

Se cuenta como frase un texto con dos o más palabras separadas por espacios, con
una palabra y al menos un hueco (f-string, `.format`, suma o `join`), o una sola
palabra con mayúscula inicial y punto. Las sumas y los `join` de literales se
miran como un solo texto. No se cuentan, por ir a quien opera Core: los
docstrings, los argumentos de `log.*` y `config_log.*`, los `raise` de `OPERATIVOS`,
los archivos de arranque de `OPERADOR` y los textos de `EXENTAS`. Los identificadores del protocolo
(`mañana`, `pasado_mañana`, `lunes`) son de una sola palabra y no cuentan.

Una palabra suelta y las expresiones regulares no se detectan: se revisan a mano.
"""

from __future__ import annotations

import ast
import re
from pathlib import Path

import pytest

PAQUETE = Path(__file__).resolve().parents[1] / "nucleo"
# Solo cargan la configuración y arrancan: todo lo que escriben es para la consola.
# Rutas dentro de `nucleo/`.
OPERADOR = {"__main__.py", "config.py", "tablas.py", "tlsutil.py"}
OPERATIVOS = {"ValueError", "RuntimeError", "ConfigError", "FileExistsError"}
REGISTROS = {"log", "config_log"}
# Los dos `OSError` del archivo corrupto de recordatorios: solo llegan al registro.
EXENTAS = {
    ("recordatorios.py", "no quedan nombres para respaldar el archivo corrupto"),
    ("recordatorios.py", "no se pudo respaldar el archivo corrupto: {}"),
}
# Formatos de protocolo, con `{}` en cada hueco: eventos SSE y cabecera de autorización.
PROTOCOLO = {"event: {}\ndata: {}\n\n", "Bearer {}"}
_UNA_FRASE = re.compile(r"[¿¡]?[A-ZÁÉÍÓÚÑ][a-záéíóúñ]+[.!?]")
_FORMATO = re.compile(r"\{\w*(?:\.\w+|\[\w+\])*(?:![rsa])?(?::[^{}]*)?\}")
_HUECO = "\x00"  # lo que se rellena al ejecutar


def _es_frase(texto: str) -> bool:
    if texto.replace(_HUECO, "{}") in PROTOCOLO:
        return False
    plantilla = _FORMATO.sub(_HUECO, texto)
    # Una palabra pegada a un hueco (`sensor.{x}`) es un identificador, no cuenta.
    palabras = [p for p in plantilla.split() if p.strip(".,;:!?¿¡«»()\"'").isalpha()]
    minimo = 1 if _HUECO in plantilla else 2
    return len(palabras) >= minimo or _UNA_FRASE.fullmatch(texto) is not None


def _para_el_operador(nodo: ast.AST) -> bool:
    if isinstance(nodo, ast.Call) and isinstance(nodo.func, ast.Attribute):
        return isinstance(nodo.func.value, ast.Name) and nodo.func.value.id in REGISTROS
    if isinstance(nodo, ast.Raise) and isinstance(nodo.exc, ast.Call):
        return isinstance(nodo.exc.func, ast.Name) and nodo.exc.func.id in OPERATIVOS
    # Un docstring o cualquier texto suelto: no llega a nadie.
    return isinstance(nodo, ast.Expr) and isinstance(nodo.value, ast.Constant)


def _juntar(separador: str, nodos: list[ast.expr]) -> tuple[str, list[ast.AST]] | None:
    """El texto que forman `nodos` y lo que queda por revisar dentro de sus huecos."""
    armados = [_armar(nodo) for nodo in nodos]
    if all(armado is None for armado in armados):
        return None
    texto = separador.join(armado[0] if armado else _HUECO for armado in armados)
    resto = [
        hijo
        for nodo, armado in zip(nodos, armados)
        for hijo in (armado[1] if armado else [nodo])
    ]
    return texto, resto


def _armar(nodo: ast.AST) -> tuple[str, list[ast.AST]] | None:
    """El texto de un literal, una f-string, una suma o un join; None si no hay."""
    if isinstance(nodo, ast.Constant):
        return (nodo.value, []) if isinstance(nodo.value, str) else None
    if isinstance(nodo, ast.JoinedStr):
        partes = [v.value if isinstance(v, ast.FormattedValue) else v for v in nodo.values]
        return _juntar("", partes) or (_HUECO * len(partes), partes)
    if isinstance(nodo, ast.BinOp) and isinstance(nodo.op, ast.Add):
        return _juntar("", [nodo.left, nodo.right])
    if (
        isinstance(nodo, ast.Call)
        and isinstance(nodo.func, ast.Attribute)
        and nodo.func.attr == "join"
        and isinstance(nodo.func.value, ast.Constant)
        and isinstance(nodo.func.value.value, str)
        and len(nodo.args) == 1
        and isinstance(nodo.args[0], (ast.List, ast.Tuple))
    ):
        return _juntar(nodo.func.value.value, nodo.args[0].elts)
    return None


def _frases(nodo: ast.AST) -> list[str]:
    if _para_el_operador(nodo):
        return []
    armado = _armar(nodo)
    if armado is None:
        return [frase for hijo in ast.iter_child_nodes(nodo) for frase in _frases(hijo)]
    texto, resto = armado
    propia = [texto.replace(_HUECO, "{}")] if _es_frase(texto) else []
    return propia + [frase for hijo in resto for frase in _frases(hijo)]


def _con_frases(paquete: Path) -> set[str]:
    rutas = {ruta.relative_to(paquete).as_posix(): ruta for ruta in paquete.rglob("*.py")}
    return {
        nombre
        for nombre, ruta in rutas.items()
        if not nombre.startswith("idiomas/")
        and nombre not in OPERADOR
        and any(
            (nombre, frase) not in EXENTAS
            for frase in _frases(ast.parse(ruta.read_text(encoding="utf-8")))
        )
    }


def test_el_criterio_distingue_lo_hablado() -> None:
    codigo = '''
"""Un docstring cualquiera."""
log.info("esto es para el registro")
raise ValueError("esto es para la consola")
DIAS = ("mañana", "pasado_mañana", "miércoles")
a = "Listo."
b = f"el {dia} de {mes}"
raise HoraInvalida("esa hora ya pasó")
'''
    assert _frases(ast.parse(codigo)) == ["Listo.", "el {} de {}", "esa hora ya pasó"]


@pytest.mark.parametrize(
    ("codigo", "frases"),
    [
        # Lo que hay dentro de los huecos de una f-string.
        ("f\"{'no pude hacerlo' if x else 'ya estaba hecho'}\"", ["no pude hacerlo", "ya estaba hecho"]),
        ("f\"{n}: {d.get(k, 'no sé cuál')}\"", ["no sé cuál"]),
        # Una palabra y un hueco.
        ('f"Listo, {n}."', ["Listo, {}."]),
        ('f"Apagado {n}"', ["Apagado {}"]),
        ('f"de {area}"', ["de {}"]),
        ('"Apagado {nombre}".format(nombre=n)', ["Apagado {nombre}"]),
        ('a = "{} de {}"', ["{} de {}"]),
        # Sumas y join de literales: un solo texto.
        ('"no " + "puedo"', ["no puedo"]),
        ('"Apagué " + nombre + " ahora"', ["Apagué {} ahora"]),
        ('" ".join(["no", "pude"])', ["no pude"]),
        ('" ".join(("Apagado", nombre))', ["Apagado {}"]),
        # Nada de esto se dice.
        ('f"sensor.{nombre}"', []),
        ('f"{base}/v1/{ruta}"', []),
        ('a + b', []),
        ('"".join(partes)', []),
        ('raise ConfigError(f"{seccion} tiene que ser texto")', []),
        ('config_log.warning("medido contra la API")', []),
    ],
)
def test_el_criterio_sigue_huecos_sumas_y_join(codigo: str, frases: list[str]) -> None:
    assert _frases(ast.parse(codigo)) == frases


def test_los_archivos_del_operador_se_nombran_por_su_ruta(tmp_path: Path) -> None:
    (tmp_path / "tipos").mkdir()
    for nombre in ("config.py", "tipos/config.py"):
        (tmp_path / nombre).write_text('a = "no pude hacerlo"\n', encoding="utf-8")
    assert _con_frases(tmp_path) == {"tipos/config.py"}


def test_ningun_archivo_tiene_frases_fuera_de_idiomas() -> None:
    sin_mudar = sorted(_con_frases(PAQUETE))
    assert not sin_mudar, f"frases fuera de idiomas/: {sin_mudar}"


def test_un_oserror_nuevo_en_espanol_hace_fallar_la_guarda(tmp_path: Path) -> None:
    exento = 'raise OSError("no quedan nombres para respaldar el archivo corrupto")\n'
    (tmp_path / "recordatorios.py").write_text(exento, encoding="utf-8")
    (tmp_path / "otro.py").write_text(exento, encoding="utf-8")
    assert _con_frases(tmp_path) == {"otro.py"}
    nuevo = exento + 'raise OSError("no pude leer el archivo")\n'
    (tmp_path / "recordatorios.py").write_text(nuevo, encoding="utf-8")
    assert _con_frases(tmp_path) == {"otro.py", "recordatorios.py"}
