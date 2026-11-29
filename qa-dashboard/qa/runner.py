"""Ejecuta las tareas del catálogo y guarda el registro real de cada ejecución.

Garantías de seguridad (verificadas en tests/test_runner.py):
  * solo se ejecuta un id del catálogo; el navegador no puede mandar comandos ni argumentos;
  * se usa una lista de argumentos fija, SIN shell;
  * la tarea recibe solo las variables de entorno de una lista blanca (ningún token ni clave);
  * las tareas que prueban una API se niegan a correr si el entorno apunta a algo que no sea local;
  * la salida se enmascara (contraseñas, tokens, formas de JWT) antes de mostrarse o guardarse.
"""
import json
import os
import re
import shutil
import signal
import subprocess
import threading
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime
from urllib.parse import urlparse

from . import catalog, config


class Busy(Exception):
    """Ya hay una ejecución usando el mismo recurso (por ejemplo, Maven)."""


class NotAvailable(Exception):
    """La tarea no se puede ejecutar ahora (falta un programa, el sistema no está levantado, etc.)."""


# ---------------------------------------------------------------- enmascarado de la salida

_MASKS = [
    (re.compile(r"[A-Za-z0-9_-]{15,}\.[A-Za-z0-9_-]{15,}\.[A-Za-z0-9_-]{15,}"), "[JWT enmascarado]"),
    # «Authorization: Bearer xxx» se enmascara entero (el esquema y el valor), para que el valor no quede a la vista
    (re.compile(r"(?i)\b(authorization)\b(\s*[=:]\s*)(?:(?:bearer|basic)\s+)?\S+"), r"\1\2***"),
    (re.compile(r"(?i)\bbearer\s+\S+"), "Bearer ***"),
    (re.compile(r"(?i)\b(password|passwd|contrase[ñn]a|token|secret|api[_-]?key)\b(\s*[=:]\s*)\S+"), r"\1\2***"),
]
_ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


def mask(line):
    line = _ANSI.sub("", line)
    for pattern, replacement in _MASKS:
        line = pattern.sub(replacement, line)
    return line


# ---------------------------------------------------------------- disponibilidad

_LOCAL_HOSTS = {"localhost", "127.0.0.1", "::1", "[::1]"}
_REACH_CACHE = {}


def is_local_url(url):
    host = urlparse(url).hostname or ""
    return host in _LOCAL_HOSTS


def reachable(url, path=""):
    """¿Responde el sistema local? (consulta de solo lectura con timeout corto, cacheada 5 s)."""
    key = url + path
    cached = _REACH_CACHE.get(key)
    if cached and time.time() - cached[0] < 5:
        return cached[1]
    try:
        with urllib.request.urlopen(url + path, timeout=1.5):
            ok = True
    except urllib.error.HTTPError:
        ok = True   # respondió (aunque sea con un código de error): está levantado
    except (urllib.error.URLError, TimeoutError, OSError):
        ok = False
    _REACH_CACHE[key] = (time.time(), ok)
    return ok


def availability(task_id):
    """(True, "") si la tarea se puede ejecutar ahora, o (False, motivo)."""
    spec = catalog.task(task_id)
    first = spec["argv"][0]
    if first == "{MVNW}":
        if not (config.APP / ("mvnw.cmd" if config.IS_WINDOWS else "mvnw")).exists():
            return False, "No se encontró el wrapper de Maven (app/mvnw)"
        if not (shutil.which("java") or os.environ.get("JAVA_HOME")):
            return False, "No se encontró Java en este equipo"
    missing = catalog.binaries_missing(task_id)
    if missing:
        return False, "Falta instalar: " + ", ".join(missing)
    needs = spec.get("requiere", [])
    if needs:
        for name in ("PETSHOP_URL", "E2E_BASE_URL", "BASE_URL"):
            value = os.environ.get(name)
            if value and not is_local_url(value):
                return False, f"El entorno apunta a una URL que no es local ({name}): el panel solo prueba el sistema local"
    if "api" in needs and not reachable(config.LOCAL_API_URL, "/api/products"):
        return False, f"La API local no responde en {config.LOCAL_API_URL}: levantala antes (docker compose up o mvnw spring-boot:run)"
    if "tienda" in needs and not reachable(config.LOCAL_WEB_URL):
        return False, f"La tienda local no responde en {config.LOCAL_WEB_URL}: levantala antes (npm run dev o docker compose up)"
    return True, ""


# ---------------------------------------------------------------- ejecuciones

_RUNS = {}
_ACTIVE_LOCKS = {}
_STATE = threading.Lock()
_MAX_MEMORY_LINES = 60000


class Run:
    def __init__(self, task_id):
        self.id = uuid.uuid4().hex[:12]
        self.task_id = task_id
        self.titulo = catalog.task(task_id)["titulo"]
        self.lines = []
        self.truncated = False
        self.state = "en_curso"          # en_curso | ok | fallo | timeout | cancelado | error
        self.exit_code = None
        self.started = datetime.now()
        self.finished = None
        self.proc = None
        self.cancelled = False
        self.timed_out = False

    def snapshot(self, since=0):
        return {
            "id": self.id, "tarea": self.task_id, "titulo": self.titulo, "estado": self.state, "codigo_salida": self.exit_code,
            "inicio": self.started.isoformat(timespec="seconds"), "fin": self.finished.isoformat(timespec="seconds") if self.finished else None,
            "lineas": self.lines[since:], "siguiente": len(self.lines), "truncado": self.truncated,
        }


def start(task_id):
    """Lanza la tarea en segundo plano. Lanza KeyError (id desconocido), NotAvailable o Busy."""
    spec = catalog.task(task_id)
    ok, reason = availability(task_id)
    if not ok:
        raise NotAvailable(reason)
    with _STATE:
        owner = _ACTIVE_LOCKS.get(spec["lock"])
        if owner and not _RUNS[owner].finished:
            raise Busy(f"Ya hay una ejecución en curso que usa «{spec['lock']}»: {_RUNS[owner].titulo}")
        run = Run(task_id)
        _RUNS[run.id] = run
        _ACTIVE_LOCKS[spec["lock"]] = run.id
    threading.Thread(target=_execute, args=(run,), daemon=True, name=f"qa-{run.id}").start()
    return run


def get(run_id):
    return _RUNS[run_id]


def cancel(run_id):
    run = _RUNS[run_id]
    if run.finished or not run.proc:
        return False
    run.cancelled = True
    _kill_tree(run.proc)
    return True


def _kill_tree(proc):
    try:
        if config.IS_WINDOWS:
            subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"], capture_output=True, timeout=20)
        else:
            os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
    except Exception:
        proc.kill()


def _decode(raw):
    try:
        return raw.decode("utf-8").rstrip("\r\n")
    except UnicodeDecodeError:
        return raw.decode("cp1252", errors="replace").rstrip("\r\n")


def _execute(run):
    spec = catalog.task(run.task_id)
    results_dir = config.RESULTS / run.task_id
    log_path = results_dir / (run.started.strftime("%Y%m%d-%H%M%S") + ".log")
    try:
        for sub in ("", "e2e", "newman", "k6", "sonda", "concurrencia"):
            (config.RESULTS / sub).mkdir(parents=True, exist_ok=True)
        results_dir.mkdir(parents=True, exist_ok=True)
        resolved = catalog.resolve(run.task_id)
        resolved["cwd"].mkdir(parents=True, exist_ok=True)
        _emit(run, None, f"$ {catalog.full_display(run.task_id, 'powershell' if config.IS_WINDOWS else 'bash')}")
        kwargs = {"cwd": str(resolved["cwd"]), "env": resolved["env"], "stdout": subprocess.PIPE,
                  "stderr": subprocess.PIPE if spec.get("stdout_only") else subprocess.STDOUT, "shell": False}
        if config.IS_WINDOWS:
            kwargs["creationflags"] = 0x00000200 | 0x08000000      # grupo de procesos nuevo, sin ventana
            command = catalog.windows_cmdline(resolved["argv"])
        else:
            kwargs["start_new_session"] = True
            command = resolved["argv"]
        run.proc = subprocess.Popen(command, **kwargs)
    except Exception as exc:
        _emit(run, None, f"No se pudo iniciar la tarea: {type(exc).__name__}")
        _finish(run, "error", None, log_path)
        return

    timer = threading.Timer(spec["timeout_s"], lambda: (setattr(run, "timed_out", True), _kill_tree(run.proc)))
    timer.daemon = True
    timer.start()
    stderr_thread = None
    stdout_file = None
    try:
        if spec.get("stdout_only"):
            stdout_file = open(results_dir / "stdout.json", "wb")
            stderr_thread = threading.Thread(target=_pump, args=(run, run.proc.stderr, log_path), daemon=True)
            stderr_thread.start()
            shutil.copyfileobj(run.proc.stdout, stdout_file)
        else:
            _pump(run, run.proc.stdout, log_path)
        run.proc.wait()
        if stderr_thread:
            stderr_thread.join(timeout=5)
    finally:
        timer.cancel()
        if stdout_file:
            stdout_file.close()
    code = run.proc.returncode
    ok_codes = spec.get("ok_exit_codes", [0])
    if run.cancelled:
        state = "cancelado"
    elif run.timed_out:
        state = "timeout"
    else:
        state = "ok" if code in ok_codes else "fallo"
    _finish(run, state, code, log_path)


def _pump(run, stream, log_path):
    with open(log_path, "a", encoding="utf-8") as log:
        for raw in iter(stream.readline, b""):
            _emit(run, log, _decode(raw))


def _emit(run, log, text):
    line = mask(text)
    if log is not None:
        log.write(line + "\n")
    if len(run.lines) < _MAX_MEMORY_LINES:
        run.lines.append(line)
    else:
        run.truncated = True


def _finish(run, state, code, log_path):
    run.state, run.exit_code, run.finished = state, code, datetime.now()
    meta = {
        "run_id": run.id, "tarea": run.task_id, "titulo": run.titulo, "estado": state, "codigo_salida": code,
        "inicio": run.started.isoformat(timespec="seconds"), "fin": run.finished.isoformat(timespec="seconds"),
        "duracion_s": round((run.finished - run.started).total_seconds(), 1),
        "comando": catalog.full_display(run.task_id, "powershell" if config.IS_WINDOWS else "bash"),
        "registro": log_path.name,
    }
    try:
        folder = config.RESULTS / run.task_id
        folder.mkdir(parents=True, exist_ok=True)
        (folder / (log_path.stem + ".json")).write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
        (folder / "latest.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
        _prune(folder)
    finally:
        with _STATE:
            lock = catalog.task(run.task_id)["lock"]
            if _ACTIVE_LOCKS.get(lock) == run.id:
                _ACTIVE_LOCKS.pop(lock, None)


def _prune(folder):
    metas = sorted(folder.glob("2*.json"))
    for old in metas[:-config.KEEP_RUNS_PER_TASK]:
        old.unlink(missing_ok=True)
        old.with_suffix(".log").unlink(missing_ok=True)


def last_run(task_id):
    path = config.RESULTS / task_id / "latest.json"
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None


def running():
    return [run.snapshot(len(run.lines)) for run in _RUNS.values() if not run.finished]
