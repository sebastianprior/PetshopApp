"""Calcula, para cada apartado, el resultado REAL a partir de los reportes y fuentes en línea, y lo compara con lo esperado.

Estados de cumplimiento:
  cumple        el resultado real alcanza lo esperado y la evidencia es reciente
  no_cumple     hay fallos o no se alcanza el umbral
  parcial       pasa, pero parte de lo esperado no se pudo verificar (pruebas omitidas, clases sin ejecutar)
  desactualizado hay evidencia que cumple, pero es de hace más de STALE_HOURS horas
  sin_ejecutar  no hay evidencia todavía
  no_disponible no se puede consultar o ejecutar en este equipo (falta Docker, k6, internet...)
  pendiente     la herramienta todavía no está implementada o no produjo ningún resultado
"""
import re
from datetime import datetime
from pathlib import Path

from . import catalog, config, docs_md, parsers, runner, sources

STALE_CI_DAYS = 7

ESTADOS = {
    "cumple": "Cumple", "no_cumple": "No cumple", "parcial": "Cumple parcialmente", "desactualizado": "Desactualizado",
    "sin_ejecutar": "Sin ejecutar", "no_disponible": "No disponible aquí", "pendiente": "Pendiente",
}

_TEST_FILES = {}


# ---------------------------------------------------------------- utilidades

def iso(when):
    return when.isoformat(timespec="seconds") if when else None


def hours_since(when):
    return (datetime.now() - when).total_seconds() / 3600.0 if when else None


def pct(ratio):
    return "—" if ratio is None else f"{ratio * 100:.1f} %".replace(".", ",")


def age_text(when):
    hours = hours_since(when)
    if hours is None:
        return ""
    if hours < 1:
        return "hace menos de 1 hora"
    if hours < 48:
        return f"hace {int(hours)} h"
    return f"hace {int(hours // 24)} días"


def _result(estado, explicacion, resumen, metricas=None, fecha=None, fuente="", extra=None):
    return {"estado": estado, "explicacion": explicacion, "resumen": resumen, "metricas": metricas or [], "fecha": fecha,
            "fuente": fuente, "extra": extra or {}}


def _apply_staleness(result):
    """Una evidencia que cumple pero es vieja se muestra como desactualizada. Un fallo viejo NO se oculta."""
    when = result["fecha"]
    if result["estado"] in ("cumple", "parcial") and when and hours_since(when) > config.STALE_HOURS:
        base = ESTADOS[result["estado"]].lower()
        result["estado"] = "desactualizado"
        result["explicacion"] = f"El último resultado ({base}) es {age_text(when)}: volvé a ejecutarlo para tener evidencia actual. " + result["explicacion"]
    return result


def find_test_file(class_name):
    if not _TEST_FILES:
        for path in (config.APP / "src" / "test").rglob("*.java"):
            _TEST_FILES[path.stem] = path.relative_to(config.ROOT).as_posix()
    return _TEST_FILES.get(class_name)


def _surefire():
    return parsers.surefire(config.APP / "target" / "surefire-reports")


def _class_row(name, classes):
    info = (classes or {}).get(name)
    if not info:
        return {"clase": name, "estado": "sin_ejecutar", "tests": None, "fallos": None, "errores": None, "omitidos": None, "fecha": None,
                "archivo": find_test_file(name), "detalle": "No hay reporte de esta clase: todavía no se ejecutó."}
    executed = info["tests"] - info["omitidos"]
    if info["fallos"] or info["errores"]:
        estado, detalle = "no_cumple", "Fallan: " + ", ".join(info["fallidos"]) if info["fallidos"] else "Hay pruebas fallidas."
    elif info["tests"] and info["omitidos"] == info["tests"]:
        estado = "parcial"
        detalle = "Omitida: " + (info["motivos_omision"][0] if info["motivos_omision"] else "sin motivo informado")
    elif info["omitidos"]:
        estado = "parcial"
        detalle = f"{info['omitidos']} omitida(s): " + (info["motivos_omision"][0] if info["motivos_omision"] else "sin motivo informado")
    else:
        estado, detalle = "cumple", ""
    return {"clase": name, "estado": estado, "tests": info["tests"], "ejecutados": executed, "fallos": info["fallos"], "errores": info["errores"],
            "omitidos": info["omitidos"], "segundos": info["segundos"], "fecha": iso(info["fecha"]), "archivo": find_test_file(name), "detalle": detalle}


def _aggregate_rows(rows):
    """Estado conjunto de un grupo de clases: gana lo peor; si faltan clases es parcial, y si faltan todas, sin ejecutar."""
    estados = [r["estado"] for r in rows]
    if "no_cumple" in estados:
        return "no_cumple"
    if all(e == "sin_ejecutar" for e in estados):
        return "sin_ejecutar"
    if "sin_ejecutar" in estados or "parcial" in estados:
        return "parcial"
    return "cumple"


def _newest(rows):
    dates = [datetime.fromisoformat(r["fecha"]) for r in rows if r.get("fecha")]
    return max(dates) if dates else None


# ---------------------------------------------------------------- tipos de apartado

def r_surefire_all(section):
    classes = _surefire()
    if not classes:
        return _result("sin_ejecutar", "No hay reportes de Surefire todavía. Ejecutá todas las pruebas del backend.", "Sin evidencia",
                       fuente="app/target/surefire-reports")
    totals = parsers.surefire_totals(classes)
    newest = max(c["fecha"] for c in classes.values())
    oldest = min(c["fecha"] for c in classes.values())
    failing = sorted(name for name, c in classes.items() if c["fallos"] or c["errores"])
    skipped = {name: c["motivos_omision"] for name, c in classes.items() if c["omitidos"]}
    metrics = [["Clases de prueba", totals["clases"]], ["Pruebas", totals["tests"]], ["Ejecutadas", totals["tests"] - totals["omitidos"]],
               ["Fallos", totals["fallos"]], ["Errores", totals["errores"]], ["Omitidas", totals["omitidos"]],
               ["Reporte más reciente", iso(newest)], ["Reporte más antiguo", iso(oldest)]]
    extra = {"fallidas": failing, "omitidas": [{"clase": n, "motivos": m} for n, m in skipped.items()]}
    if failing:
        return _result("no_cumple", f"Hay {totals['fallos'] + totals['errores']} fallo(s)/error(es) en: {', '.join(failing)}.",
                       f"{totals['fallos'] + totals['errores']} fallos", metrics, newest, "Surefire", extra)
    if totals["omitidos"]:
        reasons = sorted({m for ms in skipped.values() for m in ms})
        return _apply_staleness(_result("parcial", f"0 fallos, pero {totals['omitidos']} prueba(s) omitidas ({'; '.join(reasons) or 'sin motivo informado'}): "
                                        "esas se verifican en el CI.", f"{totals['tests'] - totals['omitidos']} pasan · {totals['omitidos']} omitidas",
                                        metrics, newest, "Surefire", extra))
    return _apply_staleness(_result("cumple", "Todas las pruebas ejecutadas pasan.", f"{totals['tests']} pruebas · 0 fallos", metrics, newest, "Surefire", extra))


def r_surefire_clases(section):
    classes = _surefire()
    rows = [_class_row(name, classes) for name in section["clases"]]
    estado = _aggregate_rows(rows)
    newest = _newest(rows)
    executed = sum(r.get("ejecutados") or 0 for r in rows)
    failed = sum((r["fallos"] or 0) + (r["errores"] or 0) for r in rows)
    metrics = [["Clases", f"{sum(1 for r in rows if r['estado'] != 'sin_ejecutar')} de {len(rows)} con reporte"], ["Pruebas ejecutadas", executed], ["Fallos", failed]]
    if section["id"] == "resiliencia":
        metrics += _timeout_metrics()
    explanation = {
        "cumple": "Todas las clases se ejecutaron y pasan.",
        "no_cumple": "Hay clases con fallos: ver el detalle.",
        "parcial": "Pasan, pero hay clases sin ejecutar u omitidas (por ejemplo, las que necesitan Docker): ver el detalle.",
        "sin_ejecutar": "Ninguna de estas clases tiene reporte todavía.",
    }[estado]
    result = _result(estado, explanation, f"{executed} pruebas · {failed} fallos", metrics, newest, "Surefire", {"clases": rows})
    result = _apply_staleness(result)
    return _with_ci(section, result)


def _timeout_metrics():
    props = (config.APP / "src" / "main" / "resources" / "application.properties").read_text(encoding="utf-8")
    values = dict(re.findall(r"^(petshop\.payments\.(?:timeout-ms|soap-read-timeout-ms))=(\d+)", props, re.M))
    out = []
    if "petshop.payments.timeout-ms" in values:
        out.append(["Timeout del checkout (application.properties)", f"{values['petshop.payments.timeout-ms']} ms"])
    if "petshop.payments.soap-read-timeout-ms" in values:
        out.append(["Timeout de lectura SOAP (application.properties)", f"{values['petshop.payments.soap-read-timeout-ms']} ms"])
    return out


def r_sec(section):
    classes = _surefire()
    criteria = []
    for item in catalog.sec_criteria():
        row = _class_row(item["clase"], classes)
        criteria.append({"id": item["id"], "titulo": item["titulo"], "dado": item["dado"], "cuando": item["cuando"], "entonces": item["entonces"],
                         "tarea": item["tarea"], "clase": item["clase"], "archivo": row["archivo"], "estado": row["estado"], "tests": row["tests"],
                         "fallos": (row["fallos"] or 0) + (row["errores"] or 0) if row["tests"] is not None else None, "fecha": row["fecha"],
                         "detalle": row["detalle"], "hallazgos": item["hallazgos"], "veredicto_informe": "CUMPLE",
                         "comando": catalog.full_display(item["tarea"], "powershell")})
    estado = _aggregate_rows(criteria)
    newest = _newest(criteria)
    passing = sum(1 for c in criteria if c["estado"] == "cumple")
    tests = sum(c["tests"] or 0 for c in criteria)
    metrics = [["Criterios que pasan", f"{passing} de {len(criteria)}"], ["Pruebas de seguridad", tests],
               ["Hallazgos declarados", sum(len(c["hallazgos"]) for c in criteria)]]
    explanation = {
        "cumple": "Los 10 criterios pasan en la última ejecución.",
        "no_cumple": "Algún criterio falla: ver la tabla.",
        "parcial": "Algunos criterios todavía no tienen reporte: ejecutá los 10.",
        "sin_ejecutar": "Todavía no se ejecutó ningún criterio.",
    }[estado]
    return _apply_staleness(_result(estado, explanation, f"{passing} de {len(criteria)} criterios cumplen", metrics, newest, "Surefire", {"criterios": criteria}))


def r_jacoco(section):
    data = parsers.jacoco(config.APP / "target" / "site" / "jacoco" / "jacoco.xml")
    thresholds = parsers.pom_thresholds(config.APP / "pom.xml")
    if not data:
        return _result("sin_ejecutar", "No hay informe de JaCoCo todavía. Ejecutá las pruebas con control de cobertura.", "Sin evidencia", fuente="app/target/site/jacoco")
    line, branch = data["negocio_line"]["ratio"], data["negocio_branch"]["ratio"]
    ok_line = line is not None and line >= thresholds.get("lineas", 0)
    ok_branch = branch is not None and branch >= thresholds.get("ramas", 0)
    metrics = [["Líneas, capa de negocio", f"{pct(line)} (mínimo {pct(thresholds.get('lineas'))})"], ["Ramas, capa de negocio", f"{pct(branch)} (mínimo {pct(thresholds.get('ramas'))})"],
               ["Líneas, proyecto completo", pct(data["proyecto_line"]["ratio"])], ["Ramas, proyecto completo", pct(data["proyecto_branch"]["ratio"])],
               ["Líneas de negocio cubiertas", f"{data['negocio_line']['cubiertas']} de {data['negocio_line']['cubiertas'] + data['negocio_line']['perdidas']}"]]
    if ok_line and ok_branch:
        result = _result("cumple", "La cobertura de la capa de negocio supera los dos mínimos del pom.xml.", f"{pct(line)} líneas · {pct(branch)} ramas", metrics, data["fecha"], "JaCoCo")
    else:
        result = _result("no_cumple", "La cobertura de la capa de negocio no alcanza algún mínimo del pom.xml: el build fallaría.", f"{pct(line)} líneas · {pct(branch)} ramas", metrics, data["fecha"], "JaCoCo")
    result["esperado_texto"] = f"Líneas ≥ {pct(thresholds.get('lineas'))} y ramas ≥ {pct(thresholds.get('ramas'))} en la capa de negocio (service y payment); umbrales leídos del pom.xml."
    return _apply_staleness(result)


def r_pit(section):
    data = parsers.pit(config.APP / "target" / "pit-reports" / "mutations.xml")
    threshold = parsers.pom_thresholds(config.APP / "pom.xml").get("mutacion", 0)
    if not data or data["puntaje"] is None:
        return _with_ci(section, _result("sin_ejecutar", "No hay informe de PIT todavía. La mutación tarda varios minutos.", "Sin evidencia", fuente="app/target/pit-reports"))
    st = data["estados"]
    metrics = [["Mutantes generados", data["mutantes"]], ["Detectados por las pruebas", data["detectados"]], ["Sobrevivieron", st.get("SURVIVED", 0)],
               ["Sin cobertura", st.get("NO_COVERAGE", 0)], ["Puntaje de mutación", f"{pct(data['puntaje'])} (mínimo {pct(threshold)})"]]
    if data["puntaje"] >= threshold:
        result = _result("cumple", "El puntaje de mutación supera el mínimo del pom.xml.", f"{pct(data['puntaje'])} ({data['detectados']} de {data['viables']})", metrics, data["fecha"], "PIT")
    else:
        result = _result("no_cumple", "El puntaje de mutación no alcanza el mínimo del pom.xml.", f"{pct(data['puntaje'])} ({data['detectados']} de {data['viables']})", metrics, data["fecha"], "PIT")
    result["esperado_texto"] = f"Puntaje de mutación ≥ {pct(threshold)} (umbral leído del pom.xml)."
    return _with_ci(section, _apply_staleness(result))


def r_sonar(section):
    gate, error = sources.sonar_quality_gate()
    if error:
        return _result("no_disponible", f"No se pudo consultar SonarCloud: {error}.", "Sin conexión", fuente="SonarCloud (API pública)")
    url = gate["url"]
    if gate["estado"] == "OK":
        return _result("cumple", "SonarCloud informa el Quality Gate aprobado.", "Quality Gate: OK", [["Estado", "OK"]], None, "SonarCloud", {"url": url, "condiciones": gate["condiciones"]})
    if gate["estado"] in ("ERROR", "WARN"):
        failing = [c for c in gate["condiciones"] if c["estado"] != "OK"]
        return _result("no_cumple", "El Quality Gate no está aprobado: ver las condiciones.", f"Quality Gate: {gate['estado']}",
                       [[c["metrica"], f"{c['valor']} (umbral {c['umbral']})"] for c in failing], None, "SonarCloud", {"url": url, "condiciones": gate["condiciones"]})
    return _result("pendiente", "SonarCloud todavía no recibió ningún análisis de este proyecto (estado NONE). Falta cargar SONAR_TOKEN en los secretos de GitHub y que el CI lo ejecute; "
                   "este panel no maneja tokens.", "Sin análisis todavía", [["Estado informado por SonarCloud", gate["estado"] or "—"]], None, "SonarCloud", {"url": url})


def r_playwright(section):
    results = config.RESULTS / "e2e" / "playwright.json"
    last_run = config.APP / "src" / "app" / "test-results" / ".last-run.json"
    data = parsers.playwright_json(results)
    if data:
        metrics = [["Pruebas que pasan", data["esperadas"]], ["Fallan", data["inesperadas"]], ["Inestables", data["inestables"]], ["Omitidas", data["omitidas"]], ["Duración", f"{data['segundos']:.0f} s"]]
        if data["inesperadas"]:
            result = _result("no_cumple", "Hay pruebas E2E fallidas.", f"{data['inesperadas']} fallan de {data['esperadas'] + data['inesperadas']}", metrics, data["fecha"], "Playwright (ejecución desde este panel)")
        elif data["inestables"]:
            result = _result("parcial", "Pasan, pero hay pruebas inestables (necesitaron reintentos).", f"{data['esperadas']} pasan · {data['inestables']} inestables", metrics, data["fecha"], "Playwright (ejecución desde este panel)")
        else:
            result = _result("cumple", "Todas las pruebas E2E pasan.", f"{data['esperadas']} pasan · 0 fallan", metrics, data["fecha"], "Playwright (ejecución desde este panel)")
        return _with_ci(section, _apply_staleness(result))
    last = parsers.playwright_last_run(last_run)
    if last:
        metrics = [["Estado de la última corrida", last["estado"]], ["Pruebas fallidas", last["fallidas"]]]
        if last["estado"] == "passed":
            result = _result("cumple", "La última corrida local de Playwright terminó sin fallos (solo se guarda el estado, no el conteo).", "Última corrida local: passed", metrics, last["fecha"], "Playwright (.last-run.json)")
        else:
            result = _result("no_cumple", "La última corrida local de Playwright tuvo fallos.", f"{last['fallidas']} fallidas", metrics, last["fecha"], "Playwright (.last-run.json)")
        return _with_ci(section, _apply_staleness(result))
    return _with_ci(section, _result("sin_ejecutar", "No hay resultados de E2E en este equipo. Se ejecutan con el sistema local levantado (o se ven en el CI).", "Sin evidencia local", fuente="Playwright"))


# ---------------------------------------------------------------- CI

def _ci_jobs_for(section):
    """Estado en GitHub Actions de los jobs que respaldan este apartado."""
    wanted = section.get("ci_jobs", [])
    if not wanted:
        return None
    runs, error = sources.github_runs()
    if error:
        return {"error": error, "filas": []}
    rows = []
    for item in wanted:
        run = sources.latest_run(runs, item["workflow"])
        if not run:
            rows.append({"job": item["job"], "workflow": item["workflow"], "estado": "sin_ejecutar", "detalle": "No hay un run terminado de este workflow."})
            continue
        jobs, jerror = sources.github_jobs(run["id"])
        if jerror:
            rows.append({"job": item["job"], "workflow": item["workflow"], "estado": "no_disponible", "detalle": jerror, "url": run["url"]})
            continue
        job = next((j for j in jobs if j["nombre"].startswith(item["job"])), None)
        if not job:
            rows.append({"job": item["job"], "workflow": item["workflow"], "estado": "sin_ejecutar", "detalle": "El job no figura en el último run.", "url": run["url"]})
            continue
        estado = {"success": "cumple", "failure": "no_cumple", "cancelled": "no_cumple", "skipped": "sin_ejecutar"}.get(job["resultado"], "sin_ejecutar")
        rows.append({"job": job["nombre"], "workflow": run["workflow"], "estado": estado, "resultado": job["resultado"], "fecha": job["fin"] or run["fecha"],
                     "commit": run["sha"], "rama": run["rama"], "url": job["url"], "detalle": f"Run del commit {run['sha']} en la rama {run['rama']}"})
    return {"filas": rows, "error": None}


def _ci_date(row):
    try:
        return datetime.fromisoformat(row["fecha"].replace("Z", "+00:00")).astimezone().replace(tzinfo=None)
    except (KeyError, ValueError, AttributeError):
        return None


def _with_ci(section, local):
    """Suma la evidencia del CI. La evidencia local manda; si no hay una reciente, el CI la reemplaza (indicando la fuente)."""
    ci = _ci_jobs_for(section)
    if ci is None:
        return local
    local["extra"]["ci"] = ci
    rows = ci["filas"]
    if local["estado"] in ("sin_ejecutar", "desactualizado") and rows and all(r["estado"] == "cumple" for r in rows):
        newest = max((d for d in (_ci_date(r) for r in rows) if d), default=None)
        if newest and (datetime.now() - newest).days <= STALE_CI_DAYS:
            local["explicacion"] = (f"No hay una ejecución local reciente; el CI de GitHub Actions ejecutó esto ({age_text(newest)}) y terminó en verde. " + local["explicacion"]).strip()
            had_local = local["estado"] == "desactualizado"
            local["resumen"] = f"{local['resumen']} ({age_text(local['fecha'])}) · verde en el CI" if had_local and local["fecha"] else "Verde en el CI"
            local["estado"], local["fuente"] = "cumple", "GitHub Actions"
            local["fecha"] = newest
    elif local["estado"] in ("sin_ejecutar", "desactualizado") and any(r["estado"] == "no_cumple" for r in rows):
        local["estado"], local["fuente"] = "no_cumple", "GitHub Actions"
        local["explicacion"] = "El último job del CI relacionado falló: ver el detalle."
    return local


def r_ci_jobs(section):
    ci = _ci_jobs_for(section)
    local_rows = _local_rows(section["id"])
    if ci and ci["error"]:
        base = _result("no_disponible", f"No se pudo consultar GitHub Actions: {ci['error']}.", "Sin conexión", fuente="GitHub Actions")
    else:
        rows = ci["filas"] if ci else []
        estados = [r["estado"] for r in rows]
        newest = max((d for d in (_ci_date(r) for r in rows) if d), default=None)
        metrics = [[f"{r['workflow']}: {r['job'][:60]}", {"cumple": "success", "no_cumple": "failure"}.get(r["estado"], r["estado"])] for r in rows]
        if not rows:
            base = _result("sin_ejecutar", "Este apartado no tiene jobs asociados.", "Sin evidencia")
        elif "no_cumple" in estados:
            base = _result("no_cumple", "Algún job del CI falló.", "Hay jobs en rojo", metrics, newest, "GitHub Actions", {"ci": ci})
        elif all(e == "cumple" for e in estados):
            base = _result("cumple", "Todos los jobs relacionados terminaron en verde en el último run.", "Verde en el CI", metrics, newest, "GitHub Actions", {"ci": ci})
        else:
            base = _result("sin_ejecutar", "Algún job todavía no tiene un run terminado.", "Sin evidencia completa", metrics, newest, "GitHub Actions", {"ci": ci})
        if base["estado"] == "cumple" and newest and (datetime.now() - newest).days > STALE_CI_DAYS:
            base["estado"] = "desactualizado"
            base["explicacion"] = f"El último run verde es {age_text(newest)}. " + base["explicacion"]
    if local_rows:
        base["extra"]["local"] = local_rows
        failing = [r for r in local_rows if r["estado"] == "no_cumple"]
        if failing:
            base["estado"] = "no_cumple"
            base["explicacion"] = "Una ejecución local de este apartado falló: " + "; ".join(r["nombre"] for r in failing) + ". " + base["explicacion"]
    return base


def _local_rows(section_id):
    """Resultados de las tareas locales opcionales (solo si ya se ejecutaron desde este panel)."""
    rows = []
    if section_id == "rendimiento":
        data = parsers.k6_json(config.RESULTS / "k6" / "carga.json")
        if data:
            ok = data["p95_ms"] is not None and data["p95_ms"] < 500 and (data["errores"] or 0) < 0.01
            rows.append({"nombre": "k6 local", "estado": "cumple" if ok else "no_cumple", "detalle": f"p95 {data['p95_ms']:.0f} ms · errores {pct(data['errores'])}", "fecha": iso(data["fecha"])})
    if section_id == "escaneos":
        audit = parsers.npm_audit_json(config.RESULTS / "npm-audit" / "stdout.json")
        if audit:
            bad = audit["criticas"] + audit["altas"]
            rows.append({"nombre": "npm audit local (solo producción)", "estado": "no_cumple" if bad else "cumple", "fecha": iso(audit["fecha"]),
                         "detalle": f"{audit['criticas']} críticas · {audit['altas']} altas · {audit['moderadas']} moderadas · {audit['bajas']} bajas"})
        probe = parsers.sonda_json(config.RESULTS / "sonda" / "sonda-resultado.json")
        if probe:
            rows.append({"nombre": "Sonda de seguridad local", "estado": "no_cumple" if probe["fallidas"] else "cumple", "fecha": iso(probe["fecha"]),
                         "detalle": f"{probe['total'] - probe['fallidas']} de {probe['total']} pruebas pasan"})
    return rows


def r_pipeline(section):
    runs, error = sources.github_runs(30)
    if error:
        return _result("no_disponible", f"No se pudo consultar GitHub Actions: {error}.", "Sin conexión", fuente="GitHub Actions")
    main_runs = [r for r in runs if r["rama"] == "main" and r["estado"] == "completed"]
    latest = {}
    for run in main_runs:
        latest.setdefault(run["workflow"], run)
    if not latest:
        return _result("sin_ejecutar", "No hay runs terminados en la rama main.", "Sin runs en main", fuente="GitHub Actions", extra={"runs": runs})
    metrics = [[f"{name} (main)", f"{run['resultado']} · {run['sha']}"] for name, run in latest.items()]
    newest = max(datetime.fromisoformat(r["fecha"].replace("Z", "+00:00")).astimezone().replace(tzinfo=None) for r in latest.values())
    extra = {"runs": runs, "workflows": latest}
    if any(r["resultado"] != "success" for r in latest.values()):
        return _result("no_cumple", "El último run de main no terminó en verde en algún workflow.", "Hay workflows en rojo", metrics, newest, "GitHub Actions", extra)
    result = _result("cumple", "El último run de la rama principal terminó en verde en todos los workflows.", "Verde en main", metrics, newest, "GitHub Actions", extra)
    if (datetime.now() - newest).days > STALE_CI_DAYS:
        result["estado"], result["explicacion"] = "desactualizado", f"El último run es {age_text(newest)}. " + result["explicacion"]
    return result


# ---------------------------------------------------------------- documentos

def r_matriz(section):
    path = config.DOCS_TESTING / "matriz-de-trazabilidad.md"
    if not path.exists():
        return _result("pendiente", "No existe la matriz de trazabilidad.", "No existe", fuente="docs/testing")
    rows = docs_md.traceability(path)
    classes = _surefire()
    out, citadas, verificadas, fallan, faltan = [], set(), set(), set(), set()
    for row in rows:
        checks = []
        for name in row["backend"]:
            citadas.add(name)
            info = (classes or {}).get(name)
            if not info:
                faltan.add(name)
                checks.append({"clase": name, "estado": "sin_ejecutar"})
            elif info["fallos"] or info["errores"]:
                fallan.add(name)
                checks.append({"clase": name, "estado": "no_cumple"})
            else:
                verificadas.add(name)
                checks.append({"clase": name, "estado": "parcial" if info["omitidos"] and info["omitidos"] == info["tests"] else "cumple"})
        states = [c["estado"] for c in checks]
        estado = "no_cumple" if "no_cumple" in states else ("sin_ejecutar" if "sin_ejecutar" in states else ("parcial" if "parcial" in states else ("cumple" if states else "pendiente")))
        out.append({**row, "verificacion": checks, "estado": estado})
    frontend = {c for r in rows for c in r["frontend"]}
    e2e = {c for r in rows for c in r["e2e"]}
    metrics = [["Historias de usuario", len(rows)], ["Pruebas de backend citadas", len(citadas)], ["Verificadas contra Surefire (pasan)", len(verificadas)],
               ["Citadas pero sin reporte", len(faltan)], ["Citadas y fallan", len(fallan)],
               ["Pruebas de frontend citadas (no verificables desde Surefire)", len(frontend)], ["Casos E2E citados (no verificables desde Surefire)", len(e2e)]]
    if not classes:
        estado, explanation = "sin_ejecutar", "Hay una matriz, pero no hay reportes de Surefire contra los que verificarla."
    elif fallan:
        estado, explanation = "no_cumple", f"Alguna prueba citada falla: {', '.join(sorted(fallan))}."
    elif faltan:
        estado, explanation = "parcial", f"{len(faltan)} prueba(s) citadas no tienen reporte: {', '.join(sorted(faltan)[:6])}."
    else:
        estado, explanation = "cumple", "Todas las pruebas de backend citadas existen y pasan en la última ejecución."
    result = _result(estado, explanation, f"{len(verificadas)} de {len(citadas)} pruebas citadas verificadas", metrics, _newest([{"fecha": iso(c['fecha'])} for c in (classes or {}).values()]), "matriz + Surefire", {"filas": out})
    return _apply_staleness(result)


def r_defectos(section):
    path = config.DOCS_TESTING / "registro-de-defectos.md"
    if not path.exists():
        return _result("pendiente", "No existe el registro de defectos.", "No existe", fuente="docs/testing")
    data = docs_md.defects(path)
    opened = data["abiertos"]
    sev = lambda items, name: sum(1 for d in items if d["severidad"].lower().startswith(name))
    critical_open = sev(opened, "bloq") + sev(opened, "crít") + sev(opened, "crit")
    major_open = sev(opened, "mayor")
    metrics = [["Defectos cerrados", len(data["cerrados"])], ["Abiertos", len(opened)], ["Abiertos críticos o bloqueantes", critical_open], ["Abiertos mayores", major_open],
               ["Cerrados críticos", sev(data["cerrados"], "crít") + sev(data["cerrados"], "crit")]]
    fecha = parsers.modified(path)
    if critical_open or major_open > 3:
        result = _result("no_cumple", "Hay defectos abiertos por encima de lo que admite la rúbrica (0 críticos y como máximo 3 mayores).", f"{len(opened)} abiertos", metrics, fecha, "registro-de-defectos.md", data)
    else:
        result = _result("cumple", f"Dentro de lo admitido: {critical_open} críticos y {major_open} mayor(es) abiertos (máximo 3 con workaround). Se declaran todos los abiertos.",
                         f"{len(data['cerrados'])} cerrados · {len(opened)} abiertos", metrics, fecha, "registro-de-defectos.md", data)
    # El registro es un documento: su fecha no es una «ejecución», por eso no se marca como desactualizado
    return result


# ---------------------------------------------------------------- armado de la respuesta

_BUILDERS = {
    "surefire_all": r_surefire_all, "surefire_clases": r_surefire_clases, "sec": r_sec, "playwright": r_playwright, "jacoco": r_jacoco, "pit": r_pit,
    "sonar": r_sonar, "ci_jobs": r_ci_jobs, "pipeline": r_pipeline, "matriz": r_matriz, "defectos": r_defectos,
}


def _commands(section):
    out = []
    for task_id in section.get("tareas", []):
        spec = catalog.task(task_id)
        ok, reason = runner.availability(task_id)
        out.append({"tarea": task_id, "titulo": spec["titulo"], "powershell": catalog.full_display(task_id, "powershell"), "bash": catalog.full_display(task_id, "bash"),
                    "nota": spec.get("nota", ""), "advertencia": spec.get("advertencia", ""), "disponible": ok, "motivo": reason,
                    "ultima_ejecucion": runner.last_run(task_id)})
    return out


def _evidence(section):
    roots = catalog.evidence_roots()
    out = []
    for item in section.get("evidencia", []):
        base = roots[item["clave"]]
        target = base / item["ruta"] if item["ruta"] else base
        exists = target.exists()
        out.append({"etiqueta": item["etiqueta"], "ruta_local": target.relative_to(config.ROOT).as_posix(), "existe": exists, "fecha": iso(parsers.modified(target)) if exists else None,
                    "url": f"/evidencia/{item['clave']}/{item['ruta']}" if exists and item["ruta"] else None})
    return out


def _github_note():
    """Si los datos de GitHub vienen de la última consulta guardada (por internet caído o límite de consultas), se dice."""
    info = sources.freshness()
    if info and info["desde_copia_guardada"]:
        return f"Los datos de GitHub son de la última consulta guardada ({age_text(datetime.fromtimestamp(info['obtenido_en']))}) porque ahora: {info['motivo']}."
    return ""


def build_section(section_id):
    section = catalog.section(section_id)
    result = _BUILDERS[section["tipo"]](section)
    if section["tipo"] in ("pipeline", "ci_jobs") or section.get("ci_jobs"):
        note = _github_note()
        if note:
            result["explicacion"] = (result["explicacion"] + " " + note).strip()
    esperado = result.pop("esperado_texto", None) or section["esperado"]
    result["fecha"] = iso(result["fecha"]) if isinstance(result["fecha"], datetime) else result["fecha"]
    return {
        "id": section["id"], "numero": section["numero"], "titulo": section["titulo"], "que": section["que"], "por_que": section["por_que"],
        "herramienta": section["herramienta"], "guion": section.get("guion", ""), "comandos": _commands(section), "esperado": esperado,
        "obtenido": {"resumen": result["resumen"], "metricas": result["metricas"], "fecha": result["fecha"], "antiguedad": age_text(datetime.fromisoformat(result["fecha"])) if result["fecha"] else "",
                     "fuente": result["fuente"]},
        "evidencia": _evidence(section), "estado": result["estado"], "estado_texto": ESTADOS[result["estado"]], "explicacion": result["explicacion"], "extra": result["extra"],
    }


def build_overview():
    sections = []
    for section in catalog.sections():
        try:
            detail = build_section(section["id"])
            sections.append({"id": detail["id"], "numero": detail["numero"], "titulo": detail["titulo"], "estado": detail["estado"], "estado_texto": detail["estado_texto"],
                             "resumen": detail["obtenido"]["resumen"], "fecha": detail["obtenido"]["fecha"], "antiguedad": detail["obtenido"]["antiguedad"], "fuente": detail["obtenido"]["fuente"]})
        except Exception as exc:     # un apartado que falla no debe tumbar el panel: se informa
            sections.append({"id": section["id"], "numero": section["numero"], "titulo": section["titulo"], "estado": "no_disponible", "estado_texto": ESTADOS["no_disponible"],
                             "resumen": f"Error al leer la evidencia ({type(exc).__name__})", "fecha": None, "antiguedad": "", "fuente": ""})
    counts = {}
    for item in sections:
        counts[item["estado"]] = counts.get(item["estado"], 0) + 1
    return {"secciones": sections, "conteo": counts, "generado": iso(datetime.now())}
