"""La guía de comandos del repositorio se genera del catálogo: si alguien cambia uno y no el otro, esta prueba falla."""
import unittest

import generar_guia
from qa import catalog


class GuideTest(unittest.TestCase):
    def test_the_committed_guide_matches_the_catalog(self):
        self.assertTrue(generar_guia.DESTINO.exists(), "falta docs/testing/guia-de-comandos.md: ejecutá python qa-dashboard/generar_guia.py")
        self.assertEqual(generar_guia.DESTINO.read_text(encoding="utf-8"), generar_guia.build())

    def test_every_task_of_the_catalog_appears_in_the_guide(self):
        text = generar_guia.build()
        for task_id, spec in catalog.tasks().items():
            if any(task_id in section.get("tareas", []) for section in catalog.sections()) or task_id.startswith("sec-"):
                self.assertIn(catalog.full_display(task_id, "powershell"), text, task_id)

    def test_the_ten_security_criteria_are_in_the_guide(self):
        text = generar_guia.build()
        for item in catalog.sec_criteria():
            self.assertIn(item["id"], text)
            self.assertIn(item["clase"], text)


if __name__ == "__main__":
    unittest.main()
