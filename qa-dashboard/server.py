#!/usr/bin/env python3
"""QA Dashboard de PetshopApp: centro de control de testing LOCAL.

    python qa-dashboard/server.py            # abre http://127.0.0.1:8765
    python qa-dashboard/server.py --abrir    # y además abre el navegador

Solo usa la biblioteca estándar de Python (no hay nada que instalar). Escucha únicamente en 127.0.0.1, no tiene terminal
remota ni ejecución arbitraria: el navegador solo puede pedir una tarea por su id y el servidor la ejecuta si está en
catalog.json. No lee archivos .env ni maneja credenciales.
"""
import hmac
import json
import mimetypes
import secrets
import shutil
import subprocess
import sys
import threading
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlparse

sys.path.insert(0, str(Path(__file__).resolve().parent))

from qa import catalog, config, runner, status  # noqa: E402

TOKEN = secrets.token_urlsafe(24)          # token de sesión: solo lo conoce la página que sirve este mismo proceso
MAX_BODY = 4096
STATIC_CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"
EVIDENCE_CSP = "default-src 'self' data: 'unsafe-inline'; frame-ancestors 'self'"

_INFO = {}


def environment_info():
    """Datos del equipo para mostrar en la cabecera (se calculan una vez; comandos fijos de solo lectura)."""
    if _INFO:
        return _INFO

    def run(argv):
        try:
            out = subprocess.run(argv, capture_output=True, text=True, timeout=8)
            return (out.stdout + out.stderr).strip().splitlines()[0] if (out.stdout + out.stderr).strip() else ""
        except Exception:
            return ""

    java = run(["java", "-version"]) if shutil.which("java") else ""
    node = run(["node", "--version"]) if shutil.which("node") else ""
    branch = run(["git", "-C", str(config.ROOT), "rev-parse", "--abbrev-ref", "HEAD"]) if shutil.which("git") else ""
    commit = run(["git", "-C", str(config.ROOT), "rev-parse", "--short", "HEAD"]) if shutil.which("git") else ""
    _INFO.update({
        "sistema": sys.platform, "python": sys.version.split()[0], "java": java.replace('"', "") or None, "node": node or None,
        "docker": bool(shutil.which("docker")), "k6": bool(shutil.which("k6")), "newman": bool(shutil.which("newman")),
        "rama": branch or None, "commit": commit or None, "repositorio_ci": config.GITHUB_REPO,
    })
    return _INFO


class Handler(BaseHTTPRequestHandler):
    server_version = "QADashboard"
    sys_version = ""

    # ------------------------------------------------------------ utilidades

    def log_message(self, fmt, *args):      # registro mínimo, sin parámetros de la URL
        sys.stderr.write("[qa] %s %s\n" % (self.command, urlparse(self.path).path))

    def _allowed_hosts(self):
        port = self.server.server_address[1]
        return {f"127.0.0.1:{port}", f"localhost:{port}"}

    def _send(self, code, body, content_type, extra=None):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        for key, value in (extra or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(data)

    def _json(self, payload, code=200):
        self._send(code, json.dumps(payload, ensure_ascii=False), "application/json; charset=utf-8", {"Content-Security-Policy": "default-src 'none'"})

    def _error(self, code, message):
        self._json({"error": message}, code)

    def _host_ok(self):
        if self.headers.get("Host", "") not in self._allowed_hosts():
            self._error(HTTPStatus.FORBIDDEN, "Host no permitido: el panel solo responde en 127.0.0.1 o localhost")
            return False
        return True

    # ------------------------------------------------------------ GET

    def do_GET(self):
        if not self._host_ok():
            return
        parsed = urlparse(self.path)
        path = unquote(parsed.path)
        try:
            if path == "/":
                return self._index()
            if path.startswith("/static/"):
                return self._static(path[len("/static/"):])
            if path.startswith("/evidencia/"):
                return self._evidence(path[len("/evidencia/"):])
            if path == "/api/estado":
                return self._json(status.build_overview())
            if path == "/api/info":
                return self._json(environment_info())
            if path.startswith("/api/seccion/"):
                try:
                    return self._json(status.build_section(path.rsplit("/", 1)[1]))
                except KeyError:
                    return self._error(HTTPStatus.NOT_FOUND, "Apartado desconocido")
            if path == "/api/tareas":
                return self._json({"tareas": [{"id": tid, "titulo": spec["titulo"], "ultima_ejecucion": runner.last_run(tid)} for tid, spec in catalog.tasks().items()],
                                   "en_curso": runner.running()})
            if path.startswith("/api/ejecuciones/"):
                run_id = path.rsplit("/", 1)[1]
                since = int(parse_qs(parsed.query).get("desde", ["0"])[0])
                try:
                    return self._json(runner.get(run_id).snapshot(max(since, 0)))
                except KeyError:
                    return self._error(HTTPStatus.NOT_FOUND, "Ejecución desconocida")
            return self._error(HTTPStatus.NOT_FOUND, "No encontrado")
        except ValueError:
            return self._error(HTTPStatus.BAD_REQUEST, "Parámetro inválido")
        except Exception as exc:
            sys.stderr.write(f"[qa] error interno: {type(exc).__name__}\n")
            return self._error(HTTPStatus.INTERNAL_SERVER_ERROR, "Error interno al leer la evidencia")

    def _index(self):
        html = (config.STATIC / "index.html").read_text(encoding="utf-8").replace("__QA_TOKEN__", TOKEN)
        self._send(200, html, "text/html; charset=utf-8", {"Content-Security-Policy": STATIC_CSP})

    def _safe_file(self, root, relative):
        root = root.resolve()
        target = (root / relative).resolve()
        if root != target and root not in target.parents:
            return None            # intento de salir de la carpeta permitida
        return target if target.is_file() else None

    def _static(self, relative):
        target = self._safe_file(config.STATIC, relative)
        if not target or target.name == "index.html":
            return self._error(HTTPStatus.NOT_FOUND, "No encontrado")
        ctype = mimetypes.guess_type(target.name)[0] or "application/octet-stream"
        if ctype.startswith("text/") or ctype in ("application/javascript", "application/json"):
            ctype += "; charset=utf-8"
        self._send(200, target.read_bytes(), ctype, {"Content-Security-Policy": STATIC_CSP})

    def _evidence(self, rest):
        key, _, relative = rest.partition("/")
        roots = catalog.evidence_roots()
        if key not in roots or not relative:
            return self._error(HTTPStatus.NOT_FOUND, "Evidencia desconocida")
        target = self._safe_file(roots[key], relative)
        if not target:
            return self._error(HTTPStatus.NOT_FOUND, "No encontrado")
        ctype = mimetypes.guess_type(target.name)[0] or "text/plain"
        if target.suffix in (".md", ".log", ".csv", ".xml"):
            ctype = "text/plain" if target.suffix != ".xml" else "text/xml"
        if ctype.startswith("text/") or ctype in ("application/javascript", "application/json"):
            ctype += "; charset=utf-8"
        self._send(200, target.read_bytes(), ctype, {"Content-Security-Policy": EVIDENCE_CSP})

    # ------------------------------------------------------------ POST (acciones)

    def do_POST(self):
        if not self._host_ok():
            return
        # Defensa contra páginas de otros sitios: el origen tiene que ser este mismo panel y el token de sesión debe coincidir
        origin = self.headers.get("Origin")
        port = self.server.server_address[1]
        if origin and origin not in (f"http://127.0.0.1:{port}", f"http://localhost:{port}"):
            return self._error(HTTPStatus.FORBIDDEN, "Origen no permitido")
        if not hmac.compare_digest(self.headers.get("X-QA-Token", ""), TOKEN):
            return self._error(HTTPStatus.FORBIDDEN, "Falta el token de sesión del panel")
        length = int(self.headers.get("Content-Length", "0") or 0)
        if length > MAX_BODY:
            return self._error(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, "Pedido demasiado grande")
        if length:
            self.rfile.read(length)     # el cuerpo se ignora a propósito: las acciones no reciben parámetros
        path = unquote(urlparse(self.path).path)
        parts = path.strip("/").split("/")
        try:
            if len(parts) == 4 and parts[:2] == ["api", "tareas"] and parts[3] == "ejecutar":
                run = runner.start(parts[2])           # solo ids del catálogo: cualquier otra cosa es KeyError
                return self._json(run.snapshot(0), HTTPStatus.ACCEPTED)
            if len(parts) == 4 and parts[:2] == ["api", "ejecuciones"] and parts[3] == "cancelar":
                return self._json({"cancelada": runner.cancel(parts[2])})
        except KeyError:
            return self._error(HTTPStatus.NOT_FOUND, "Tarea desconocida: no está en el catálogo")
        except runner.NotAvailable as exc:
            return self._error(HTTPStatus.PRECONDITION_FAILED, str(exc))
        except runner.Busy as exc:
            return self._error(HTTPStatus.CONFLICT, str(exc))
        return self._error(HTTPStatus.NOT_FOUND, "No encontrado")

    def do_PUT(self):
        self._error(HTTPStatus.METHOD_NOT_ALLOWED, "Método no permitido")

    do_DELETE = do_PATCH = do_PUT


def make_server(port=None):
    return ThreadingHTTPServer((config.HOST, config.PORT if port is None else port), Handler)


def main():
    problems = catalog.validate()
    if problems:
        print("El catálogo tiene errores y el panel no arranca:\n - " + "\n - ".join(problems), file=sys.stderr)
        return 2
    try:
        server = make_server()
    except OSError as exc:
        print(f"No se pudo abrir el puerto {config.PORT} ({exc}). Probá con QA_DASHBOARD_PORT=8766.", file=sys.stderr)
        return 1
    url = f"http://127.0.0.1:{server.server_address[1]}/"
    print(f"QA Dashboard de PetshopApp listo en {url}\n(solo local; Ctrl+C para cerrar)")
    if "--abrir" in sys.argv:
        threading.Timer(0.8, lambda: webbrowser.open(url)).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nPanel cerrado.")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
