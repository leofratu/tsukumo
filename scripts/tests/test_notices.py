"""check_notices.py debe fallar si el APK pierde el aviso de un componente declarado."""
import contextlib
import importlib.util
import io
import pathlib
import re
import shutil
import tempfile
import unittest
from unittest import mock

SCRIPTS = pathlib.Path(__file__).resolve().parent.parent
spec = importlib.util.spec_from_file_location("check_notices", SCRIPTS / "check_notices.py")
notices = importlib.util.module_from_spec(spec)
spec.loader.exec_module(notices)


class AvisosDelApk(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.copy = pathlib.Path(temp.name) / "third_party"
        shutil.copytree(notices.APK, self.copy)

    def test_los_avisos_del_repo_estan_completos(self):
        self.assertEqual(notices.missing_apk_notices(notices.APK), [])

    def test_falla_si_falta_el_aviso_de_un_componente(self):
        for file, names in notices.APK_SECTIONS.items():
            original = (self.copy / file).read_text()
            for name in names:
                with self.subTest(file=file, component=name):
                    changed = re.sub(rf"^# {re.escape(name)}$", "# otro", original, flags=re.M)
                    (self.copy / file).write_text(changed)
                    self.assertIn(f"{file}: {name}", notices.missing_apk_notices(self.copy))
            (self.copy / file).write_text(original)

    def test_falla_si_un_aviso_queda_vacio(self):
        (self.copy / "litert/NOTICE").write_text("# XNNPACK\n\n# cpuinfo\ntexto\n")
        self.assertIn("litert/NOTICE: XNNPACK", notices.missing_apk_notices(self.copy))

    def test_falla_si_falta_un_texto_obligatorio(self):
        for file in notices.APK_TEXTS:
            with self.subTest(file=file):
                original = (self.copy / file).read_bytes()
                (self.copy / file).unlink()
                self.assertIn(file, notices.missing_apk_notices(self.copy))
                (self.copy / file).write_bytes(original)

    def test_falla_si_un_texto_obligatorio_tiene_otro_contenido(self):
        for file in notices.APK_TEXTS:
            with self.subTest(file=file):
                original = (self.copy / file).read_bytes()
                (self.copy / file).write_text("otro texto\n")
                self.assertIn(file, notices.missing_apk_notices(self.copy))
                (self.copy / file).write_bytes(original)

    def test_el_comando_devuelve_error_si_falta_un_aviso(self):
        with mock.patch.object(notices, "APK", self.copy), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(notices.main([]), 0)
            (self.copy / "LICENSE").unlink()
            self.assertEqual(notices.main([]), 1)


if __name__ == "__main__":
    unittest.main()
