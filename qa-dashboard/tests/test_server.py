"""El servidor se prueba por HTTP real contra un puerto libre, con las fuentes en línea reemplazadas (sin internet)."""
import http.client
import json
import threading
import unittest
from unittest import mock

import server
from qa import sources


class ServerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.patches = [mock.patch.object(sources, "github_runs", return_value=(None, "sin conexión (prueba)")),
                       mock.patch.object(sources, "sonar_quality_gate", return_value=(None, "sin conexión (prueba)"))]
        for patch in cls.patches:
            patch.start()
        cls.httpd = server.make_server(0)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        for patch in cls.patches:
            patch.stop()

    def request(self, method, path, headers=None, host=None):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
        merged = {"Host": host or f"127.0.0.1:{self.port}"}
        merged.update(headers or {})
        connection.request(method, path, headers=merged)
        response = connection.getresponse()
        body = response.read()
        connection.close()
        return response.status, dict(response.getheaders()), body

    # ---------------------------------------------------------------- dónde escucha y a quién responde

    def test_it_only_listens_on_the_loopback_address(self):
        self.assertEqual(self.httpd.server_address[0], "127.0.0.1")

    def test_a_request_with_a_foreign_host_header_is_rejected(self):
        for host in ("evil.example.com", "evil.example.com:80", f"127.0.0.1.evil.com:{self.port}", "169.254.169.254"):
            status, _, _ = self.request("GET", "/api/estado", host=host)
            self.assertEqual(status, 403, host)

    def test_the_home_page_carries_the_session_token_and_a_content_security_policy(self):
        status, headers, body = self.request("GET", "/")
        self.assertEqual(status, 200)
        self.assertIn(server.TOKEN.encode(), body)
        self.assertIn("script-src 'self'", headers["Content-Security-Policy"])
        self.assertEqual(headers["X-Content-Type-Options"], "nosniff")

    # ---------------------------------------------------------------- las acciones exigen token y solo aceptan ids del catálogo

    def test_actions_without_the_session_token_are_rejected(self):
        status, _, _ = self.request("POST", "/api/tareas/backend-test/ejecutar")
        self.assertEqual(status, 403)
        status, _, _ = self.request("POST", "/api/tareas/backend-test/ejecutar", {"X-QA-Token": "token-equivocado"})
        self.assertEqual(status, 403)

    def test_actions_coming_from_another_origin_are_rejected_even_with_the_token(self):
        status, _, _ = self.request("POST", "/api/tareas/backend-test/ejecutar", {"X-QA-Token": server.TOKEN, "Origin": "https://evil.example.com"})
        self.assertEqual(status, 403)

    def test_a_task_that_is_not_in_the_catalog_cannot_be_started(self):
        from qa import runner
        for bad in ("no-existe", "backend-test%3B%20calc", "..%2F..%2Fwindows", "cmd%20%2Fc%20dir", "echo%20hola"):
            status, _, body = self.request("POST", f"/api/tareas/{bad}/ejecutar", {"X-QA-Token": server.TOKEN})
            self.assertEqual(status, 404, bad)
            # Un id con texto raro da "no está en el catálogo"; uno con barras codificadas ni siquiera coincide con la ruta
            self.assertIn(json.loads(body)["error"], ("Tarea desconocida: no está en el catálogo", "No encontrado"), bad)
        self.assertEqual(runner.running(), [], "ninguna de esas peticiones debe haber arrancado un proceso")

    def test_there_is_no_endpoint_that_accepts_a_command(self):
        for path in ("/api/ejecutar", "/api/comando", "/api/shell", "/api/exec", "/api/tareas/ejecutar"):
            status, _, _ = self.request("POST", path, {"X-QA-Token": server.TOKEN})
            self.assertEqual(status, 404, path)

    def test_methods_other_than_get_and_post_are_not_allowed(self):
        for method in ("PUT", "DELETE", "PATCH"):
            status, _, _ = self.request(method, "/api/estado")
            self.assertEqual(status, 405, method)

    # ---------------------------------------------------------------- archivos: solo las carpetas permitidas

    def test_paths_cannot_escape_the_static_or_the_evidence_folders(self):
        for path in ("/static/../server.py", "/static/..%2fserver.py", "/static/%2e%2e/server.py", "/static/..\\server.py",
                     "/evidencia/surefire/../../pom.xml", "/evidencia/surefire/..%2f..%2fpom.xml", "/evidencia/docs/../../../.gitignore",
                     "/evidencia/otra-carpeta/x", "/evidencia/surefire/", "/evidencia/", "/evidencia/resultados/../../../README.md"):
            status, _, body = self.request("GET", path)
            self.assertEqual(status, 404, path)
            self.assertNotIn(b"def main", body)

    def test_the_html_of_the_page_is_not_served_as_a_static_file(self):
        status, _, _ = self.request("GET", "/static/index.html")
        self.assertEqual(status, 404)

    # ---------------------------------------------------------------- datos

    def test_the_overview_lists_the_thirteen_sections_with_a_state_each(self):
        status, _, body = self.request("GET", "/api/estado")
        data = json.loads(body)
        self.assertEqual(status, 200)
        self.assertEqual([s["numero"] for s in data["secciones"]], list(range(1, 14)))
        allowed = {"cumple", "no_cumple", "parcial", "desactualizado", "sin_ejecutar", "no_disponible", "pendiente"}
        self.assertTrue(all(s["estado"] in allowed for s in data["secciones"]))

    def test_when_github_cannot_be_reached_the_dashboard_says_so_instead_of_inventing_a_result(self):
        status, _, body = self.request("GET", "/api/seccion/pipeline")
        data = json.loads(body)
        self.assertEqual(status, 200)
        self.assertEqual(data["estado"], "no_disponible")
        self.assertIn("sin conexión", data["explicacion"])

    def test_sonarcloud_without_connection_is_not_reported_as_passing(self):
        data = json.loads(self.request("GET", "/api/seccion/sonar")[2])
        self.assertEqual(data["estado"], "no_disponible")

    def test_an_unknown_section_is_a_404(self):
        self.assertEqual(self.request("GET", "/api/seccion/no-existe")[0], 404)

    def test_the_commands_shown_for_a_section_come_from_the_catalog(self):
        data = json.loads(self.request("GET", "/api/seccion/junit")[2])
        self.assertTrue(data["comandos"][0]["powershell"].endswith("-B test \"-Djacoco.append=false\""))
        self.assertIn("mvnw", data["comandos"][0]["bash"])


if __name__ == "__main__":
    unittest.main()
