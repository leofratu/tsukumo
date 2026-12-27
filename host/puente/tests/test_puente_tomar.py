"""Lo que Core responde al tomar se valida antes de lanzar o anotar nada."""

from __future__ import annotations

import json
import tempfile
import unittest
from pathlib import Path

from test_puente import PIN, CoreFalso, SaludFalsa, _config, puente

TOMAR = "/v1/puente/tomar"
MARCA = "MARCA-PRIVADA"
BUENO = {"id": "abcd1234", "texto": "ordena los respaldos", "intento": 1}


class TestTomarValida(unittest.TestCase):
    def _respuesta(self, core: CoreFalso, datos: object) -> None:
        core.respuestas[TOMAR] = (200, json.dumps(datos).encode("utf-8"))

    def test_una_respuesta_invalida_no_se_lanza_ni_se_anota(self) -> None:
        casos = {
            "id con saltos": {**BUENO, "id": f"abcd1234\n{MARCA}\n"},
            "id con espacios": {**BUENO, "id": f"x; touch {MARCA} #"},
            "id con salto final": {**BUENO, "id": "abcd1234\n"},
            "id que no es texto": {**BUENO, "id": 12345678},
            "intento cero": {**BUENO, "intento": 0},
            "intento texto": {**BUENO, "intento": MARCA},
            "intento booleano": {**BUENO, "intento": True},
            "intento decimal": {**BUENO, "intento": 1.5},
            "sin intento": {"id": "abcd1234", "texto": MARCA},
            "texto que no es texto": {**BUENO, "texto": [MARCA]},
            "sin texto": {"id": "abcd1234", "intento": 1},
            "no es objeto": [MARCA],
        }
        for nombre, datos in casos.items():
            with self.subTest(nombre), tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
                tmp = Path(carpeta)
                config = _config(tmp, url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
                self._respuesta(core, datos)
                real = puente.Puente(config, salud=SaludFalsa())
                with self.assertLogs("puente", level="INFO") as capturado:
                    # False: la vuelta termina y el bucle espera su intervalo.
                    self.assertFalse(real.una_vez())
                self.assertEqual(len(capturado.output), 1, capturado.output)
                self.assertNotIn(MARCA, capturado.output[0])
                self.assertNotIn("abcd1234", capturado.output[0])
                self.assertEqual([ruta for ruta, _ in core.visto], [TOMAR])
                self.assertEqual(list(config.state_dir.glob("*.json*")), [])

    def test_un_texto_de_mas_de_2000_caracteres_se_toma(self) -> None:
        # El largo lo limita Core, con su texto_max configurable.
        datos = {**BUENO, "intento": 7, "texto": "ñ" * 2001}
        with tempfile.TemporaryDirectory() as carpeta, CoreFalso() as core:
            config = _config(Path(carpeta), url=f"https://127.0.0.1:{core.puerto}", pin=PIN)
            self._respuesta(core, datos)
            self.assertEqual(puente.Cliente(config).tomar(), datos)


if __name__ == "__main__":
    unittest.main()
