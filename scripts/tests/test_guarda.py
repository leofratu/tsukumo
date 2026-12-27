"""Pruebas de scripts/guarda.sh sobre un repo temporal.

Los datos falsos se arman por partes para que este archivo no dispare la guarda.
"""

import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

GUARDA = Path(__file__).resolve().parents[1] / "guarda.sh"

FALSOS = {
    "ip-privada": "host = " + ".".join(["192", "168", "7", "33"]),
    "ip-privada ": "host = " + ".".join(["172", "20", "1", "2"]) + ":8123",
    "mac": "mac " + ":".join(["a4", "5e", "60", "1b", "2c", "3d"]),
    "tailnet": "https://caja.cola-rara" + ".ts" + ".net/x",
    "ruta-usuario": "path = /Us" + "ers/fulano/proyecto",
    "ruta-usuario ": "path = /ho" + "me/fulano/.ssh",
    "correo": "de fulano" + "@" + "empresa.cl",
    "serie-adb": "adb " + "-s ZX1G22" + "B7Q9 shell",
    "serie-adb ": "ADB_" + "SERIAL=ab12" + "cd34 ./cobertura.sh",
    "clave-privada": "-----BEGIN RSA " + "PRIVATE KEY-----",
    "mac  ": "mac:" + ":".join(["a4", "5e", "60", "1b", "2c", "3d"]),
    "mac   ": "tablet-" + "-".join(["a4", "5e", "60", "1b", "2c", "3d"]),
    "ip-privada  ": "vpn " + ".".join(["100", "101", "7", "33"]),
    "serie-adb  ": "adb " + "--serial ZX1G22" + "B7Q9 shell",
    "serie-adb   ": "fastboot " + "-s ZX1G22" + "B7Q9 reboot",
    "serie-adb    ": '{"serial' + '": "ZX1G22' + 'B7Q9"}',
    "ruta-usuario  ": '"C:' + "\\\\Us" + 'ers\\\\fulano"',
    "token-telegram": "bot 123456789" + ":" + "Ab1_" * 8 + "xyz",
    "tailnet ": "Caja.Cola-Rara" + ".TS" + ".NET",
}


class Guarda(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.raiz = Path(tmp.name) / "repo"
        (self.raiz / "scripts").mkdir(parents=True)
        shutil.copy(GUARDA, self.raiz / "scripts" / "guarda.sh")
        self.fuera = Path(tmp.name)
        subprocess.run(["git", "init", "-q", str(self.raiz)], check=True)

    def escribe(self, ruta, texto):
        destino = self.raiz / ruta
        destino.parent.mkdir(parents=True, exist_ok=True)
        destino.write_text(texto, encoding="utf-8")

    def excepciones(self, *lineas):
        self.escribe("scripts/guarda-excepciones.txt", "\n".join(lineas) + "\n")

    def corre(self, privada=None, gitleaks="no-instalado"):
        entorno = {k: v for k, v in os.environ.items() if k != "JARVIS_GUARDA_PRIVADA"}
        # Nunca el gitleaks del equipo: o ninguno o uno falso.
        entorno["JARVIS_GUARDA_GITLEAKS"] = str(gitleaks)
        if privada is not None:
            entorno["JARVIS_GUARDA_PRIVADA"] = str(privada)
        return subprocess.run(
            ["bash", str(self.raiz / "scripts" / "guarda.sh")],
            capture_output=True,
            text=True,
            env=entorno,
        )

    def lista(self, *terminos):
        ruta = self.fuera / "lista.txt"
        ruta.write_text("\n".join(terminos) + "\n", encoding="utf-8")
        return ruta

    def test_un_repo_limpio_pasa_y_avisa_lo_que_no_corrio(self):
        self.escribe("a.txt", "nada que ver\n")
        r = self.corre()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn("gitleaks no está instalado", r.stdout)
        self.assertIn("sin lista privada", r.stdout)

    def test_cada_dato_falso_falla_con_tipo_archivo_y_linea(self):
        for tipo, linea in FALSOS.items():
            with self.subTest(tipo=tipo):
                self.escribe("plantado.txt", "uno\n" + linea + "\n")
                r = self.corre()
                self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
                self.assertIn(f"plantado.txt:2: {tipo.strip()}", r.stdout)
                self.assertNotIn(linea, r.stdout + r.stderr)

    def test_no_confunde_marcadores_ni_codigo(self):
        self.escribe(
            "a.txt",
            'adb -s <serie> shell\n"$ADB" -s "$ADB_SERIAL" shell\n'
            "api/home/estado\n8.8.8.8 192.169.0.1\n",
        )
        r = self.corre()
        self.assertEqual(r.returncode, 0, r.stdout)

    def test_una_excepcion_cubre_solo_su_tipo_ruta_y_valor(self):
        ip = ".".join(["10", "0", "0", "8"])
        otra = ".".join(["10", "0", "0", "9"])
        self.excepciones(f"ip-privada | pruebas/* | {re.escape(ip)} | dato de prueba")
        self.escribe("pruebas/a.txt", ip + "\n")
        self.assertEqual(self.corre().returncode, 0)
        self.escribe("pruebas/a.txt", ip + " " + otra + "\n")
        self.assertIn("pruebas/a.txt:1: ip-privada", self.corre().stdout)
        self.escribe("pruebas/a.txt", ip + "\n")
        self.escribe("otra.txt", ip + "\n")
        self.assertIn("otra.txt:1: ip-privada", self.corre().stdout)

    def test_una_excepcion_de_otro_tipo_no_cubre(self):
        ip = ".".join(["10", "0", "0", "8"])
        self.excepciones(f"mac | a.txt | {re.escape(ip)} | otro tipo")
        self.escribe("a.txt", ip + "\n")
        self.assertIn("a.txt:1: ip-privada", self.corre().stdout)

    def test_el_valor_de_la_excepcion_debe_cubrir_todo_lo_hallado(self):
        self.excepciones("ip-privada | a.txt | 10 | solo un trozo")
        self.escribe("a.txt", ".".join(["10", "0", "0", "8"]) + "\n")
        self.assertIn("a.txt:1: ip-privada", self.corre().stdout)

    def test_una_excepcion_sin_motivo_es_un_error(self):
        self.excepciones("ip-privada | a.txt | *")
        r = self.corre()
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.assertIn("guarda-excepciones.txt:1", r.stderr)

    def test_el_termino_privado_se_ubica_sin_imprimirlo(self):
        self.escribe("a.txt", "uno\nvive en Villa Inventada.\n")
        r = self.corre(self.lista("# comentario", "", "villa inventada"))
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("a.txt:2: privado", r.stdout)
        self.assertNotIn("inventada", (r.stdout + r.stderr).lower())

    def test_el_termino_privado_en_el_nombre_del_archivo(self):
        self.escribe("notas-zutano.md", "nada\n")
        r = self.corre(self.lista("zutano"))
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn("privado", r.stdout)
        self.assertNotIn("zutano", r.stdout + r.stderr)

    def test_una_lista_privada_que_no_existe_es_un_error(self):
        r = self.corre(self.fuera / "no-esta.txt")
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def limpio(self, r):
        self.assertNotIn("zutano", (r.stdout + r.stderr).lower())
        self.assertNotIn("Traceback", r.stderr)

    def test_un_archivo_ilegible_no_filtra_su_nombre(self):
        self.escribe("notas-zutano.md", "nada\n")
        (self.raiz / "notas-zutano.md").chmod(0)
        r = self.corre(self.lista("zutano"))
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.assertIn("PermissionError", r.stderr)
        self.limpio(r)

    def test_unas_excepciones_ilegibles_son_un_error_sin_traza(self):
        (self.raiz / "scripts" / "guarda-excepciones.txt").write_bytes(b"\xff\n")
        r = self.corre()
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.limpio(r)

    def test_sin_git_o_sin_python_sale_con_2(self):
        for programas in (("bash", "dirname", "python3"), ("bash", "dirname")):
            with self.subTest(programas=programas):
                carpeta = Path(tempfile.mkdtemp(dir=self.fuera))
                for programa in programas:
                    (carpeta / programa).symlink_to(shutil.which(programa))
                r = subprocess.run(
                    [shutil.which("bash"), str(self.raiz / "scripts" / "guarda.sh")],
                    capture_output=True,
                    text=True,
                    env={"PATH": str(carpeta)},
                )
                self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
                self.limpio(r)

    def test_una_lista_con_bom_conserva_su_primer_termino(self):
        self.escribe("a.txt", "zutano\n")
        r = self.corre(self.lista("\ufeffzutano"))
        self.assertIn("a.txt:1: privado", r.stdout)

    def test_una_lista_solo_con_comentarios_es_un_error(self):
        r = self.corre(self.lista("# nada", ""))
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)

    def test_los_comentarios_de_la_lista_no_son_terminos(self):
        self.escribe("a.txt", "# zutano\n")
        r = self.corre(self.lista("# zutano", "mengano"))
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_un_termino_con_barra_invertida_es_un_error_sin_mostrarlo(self):
        r = self.corre(self.lista("# con \\ en comentario", "", "mengano", r"\bzutano\b"))
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.assertIn("línea 4", r.stderr)
        self.assertIn("texto literal", r.stderr)
        self.limpio(r)

    def test_un_termino_nfc_encuentra_contenido_nfd(self):
        self.escribe("a.txt", "Nun\u0303ez\n")
        r = self.corre(self.lista("nu\u00f1ez"))
        self.assertIn("a.txt:1: privado", r.stdout)

    def test_mira_utf16_latin1_y_binarios(self):
        ip = FALSOS["ip-privada"]
        casos = {
            "utf16": (ip + " zutano").encode("utf-16"),
            "utf32": (ip + " zutano").encode("utf-32"),
            "nulo": b"\0\n" + (ip + " zutano").encode(),
            "latin1": (ip + " \u00f1andu").encode("latin-1"),
        }
        for nombre, datos in casos.items():
            with self.subTest(nombre):
                (self.raiz / "dato").write_bytes(datos)
                r = self.corre(self.lista("zutano", "\u00f1andu"))
                self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
                self.assertRegex(r.stdout, r"dato:\d: ip-privada")
                self.assertRegex(r.stdout, r"dato:\d: privado")
                self.assertEqual("1 binarios" in r.stdout, nombre == "nulo")

    def test_mira_el_destino_de_un_enlace(self):
        (self.raiz / "enlace").symlink_to("/Us" + "ers/fulano/x")
        self.assertIn("enlace:1: ruta-usuario", self.corre().stdout)

    def test_un_nombre_con_un_dato_se_indica_sin_mostrarlo(self):
        ip = ".".join(["192", "168", "7", "33"])
        self.escribe(f"log-{ip}.txt", "nada\n")
        r = self.corre()
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        self.assertIn(": ip-privada (en el nombre)", r.stdout)
        self.assertNotIn(ip, r.stdout + r.stderr)

    def test_el_numero_de_archivo_es_la_linea_de_git_ls_files(self):
        self.escribe("a-versionado", "nada\n")
        subprocess.run(["git", "-C", str(self.raiz), "add", "a-versionado"], check=True)
        self.escribe("notas-zutano.md", FALSOS["correo"] + "\n")
        self.escribe("z-nuevo", "nada\n")
        r = self.corre(self.lista("zutano"))
        lista = subprocess.run(
            ["git", "-C", str(self.raiz), "ls-files", "-co", "--exclude-standard"],
            capture_output=True,
            text=True,
        ).stdout.splitlines()
        numero = lista.index("notas-zutano.md") + 1
        self.assertIn(f"archivo n.º {numero}: privado (en el nombre)", r.stdout)
        # Un hallazgo de patrón en ese archivo tampoco muestra el nombre.
        self.assertIn(f"archivo n.º {numero}:1: correo", r.stdout)
        self.limpio(r)

    def gitleaks_falso(self, informe, codigo=0):
        programa = self.fuera / "gitleaks-falso"
        argumentos = self.fuera / "argumentos"
        datos = self.fuera / "informe.json"
        datos.write_text(json.dumps(informe), encoding="utf-8")
        programa.write_text(
            f'#!/bin/sh\necho "$@" > "{argumentos}"\ncat "{datos}"\nexit {codigo}\n'
        )
        programa.chmod(0o755)
        return programa

    def test_informa_lo_de_gitleaks_y_lo_llama_sin_mostrar_claves(self):
        self.escribe("a.txt", "uno\nclave falsa\n")
        hallado = {"File": "a.txt", "StartLine": 2, "EndLine": 2, "RuleID": "regla"}
        falso = self.gitleaks_falso([hallado])
        r = self.corre(gitleaks=falso)
        self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
        huella = hashlib.sha256(b"clave falsa").hexdigest()[:12]
        self.assertIn(f"a.txt:2: gitleaks regla:{huella}", r.stdout)
        argumentos = (self.fuera / "argumentos").read_text().split()
        self.assertEqual(argumentos[:2], ["dir", "."])
        self.assertIn("--redact", argumentos)

        self.excepciones(f"gitleaks | a.txt | regla:{huella} | falsa")
        self.assertEqual(self.corre(gitleaks=falso).returncode, 0)
        # La excepción es de ese valor: otro en el mismo archivo y regla falla.
        self.escribe("a.txt", "uno\notra clave\n")
        self.assertEqual(self.corre(gitleaks=falso).returncode, 1)

    def test_si_gitleaks_falla_no_dice_ok(self):
        r = self.corre(gitleaks=self.gitleaks_falso([], codigo=1))
        self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
        self.assertIn("gitleaks falló", r.stderr)

    def test_gitleaks_recibe_crudo_y_decodificado_lo_que_tiene_marca(self):
        ascii_par = b"uno\nclave falsa\n\n\n"
        real = "uno\n".encode("utf-16")
        casos = {
            "le": b"\xff\xfe" + ascii_par,
            "be": b"\xfe\xff" + ascii_par,
            "anexado": real + b"clave falsa\n\n\n",
        }
        hallado = {"StartLine": 2, "EndLine": 2, "RuleID": "regla"}
        for nombre, datos in casos.items():
            with self.subTest(nombre):
                self.assertEqual(len(datos) % 2, 0)
                datos.decode("utf-16")
                (self.raiz / "dato").write_bytes(datos)
                # La huella es la de la línea 2 de los bytes del archivo.
                linea = datos.split(b"\n")[1].decode().strip()
                huella = hashlib.sha256(linea.encode()).hexdigest()[:12]
                r = self.corre(gitleaks=self.gitleaks_que_lee(hallado))
                self.assertEqual(r.returncode, 1, r.stdout + r.stderr)
                self.assertEqual(r.stdout.count(": gitleaks "), 1, r.stdout)
                self.assertIn(f"dato:2: gitleaks regla:{huella}", r.stdout)

    def test_un_hallazgo_de_las_dos_copias_sale_una_vez(self):
        (self.raiz / "dato").write_bytes("uno\ndos\n".encode("utf-16"))
        hallado = {"File": "dato", "StartLine": 1, "EndLine": 1, "RuleID": "regla"}
        falso = self.fuera / "gitleaks-igual"
        falso.write_text(f"#!/bin/sh\necho '{json.dumps([hallado])}'\n")
        falso.chmod(0o755)
        self.excepciones("gitleaks | dato | regla:.* | falsa")
        self.assertEqual(self.corre(gitleaks=falso).returncode, 0)

    def test_patrones_y_lista_ven_el_texto_de_8_bits_tras_una_marca(self):
        linea = FALSOS["ip-privada"] + " zutano"
        ascii_par = ("uno\n" + linea + "\n").encode()
        ascii_par += b"\n" * (len(ascii_par) % 2)
        casos = {
            "le": b"\xff\xfe" + ascii_par,
            "be": b"\xfe\xff" + ascii_par,
            "anexado": "uno\n".encode("utf-16") + ascii_par,
        }
        for nombre, datos in casos.items():
            with self.subTest(nombre):
                datos.decode("utf-16")
                (self.raiz / "dato").write_bytes(datos)
                r = self.corre(self.lista("zutano"))
                # En UTF-16 LE el salto es `0A 00`: la línea se cuenta en bytes.
                numero = datos.split(linea.encode())[0].count(b"\n") + 1
                self.assertIn(f"dato:{numero}: ip-privada", r.stdout)
                self.assertIn(f"dato:{numero}: privado", r.stdout)

    def test_un_termino_de_palabra_completa_no_calza_dentro_de_otra(self):
        lista = self.lista("= Zutano")
        calzan = (
            "zutano",
            "ZUTANO llega",
            "llega zutano",
            '"zutano"',
            "`zutano`",
            "[zutano]",
            "zutano's",
            "zutano\u2019s",
            "name: zutano;",
            "\u00bfzutano? \u00a1zutano!",
            "zutano-perez/zutano\u2026",
        )
        no_calzan = (
            "zutanos",
            "azutano",
            "zutano2",
            "2zutano",
            "zutano_x",
            "pc_zutano",
            "zutan\u00f3",
            "zutano\u0301",
            "\u00e9zutano",
            "zutano\u00f1o",
        )
        for texto in calzan:
            with self.subTest(texto=texto):
                self.escribe("a.txt", texto + "\n")
                self.assertIn("a.txt:1: privado", self.corre(lista).stdout)
        for texto in no_calzan:
            with self.subTest(texto=texto):
                self.escribe("a.txt", texto + "\n")
                r = self.corre(lista)
                self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_palabra_completa_en_un_archivo_latin1(self):
        lista = self.lista("=zutano")
        (self.raiz / "a.txt").write_bytes("\u00e9 \u201czutano".encode("cp1252"))
        self.assertIn("a.txt:1: privado", self.corre(lista).stdout)
        (self.raiz / "a.txt").write_bytes("zutano\u00e9 \u00e9zutano".encode("latin-1"))
        r = self.corre(lista)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)

    def test_palabra_completa_en_el_nombre_del_archivo(self):
        self.escribe("notas-zutano.md", "nada\n")
        r = self.corre(self.lista("=zutano"))
        self.assertIn("privado (en el nombre)", r.stdout)
        self.limpio(r)

    def test_una_marca_de_palabra_completa_sin_termino_es_un_error(self):
        for linea in ("=", "  =   "):
            with self.subTest(linea=linea):
                r = self.corre(self.lista("mengano", linea))
                self.assertEqual(r.returncode, 2, r.stdout + r.stderr)
                self.assertIn("línea 2", r.stderr)
                self.assertNotIn("mengano", r.stdout + r.stderr)

    def gitleaks_que_lee(self, hallado):
        """Informa una línea de cada archivo que contenga la clave falsa."""
        programa = self.fuera / "gitleaks-lector"
        programa.write_text(
            "#!/usr/bin/env python3\n"
            "import json, pathlib\n"
            "print(json.dumps([\n"
            f"    dict({hallado!r}, File=str(p))\n"
            '    for p in pathlib.Path(".").rglob("*")\n'
            '    if p.is_file() and b"clave falsa" in p.read_bytes()\n'
            "]))\n"
        )
        programa.chmod(0o755)
        return programa

    def test_gitleaks_recibe_decodificado_lo_que_tiene_marca(self):
        texto = "uno\r\nclave falsa \u00f1\n"
        con_marca = {
            "utf16": texto.encode("utf-16"),
            "utf32": texto.encode("utf-32"),
            "utf16be": b"\xfe\xff" + texto.encode("utf-16-be"),
            "utf32be": b"\0\0\xfe\xff" + texto.encode("utf-32-be"),
        }
        sin_marca = {
            "utf8": b"\xef\xbb\xbf" + texto.encode(),
            "latin1": texto.encode("latin-1"),
            "rota": b"\xff\xfea",
        }
        originales = {**con_marca, **sin_marca}
        for nombre, datos in originales.items():
            (self.raiz / nombre).write_bytes(datos)
        copias = self.fuera / "copias"
        programa = self.fuera / "gitleaks-copia"
        programa.write_text(
            f'#!/bin/sh\nmkdir -p "{copias}"\ncp -R . "$(mktemp -d "{copias}/XXXXXX")"\n'
            'echo "[]"\n'
        )
        programa.chmod(0o755)
        r = self.corre(gitleaks=programa)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        for nombre, datos in originales.items():
            with self.subTest(nombre):
                recibido = {p.read_bytes() for p in copias.glob(f"*/{nombre}")}
                decodificado = {texto.encode()} if nombre in con_marca else set()
                self.assertEqual(recibido, {datos} | decodificado)

    def test_una_excepcion_privado_por_huella_cubre_solo_esa_linea(self):
        linea = "frase con zutano"
        huella = hashlib.sha256(linea.encode()).hexdigest()[:12]
        lista = self.lista("zutano", "mengano")
        self.escribe("a.txt", f"  {linea}  \n")
        r = self.corre(lista)
        self.assertIn(f"a.txt:1: privado {huella}", r.stdout)
        self.assertNotIn("zutano", r.stdout + r.stderr)
        self.excepciones(f"privado | a.txt | {huella} | ejemplo")
        r = self.corre(lista)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.escribe("a.txt", f"{linea}\nvino mengano\n")
        r = self.corre(lista)
        self.assertIn("a.txt:2: privado", r.stdout)
        self.assertNotIn("a.txt:1:", r.stdout)
        self.escribe("a.txt", f"{linea} otra vez\n")
        self.assertIn("a.txt:1: privado", self.corre(lista).stdout)

    def test_la_huella_privado_sale_de_la_lectura_donde_calzo(self):
        lista = self.lista("zutano\u00f1")
        # UTF-8 válido: una sola huella. Latin-1: calza solo en la segunda lectura.
        for datos, leida in (
            ("zutano\u00f1 \u00e9".encode(), "zutano\u00f1 \u00e9"),
            ("zutano\u00f1 \u00e9".encode("latin-1"), "zutano\u00f1 \u00e9"),
        ):
            with self.subTest(datos=datos):
                (self.raiz / "a.txt").write_bytes(datos)
                huella = hashlib.sha256(leida.encode()).hexdigest()[:12]
                r = self.corre(lista)
                self.assertEqual(
                    [x for x in r.stdout.splitlines() if x.startswith("a.txt")],
                    [f"a.txt:1: privado {huella}"],
                )

    def test_no_mira_lo_que_git_ignora(self):
        self.escribe(".gitignore", "local.txt\n")
        self.escribe("local.txt", FALSOS["correo"] + "\n")
        self.assertEqual(self.corre().returncode, 0)


if __name__ == "__main__":
    unittest.main()
