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

def _sonar_project_key():
    """El proyecto de SonarCloud se lee de sonar-project.properties, para que el panel siempre siga al repositorio."""
    try:
        for line in (ROOT / "sonar-project.properties").read_text(encoding="utf-8").splitlines():
            if line.strip().startswith("sonar.projectKey="):
                return line.split("=", 1)[1].strip()
    except OSError:
        pass
    return "sebastianprior_PetshopApp"


# Repositorio público de cuyo CI se muestran los runs. Se puede cambiar sin tocar código: QA_GITHUB_REPO=JuanBPeiretti/PetshopApp
GITHUB_REPO = os.environ.get("QA_GITHUB_REPO", "sebastianprior/PetshopApp")
SONAR_PROJECT = os.environ.get("QA_SONAR_PROJECT") or _sonar_project_key()

STALE_HOURS = 24                                     # una evidencia más vieja que esto se marca como «desactualizada»
KEEP_RUNS_PER_TASK = 5
IS_WINDOWS = platform.system() == "Windows"

# Dónde está el sistema que se prueba (solo lectura, para saber si está levantado). Siempre local.
LOCAL_API_URL = "http://127.0.0.1:8080"
LOCAL_WEB_URL = "http://127.0.0.1:5173"
