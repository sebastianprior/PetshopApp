"""El catálogo es la lista blanca de lo que el panel puede ejecutar: se prueba que sea consistente y segura."""
import os
import unittest

from qa import catalog, config

SEC_IDS = ["SEC-W01", "SEC-W02", "SEC-W03", "SEC-W04", "SEC-W05", "SEC-W06", "SEC-I01", "SEC-I02", "SEC-D01", "SEC-D02"]


class CatalogTest(unittest.TestCase):
    def test_the_catalog_has_no_problems(self):
        self.assertEqual(catalog.validate(), [])

    def test_there_are_thirteen_sections_numbered_one_to_thirteen(self):
        numbers = [s["numero"] for s in catalog.sections()]
        self.assertEqual(numbers, list(range(1, 14)))
        self.assertEqual(len({s["id"] for s in catalog.sections()}), 13)

    def test_every_section_has_the_fields_the_screen_shows(self):
        for section in catalog.sections():
            for field in ("que", "por_que", "herramienta", "esperado", "tipo"):
                self.assertTrue(section.get(field), f"{section['id']} no tiene «{field}»")

    def test_the_ten_sec_criteria_are_declared_and_their_tests_exist_in_the_repository(self):
        criteria = catalog.sec_criteria()
        self.assertEqual([c["id"] for c in criteria], SEC_IDS)
        for item in criteria:
            matches = list((config.APP / "src" / "test").rglob(item["clase"] + ".java"))
            self.assertEqual(len(matches), 1, f"{item['clase']} debe existir exactamente una vez")
            for field in ("dado", "cuando", "entonces", "hallazgos"):
                self.assertTrue(item[field])

    def test_every_class_named_in_a_section_exists_as_a_test(self):
        for section in catalog.sections():
            for name in section.get("clases", []):
                self.assertTrue(list((config.APP / "src" / "test").rglob(name + ".java")), f"{name} no existe")

    def test_a_task_is_just_a_fixed_argument_list_without_shell_operators(self):
        for task_id, spec in catalog.tasks().items():
            self.assertIsInstance(spec["argv"], list, task_id)
            for part in spec["argv"]:
                self.assertIsInstance(part, str)
                for forbidden in ("&&", "||", "|", ";", "`", "$(", ">", "<", "\n"):
                    self.assertNotIn(forbidden, part, f"{task_id}: {part}")

    def test_the_program_of_each_task_is_a_known_placeholder_or_one_of_the_two_allowed_binaries(self):
        allowed = {"{MVNW}", "{NPM}", "{PYTHON}", "{PLAYWRIGHT}", "newman", "k6"}
        for task_id, spec in catalog.tasks().items():
            self.assertIn(spec["argv"][0], allowed, task_id)

    def test_every_working_directory_stays_inside_the_repository(self):
        for task_id in catalog.tasks():
            cwd = catalog.resolve(task_id)["cwd"].resolve()
            self.assertTrue(config.ROOT.resolve() in cwd.parents or cwd == config.ROOT.resolve(), f"{task_id}: {cwd}")

    def test_partial_maven_runs_do_not_overwrite_the_coverage_data(self):
        for task_id in ["sec-all", "backend-integracion", "backend-resiliencia"] + [t for t in catalog.tasks() if t.startswith("sec-")]:
            self.assertIn("-Djacoco.skip=true", catalog.task(task_id)["argv"], task_id)

    def test_full_runs_measure_coverage_from_zero(self):
        for task_id in ("backend-test", "backend-verify"):
            self.assertIn("-Djacoco.append=false", catalog.task(task_id)["argv"], task_id)

    def test_the_environment_given_to_a_task_never_includes_secrets(self):
        names = ["SONAR_TOKEN", "GITHUB_TOKEN", "JWT_SECRET", "ADMIN_PASSWORD", "DB_PASSWORD", "MP_ACCESS_TOKEN"]
        for name in names:
            os.environ[name] = "valor-ficticio"
        try:
            for task_id in catalog.tasks():
                env = catalog.resolve(task_id)["env"]
                for name in names:
                    self.assertNotIn(name, env, f"{task_id} recibiría {name}")
        finally:
            for name in names:
                os.environ.pop(name, None)

    def test_windows_quotes_arguments_that_the_cmd_interpreter_would_split(self):
        line = catalog.windows_cmdline([r"C:\x\mvnw.cmd", "-B", "test", "-Dtest=A,B"])
        self.assertEqual(line, r'C:\x\mvnw.cmd -B test "-Dtest=A,B"')

    def test_the_displayed_command_is_what_one_would_type_by_hand(self):
        self.assertEqual(catalog.full_display("sec-w01", "powershell"), r'cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=LoginRateLimitSec01Test"')
        self.assertIn("python3 app/tests-api/sonda_seguridad.py", catalog.full_display("sonda", "bash"))

    def test_an_unknown_task_id_is_not_in_the_catalog(self):
        for bad in ("rm -rf /", "../../etc/passwd", "backend-test; calc", ""):
            with self.assertRaises(KeyError):
                catalog.task(bad)


if __name__ == "__main__":
    unittest.main()
