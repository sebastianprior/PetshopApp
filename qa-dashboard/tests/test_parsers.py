"""Los lectores de reportes se prueban con reportes de muestra construidos acá (no dependen de lo que haya en target/)."""
import tempfile
import unittest
from pathlib import Path

from qa import docs_md, parsers

SUREFIRE = """<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="com.petshop.app.demo.%s" tests="%d" errors="%d" skipped="%d" failures="%d" time="1.5">
%s</testsuite>"""

JACOCO = """<?xml version="1.0" encoding="UTF-8"?>
<report name="demo">
  <package name="com/petshop/app/service"><counter type="LINE" missed="10" covered="90"/><counter type="BRANCH" missed="20" covered="80"/></package>
  <package name="com/petshop/app/payment/soap"><counter type="LINE" missed="0" covered="100"/><counter type="BRANCH" missed="0" covered="0"/></package>
  <package name="com/petshop/app/controller"><counter type="LINE" missed="100" covered="0"/><counter type="BRANCH" missed="50" covered="0"/></package>
  <counter type="LINE" missed="110" covered="190"/><counter type="BRANCH" missed="70" covered="80"/>
</report>"""

PIT = """<?xml version="1.0" encoding="UTF-8"?>
<mutations>
  <mutation detected='true' status='KILLED'><x/></mutation><mutation detected='true' status='KILLED'><x/></mutation>
  <mutation detected='true' status='TIMED_OUT'><x/></mutation><mutation detected='false' status='SURVIVED'><x/></mutation>
  <mutation detected='false' status='NON_VIABLE'><x/></mutation>
</mutations>"""


class SurefireTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.path = Path(self.dir.name)

    def tearDown(self):
        self.dir.cleanup()

    def write(self, name, tests, errors, skipped, failures, body=""):
        (self.path / f"TEST-com.petshop.app.demo.{name}.xml").write_text(SUREFIRE % (name, tests, errors, skipped, failures, body), encoding="utf-8")

    def test_reads_counts_and_the_failing_test_names(self):
        self.write("AlfaTest", 3, 0, 0, 1, '<testcase name="pasa"/><testcase name="falla"><failure message="x"/></testcase><testcase name="pasa2"/>')
        result = parsers.surefire(self.path)["AlfaTest"]
        self.assertEqual((result["tests"], result["fallos"], result["errores"], result["omitidos"]), (3, 1, 0, 0))
        self.assertEqual(result["fallidos"], ["falla"])

    def test_reads_why_a_test_was_skipped(self):
        self.write("BetaTest", 1, 0, 1, 0, '<testcase name="requiereDocker"><skipped message="Docker no disponible"/></testcase>')
        self.assertEqual(parsers.surefire(self.path)["BetaTest"]["motivos_omision"], ["Docker no disponible"])

    def test_totals_add_up_every_class(self):
        self.write("AlfaTest", 3, 0, 0, 0)
        self.write("BetaTest", 2, 0, 1, 0)
        totals = parsers.surefire_totals(parsers.surefire(self.path))
        self.assertEqual((totals["clases"], totals["tests"], totals["omitidos"]), (2, 5, 1))

    def test_no_reports_means_none_not_zero(self):
        self.assertIsNone(parsers.surefire(self.path))
        self.assertIsNone(parsers.surefire(self.path / "no-existe"))


class CoverageAndMutationTest(unittest.TestCase):
    def test_jacoco_business_layer_uses_the_same_packages_the_pom_controls(self):
        with tempfile.TemporaryDirectory() as folder:
            xml = Path(folder) / "jacoco.xml"
            xml.write_text(JACOCO, encoding="utf-8")
            data = parsers.jacoco(xml)
        self.assertAlmostEqual(data["negocio_line"]["ratio"], 190 / 200)          # service + payment, sin controller
        self.assertAlmostEqual(data["negocio_branch"]["ratio"], 80 / 100)
        self.assertAlmostEqual(data["proyecto_line"]["ratio"], 190 / 300)

    def test_pit_score_excludes_non_viable_mutants(self):
        with tempfile.TemporaryDirectory() as folder:
            xml = Path(folder) / "mutations.xml"
            xml.write_text(PIT, encoding="utf-8")
            data = parsers.pit(xml)
        self.assertEqual((data["mutantes"], data["viables"], data["detectados"]), (5, 4, 3))
        self.assertAlmostEqual(data["puntaje"], 0.75)

    def test_thresholds_are_read_from_the_pom_not_copied(self):
        with tempfile.TemporaryDirectory() as folder:
            pom = Path(folder) / "pom.xml"
            pom.write_text("<counter>LINE</counter><value>COVEREDRATIO</value><minimum>0.55</minimum>"
                           "<counter>BRANCH</counter><value>COVEREDRATIO</value><minimum>0.44</minimum><mutationThreshold>33</mutationThreshold>", encoding="utf-8")
            self.assertEqual(parsers.pom_thresholds(pom), {"lineas": 0.55, "ramas": 0.44, "mutacion": 0.33})

    def test_a_missing_report_returns_none(self):
        self.assertIsNone(parsers.pit("no-existe.xml"))
        self.assertIsNone(parsers.jacoco("no-existe.xml"))


class MarkdownTest(unittest.TestCase):
    MATRIZ = """# Matriz
| HU | Requisito | Casos | Pruebas automatizadas | Jira |
| --- | --- | --- | --- | --- |
| HU-01 Explorar | RF-01 | CP-01-1 | E2E-01; F: `ProductsScreen.test`; B: `ProductControllerTest`, `CategoryControllerTest`; CP-01-3: Man. | |
"""
    DEFECTOS = """| ID | Sev. | Defecto y cómo se reprodujo | Causa raíz | Cierre |
| --- | --- | --- | --- | --- |
| D-01 | Crítica | **Sobreventa** | carrera | UPDATE atómico |

## Defectos abiertos
| Sev. | Descripción | Mitigación |
| --- | --- | --- |
| Menor | Emails simulados | Documentado |
"""

    def write(self, text):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        path = Path(folder.name) / "doc.md"
        path.write_text(text, encoding="utf-8")
        return path

    def test_traceability_separates_backend_frontend_and_e2e_references(self):
        row = docs_md.traceability(self.write(self.MATRIZ))[0]
        self.assertEqual(row["backend"], ["CategoryControllerTest", "ProductControllerTest"])
        self.assertEqual(row["frontend"], ["ProductsScreen.test"])
        self.assertEqual(row["e2e"], ["E2E-01"])
        self.assertTrue(row["manual"])

    def test_defects_are_split_into_closed_and_open(self):
        data = docs_md.defects(self.write(self.DEFECTOS))
        self.assertEqual([d["id"] for d in data["cerrados"]], ["D-01"])
        self.assertEqual(data["cerrados"][0]["descripcion"], "Sobreventa")
        self.assertEqual(data["abiertos"][0]["severidad"], "Menor")


if __name__ == "__main__":
    unittest.main()
