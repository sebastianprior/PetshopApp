"""Lector de las tablas de los documentos de testing (matriz de trazabilidad y registro de defectos)."""
import re
from pathlib import Path


def tables(text):
    """Todas las tablas markdown del texto: lista de {titulo, columnas, filas[dict]} (el título es el último encabezado visto)."""
    result, title, lines, i = [], "", text.splitlines(), 0
    while i < len(lines):
        line = lines[i].strip()
        if line.startswith("#"):
            title = line.lstrip("# ").strip()
        if line.startswith("|") and i + 1 < len(lines) and re.match(r"^\|[\s:|-]+\|?$", lines[i + 1].strip()):
            columns = _cells(line)
            rows, j = [], i + 2
            while j < len(lines) and lines[j].strip().startswith("|"):
                cells = _cells(lines[j])
                if len(cells) == len(columns):
                    rows.append(dict(zip(columns, cells)))
                j += 1
            result.append({"titulo": title, "columnas": columns, "filas": rows})
            i = j
            continue
        i += 1
    return result


def _cells(line):
    line = line.strip()
    if line.startswith("|"):
        line = line[1:]
    if line.endswith("|"):
        line = line[:-1]
    return [cell.strip() for cell in line.split("|")]


def clean(text):
    """Texto sin el formato markdown (negritas, código, enlaces)."""
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    return re.sub(r"[*`_]", "", text).strip()


_BACKEND_TEST = re.compile(r"`([A-Z][A-Za-z0-9]*Test)`")
_FRONTEND_TEST = re.compile(r"`([A-Za-z0-9]+\.test)`")
_E2E = re.compile(r"\b(E2E-\d+[a-z]?)\b")


def traceability(path):
    """Filas de la matriz: historia, requisito, casos y las pruebas que cita (backend, frontend y E2E por separado)."""
    text = Path(path).read_text(encoding="utf-8")
    table = next((t for t in tables(text) if "HU" in t["columnas"]), None)
    if not table:
        return []
    rows = []
    for row in table["filas"]:
        tests_text = row.get("Pruebas automatizadas", "")
        rows.append({
            "hu": clean(row["HU"]), "requisito": clean(row.get("Requisito", "")), "casos": clean(row.get("Casos", "")),
            "pruebas_texto": clean(tests_text),
            "backend": sorted(set(_BACKEND_TEST.findall(tests_text))),
            "frontend": sorted(set(_FRONTEND_TEST.findall(tests_text))),
            "e2e": sorted(set(_E2E.findall(tests_text))),
            "manual": "Man." in tests_text,
        })
    return rows


def defects(path):
    """Defectos cerrados y abiertos del registro."""
    text = Path(path).read_text(encoding="utf-8")
    closed, opened = [], []
    for table in tables(text):
        columns = table["columnas"]
        if "ID" in columns and "Sev." in columns:
            for row in table["filas"]:
                closed.append({"id": clean(row["ID"]), "severidad": clean(row["Sev."]), "descripcion": clean(row.get("Defecto y cómo se reprodujo", "")),
                               "causa": clean(row.get("Causa raíz", "")), "cierre": clean(row.get("Cierre", ""))})
        elif "Sev." in columns and "Mitigación" in columns:
            for row in table["filas"]:
                opened.append({"severidad": clean(row["Sev."]), "descripcion": clean(row.get("Descripción", "")), "mitigacion": clean(row["Mitigación"])})
    return {"cerrados": closed, "abiertos": opened}
