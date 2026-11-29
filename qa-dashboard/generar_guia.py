#!/usr/bin/env python3
"""Genera docs/testing/guia-de-comandos.md a partir de catalog.json (la misma fuente que usa el panel).

    python qa-dashboard/generar_guia.py            # escribe la guía
    python qa-dashboard/generar_guia.py --verificar  # falla si la guía del repositorio no coincide con el catálogo
"""
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from qa import catalog, config  # noqa: E402

DESTINO = config.DOCS_TESTING / "guia-de-comandos.md"


def block(title, powershell, bash):
    return [f"**{title}**", "", "PowerShell (Windows):", "", "```powershell", powershell, "```", "", "Bash (Linux, macOS o Git Bash):", "", "```bash", bash, "```", ""]


def build():
    out = [
        "# Guía de comandos de testing",
        "",
        "> Este archivo se **genera** desde `qa-dashboard/catalog.json` (`python qa-dashboard/generar_guia.py`): los comandos son exactamente los que ejecuta el QA Dashboard. "
        "No lo edites a mano.",
        "",
        "## Antes de empezar",
        "",
        "| Necesitás | Para qué | Cómo comprobarlo |",
        "| --- | --- | --- |",
        "| Java 21 o más | Backend, pruebas JUnit, JaCoCo, PIT | `java -version` |",
        "| Node.js | Tienda, Playwright, `npm audit` | `node --version` |",
        "| Python 3 | QA Dashboard, sonda de seguridad y concurrencia | `python --version` |",
        "| Docker (opcional) | Pruebas con MySQL real (Testcontainers) y `docker compose` | `docker --version` |",
        "",
        "Los comandos de Maven se ejecutan desde la carpeta `app`. En PowerShell, los argumentos que llevan punto, coma o signo igual "
        "(por ejemplo `-Dtest=A,B`) van **entre comillas**, como se ve abajo.",
        "",
        "## Abrir el QA Dashboard",
        "",
        "```powershell",
        "python qa-dashboard/server.py --abrir",
        "```",
        "",
        "Se abre en <http://127.0.0.1:8765> (solo local). Para cerrarlo: `Ctrl+C`.",
        "",
        "## Levantar el sistema (solo para E2E, sonda, concurrencia, Newman y k6)",
        "",
        "```powershell",
        "docker compose up --build        # MySQL + API (8080) + tienda (5173), un solo comando",
        "```",
        "",
        "Sin Docker: dejá corriendo MySQL, `cd app; .\\mvnw.cmd spring-boot:run` y, en otra terminal, `cd app/src/app; npm run dev`.",
        "",
        "---",
        "",
    ]
    for section in catalog.sections():
        out += [f"## {section['numero']}. {section['titulo']}", "", f"- **Qué se prueba:** {section['que']}", f"- **Por qué:** {section['por_que']}",
                f"- **Herramienta:** {section['herramienta']}", f"- **Resultado esperado:** {section['esperado']}"]
        evidence = catalog.load()["evidencias"]
        for item in section.get("evidencia", []):
            out.append(f"- **Reporte:** {item['etiqueta']}: `{evidence[item['clave']]}/{item['ruta']}`".rstrip("/").replace("`/", "`") if item["ruta"] else f"- **Reporte:** {item['etiqueta']}: `{evidence[item['clave']]}`")
        out.append("")
        tasks = section.get("tareas", [])
        if not tasks:
            out += ["_Este apartado no se ejecuta con un comando: el panel consulta una fuente en línea o un documento del repositorio._", ""]
        for task_id in tasks:
            spec = catalog.task(task_id)
            out += block(spec["titulo"], catalog.full_display(task_id, "powershell"), catalog.full_display(task_id, "bash"))
            if spec.get("nota"):
                out += [f"> {spec['nota']}", ""]
            if spec.get("advertencia"):
                out += [f"> ⚠ {spec['advertencia']}", ""]
        out += ["---", ""]

    out += ["## Los 10 criterios de seguridad, uno por uno", "", "| Criterio | Test | Comando (PowerShell) |", "| --- | --- | --- |"]
    for item in catalog.sec_criteria():
        out.append(f"| **{item['id']}** {item['titulo']} | `{item['clase']}` | `{catalog.full_display(item['tarea'], 'powershell')}` |")
    out += ["", "Cada criterio y sus hallazgos están en `docs/testing/` y en la pestaña «Los 10 criterios SEC» del panel.", ""]
    return "\n".join(out)


def main():
    text = build()
    if "--verificar" in sys.argv:
        current = DESTINO.read_text(encoding="utf-8") if DESTINO.exists() else ""
        if current != text:
            print("La guía de comandos no coincide con catalog.json: ejecutá python qa-dashboard/generar_guia.py", file=sys.stderr)
            return 1
        print("La guía de comandos está al día.")
        return 0
    DESTINO.write_text(text, encoding="utf-8", newline="\n")
    print(f"Guía escrita en {DESTINO.relative_to(config.ROOT)} ({len(text.splitlines())} líneas)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
