"""Catálogo: la lista blanca de tareas que el panel puede ejecutar y la descripción de cada apartado.

El navegador nunca envía un comando: solo el id de una tarea. Acá se convierte ese id en una lista de argumentos fija
(sin shell, sin texto del usuario) con las rutas resueltas para este equipo.
"""
import json
import os
import shutil
import sys
from pathlib import Path

from . import config

_CATALOG = None

# Variables de entorno que se le pasan a una tarea (lista blanca). Todo lo demás —tokens, claves, SONAR_TOKEN, etc.— NO llega.
ENV_ALLOWLIST = ["PATH", "PATHEXT", "SYSTEMROOT", "SystemDrive", "COMSPEC", "WINDIR", "TEMP", "TMP", "TMPDIR",
                 "USERPROFILE", "HOME", "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA", "PROGRAMFILES", "PROGRAMFILES(X86)",
                 "PROGRAMDATA", "JAVA_HOME", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE", "OS", "LANG", "LC_ALL"]

# Caracteres que una lista de argumentos fija nunca necesita y que delatarían un intento de encadenar comandos
_FORBIDDEN_IN_ARGV = ["&&", "||", "|", ";", "`", "$(", ">", "<", "\n", "\r"]


def load(force=False):
    global _CATALOG
    if _CATALOG is None or force:
        with open(config.DASH / "catalog.json", encoding="utf-8") as handle:
            _CATALOG = json.load(handle)
    return _CATALOG


def tasks():
    return load()["tareas"]


def task(task_id):
    """Devuelve la tarea o lanza KeyError: un id que no está en el catálogo no se puede ejecutar."""
    return tasks()[task_id]


def sections():
    return load()["secciones"]


def section(section_id):
    for item in sections():
        if item["id"] == section_id:
            return item
    raise KeyError(section_id)


def sec_criteria():
    return load()["criterios_sec"]


def evidence_roots():
    return {key: (config.ROOT / rel) for key, rel in load()["evidencias"].items()}


# ---------------------------------------------------------------- resolución de marcadores

def _tool(name):
    if name == "MVNW":
        return str(config.APP / ("mvnw.cmd" if config.IS_WINDOWS else "mvnw"))
    if name == "NPM":
        return shutil.which("npm.cmd" if config.IS_WINDOWS else "npm") or ("npm.cmd" if config.IS_WINDOWS else "npm")
    if name == "PYTHON":
        return sys.executable
    if name == "PLAYWRIGHT":
        return str(config.APP / "src" / "app" / "node_modules" / ".bin" / ("playwright.cmd" if config.IS_WINDOWS else "playwright"))
    if name == "ROOT":
        return str(config.ROOT)
    if name == "RESULTS":
        return str(config.RESULTS)
    if name == "PW_CHANNEL":
        return os.environ.get("PW_CHANNEL", "")
    raise KeyError(name)


def _substitute(text):
    for marker in ("MVNW", "NPM", "PYTHON", "PLAYWRIGHT", "ROOT", "RESULTS", "PW_CHANNEL"):
        token = "{" + marker + "}"
        if token in text:
            text = text.replace(token, _tool(marker))
    return text


def resolve(task_id):
    """Lista de argumentos, directorio de trabajo y entorno ya resueltos para este equipo."""
    spec = task(task_id)
    argv = [_substitute(part) for part in spec["argv"]]
    # Un programa dado por nombre (newman, k6) se busca en el PATH: así se ejecuta el binario real
    first = argv[0]
    if not os.path.isabs(first):
        argv[0] = shutil.which(first) or first
    cwd_text = spec["cwd"]
    if cwd_text.startswith("@resultados"):
        sub = cwd_text.split("/", 1)[1] if "/" in cwd_text else ""
        cwd = config.RESULTS / sub
    else:
        cwd = config.ROOT / cwd_text
    env = {key: os.environ[key] for key in ENV_ALLOWLIST if key in os.environ}
    for key, value in spec.get("env", {}).items():
        value = _substitute(value)
        if value != "":
            env[key] = value
    return {"argv": argv, "cwd": cwd, "env": env}


def binaries_missing(task_id):
    """Programas que la tarea necesita y no están en este equipo."""
    missing = []
    for name in task(task_id).get("binarios", []):
        resolved = _substitute(name)
        if not (os.path.isabs(resolved) and os.path.exists(resolved)) and not shutil.which(resolved):
            missing.append(os.path.basename(resolved).replace(".cmd", ""))
    return missing


# ---------------------------------------------------------------- cómo se escribe el comando (pantalla y guía)

_NEEDS_QUOTES = set(" ,;=&|()<>^%!'\"")


def _quote(arg, style):
    if arg == "" or any(ch in _NEEDS_QUOTES for ch in arg):
        if '"' in arg:
            raise ValueError("un argumento del catálogo no puede contener comillas dobles")
        return '"' + arg + '"'
    return arg


def windows_cmdline(argv):
    """Línea de comandos para CreateProcess: se entrecomillan los argumentos con espacios, comas o signos igual,
    que el intérprete de los .cmd trata como separadores (por ejemplo -Dtest=A,B)."""
    return " ".join(_quote(part, "windows") for part in argv)


def display_command(task_id, shell="powershell"):
    """El comando tal como se escribiría a mano en una terminal (relativo al repositorio, sin rutas de este equipo)."""
    spec = task(task_id)
    parts = []
    for raw in spec["argv"]:
        text = raw
        text = text.replace("{MVNW}", ".\\mvnw.cmd" if shell == "powershell" else "./mvnw")
        text = text.replace("{PLAYWRIGHT}", "npx playwright")
        text = text.replace("{NPM}", "npm").replace("{PYTHON}", "python" if shell == "powershell" else "python3")
        text = text.replace("{ROOT}/", "").replace("{RESULTS}/", "qa-dashboard/resultados/")
        parts.append(text)
    command = " ".join(p if p == "npx playwright" else _quote(p, shell) for p in parts)
    cwd = spec["cwd"]
    cwd = "." if cwd.startswith("@resultados") else cwd
    # Los comandos que se escriben desde la raíz del repositorio usan rutas relativas a ella
    return {"cwd": cwd, "comando": command}


def full_display(task_id, shell="powershell"):
    info = display_command(task_id, shell)
    if info["cwd"] in (".", ""):
        return info["comando"]
    joiner = "; " if shell == "powershell" else " && "
    return f"cd {info['cwd']}{joiner}{info['comando']}"


# ---------------------------------------------------------------- validación

def validate():
    """Problemas del catálogo (lista vacía si está bien). Se usa al arrancar y en las pruebas del panel."""
    problems = []
    catalog = load()
    for task_id, spec in catalog["tareas"].items():
        for field in ("titulo", "cwd", "argv", "timeout_s", "lock"):
            if field not in spec:
                problems.append(f"tarea {task_id}: falta «{field}»")
        argv = spec.get("argv", [])
        if not argv or not all(isinstance(part, str) for part in argv):
            problems.append(f"tarea {task_id}: argv debe ser una lista de textos")
        for part in argv:
            for bad in _FORBIDDEN_IN_ARGV:
                if bad in part:
                    problems.append(f"tarea {task_id}: el argumento «{part}» contiene «{bad}»")
        cwd = spec.get("cwd", "")
        if cwd.startswith("/") or ".." in cwd or ":" in cwd:
            problems.append(f"tarea {task_id}: cwd «{cwd}» debe ser relativo al repositorio")
    for item in catalog["secciones"]:
        for task_id in item.get("tareas", []):
            if task_id not in catalog["tareas"]:
                problems.append(f"sección {item['id']}: la tarea «{task_id}» no existe")
        for ev in item.get("evidencia", []):
            if ev["clave"] not in catalog["evidencias"]:
                problems.append(f"sección {item['id']}: evidencia «{ev['clave']}» desconocida")
    for criterion in catalog["criterios_sec"]:
        if criterion["tarea"] not in catalog["tareas"]:
            problems.append(f"criterio {criterion['id']}: la tarea «{criterion['tarea']}» no existe")
    return problems
