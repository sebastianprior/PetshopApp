"""Fuentes en línea de SOLO LECTURA: GitHub Actions y SonarCloud (APIs públicas, sin credenciales de ningún tipo).
Si no hay internet o la API limita las consultas, se informa el motivo real; nunca se inventan datos."""
import json
import time
import urllib.error
import urllib.request

from . import config

_CACHE = {}
_META = {}
_TTL_SECONDS = 600          # GitHub permite solo 60 consultas por hora sin credenciales: se consulta a lo sumo cada 10 minutos
_HEADERS = {"User-Agent": "petshop-qa-dashboard", "Accept": "application/json"}


def _disk_path(url):
    import hashlib
    return config.RESULTS / "_cache" / (hashlib.sha1(url.encode()).hexdigest()[:16] + ".json")


def _get(url, ttl=_TTL_SECONDS):
    """Devuelve (datos, error). Cache en memoria; ante un fallo (sin internet, límite de GitHub) se usa la última consulta
    exitosa guardada en disco y se deja registrado de cuándo es (ver freshness)."""
    now = time.time()
    cached = _CACHE.get(url)
    if cached and now - cached[0] < ttl:
        return cached[1], None
    try:
        request = urllib.request.Request(url, headers=_HEADERS)
        with urllib.request.urlopen(request, timeout=12) as response:
            data = json.loads(response.read().decode("utf-8"))
        _CACHE[url] = (now, data)
        _META[url] = {"t": now, "cache": False, "motivo": ""}
        try:
            path = _disk_path(url)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(json.dumps({"t": now, "data": data}), encoding="utf-8")
        except OSError:
            pass
        return data, None
    except urllib.error.HTTPError as exc:
        if exc.code == 403 and exc.headers.get("X-RateLimit-Remaining") == "0":
            reset = exc.headers.get("X-RateLimit-Reset")
            when = time.strftime("%H:%M", time.localtime(int(reset))) if reset and reset.isdigit() else "dentro de unos minutos"
            reason = f"GitHub limitó las consultas anónimas (60 por hora); se renueva a las {when}"
        else:
            reason = f"GitHub respondió HTTP {exc.code}"
    except (urllib.error.URLError, TimeoutError, OSError, ValueError) as exc:
        reason = f"sin conexión ({type(exc).__name__})"
    # Falló la consulta: se usa la última copia buena, rotulada con su antigüedad
    try:
        saved = json.loads(_disk_path(url).read_text(encoding="utf-8"))
        _META[url] = {"t": saved["t"], "cache": True, "motivo": reason}
        return saved["data"], None
    except (OSError, ValueError, KeyError):
        return None, reason


def freshness(url_part="/actions/runs?"):
    """De cuándo son los datos de GitHub que se están mostrando y si vienen de la copia guardada."""
    for url, meta in _META.items():
        if url_part in url:
            return {"obtenido_en": meta["t"], "desde_copia_guardada": meta["cache"], "motivo": meta["motivo"]}
    return None


# ---------------------------------------------------------------- GitHub Actions

def github_runs(limit=30):
    url = f"https://api.github.com/repos/{config.GITHUB_REPO}/actions/runs?per_page={limit}"
    data, error = _get(url)
    if error or not data:
        return None, error or "sin datos"
    runs = [{
        "id": run["id"], "workflow": run["name"], "rama": run["head_branch"], "sha": run["head_sha"][:7], "estado": run["status"],
        "resultado": run["conclusion"], "fecha": run["created_at"], "evento": run["event"], "url": run["html_url"],
        "mensaje": (run.get("display_title") or "")[:90],
    } for run in data.get("workflow_runs", [])]
    return runs, None


def github_jobs(run_id):
    data, error = _get(f"https://api.github.com/repos/{config.GITHUB_REPO}/actions/runs/{run_id}/jobs?per_page=30")
    if error or not data:
        return None, error or "sin datos"
    return [{"nombre": job["name"], "estado": job["status"], "resultado": job["conclusion"], "url": job["html_url"],
             "inicio": job.get("started_at"), "fin": job.get("completed_at")} for job in data.get("jobs", [])], None


def latest_run(runs, workflow_name, branch=None):
    """El run más reciente (ya terminado) de un workflow; prefiere la rama principal si existe."""
    candidates = [r for r in runs if r["workflow"].startswith(workflow_name) and r["estado"] == "completed"]
    preferred = [r for r in candidates if r["rama"] == (branch or "main")]
    pool = preferred or candidates
    return pool[0] if pool else None


# ---------------------------------------------------------------- SonarCloud

def sonar_quality_gate():
    url = f"https://sonarcloud.io/api/qualitygates/project_status?projectKey={config.SONAR_PROJECT}"
    data, error = _get(url)
    if error or not data:
        return None, error or "sin datos"
    status = data.get("projectStatus", {})
    return {
        "estado": status.get("status"),
        "condiciones": [{"metrica": c.get("metricKey"), "estado": c.get("status"), "valor": c.get("actualValue"),
                         "umbral": c.get("errorThreshold")} for c in status.get("conditions", [])],
        "url": f"https://sonarcloud.io/project/overview?id={config.SONAR_PROJECT}",
    }, None
