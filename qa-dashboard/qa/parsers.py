"""Lectores de los reportes REALES que generan las herramientas. Cada función recibe una carpeta o un archivo y devuelve
datos medidos; si el archivo no existe devuelve None (el panel lo mostrará como «sin ejecutar», nunca con un valor inventado)."""
import json
import os
import xml.etree.ElementTree as ET
from datetime import datetime
from pathlib import Path

_MEMO = {}


def _memo(path, loader):
    """Evita volver a leer un reporte grande si su archivo no cambió."""
    path = Path(path)
    try:
        stamp = (path.stat().st_mtime_ns, path.stat().st_size)
    except OSError:
        return None
    key = str(path)
    cached = _MEMO.get(key)
    if cached and cached[0] == stamp:
        return cached[1]
    value = loader(path)
    _MEMO[key] = (stamp, value)
    return value


def modified(path):
    """Fecha de modificación de un archivo o de lo más reciente que haya dentro de una carpeta."""
    path = Path(path)
    if not path.exists():
        return None
    if path.is_file():
        return datetime.fromtimestamp(path.stat().st_mtime)
    newest = None
    for child in path.rglob("*"):
        if child.is_file():
            when = child.stat().st_mtime
            newest = when if newest is None or when > newest else newest
    return datetime.fromtimestamp(newest) if newest else None


# ---------------------------------------------------------------- Surefire (JUnit)

def surefire(directory):
    """{clase_simple: {...}} a partir de TEST-*.xml, o None si no hay reportes."""
    directory = Path(directory)
    files = sorted(directory.glob("TEST-*.xml")) if directory.exists() else []
    if not files:
        return None
    result = {}
    for file in files:
        info = _memo(file, _read_suite)
        if info:
            result[info["clase"]] = info
    return result or None


def _read_suite(file):
    suite = None
    failing, skipped_messages = [], []
    current = None
    try:
        for event, elem in ET.iterparse(file, events=("start", "end")):
            if event == "start":
                if elem.tag == "testsuite" and suite is None:
                    suite = dict(elem.attrib)
                elif elem.tag == "testcase":
                    current = elem.attrib.get("name", "?")
            else:
                if elem.tag in ("failure", "error") and current:
                    failing.append(current)
                elif elem.tag == "skipped":
                    skipped_messages.append((elem.attrib.get("message") or "").strip())
                if elem.tag in ("testcase", "system-out", "system-err"):
                    elem.clear()
    except ET.ParseError:
        return None
    if suite is None:
        return None
    full_name = suite.get("name", file.stem)
    return {
        "clase": full_name.rsplit(".", 1)[-1],
        "nombre_completo": full_name,
        "tests": int(suite.get("tests", 0)),
        "fallos": int(suite.get("failures", 0)),
        "errores": int(suite.get("errors", 0)),
        "omitidos": int(suite.get("skipped", 0)),
        "segundos": float(suite.get("time", 0) or 0),
        "fecha": datetime.fromtimestamp(file.stat().st_mtime),
        "fallidos": failing[:10],
        "motivos_omision": sorted({m for m in skipped_messages if m}),
    }


def surefire_totals(classes):
    return {
        "clases": len(classes),
        "tests": sum(c["tests"] for c in classes.values()),
        "fallos": sum(c["fallos"] for c in classes.values()),
        "errores": sum(c["errores"] for c in classes.values()),
        "omitidos": sum(c["omitidos"] for c in classes.values()),
    }


# ---------------------------------------------------------------- JaCoCo

def jacoco(xml_file, business_prefixes=("com/petshop/app/service", "com/petshop/app/payment")):
    """Cobertura del proyecto y de la capa de negocio (mismos paquetes que controla el pom.xml)."""
    return _memo(xml_file, lambda path: _read_jacoco(path, business_prefixes))


def _counter(elem, kind):
    for counter in elem.findall("counter"):
        if counter.attrib.get("type") == kind:
            return int(counter.attrib["missed"]), int(counter.attrib["covered"])
    return 0, 0


def _ratio(missed, covered):
    total = missed + covered
    return None if total == 0 else covered / total


def _read_jacoco(path, prefixes):
    try:
        root = ET.parse(path).getroot()
    except ET.ParseError:
        return None
    business = {"LINE": [0, 0], "BRANCH": [0, 0]}
    for package in root.findall("package"):
        if any(package.attrib.get("name", "").startswith(prefix) for prefix in prefixes):
            for kind in business:
                missed, covered = _counter(package, kind)
                business[kind][0] += missed
                business[kind][1] += covered
    result = {"fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}
    for scope, source in (("negocio", None), ("proyecto", root)):
        for kind in ("LINE", "BRANCH"):
            missed, covered = business[kind] if source is None else _counter(source, kind)
            result[f"{scope}_{kind.lower()}"] = {"cubiertas": covered, "perdidas": missed, "ratio": _ratio(missed, covered)}
    return result


# ---------------------------------------------------------------- PIT

def pit(xml_file):
    return _memo(xml_file, _read_pit)


def _read_pit(path):
    counts = {}
    detected = 0
    try:
        for _event, elem in ET.iterparse(path, events=("end",)):
            if elem.tag == "mutation":
                status = elem.attrib.get("status", "?")
                counts[status] = counts.get(status, 0) + 1
                if elem.attrib.get("detected") == "true":
                    detected += 1
                elem.clear()
    except ET.ParseError:
        return None
    viable = sum(v for k, v in counts.items() if k != "NON_VIABLE")
    return {
        "mutantes": sum(counts.values()),
        "viables": viable,
        "detectados": detected,
        "puntaje": (detected / viable) if viable else None,
        "estados": counts,
        "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime),
    }


# ---------------------------------------------------------------- umbrales declarados en el pom.xml

def pom_thresholds(pom_file):
    """Los mínimos que hacen fallar al build: se leen del pom.xml, no se copian a mano."""
    text = Path(pom_file).read_text(encoding="utf-8")
    thresholds = {}
    import re
    line = re.search(r"<counter>LINE</counter>\s*<value>COVEREDRATIO</value>\s*<minimum>([0-9.]+)</minimum>", text)
    branch = re.search(r"<counter>BRANCH</counter>\s*<value>COVEREDRATIO</value>\s*<minimum>([0-9.]+)</minimum>", text)
    mutation = re.search(r"<mutationThreshold>(\d+)</mutationThreshold>", text)
    if line:
        thresholds["lineas"] = float(line.group(1))
    if branch:
        thresholds["ramas"] = float(branch.group(1))
    if mutation:
        thresholds["mutacion"] = float(mutation.group(1)) / 100.0
    return thresholds


# ---------------------------------------------------------------- Playwright, sonda, Newman, k6, npm audit

def read_json(path):
    return _memo(path, lambda p: json.loads(Path(p).read_text(encoding="utf-8-sig")))


def playwright_json(path):
    data = read_json(path)
    if not data:
        return None
    stats = data.get("stats", {})
    return {
        "esperadas": stats.get("expected", 0), "inesperadas": stats.get("unexpected", 0),
        "inestables": stats.get("flaky", 0), "omitidas": stats.get("skipped", 0),
        "segundos": (stats.get("duration", 0) or 0) / 1000.0,
        "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime),
    }


def playwright_last_run(path):
    data = read_json(path)
    if not data:
        return None
    return {"estado": data.get("status"), "fallidas": len(data.get("failedTests", [])), "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}


def sonda_json(path):
    data = read_json(path)
    if not isinstance(data, list):
        return None
    failed = [item for item in data if not item.get("ok")]
    return {"total": len(data), "fallidas": len(failed), "nombres_fallidos": [f"{i.get('area')}: {i.get('prueba')}" for i in failed[:10]],
            "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}


def newman_json(path):
    data = read_json(path)
    if not data or "run" not in data:
        return None
    stats = data["run"].get("stats", {})
    return {"solicitudes": stats.get("requests", {}).get("total", 0), "aserciones": stats.get("assertions", {}).get("total", 0),
            "fallidas": stats.get("assertions", {}).get("failed", 0), "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}


def k6_json(path):
    data = read_json(path)
    if not data or "metrics" not in data:
        return None
    metrics = data["metrics"]
    duration = metrics.get("http_req_duration", {})
    failed = metrics.get("http_req_failed", {})
    return {"p95_ms": duration.get("p(95)"), "mediana_ms": duration.get("med"), "errores": failed.get("value", failed.get("rate")),
            "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}


def npm_audit_json(path):
    data = read_json(path)
    if not data or "metadata" not in data:
        return None
    vulnerabilities = data["metadata"].get("vulnerabilities", {})
    return {"total": vulnerabilities.get("total", 0), "criticas": vulnerabilities.get("critical", 0), "altas": vulnerabilities.get("high", 0),
            "moderadas": vulnerabilities.get("moderate", 0), "bajas": vulnerabilities.get("low", 0),
            "fecha": datetime.fromtimestamp(Path(path).stat().st_mtime)}
