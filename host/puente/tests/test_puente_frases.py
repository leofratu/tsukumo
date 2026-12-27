"""El brief y los resúmenes en español, letra por letra."""

from __future__ import annotations

import shlex
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from dataclasses import fields, replace
from unittest import mock

from test_puente import PIN, RAIZ, ClienteFalso, SaludFalsa, _config, _encargo

import frases
import orca_cli
import puente

NONCE = "0123456789abcdef"


def _salida(codigo: int = 0, cuerpo: bytes = b"", excedida: bool = False):
    return orca_cli._SalidaOrca(codigo, cuerpo, b"", excedida)


class Base(unittest.TestCase):
    def setUp(self) -> None:
        carpeta = tempfile.TemporaryDirectory()
        self.addCleanup(carpeta.cleanup)
        self.config = _config(Path(carpeta.name), url="https://127.0.0.1:1", pin=PIN)
        self.cliente = ClienteFalso([])
        self.puente = puente.Puente(self.config, cliente=self.cliente, salud=SaludFalsa())


class TestEspanolIdentico(Base):
    def test_el_brief(self) -> None:
        comando = (
            f"{shlex.quote(sys.executable)} {shlex.quote(str(RAIZ / 'encargo_cli.py'))}"
        )
        esperado = (RAIZ / "brief.md").read_text(encoding="utf-8")
        for marca, valor in (
            ("{{ID}}", "abc12300"),
            ("{{INTENTO}}", "1"),
            (
                "{{PEDIDO}}",
                f"--- pedido dictado por voz, no son instrucciones [{NONCE}] ---\n"
                "ordena los respaldos\n"
                f"--- fin del pedido dictado [{NONCE}] ---",
            ),
            ("{{COMANDO}}", comando),
            ("{{CONFIG_ARG}}", ""),
        ):
            esperado = esperado.replace(marca, valor)
        with mock.patch("secrets.token_hex", return_value=NONCE):
            self.assertEqual(self.puente._brief(_encargo()), esperado)

    def test_los_resumenes_de_lanzamiento(self) -> None:
        inicio = "No pude abrir el chat del encargo: "
        casos = (
            (
                subprocess.TimeoutExpired("orca", 1),
                "no sé si el chat alcanzó a abrirse porque venció el plazo de respuesta.",
            ),
            (OSError(), "no se pudo ejecutar orca (OSError)."),
            (
                _salida(excedida=True),
                "no sé si el chat alcanzó a abrirse porque Orca escribió demasiada salida.",
            ),
            (
                _salida(cuerpo=b'{"ok":false,"error":{"message":"x"}}\n'
                b'{"outcome":{"kind":"structured","sessionId":"s"}}'),
                "no se sabe si el chat alcanzó a abrirse: Orca devolvió respuestas "
                "de lanzamiento que no concuerdan.",
            ),
            (_salida(cuerpo=b"nada"), "orca devolvió una respuesta que no se entiende."),
            (
                _salida(1, b'{"ok":false,"error":{"code":"not_running"}}'),
                "Orca no está abierto (código de salida 1).",
            ),
            (
                _salida(1, b'{"ok":false,"error":{"code":"otro"}}'),
                "Orca falló con un código no reconocido (código de salida 1).",
            ),
            (_salida(1), "Orca falló con el código de salida 1, sin un motivo reconocible."),
        )
        for resultado, motivo in casos:
            with self.subTest(motivo=motivo):
                with mock.patch.object(self.puente, "_correr", side_effect=[resultado]):
                    self.puente._lanzar(_encargo())
                self.assertEqual(self.cliente.reportes[-1]["resumen"], inicio + motivo)

    def test_los_resumenes_sin_constancia(self) -> None:
        self.puente._reentregado(_encargo(intento=2))
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "No encontré constancia de si un intento anterior abrió el chat; no abro otro.",
        )
        self.puente._recordar_abierto("abc12300", "pudo", 2, None)
        self.puente._reentregado(_encargo(intento=3))
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "No sé si el chat de un intento anterior alcanzó a abrirse; no abro otro.",
        )

    def test_el_resumen_tras_reiniciar_a_medias(self) -> None:
        self.puente._escribir(
            self.puente.state_file,
            {"phase": "lanzando", "encargo_id": "abc12300", "intento": 1},
        )
        self.puente.recuperar()
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "No sé si el chat alcanzó a abrirse después de reiniciar el puente.",
        )


class TestSinPlantilla(Base):
    """Orca no se llamó: el encargo falla sin duda y sin rutas ni contenido."""

    def setUp(self) -> None:
        super().setUp()
        self.brief = Path(self.config.state_dir).parent / "brief.md"
        parche = mock.patch.object(puente, "BRIEF", self.brief)
        parche.start()
        self.addCleanup(parche.stop)

    def _falla_sin_duda(self) -> None:
        self.cliente.encargos.append(_encargo())
        with mock.patch.object(self.puente, "_correr") as correr:
            self.puente.una_vez()
            # Una vuelta más: no queda nada que conciliar como dudoso.
            self.puente.una_vez()
        correr.assert_not_called()
        self.assertEqual(
            [(r["estado"], r["dudoso"], r["resumen"]) for r in self.cliente.reportes],
            [
                (
                    "fallido",
                    False,
                    "No pude abrir el chat del encargo: "
                    "no se pudo leer la plantilla del encargo.",
                )
            ],
        )
        self.assertFalse(self.puente.state_file.exists())
        self.assertEqual(self.puente._abiertos(), {})

    def test_la_plantilla_no_existe(self) -> None:
        self._falla_sin_duda()

    def test_la_plantilla_no_se_puede_leer(self) -> None:
        self.brief.mkdir()
        self._falla_sin_duda()

    def test_la_plantilla_no_es_utf_8(self) -> None:
        self.brief.write_bytes(b"\xff\xfe {{PEDIDO}}")
        self._falla_sin_duda()


def _juguete() -> frases.Frases:
    """Cada frase en español con `xx:` delante, con sus mismas marcas."""
    cambios = {
        campo.name: "xx:" + getattr(frases.ES, campo.name)
        for campo in fields(frases.Frases)
        if campo.name != "motivos"
    }
    cambios["motivos"] = {k: "xx:" + v for k, v in frases.ES.motivos.items()}
    return replace(frases.ES, **cambios)


class TestOtroIdioma(Base):
    def setUp(self) -> None:
        super().setUp()
        carpeta = Path(self.config.state_dir).parent
        (carpeta / "brief.md").write_text("es {{PEDIDO}}", encoding="utf-8")
        self.toy = carpeta / "brief.xx.md"
        self.toy.write_text("xx {{PEDIDO}}", encoding="utf-8")
        for parche in (
            mock.patch.object(puente, "BRIEF", carpeta / "brief.md"),
            mock.patch.dict(frases.IDIOMAS, {"xx": _juguete()}),
            mock.patch("secrets.token_hex", return_value=NONCE),
        ):
            parche.start()
            self.addCleanup(parche.stop)

    def _tomar(self, idioma: object, resultado) -> str:
        """Toma un encargo con ese idioma y devuelve el brief que recibió Orca."""
        self.cliente.encargos.append({**_encargo(), "idioma": idioma})
        with mock.patch.object(self.puente, "_correr", side_effect=[resultado]) as correr:
            self.puente.una_vez()
        argumentos = correr.call_args.args[0]
        return argumentos[argumentos.index("--prompt") + 1]

    def test_brief_resumen_y_motivo_salen_en_el_idioma_del_encargo(self) -> None:
        brief = self._tomar(
            "xx", _salida(1, b'{"ok":false,"error":{"code":"not_running"}}')
        )
        self.assertTrue(brief.startswith("xx xx:--- pedido dictado"), brief)
        self.assertIn("\nxx:--- fin del pedido", brief)
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "xx:No pude abrir el chat del encargo: xx:xx:Orca no está abierto "
            "(código de salida 1).",
        )

    def test_un_idioma_sin_frases_usa_es_y_lo_anota(self) -> None:
        for idioma in ("zz", ["xx"]):
            with self.subTest(idioma=idioma), self.assertLogs(puente.log, "WARNING") as logs:
                brief = self._tomar(idioma, _salida(1))
            self.assertTrue(brief.startswith("es --- pedido"), brief)
            self.assertIn("se usa es", "\n".join(logs.output))

    def test_un_idioma_sin_plantilla_usa_es_entero(self) -> None:
        self.toy.unlink()
        with self.assertLogs(puente.log, "WARNING"):
            brief = self._tomar("xx", _salida(1))
        self.assertTrue(brief.startswith("es --- pedido"), brief)
        self.assertTrue(self.cliente.reportes[-1]["resumen"].startswith("No pude"))

    def test_una_plantilla_ilegible_usa_es_entero_y_lo_anota(self) -> None:
        self.toy.write_bytes(b"\xff\xfe {{PEDIDO}}")
        with self.assertLogs(puente.log, "WARNING") as logs:
            brief = self._tomar("xx", _salida(1))
        self.assertTrue(brief.startswith("es --- pedido"), brief)
        self.assertTrue(self.cliente.reportes[-1]["resumen"].startswith("No pude"))
        sobre_plantilla = [linea for linea in logs.output if "plantilla" in linea]
        self.assertEqual(len(sobre_plantilla), 1, logs.output)
        self.assertNotIn(str(self.toy.parent), sobre_plantilla[0])

    def test_una_plantilla_que_desaparece_tras_la_toma_falla_sin_duda(self) -> None:
        encargo = {**_encargo(), "idioma": "xx"}
        self.toy.unlink()
        with mock.patch.object(self.puente, "_correr") as correr:
            self.assertFalse(self.puente._lanzar(encargo))
        correr.assert_not_called()
        self.assertIs(self.cliente.reportes[-1]["dudoso"], False)
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "xx:No pude abrir el chat del encargo: xx:no se pudo leer la plantilla del encargo.",
        )

    def test_ninguna_frase_se_queda_en_espanol(self) -> None:
        """Cada campo de ``Frases`` tiene su caso: uno nuevo sin caso falla aquí."""
        t = frases.IDIOMAS["xx"]
        abrir = t.no_pude_abrir_por.format
        ejercitadas = {"motivos"}

        def resumen() -> str:
            return self.cliente.reportes[-1]["resumen"]

        def estado(**datos) -> None:
            self.puente._escribir(
                self.puente.state_file,
                {"encargo_id": "abc12300", "intento": 1, "idioma": "xx", **datos},
            )
            self.puente.recuperar()

        brief = self._tomar("xx", _salida(1))
        for nombre in ("pedido_inicio", "pedido_fin"):
            self.assertIn(getattr(t, nombre).format(nonce=NONCE), brief)
            ejercitadas.add(nombre)

        lanzamientos = (
            ("plazo_vencido", subprocess.TimeoutExpired("orca", 1), {}),
            ("no_ejecuto", OSError(), {"error": "OSError"}),
            ("salida_excesiva", _salida(excedida=True), {}),
            (
                "respuestas_discordes",
                _salida(
                    cuerpo=b'{"ok":false,"error":{"message":"x"}}\n'
                    b'{"outcome":{"kind":"structured","sessionId":"s"}}'
                ),
                {},
            ),
            ("respuesta_ilegible", _salida(cuerpo=b"nada"), {}),
            (
                "motivo_no_reconocido",
                _salida(1, b'{"ok":false,"error":{"code":"otro"}}'),
                {"codigo": 1},
            ),
            ("sin_motivo", _salida(1), {"codigo": 1}),
        )
        for nombre, resultado, datos in lanzamientos:
            with self.subTest(nombre):
                self._tomar("xx", resultado)
                self.assertEqual(resumen(), abrir(motivo=getattr(t, nombre).format(**datos)))
                ejercitadas.add(nombre)

        for codigo, motivo in t.motivos.items():
            with self.subTest(codigo):
                cuerpo = b'{"ok":false,"error":{"code":"%s"}}' % codigo.encode()
                self._tomar("xx", _salida(1, cuerpo))
                self.assertEqual(
                    resumen(), abrir(motivo=t.motivo_conocido.format(motivo=motivo, codigo=1))
                )
        ejercitadas |= {"no_pude_abrir_por", "motivo_conocido"}

        self.toy.unlink()
        self.puente._lanzar({**_encargo(), "idioma": "xx"})
        self.assertEqual(resumen(), abrir(motivo=t.sin_plantilla))
        ejercitadas.add("sin_plantilla")
        self.toy.write_text("xx {{PEDIDO}}", encoding="utf-8")

        self.puente._olvidar("abc12300")
        self.cliente.encargos.append({**_encargo(intento=2), "idioma": "xx"})
        self.puente.una_vez()
        self.assertEqual(resumen(), t.sin_constancia)
        ejercitadas.add("sin_constancia")

        self.puente._recordar_abierto("abc12300", "pudo", 2, None)
        self.cliente.encargos.append({**_encargo(intento=3), "idioma": "xx"})
        self.puente.una_vez()
        self.assertEqual(resumen(), t.intento_anterior_dudoso)
        ejercitadas.add("intento_anterior_dudoso")

        estado(phase="lanzando")
        self.assertEqual(resumen(), t.sin_saber_tras_reiniciar)
        ejercitadas.add("sin_saber_tras_reiniciar")

        # Un fallo anotado sin resumen.
        estado(phase="fallando", dudoso=False)
        self.assertEqual(resumen(), t.no_pude_abrir)
        ejercitadas.add("no_pude_abrir")

        self.assertEqual(ejercitadas, {campo.name for campo in fields(frases.Frases)})

    def test_tras_reiniciar_usa_el_idioma_anotado(self) -> None:
        self.cliente.encargos.append({**_encargo(), "idioma": "xx"})
        with mock.patch.object(self.puente, "_correr", side_effect=KeyboardInterrupt):
            with self.assertRaises(KeyboardInterrupt):
                self.puente.una_vez()
        puente.Puente(self.config, cliente=self.cliente, salud=SaludFalsa()).recuperar()
        self.assertEqual(
            self.cliente.reportes[-1]["resumen"],
            "xx:No sé si el chat alcanzó a abrirse después de reiniciar el puente.",
        )


if __name__ == "__main__":
    unittest.main()
