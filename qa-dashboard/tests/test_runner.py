"""El ejecutor corre tareas reales (pequeñas, con Python) y se comprueban sus garantías de seguridad."""
import os
import tempfile
import time
import unittest
from pathlib import Path

from qa import catalog, config, runner


def py(code):
    return ["{PYTHON}", "-c", code]


TEST_TASKS = {
    "t-eco": {"titulo": "Eco", "cwd": ".", "timeout_s": 30, "lock": "t-eco", "argv": py("import os;print('SIN-TOKEN' if 'SONAR_TOKEN' not in os.environ else 'CON-TOKEN');print('password=abc123 token=zzz');print('hola')")},
    "t-dormir": {"titulo": "Dormir", "cwd": ".", "timeout_s": 120, "lock": "t-dormir", "argv": py("import time;print('inicio', flush=True);time.sleep(60)")},
    "t-lento": {"titulo": "Lento", "cwd": ".", "timeout_s": 1, "lock": "t-lento", "argv": py("import time;time.sleep(30)")},
    "t-falla": {"titulo": "Falla", "cwd": ".", "timeout_s": 30, "lock": "t-falla", "argv": py("import sys;sys.exit(3)")},
    "t-tolera": {"titulo": "Tolera 3", "cwd": ".", "timeout_s": 30, "lock": "t-tolera", "ok_exit_codes": [0, 3], "argv": py("import sys;sys.exit(3)")},
    "t-ocupa-a": {"titulo": "Ocupa A", "cwd": ".", "timeout_s": 120, "lock": "recurso", "argv": py("import time;print('a', flush=True);time.sleep(60)")},
    "t-ocupa-b": {"titulo": "Ocupa B", "cwd": ".", "timeout_s": 120, "lock": "recurso", "argv": py("print('b')")},
}


def wait_finished(run, seconds=40):
    deadline = time.time() + seconds
    while time.time() < deadline and not run.finished:
        time.sleep(0.1)
    return run


def wait_for_line(run, text, seconds=20):
    deadline = time.time() + seconds
    while time.time() < deadline and not any(text in line for line in run.lines):
        time.sleep(0.1)


class MaskTest(unittest.TestCase):
    def test_masks_passwords_tokens_bearer_and_jwt_shapes(self):
        self.assertEqual(runner.mask("password=Secreta123"), "password=***")
        self.assertEqual(runner.mask("token: abcdef"), "token: ***")
        self.assertEqual(runner.mask("Authorization: Bearer abc.def"), "Authorization: ***")
        jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1LTEifQ.firma-de-ejemplo-muy-larga-1234"
        self.assertNotIn("eyJ", runner.mask("el token es " + jwt))

    def test_leaves_normal_lines_alone_and_strips_colors(self):
        self.assertEqual(runner.mask("Tests run: 5, Failures: 0"), "Tests run: 5, Failures: 0")
        self.assertEqual(runner.mask("\x1b[32mOK\x1b[0m"), "OK")


class LocalOnlyGuardTest(unittest.TestCase):
    def test_which_urls_are_local(self):
        for url in ("http://localhost:8080", "http://127.0.0.1:5173/x", "http://[::1]:8080"):
            self.assertTrue(runner.is_local_url(url), url)
        for url in ("https://petshopapp-i4kn.onrender.com", "http://192.168.1.10:8080", "http://localhost.evil.com", "https://petshop-app-five.vercel.app"):
            self.assertFalse(runner.is_local_url(url), url)

    def test_a_task_that_attacks_an_api_refuses_to_run_if_the_environment_points_outside(self):
        for name in ("PETSHOP_URL", "E2E_BASE_URL", "BASE_URL"):
            os.environ[name] = "https://petshopapp-i4kn.onrender.com"
            try:
                ok, reason = runner.availability("sonda")
                self.assertFalse(ok, name)
                self.assertIn("no es local", reason)
            finally:
                os.environ.pop(name)

    def test_a_task_that_needs_the_api_says_so_when_it_is_not_running(self):
        original = runner.reachable
        runner.reachable = lambda url, path="": False
        try:
            ok, reason = runner.availability("e2e")
            self.assertFalse(ok)
            self.assertIn("no responde", reason)
        finally:
            runner.reachable = original

    def test_the_children_never_receive_the_url_variables(self):
        os.environ["PETSHOP_URL"] = "https://alguien.example.com"
        try:
            self.assertNotIn("PETSHOP_URL", catalog.resolve("sonda")["env"])
        finally:
            os.environ.pop("PETSHOP_URL")


class RunnerTest(unittest.TestCase):
    def setUp(self):
        self.folder = tempfile.TemporaryDirectory()
        self.old_results = config.RESULTS
        config.RESULTS = Path(self.folder.name)
        catalog.load()["tareas"].update(TEST_TASKS)
        os.environ["SONAR_TOKEN"] = "valor-ficticio"
        self.runs = []

    def tearDown(self):
        for run in self.runs:
            if not run.finished:
                runner.cancel(run.id)
                wait_finished(run, 20)
        for name in TEST_TASKS:
            catalog.load()["tareas"].pop(name, None)
        os.environ.pop("SONAR_TOKEN", None)
        config.RESULTS = self.old_results
        self.folder.cleanup()

    def start(self, task_id):
        run = runner.start(task_id)
        self.runs.append(run)
        return run

    def test_runs_a_real_process_and_records_the_result(self):
        run = wait_finished(self.start("t-eco"))
        self.assertEqual(run.state, "ok")
        self.assertEqual(run.exit_code, 0)
        self.assertIn("hola", run.lines)
        meta = runner.last_run("t-eco")
        self.assertEqual((meta["estado"], meta["codigo_salida"]), ("ok", 0))
        self.assertTrue((config.RESULTS / "t-eco" / meta["registro"]).exists())

    def test_the_task_does_not_receive_secrets_from_the_environment(self):
        run = wait_finished(self.start("t-eco"))
        self.assertIn("SIN-TOKEN", run.lines)
        self.assertNotIn("CON-TOKEN", run.lines)

    def test_the_output_is_masked_before_it_is_shown_or_saved(self):
        run = wait_finished(self.start("t-eco"))
        shown = "\n".join(run.lines)
        self.assertNotIn("abc123", shown)
        self.assertNotIn("zzz", shown)
        saved = (config.RESULTS / "t-eco" / runner.last_run("t-eco")["registro"]).read_text(encoding="utf-8")
        self.assertNotIn("abc123", saved)
        self.assertIn("password=***", saved)

    def test_a_non_zero_exit_code_is_a_failure_unless_the_task_declares_it_valid(self):
        self.assertEqual(wait_finished(self.start("t-falla")).state, "fallo")
        self.assertEqual(wait_finished(self.start("t-tolera")).state, "ok")

    def test_an_unknown_id_cannot_be_started(self):
        for bad in ("no-existe", "t-eco; calc", "../t-eco", ""):
            with self.assertRaises(KeyError):
                runner.start(bad)

    def test_a_running_task_can_be_cancelled(self):
        run = self.start("t-dormir")
        wait_for_line(run, "inicio")
        self.assertTrue(runner.cancel(run.id))
        wait_finished(run)
        self.assertEqual(run.state, "cancelado")

    def test_a_task_that_exceeds_its_timeout_is_stopped(self):
        run = wait_finished(self.start("t-lento"), 30)
        self.assertEqual(run.state, "timeout")

    def test_two_tasks_cannot_use_the_same_resource_at_once(self):
        first = self.start("t-ocupa-a")
        wait_for_line(first, "a")
        with self.assertRaises(runner.Busy):
            runner.start("t-ocupa-b")
        runner.cancel(first.id)
        wait_finished(first)
        self.assertEqual(wait_finished(self.start("t-ocupa-b")).state, "ok")

    def test_only_the_last_runs_of_each_task_are_kept(self):
        for _ in range(config.KEEP_RUNS_PER_TASK + 2):
            wait_finished(self.start("t-eco"))
            time.sleep(1.05)          # el nombre de cada registro lleva la hora al segundo
        self.assertLessEqual(len(list((config.RESULTS / "t-eco").glob("2*.json"))), config.KEEP_RUNS_PER_TASK)


if __name__ == "__main__":
    unittest.main()
