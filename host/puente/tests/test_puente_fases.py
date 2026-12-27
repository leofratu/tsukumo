"""Tabla de lo que el puente deja en disco por fase, respuesta de Core y de Orca.

Todo pasa por ``Puente.una_vez`` y se mira en los archivos de estado. Lo falso
está en la frontera de la biblioteca estándar (``HTTPSConnection`` y ``Popen``),
así que no depende de en qué módulo viva cada función.

Los comentarios ``DEFECTO`` marcan comportamiento actual que parece un error: se
fija tal como está.
"""

from __future__ import annotations

import contextlib
import dataclasses
import http.client
import json
import os
from pathlib import Path
import ssl
import subprocess
import sys
import tempfile
from typing import NamedTuple
import unittest
from unittest import mock

RAIZ = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(RAIZ))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import puente  # noqa: E402

from test_puente import CERT, PIN, SaludFalsa, _config  # noqa: E402

DER = ssl.PEM_cert_to_DER_cert(CERT.read_text(encoding="ascii"))
ID = "0a1b2c3d"
OTRO_ID = "4e5f6a7b"
SESION = "orca_1"
ESPACIO = "repo::/nada/espacio"
TOMAR = "tomar"


def _j(datos: object) -> bytes:
    return json.dumps(datos).encode("utf-8")


# --- respuestas de Core a un reporte -----------------------------------------

RESPUESTAS: dict[str, tuple[int, bytes] | type[Exception]] = {
    "200": (200, _j({"estado": "trabajando"})),
    "200-ilegible": (200, b"esto no es json"),
    "404-encargo": (404, _j({"error": "encargo_not_found"})),
    "404-ruta": (404, b"{}"),
    "409": (409, _j({"error": "conflict"})),
    "400": (400, b"{}"),
    "401": (401, b"{}"),
    "503": (503, b"{}"),
    "corte": http.client.RemoteDisconnected,
    "agotado": TimeoutError,
    # La conexión se rechaza en connect(): el reporte no llega a enviarse.
    "caido": ConnectionRefusedError,
}
ACEPTA = ("200", "200-ilegible")
SIN_CORE = ("404-ruta", "401", "corte", "agotado", "caido")
RECHAZA = ("404-encargo", "409", "400", "503")
# Lo que dice el aviso cuando un fallo retenido frena la toma.
FRENO = "mientras tanto no se toman encargos nuevos"


# --- lo que hace Orca en cada ejecución --------------------------------------

def _emite(salida: str, codigo: int = 0) -> str:
    return f"printf '%s' '{salida}'; exit {codigo}"


def _error(codigo: str, **extra: object) -> str:
    return json.dumps({"ok": False, "error": {"code": codigo}, **extra})


_BIEN = json.dumps(
    {
        "ok": True,
        "result": {
            "worktree": {"id": ESPACIO, "path": "/nada/ruta"},
            "launch": {"outcome": {"sessionId": SESION}},
        },
    }
)

ORCA: dict[str, object] = {
    "bien": _emite(_BIEN),
    "bien-sin-sesion": _emite(json.dumps({"ok": True, "result": {}})),
    "ok-falso": _emite(_error("runtime_error")),
    "no-encontrado": _emite(_error("selector_not_found"), 1),
    "desconocido": _emite(_error("agent_session_operation_unknown"), 1),
    "ilegible-0": _emite("nada que entender"),
    "ilegible-1": _emite("nada que entender", 1),
    "senal": "kill -9 $$",
    "demasiada": "head -c 1100000 /dev/zero",
    "con-operacion": _emite(_error("runtime_timeout", operationId="op_1"), 1),
    "con-sesion": _emite(
        _error("runtime_error", operationId="op_1", sessionId="orca_9"), 1
    ),
    "ambiguo": _emite(
        '{"ok": true, "operationId": "op_1"}\n{"ok": false, "operationId": "op_1"}'
    ),
    "ambiguo-sin-operacion": _emite('{"ok": true}\n{"ok": false}'),
    # Se levantan en la frontera de Popen: sin esperas ni carreras.
    "agotado": subprocess.TimeoutExpired("orca", 1),
    "no-ejecuta": FileNotFoundError("orca"),
}


class Reinicio(BaseException):
    """El proceso del puente muere en este punto."""


ORCA["reinicio"] = Reinicio()


class _Respuesta:
    def __init__(self, estado: int, cuerpo: bytes) -> None:
        self.status = estado
        self._cuerpo = cuerpo

    def read(self) -> bytes:
        return self._cuerpo


class _Zocalo:
    def getpeercert(self, binary_form: bool = False) -> bytes:
        return DER


_MARCAS = ("started", "cuando", "abierto")


def _sin_marcas(datos: object) -> object:
    if isinstance(datos, dict):
        return {k: _sin_marcas(v) for k, v in datos.items() if k not in _MARCAS}
    if isinstance(datos, list):
        return [_sin_marcas(v) for v in datos]
    return datos


class Mundo:
    """Core y Orca falsos alrededor de un directorio de estado real."""

    def __init__(self, tmp: Path) -> None:
        self.config = _config(tmp, url="https://core.invalid:8443", pin=PIN)
        self.estado_dir = self.config.state_dir
        self.respuesta = "200"
        self.tomar: tuple[int, bytes] | type[Exception] = (204, b"")
        self.orca: list[str] = []
        self.enviado: list[object] = []
        self.lanzamientos: list[str | None] = []
        self.muere_al_reportar = False
        # Con Core caído: si aún ha de entregar la toma antes de caerse, y las
        # conexiones que rechazó.
        self.cae_tras_la_toma = False
        self.rechazadas = 0
        self._popen_real = subprocess.Popen

    def __enter__(self) -> "Mundo":
        mundo = self

        class Conexion:
            def __init__(self, *_args, **_kwargs) -> None:
                self.sock = None

            def connect(self) -> None:
                if mundo.respuesta == "caido" and not mundo.cae_tras_la_toma:
                    mundo.rechazadas += 1
                    raise RESPUESTAS["caido"]("falla simulada")
                self.sock = _Zocalo()

            def request(self, metodo, ruta, body=None, headers=None) -> None:
                self.pedido = (metodo, ruta, body)

            def getresponse(self) -> _Respuesta:
                return mundo._responder(*self.pedido)

            def close(self) -> None:
                pass

        self._parches = [
            mock.patch.object(http.client, "HTTPSConnection", Conexion),
            mock.patch.object(subprocess, "Popen", self._popen),
        ]
        for parche in self._parches:
            parche.start()
        return self

    def __exit__(self, *_args) -> None:
        for parche in reversed(self._parches):
            parche.stop()

    def _responder(self, metodo: str, ruta: str, cuerpo: bytes | None) -> _Respuesta:
        if metodo == "GET":
            # Consulta del cierre de chats: sin respuesta útil no cierra nada.
            return _Respuesta(503, b"{}")
        if ruta == "/v1/puente/tomar":
            self.enviado.append(TOMAR)
            self.cae_tras_la_toma = False
            guion = self.tomar
        else:
            self.enviado.append((ruta.rsplit("/", 1)[1], json.loads(cuerpo)))
            if self.muere_al_reportar:
                raise Reinicio()
            guion = RESPUESTAS[self.respuesta]
        if isinstance(guion, type):
            raise guion("falla simulada")
        return _Respuesta(*guion)

    def _popen(self, argumentos, **opciones):
        if argumentos[0] == "/bin/sh":  # la segunda pasada por el parche
            return self._popen_real(argumentos, **opciones)
        if argumentos[1:3] != ["worktree", "create"]:
            raise AssertionError(f"ejecución no prevista: {argumentos[:3]}")
        operacion = None
        if "--retry-launch" in argumentos:
            operacion = argumentos[argumentos.index("--retry-launch") + 1]
        self.lanzamientos.append(operacion)
        guion = ORCA[self.orca.pop(0)]
        if isinstance(guion, BaseException):
            raise guion
        return self._popen_real(["/bin/sh", "-c", guion], **opciones)

    def entregar(self, intento: int, encargo_id: str = ID) -> None:
        self.tomar = (200, _j({"id": encargo_id, "texto": "tarea de prueba", "intento": intento}))

    def puente(self) -> puente.Puente:
        return puente.Puente(self.config, salud=SaludFalsa())

    def vuelta(self, instancia: puente.Puente | None = None) -> list[object]:
        """Una vuelta; sin instancia, con un puente recién arrancado."""
        self.enviado = []
        self.rechazadas = 0
        (instancia or self.puente()).una_vez()
        return self.enviado

    def escribir(self, nombre: str, datos: object) -> None:
        self.estado_dir.mkdir(parents=True, exist_ok=True)
        texto = datos if isinstance(datos, str) else json.dumps(datos)
        (self.estado_dir / nombre).write_text(texto, encoding="utf-8")

    def disco(self) -> dict[str, object]:
        if not self.estado_dir.exists():
            return {}
        return {
            ruta.name: _sin_marcas(json.loads(ruta.read_text(encoding="utf-8")))
            for ruta in sorted(self.estado_dir.iterdir())
            if ruta.suffix not in (".lock", ".tmp")
        }


# --- contenidos esperados ----------------------------------------------------

def _reporte(estado: str, intento: int, *, resumen="", sesion=None, dudoso=False):
    cuerpo = {
        "estado": estado,
        "resumen": resumen,
        "intento": intento,
        "reportante": "puente",
        "dudoso": dudoso,
    }
    if sesion is not None:
        cuerpo["orca_session_id"] = sesion
    return (ID, cuerpo)


def _trabajando(intento: int = 1, sesion: str | None = SESION):
    return _reporte("trabajando", intento, sesion=sesion)


def _fallido(resumen: str, dudoso: bool, intento: int = 1):
    return _reporte("fallido", intento, resumen=resumen, dudoso=dudoso)


def _lanzando(intento: int = 1) -> dict:
    return {"phase": "lanzando", "encargo_id": ID, "intento": intento}


def _reportando(intento: int = 1, sesion: str | None = SESION) -> dict:
    return {
        "phase": "reportando",
        "encargo_id": ID,
        "intento": intento,
        "orca_session_id": sesion,
    }


def _fallando(resumen: str, dudoso: bool, intento: int = 1) -> dict:
    return {
        "phase": "fallando",
        "encargo_id": ID,
        "intento": intento,
        "resumen": resumen,
        "dudoso": dudoso,
    }


def _registro(estado: str, intento: int = 1, sesion: str | None = None) -> dict:
    return {ID: {"estado": estado, "intento": intento, "orca_session_id": sesion}}


def _espacios(intento: int = 1) -> dict:
    return {
        "espacios": {
            ID: [
                {
                    "encargo_id": ID,
                    "intento": intento,
                    "worktree_id": ESPACIO,
                    "orca_session_id": SESION,
                    "ruta": "/nada/ruta",
                }
            ]
        }
    }


def _archivos(lanzamiento=None, abiertos=None, intento=1, espacios=None) -> dict:
    archivos: dict[str, object] = {"intentos.json": {ID: {"intento": intento}}}
    if lanzamiento is not None:
        archivos["lanzamiento.json"] = lanzamiento
    if abiertos is not None:
        archivos["abiertos.json"] = abiertos
    if espacios is not None:
        archivos["espacios.json"] = espacios
    return archivos


ABRIR = "No pude abrir el chat del encargo: "
NO_ENCONTRADO = ABRIR + "no se encontró el proyecto o el worktree (código de salida 1)."
VENCIDO = ABRIR + "no sé si el chat alcanzó a abrirse porque venció el plazo de respuesta."
TRAS_REINICIO = "No sé si el chat alcanzó a abrirse después de reiniciar el puente."
SIN_CONSTANCIA = (
    "No encontré constancia de si un intento anterior abrió el chat; no abro otro."
)
DUDA_ANTERIOR = "No sé si el chat de un intento anterior alcanzó a abrirse; no abro otro."


class Celda(NamedTuple):
    """Lo que queda después de la vuelta y si la siguiente vuelve a tomar."""

    archivos: dict
    reporte: tuple
    toma: bool
    # Si la vuelta siguiente reenvía el pendiente y lo cierra: lo que deja.
    cierra: dict | None = None


def _tabla(
    acepta: Celda,
    sin_core: Celda,
    rechaza: Celda,
    pasajero: Celda | None = None,
) -> dict[str, Celda]:
    tabla = {nombre: acepta for nombre in ACEPTA}
    tabla.update({nombre: sin_core for nombre in SIN_CORE})
    tabla.update({nombre: rechaza for nombre in RECHAZA})
    if pasajero is not None:
        tabla["503"] = pasajero
    return tabla


class _ConMundo(unittest.TestCase):
    def mundo(self) -> Mundo:
        carpeta = tempfile.TemporaryDirectory()
        self.addCleanup(carpeta.cleanup)
        mundo = Mundo(Path(carpeta.name))
        mundo.__enter__()
        self.addCleanup(mundo.__exit__)
        return mundo

    def setUp(self) -> None:
        # Los avisos del puente no son parte de la tabla.
        parche = mock.patch.object(puente.log, "disabled", True)
        parche.start()
        self.addCleanup(parche.stop)

    def comprobar_siguientes(
        self, mundo: Mundo, instancia: puente.Puente, celda: Celda
    ) -> None:
        """Otra vuelta del mismo puente y otra tras reiniciar: ni Orca ni cambios.

        Al final Core vuelve a entregar el encargo: nunca se abre otro chat.
        """
        lanzados = len(mundo.lanzamientos)
        if celda.cierra is not None:
            mundo.tomar = (204, b"")
            self.comprobar_envios(
                mundo,
                mundo.vuelta(instancia),
                [celda.reporte, TOMAR],
                Celda(celda.cierra, celda.reporte, True),
            )
            self.assertEqual(mundo.disco(), celda.cierra)
            celda = Celda(celda.cierra, celda.reporte, True)
        pendiente = "lanzamiento.json" in celda.archivos
        esperado = [celda.reporte] if pendiente else []
        if celda.toma:
            esperado.append(TOMAR)
        mundo.tomar = (204, b"")
        for nombre, actual in (("mismo puente", instancia), ("reinicio", None)):
            with self.subTest(vuelta=nombre):
                self.comprobar_envios(mundo, mundo.vuelta(actual), esperado, celda)
                self.assertEqual(mundo.disco(), celda.archivos)
                self.assertEqual(len(mundo.lanzamientos), lanzados)
        mundo.entregar(9)
        mundo.orca = ["bien"]
        mundo.vuelta()
        self.assertEqual(len(mundo.lanzamientos), lanzados)

    def comprobar_envios(
        self, mundo: Mundo, enviado: list, esperado: list, celda: Celda
    ) -> None:
        """Con Core caído el reporte se intenta, pero nunca se envía."""
        caido = mundo.respuesta == "caido"
        if caido:
            esperado = [envio for envio in esperado if envio != celda.reporte]
        self.assertEqual(enviado, esperado)
        intenta = caido and "lanzamiento.json" in celda.archivos
        self.assertEqual(mundo.rechazadas, 1 if intenta else 0)


# --- 1. fase pendiente × respuesta de Core × reinicio ------------------------

def _morir_al_escribir(mundo: Mundo, fase: str):
    real = os.replace

    def reemplazar(origen, destino):
        if Path(destino).name == "lanzamiento.json":
            if json.loads(Path(origen).read_text(encoding="utf-8"))["phase"] == fase:
                raise Reinicio()
        return real(origen, destino)

    return mock.patch.object(os, "replace", reemplazar)


def _preparar_fase(mundo: Mundo, caso: unittest.TestCase, origen: str) -> Mundo:
    """Deja en disco el pendiente de ``origen`` haciendo correr el puente."""
    mundo.entregar(1)
    mundo.respuesta = "corte"
    if origen == "lanzando":
        mundo.orca = ["reinicio"]
        with caso.assertRaises(Reinicio):
            mundo.vuelta()
    elif origen == "lanzando-con-chat":
        mundo.orca = ["bien"]
        with _morir_al_escribir(mundo, "reportando"), caso.assertRaises(Reinicio):
            mundo.vuelta()
    else:
        mundo.orca = [
            {"reportando": "bien", "fallando": "no-encontrado", "fallando-dudoso": "agotado"}[origen]
        ]
        mundo.vuelta()
    mundo.tomar = (204, b"")
    return mundo


@contextlib.contextmanager
def _escuchar(caso: unittest.TestCase):
    """Los avisos del puente, que el resto de estas pruebas silencia."""
    with mock.patch.object(puente.log, "disabled", False):
        with caso.assertLogs(puente.log, "WARNING") as registro:
            yield registro


class TestFasePendiente(_ConMundo):
    """El estado previo lo deja el propio puente, no se escribe a mano."""

    def _preparar(self, origen: str) -> Mundo:
        return _preparar_fase(self.mundo(), self, origen)

    def _recorrer(self, origen: str, antes: dict, tabla: dict[str, Celda]) -> None:
        self.assertEqual(set(tabla), set(RESPUESTAS))
        for respuesta, celda in tabla.items():
            with self.subTest(origen=origen, respuesta=respuesta):
                mundo = self._preparar(origen)
                self.assertEqual(mundo.disco(), antes)
                lanzados = len(mundo.lanzamientos)
                mundo.respuesta = respuesta
                instancia = mundo.puente()
                esperado = [celda.reporte] + ([TOMAR] if celda.toma else [])
                self.comprobar_envios(mundo, mundo.vuelta(instancia), esperado, celda)
                self.assertEqual(mundo.disco(), celda.archivos)
                self.assertEqual(len(mundo.lanzamientos), lanzados)
                self.comprobar_siguientes(mundo, instancia, celda)

    def test_lanzando(self) -> None:
        antes = _archivos(_lanzando())
        reporte = _fallido(TRAS_REINICIO, True)
        pudo = _registro("pudo")
        self._recorrer(
            "lanzando",
            antes,
            _tabla(
                acepta=Celda(_archivos(abiertos={}), reporte, True),
                sin_core=Celda(_archivos(_lanzando(), pudo), reporte, False),
                rechaza=Celda(_archivos(abiertos=pudo), reporte, True),
                pasajero=Celda(_archivos(_lanzando(), pudo), reporte, False),
            ),
        )

    def test_lanzando_con_el_chat_ya_anotado(self) -> None:
        # El puente murió entre anotar el chat y pasar a "reportando".
        antes = _archivos(_lanzando(), _registro("abierto", 1, SESION), espacios=_espacios())
        abierto = _registro("abierto", 1, SESION)
        reporte = _trabajando()
        soltado = Celda(_archivos(abiertos=abierto, espacios=_espacios()), reporte, True)
        retenido = Celda(_archivos(_reportando(), abierto, espacios=_espacios()), reporte, False)
        self._recorrer(
            "lanzando-con-chat",
            antes,
            _tabla(acepta=soltado, sin_core=retenido, rechaza=soltado, pasajero=retenido),
        )

    def test_reportando(self) -> None:
        abierto = _registro("abierto", 1, SESION)
        antes = _archivos(_reportando(), abierto, espacios=_espacios())
        reporte = _trabajando()
        soltado = Celda(_archivos(abiertos=abierto, espacios=_espacios()), reporte, True)
        self._recorrer(
            "reportando",
            antes,
            _tabla(
                acepta=soltado,
                sin_core=Celda(antes, reporte, False),
                rechaza=soltado,
                pasajero=Celda(antes, reporte, False),
            ),
        )

    def test_fallando_sin_duda(self) -> None:
        antes = _archivos(_fallando(NO_ENCONTRADO, False))
        reporte = _fallido(NO_ENCONTRADO, False)
        self._recorrer(
            "fallando",
            antes,
            _tabla(
                # No había constancia: abiertos.json ni se crea.
                acepta=Celda(_archivos(), reporte, True),
                sin_core=Celda(antes, reporte, False),
                rechaza=Celda(_archivos(), reporte, True),
                pasajero=Celda(antes, reporte, False),
            ),
        )

    def test_fallando_dudoso(self) -> None:
        antes = _archivos(_fallando(VENCIDO, True), _registro("pudo"))
        reporte = _fallido(VENCIDO, True)
        self._recorrer(
            "fallando-dudoso",
            antes,
            _tabla(
                acepta=Celda(_archivos(abiertos={}), reporte, True),
                sin_core=Celda(antes, reporte, False),
                rechaza=Celda(_archivos(abiertos=_registro("pudo")), reporte, True),
                pasajero=Celda(antes, reporte, False),
            ),
        )

    def test_un_estado_que_no_se_entiende_no_manda_ni_lanza_ni_cambia(self) -> None:
        casos = {
            "fase desconocida": json.dumps({"phase": "rara", "encargo_id": ID, "intento": 1}),
            "sin fase": json.dumps({"encargo_id": ID, "intento": 1}),
            "sin intento": json.dumps({"phase": "lanzando", "encargo_id": ID}),
            "roto": "{roto",
            "lista": "[]",
        }
        for nombre, texto in casos.items():
            with self.subTest(caso=nombre):
                mundo = self.mundo()
                mundo.escribir("lanzamiento.json", texto)
                mundo.entregar(1)
                for _ in range(2):
                    self.assertEqual(mundo.vuelta(), [])
                    self.assertEqual(
                        (mundo.estado_dir / "lanzamiento.json").read_text(encoding="utf-8"), texto
                    )
                self.assertEqual(mundo.lanzamientos, [])

    def test_un_fallo_retenido_no_lo_pisa_el_encargo_siguiente(self) -> None:
        chat = {"id": OTRO_ID, "estado": "listo", "intento": 1, "resumen": "hecho"}
        for origen in ("lanzando", "fallando", "fallando-dudoso"):
            with self.subTest(origen=origen):
                mundo = self._preparar(origen)
                lanzados = len(mundo.lanzamientos)
                retenido = mundo.disco()["lanzamiento.json"]
                mundo.escribir("reportes-pendientes.json", {"reportes": [chat]})
                mundo.respuesta = "503"
                mundo.entregar(1, OTRO_ID)
                mundo.orca = ["bien"]
                instancia = mundo.puente()
                for _ in range(2):
                    with _escuchar(self) as registro:
                        enviado = mundo.vuelta(instancia)
                    avisos = [linea for linea in registro.output if FRENO in linea]
                    self.assertEqual(len(avisos), 1)
                    # No toma, pero la cola de los chats se sigue intentando.
                    self.assertEqual([envio[0] for envio in enviado], [ID, OTRO_ID])
                    self.assertEqual(mundo.disco()["lanzamiento.json"], retenido)
                    self.assertEqual(len(mundo.lanzamientos), lanzados)
                mundo.respuesta = "200"
                enviado = mundo.vuelta(instancia)
                self.assertEqual(enviado[0][0], ID)
                self.assertEqual(enviado[0][1]["estado"], "fallido")
                self.assertIn(TOMAR, enviado)
                self.assertEqual(len(mundo.lanzamientos), lanzados + 1)
                self.assertNotIn("lanzamiento.json", mundo.disco())
                mundo.entregar(2)
                mundo.vuelta(instancia)
                self.assertEqual(len(mundo.lanzamientos), lanzados + 1)

    def test_un_fallo_con_400_no_frena_el_encargo_siguiente(self) -> None:
        # Core nunca aceptará ese reporte: se suelta, con aviso y sin el pedido.
        mundo = self._preparar("fallando")
        mundo.respuesta = "400"
        mundo.entregar(1, OTRO_ID)
        mundo.orca = ["bien"]
        with _escuchar(self) as registro:
            enviado = mundo.vuelta()
        avisos = "\n".join(registro.output)
        self.assertNotIn(FRENO, avisos)
        self.assertIn(f"encargo {ID}; no lo aceptará nunca y se suelta", avisos)
        self.assertNotIn("tarea de prueba", avisos)
        self.assertEqual([enviado[0], enviado[1]], [_fallido(NO_ENCONTRADO, False), TOMAR])
        self.assertEqual(enviado[2][0], OTRO_ID)
        self.assertNotIn("lanzamiento.json", mundo.disco())


# --- 1b. los reportes que salen de una toma ----------------------------------

class TestTomaYReporte(_ConMundo):
    """Primera respuesta al lanzar y los tres caminos del reentregado."""

    def _recorrer(self, preparar, intento: int, lanzados: int, tabla: dict[str, Celda]) -> None:
        self.assertEqual(set(tabla), set(RESPUESTAS))
        for respuesta, celda in tabla.items():
            with self.subTest(respuesta=respuesta):
                mundo = self.mundo()
                preparar(mundo)
                mundo.entregar(intento)
                mundo.respuesta = respuesta
                mundo.cae_tras_la_toma = respuesta == "caido"
                instancia = mundo.puente()
                self.comprobar_envios(
                    mundo, mundo.vuelta(instancia), [TOMAR, celda.reporte], celda
                )
                self.assertEqual(mundo.disco(), celda.archivos)
                self.assertEqual(mundo.lanzamientos, [None] * lanzados)
                self.comprobar_siguientes(mundo, instancia, celda)

    def test_reporte_trabajando_al_lanzar(self) -> None:
        def preparar(mundo: Mundo) -> None:
            mundo.orca = ["bien"]

        abierto = _registro("abierto", 1, SESION)
        soltado = Celda(_archivos(abiertos=abierto, espacios=_espacios()), _trabajando(), True)
        retenido = Celda(
            _archivos(_reportando(), abierto, espacios=_espacios()), _trabajando(), False
        )
        self._recorrer(
            preparar,
            intento=1,
            lanzados=1,
            tabla=_tabla(
                acepta=soltado, sin_core=retenido, rechaza=soltado, pasajero=retenido
            ),
        )

    def test_reporte_fallido_al_lanzar(self) -> None:
        casos = (
            ("no-encontrado", NO_ENCONTRADO, False, None, _archivos()),
            ("agotado", VENCIDO, True, _registro("pudo"), _archivos(abiertos={})),
        )
        for orca, resumen, dudoso, abiertos, aceptado in casos:
            with self.subTest(orca=orca):
                reporte = _fallido(resumen, dudoso)
                retenido = _archivos(_fallando(resumen, dudoso), abiertos)
                self._recorrer(
                    lambda mundo, orca=orca: mundo.orca.append(orca),
                    intento=1,
                    lanzados=1,
                    tabla=_tabla(
                        acepta=Celda(aceptado, reporte, True),
                        sin_core=Celda(retenido, reporte, False),
                        rechaza=Celda(
                            retenido, reporte, True, cierra=_archivos(abiertos=abiertos)
                        ),
                        pasajero=Celda(retenido, reporte, False),
                    ),
                )

    def test_reentregado_sin_constancia(self) -> None:
        reporte = _fallido(SIN_CONSTANCIA, True, 2)
        retenido = _archivos(_fallando(SIN_CONSTANCIA, True, 2), intento=2)
        self._recorrer(
            lambda mundo: None,
            intento=2,
            lanzados=0,
            tabla=_tabla(
                acepta=Celda(_archivos(intento=2), reporte, True),
                sin_core=Celda(retenido, reporte, False),
                rechaza=Celda(retenido, reporte, True, cierra=_archivos(intento=2)),
                pasajero=Celda(retenido, reporte, False),
            ),
        )

    def test_reentregado_con_chat_abierto(self) -> None:
        viejo = _registro("abierto", 1, SESION)

        def preparar(mundo: Mundo) -> None:
            mundo.escribir("abiertos.json", {ID: {**viejo[ID], "cuando": 4e9}})
            mundo.escribir("espacios.json", _espacios())

        reporte = _trabajando(2)
        # El espacio pasa al intento nuevo aunque Core no acepte el reporte.
        espacios = _espacios(2)
        retenido = Celda(
            _archivos(_reportando(2), viejo, intento=2, espacios=espacios), reporte, False
        )
        self._recorrer(
            preparar,
            intento=2,
            lanzados=0,
            tabla=_tabla(
                acepta=Celda(
                    _archivos(abiertos=_registro("abierto", 2, SESION), intento=2, espacios=espacios),
                    reporte,
                    True,
                ),
                sin_core=retenido,
                # Core no lo acepta, pero el chat sigue abierto: queda con el intento nuevo.
                rechaza=Celda(
                    _archivos(abiertos=_registro("abierto", 2, SESION), intento=2, espacios=espacios),
                    reporte,
                    True,
                ),
                pasajero=retenido,
            ),
        )

    def test_reentregado_que_pudo_abrirse(self) -> None:
        def preparar(mundo: Mundo) -> None:
            mundo.escribir("abiertos.json", {ID: {**_registro("pudo")[ID], "cuando": 4e9}})

        reporte = _fallido(DUDA_ANTERIOR, True, 2)
        retenido = _archivos(_fallando(DUDA_ANTERIOR, True, 2), _registro("pudo"), intento=2)
        self._recorrer(
            preparar,
            intento=2,
            lanzados=0,
            tabla=_tabla(
                acepta=Celda(_archivos(abiertos={}, intento=2), reporte, True),
                sin_core=Celda(retenido, reporte, False),
                rechaza=Celda(
                    retenido, reporte, True, cierra=_archivos(abiertos=_registro("pudo"), intento=2)
                ),
                pasajero=Celda(retenido, reporte, False),
            ),
        )

    def test_respuestas_a_la_toma(self) -> None:
        sin_encargo: dict[str, object] = {
            "204": (204, b""),
            **{nombre: RESPUESTAS[nombre] for nombre in (*SIN_CORE, *RECHAZA)},
        }
        for nombre, guion in sin_encargo.items():
            with self.subTest(respuesta=nombre):
                mundo = self.mundo()
                mundo.tomar = guion
                enviado = [TOMAR]
                if nombre == "caido":
                    mundo.respuesta, enviado = "caido", []
                for _ in range(2):
                    self.assertEqual(mundo.vuelta(), enviado)
                    self.assertEqual(mundo.rechazadas, int(nombre == "caido"))
                    self.assertEqual(mundo.disco(), {})
                self.assertEqual(mundo.lanzamientos, [])

    def test_una_toma_con_200_ilegible_es_una_respuesta_mala_de_core(self) -> None:
        cuerpos = {
            "no es json": RESPUESTAS["200-ilegible"][1],
            "no es utf-8": b"\xff\xfe",
            "número desmesurado": b'{"intento": 1' + b"0" * 5000 + b"}",
        }
        for nombre, cuerpo in cuerpos.items():
            with self.subTest(cuerpo=nombre):
                mundo = self.mundo()
                mundo.tomar = (200, cuerpo)
                for _ in range(2):
                    with _escuchar(self) as registro:
                        self.assertEqual(mundo.vuelta(), [TOMAR])
                    self.assertIn("encargo ilegible", "\n".join(registro.output))
                    self.assertEqual(mundo.disco(), {})
                self.assertEqual(mundo.lanzamientos, [])

    def test_un_trabajando_con_503_llega_cuando_core_contesta(self) -> None:
        def reentregado(mundo: Mundo) -> None:
            mundo.escribir("abiertos.json", {ID: {**_registro("abierto", 1, SESION)[ID], "cuando": 4e9}})
            mundo.escribir("espacios.json", _espacios())

        casos = (
            ("al lanzar", lambda mundo: mundo.orca.append("bien"), 1, 1),
            ("reentregado", reentregado, 2, 0),
        )
        for nombre, preparar, intento, lanzados in casos:
            with self.subTest(caso=nombre):
                mundo = self.mundo()
                preparar(mundo)
                mundo.entregar(intento)
                mundo.respuesta = "503"
                instancia = mundo.puente()
                mundo.vuelta(instancia)
                mundo.tomar = (204, b"")
                # La recuperación también recibe un 503 y conserva el pendiente.
                self.assertEqual(mundo.vuelta(instancia), [_trabajando(intento)])
                mundo.respuesta = "200"
                self.assertEqual(mundo.vuelta(), [_trabajando(intento), TOMAR])
                self.assertEqual(
                    mundo.disco(),
                    _archivos(
                        abiertos=_registro("abierto", intento, SESION),
                        intento=intento,
                        espacios=_espacios(intento),
                    ),
                )
                self.assertEqual(len(mundo.lanzamientos), lanzados)


# --- 1c. el puente muere mientras reporta -------------------------------------

class TestMuereAlReportar(_ConMundo):
    """El reporte sale y el proceso muere antes de saber qué respondió Core."""

    def _comprobar(
        self, mundo: Mundo, primera: list, reenvio: list, queda: dict, despues: dict
    ) -> None:
        """``reenvio`` es lo que manda, antes de tomar, el puente ya reiniciado."""
        mundo.muere_al_reportar = True
        mundo.enviado = []
        lanzados = len(mundo.lanzamientos)
        with self.assertRaises(Reinicio):
            mundo.puente().una_vez()
        self.assertEqual(mundo.enviado, primera)
        self.assertEqual(mundo.disco(), queda)
        ejecutados = len(mundo.lanzamientos)
        self.assertEqual(ejecutados - lanzados, len(mundo.orca_previsto))
        mundo.muere_al_reportar = False
        mundo.respuesta = "200"
        mundo.tomar = (204, b"")
        self.assertEqual(mundo.vuelta(), [*reenvio, TOMAR])
        self.assertEqual(mundo.disco(), despues)
        self.assertEqual(len(mundo.lanzamientos), ejecutados)

    def _al_tomar(
        self,
        preparar,
        intento: int,
        orca: list,
        reporte: tuple,
        queda: dict,
        despues: dict,
    ) -> None:
        mundo = self.mundo()
        preparar(mundo)
        mundo.entregar(intento)
        mundo.orca = list(orca)
        mundo.orca_previsto = orca
        self._comprobar(mundo, [TOMAR, reporte], [reporte], queda, despues)

    def test_al_lanzar_bien(self) -> None:
        abierto = _registro("abierto", 1, SESION)
        self._al_tomar(
            lambda mundo: None,
            1,
            ["bien"],
            _trabajando(),
            _archivos(_reportando(), abierto, espacios=_espacios()),
            _archivos(abiertos=abierto, espacios=_espacios()),
        )

    def test_al_lanzar_fallido(self) -> None:
        casos = (
            ("no-encontrado", NO_ENCONTRADO, False, None, _archivos()),
            ("agotado", VENCIDO, True, _registro("pudo"), _archivos(abiertos={})),
        )
        for orca, resumen, dudoso, abiertos, despues in casos:
            with self.subTest(orca=orca):
                self._al_tomar(
                    lambda mundo: None,
                    1,
                    [orca],
                    _fallido(resumen, dudoso),
                    _archivos(_fallando(resumen, dudoso), abiertos),
                    despues,
                )

    def test_reentregado_sin_constancia(self) -> None:
        self._al_tomar(
            lambda mundo: None,
            2,
            [],
            _fallido(SIN_CONSTANCIA, True, 2),
            _archivos(_fallando(SIN_CONSTANCIA, True, 2), intento=2),
            _archivos(intento=2),
        )

    def test_reentregado_con_chat_abierto(self) -> None:
        viejo = _registro("abierto", 1, SESION)

        def preparar(mundo: Mundo) -> None:
            mundo.escribir("abiertos.json", {ID: {**viejo[ID], "cuando": 4e9}})
            mundo.escribir("espacios.json", _espacios())

        espacios = _espacios(2)
        self._al_tomar(
            preparar,
            2,
            [],
            _trabajando(2),
            _archivos(_reportando(2), viejo, intento=2, espacios=espacios),
            _archivos(abiertos=_registro("abierto", 2, SESION), intento=2, espacios=espacios),
        )

    def test_reentregado_que_pudo_abrirse(self) -> None:
        def preparar(mundo: Mundo) -> None:
            mundo.escribir("abiertos.json", {ID: {**_registro("pudo")[ID], "cuando": 4e9}})

        self._al_tomar(
            preparar,
            2,
            [],
            _fallido(DUDA_ANTERIOR, True, 2),
            _archivos(_fallando(DUDA_ANTERIOR, True, 2), _registro("pudo"), intento=2),
            _archivos(abiertos={}, intento=2),
        )

    def test_al_recuperar(self) -> None:
        abierto = _registro("abierto", 1, SESION)
        pudo = _registro("pudo")
        casos = (
            (
                "lanzando",
                _fallido(TRAS_REINICIO, True),
                _archivos(_lanzando(), pudo),
                _archivos(abiertos={}),
            ),
            (
                "lanzando-con-chat",
                _trabajando(),
                _archivos(_reportando(), abierto, espacios=_espacios()),
                _archivos(abiertos=abierto, espacios=_espacios()),
            ),
            (
                "reportando",
                _trabajando(),
                _archivos(_reportando(), abierto, espacios=_espacios()),
                _archivos(abiertos=abierto, espacios=_espacios()),
            ),
            (
                "fallando",
                _fallido(NO_ENCONTRADO, False),
                _archivos(_fallando(NO_ENCONTRADO, False)),
                _archivos(),
            ),
            (
                "fallando-dudoso",
                _fallido(VENCIDO, True),
                _archivos(_fallando(VENCIDO, True), pudo),
                _archivos(abiertos={}),
            ),
        )
        for origen, reporte, queda, despues in casos:
            with self.subTest(origen=origen):
                mundo = _preparar_fase(self.mundo(), self, origen)
                mundo.orca_previsto = []
                self._comprobar(mundo, [reporte], [reporte], queda, despues)


# --- 2. respuesta ambigua de Orca al lanzar ----------------------------------

class Fin(NamedTuple):
    """Cómo termina un lanzamiento: trabajando, o fallido con resumen y duda."""

    resumen: str | None
    dudoso: bool = False
    sesion: str | None = None
    espacio: bool = False


def _salida(codigo: object) -> str:
    return f"Orca falló con el código de salida {codigo}, sin un motivo reconocible."


BIEN = Fin(None, sesion=SESION, espacio=True)
SIN_SESION = Fin(None)
NO_CONCUERDAN = ABRIR + (
    "no se sabe si el chat alcanzó a abrirse: Orca devolvió respuestas "
    "de lanzamiento que no concuerdan."
)
ILEGIBLE = ABRIR + "orca devolvió una respuesta que no se entiende."
DEMASIADA = ABRIR + "no sé si el chat alcanzó a abrirse porque Orca escribió demasiada salida."
NO_SE_SABE = ABRIR + (
    "no se sabe si el chat alcanzó a abrirse, así que no se repite el lanzamiento "
    "(código de salida 1)."
)
ERROR_0 = ABRIR + "Orca devolvió un error (código de salida 0)."
ERROR_1 = ABRIR + "Orca devolvió un error (código de salida 1)."
NO_A_TIEMPO = ABRIR + "Orca no respondió a tiempo (código de salida 1)."
NO_EJECUTA = ABRIR + "no se pudo ejecutar orca (FileNotFoundError)."

PRIMERA: dict[str, Fin] = {
    "bien": BIEN,
    "bien-sin-sesion": SIN_SESION,
    "ok-falso": Fin(ERROR_0),
    "no-encontrado": Fin(NO_ENCONTRADO),
    "desconocido": Fin(NO_SE_SABE, True),
    "ilegible-0": Fin(ILEGIBLE, True),
    "ilegible-1": Fin(ABRIR + _salida(1)),
    "senal": Fin(ABRIR + _salida(-9), True),
    "demasiada": Fin(DEMASIADA, True),
    "con-sesion": Fin(ERROR_1, True),
    "ambiguo-sin-operacion": Fin(NO_CONCUERDAN, True),
    "agotado": Fin(VENCIDO, True),
    "no-ejecuta": Fin(NO_EJECUTA),
}
REINTENTAN = ("con-operacion", "ambiguo")
# Tras --retry-launch no hay tercer intento y todo fallo es dudoso.
SEGUNDA: dict[str, Fin] = {
    nombre: fin if fin.resumen is None else fin._replace(dudoso=True)
    for nombre, fin in PRIMERA.items()
} | {
    "con-operacion": Fin(NO_A_TIEMPO, True),
    "ambiguo": Fin(NO_CONCUERDAN, True),
}


class TestRespuestaDeOrca(_ConMundo):
    def test_la_tabla_cubre_todas_las_respuestas_de_orca(self) -> None:
        self.assertEqual(set(PRIMERA) | set(REINTENTAN), set(ORCA) - {"reinicio"})
        self.assertEqual(set(SEGUNDA), set(ORCA) - {"reinicio"})

    def _comprobar(self, guiones: list[str], operaciones: list, fin: Fin) -> None:
        espacios = _espacios() if fin.espacio else None
        if fin.resumen is None:
            reporte = _trabajando(sesion=fin.sesion)
            abierto = _registro("abierto", 1, fin.sesion)
            aceptado = _archivos(abiertos=abierto, espacios=espacios)
            retenido = _archivos(_reportando(sesion=fin.sesion), abierto, espacios=espacios)
        else:
            reporte = _fallido(fin.resumen, fin.dudoso)
            abierto = _registro("pudo") if fin.dudoso else None
            aceptado = _archivos(abiertos={} if fin.dudoso else None)
            retenido = _archivos(_fallando(fin.resumen, fin.dudoso), abierto)
        for respuesta, celda in (
            ("200", Celda(aceptado, reporte, True)),
            ("corte", Celda(retenido, reporte, False)),
        ):
            with self.subTest(guiones=guiones, respuesta=respuesta):
                mundo = self.mundo()
                mundo.entregar(1)
                mundo.orca = list(guiones)
                mundo.respuesta = respuesta
                instancia = mundo.puente()
                self.assertEqual(mundo.vuelta(instancia), [TOMAR, reporte])
                self.assertEqual(mundo.lanzamientos, operaciones)
                self.assertEqual(mundo.disco(), celda.archivos)
                self.comprobar_siguientes(mundo, instancia, celda)

    def test_una_sola_ejecucion(self) -> None:
        for nombre, fin in PRIMERA.items():
            self._comprobar([nombre], [None], fin)

    def test_con_retry_launch(self) -> None:
        for primera in REINTENTAN:
            for segunda, fin in SEGUNDA.items():
                self._comprobar([primera, segunda], [None, "op_1"], fin)


# --- 3. nunca dos chats ------------------------------------------------------

class TestNuncaDosChats(_ConMundo):
    """Recorre todas las secuencias de hasta cuatro pasos, con reinicio entre ellos.

    Cada paso es una vuelta: qué entrega Core al tomar (cada entrega sube el
    intento, también la que se pierde), qué responde al reporte, qué hace Orca y
    en qué punto muere el puente. Como un puente recién arrancado solo depende
    del disco, dos secuencias que llegan al mismo disco se siguen una vez.

    La entrega «perdida» no se ejecuta: una toma que falla deja el mismo disco
    que una sin encargo, así que se deriva de «nada» subiendo el intento.
    """

    PASOS = 4
    ENTREGAS = ("encargo", "nada")
    # Un representante de cada forma en que el puente trata la respuesta; las
    # tablas de arriba ya recorren todas, una por una.
    RESPUESTAS = ("200", "corte", "404-encargo", "400", "503")
    ORCAS = ("bien", "no-encontrado", "agotado", "con-operacion", "ambiguo-sin-operacion")

    def _pasos(self, mundo: Mundo, disco: dict, intento: int, abiertos: int):
        """Ejecuta cada paso posible desde un disco y devuelve dónde queda."""
        for entrega in self.ENTREGAS:
            reportes = list(self.RESPUESTAS)
            while reportes:
                respuesta = reportes.pop(0)
                muertes: list[object] = [None, "al reportar", 1]
                while muertes:
                    muerte = muertes.pop(0)
                    orcas = [self.ORCAS[0]]
                    while orcas:
                        orca = orcas.pop(0)
                        self._restaurar(mundo, disco)
                        murio, escrituras = self._paso(
                            mundo, intento, entrega, respuesta, orca, muerte
                        )
                        if mundo.lanzamientos and orca == self.ORCAS[0]:
                            # Solo importa lo que hace Orca si se ejecuta.
                            orcas = list(self.ORCAS[1:])
                        reporto = any(envio != TOMAR for envio in mundo.enviado)
                        if muerte is None and not reporto and respuesta == self.RESPUESTAS[0]:
                            # Sin reporte, la respuesta de Core no cambia nada.
                            reportes = []
                        tomo = TOMAR in mundo.enviado
                        nuevos = abiertos + mundo.lanzamientos.count(None)
                        capturado = self._capturar(mundo)
                        yield (
                            (entrega, respuesta, orca, muerte),
                            capturado,
                            intento + (entrega == "encargo" and tomo),
                            nuevos,
                        )
                        if entrega == "nada" and tomo:
                            yield (
                                ("perdida", respuesta, orca, muerte),
                                capturado,
                                intento + 1,
                                nuevos,
                            )
                    if isinstance(muerte, int) and murio:
                        muertes.append(muerte + 1)

    def _paso(self, mundo, intento, entrega, respuesta, orca, muerte):
        mundo.respuesta = respuesta
        if entrega == "encargo":
            mundo.entregar(intento + 1)
        else:
            mundo.tomar = (204, b"")
        # Con --retry-launch la segunda ejecución sale bien.
        mundo.orca = [orca, "bien"]
        mundo.lanzamientos = []
        mundo.muere_al_reportar = muerte == "al reportar"
        real = os.replace
        escrituras = 0

        def reemplazar(origen, destino):
            nonlocal escrituras
            escrituras += 1
            if escrituras == muerte:
                raise Reinicio()
            return real(origen, destino)

        try:
            with mock.patch.object(os, "replace", reemplazar):
                mundo.vuelta()
        except Reinicio:
            return True, escrituras
        return False, escrituras

    def _capturar(self, mundo: Mundo) -> dict:
        if not mundo.estado_dir.exists():
            return {}
        return {
            ruta.name: ruta.read_text(encoding="utf-8")
            for ruta in mundo.estado_dir.iterdir()
            if ruta.suffix not in (".lock", ".tmp")
        }

    def _restaurar(self, mundo: Mundo, disco: dict) -> None:
        if mundo.estado_dir.exists():
            for ruta in mundo.estado_dir.iterdir():
                ruta.unlink()
        for nombre, texto in disco.items():
            mundo.escribir(nombre, texto)

    def test_ninguna_secuencia_lanza_dos_chats(self) -> None:
        mundo = self.mundo()
        # fsync no cambia lo que se lee y multiplica la duración del recorrido.
        parche = mock.patch.object(os, "fsync", lambda _fd: None)
        parche.start()
        self.addCleanup(parche.stop)

        def clave(disco: dict, intento: int, abiertos: int) -> str:
            limpio = {n: _sin_marcas(json.loads(t)) for n, t in disco.items()}
            return json.dumps([limpio, intento, abiertos], sort_keys=True)

        frontera = [({}, 0, 0, ())]
        vistos = {clave({}, 0, 0)}
        con_chat = 0
        for _ in range(self.PASOS):
            siguiente = []
            for disco, intento, abiertos, camino in frontera:
                for paso, nuevo, nuevo_intento, nuevos in self._pasos(
                    mundo, disco, intento, abiertos
                ):
                    # Un solo chat por encargo, así que tampoco dos por intento.
                    # --retry-launch repite la misma operación: no cuenta.
                    if nuevos > 1:
                        self.fail(f"dos chats con la secuencia {(*camino, paso)}")
                    huella = clave(nuevo, nuevo_intento, nuevos)
                    if huella in vistos:
                        continue
                    vistos.add(huella)
                    con_chat += nuevos
                    siguiente.append((nuevo, nuevo_intento, nuevos, (*camino, paso)))
            frontera = siguiente
        # Que el recorrido no esté vacío: llegó al cuarto paso y abrió chats.
        self.assertTrue(frontera)
        self.assertGreater(con_chat, 0)


class TestSinIntentos(_ConMundo):
    """intentos.json no decide ningún lanzamiento: perderlo no abre otro chat."""

    def test_perder_el_intento_no_lanza_otra_vez(self) -> None:
        for perdida in (None, "{roto", {}):
            for historial in (True, False):
                with self.subTest(perdida=perdida, historial=historial):
                    mundo = self.mundo()
                    mundo.entregar(1)
                    mundo.orca = ["bien"]
                    mundo.vuelta()
                    archivo = mundo.estado_dir / "intentos.json"
                    if perdida is None:
                        archivo.unlink()
                    else:
                        mundo.escribir("intentos.json", perdida)
                    if not historial:
                        (mundo.estado_dir / "abiertos.json").unlink()
                    mundo.entregar(2)
                    mundo.vuelta()
                    self.assertEqual(len(mundo.lanzamientos), 1)


if __name__ == "__main__":
    unittest.main()
