"""Configuración fija del QA Dashboard. No contiene secretos: solo rutas, el puerto local y los nombres públicos del repositorio."""
import os
import platform
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]          # raíz del repositorio
APP = ROOT / "app"
DASH = ROOT / "qa-dashboard"
STATIC = DASH / "static"
RESULTS = DASH / "resultados"                        # una carpeta por tarea con el registro de cada ejecución real (ignorada por Git)
DOCS_TESTING = ROOT / "docs" / "testing"

HOST = "127.0.0.1"                                   # solo local: el panel nunca escucha en la red
PORT = int(os.environ.get("QA_DASHBOARD_PORT", "8765"))

GITHUB_REPO = os.environ.get("QA_GITHUB_REPO", "sebastianprior/PetshopApp")   # repositorio público donde corre el CI
SONAR_PROJECT = os.environ.get("QA_SONAR_PROJECT", "sebastianprior_PetshopApp")

STALE_HOURS = 24                                     # una evidencia más vieja que esto se marca como «desactualizada»
KEEP_RUNS_PER_TASK = 5
IS_WINDOWS = platform.system() == "Windows"

# Dónde está el sistema que se prueba (solo lectura, para saber si está levantado). Siempre local.
LOCAL_API_URL = "http://127.0.0.1:8080"
LOCAL_WEB_URL = "http://127.0.0.1:5173"
