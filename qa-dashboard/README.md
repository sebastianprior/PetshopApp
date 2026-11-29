# QA Dashboard de PetshopApp

Centro de control de testing **local** para ejecutar, ver y explicar las pruebas del sistema durante la defensa. Es independiente de la
aplicación: vive en esta carpeta, no toca `app/` y no se publica en Render ni en Vercel.

```powershell
python qa-dashboard/server.py --abrir        # se abre en http://127.0.0.1:8765
```

No hay nada que instalar: usa solo la biblioteca estándar de Python y una página estática (sin CDN, funciona sin internet salvo las
consultas a GitHub y SonarCloud).

## Qué muestra

Trece apartados: tests unitarios, de integración, los 10 criterios SEC, E2E, cobertura (JaCoCo), mutación (PIT), Quality Gate de
SonarCloud, rendimiento, resiliencia SOAP/Artemis, escaneos de seguridad, pipeline de GitHub Actions, matriz de trazabilidad y registro
de defectos. De cada uno: qué se prueba, por qué, herramienta, comando real, resultado esperado, **resultado realmente obtenido**,
reporte y evidencia, y estado de cumplimiento.

El **modo defensa** (botón 🎓) agranda el texto y deja un apartado por pantalla; se navega con las flechas del teclado.

## De dónde sale cada resultado (nada está inventado)

| Apartado | Fuente real |
| --- | --- |
| Unitarios, integración, SEC, resiliencia | `app/target/surefire-reports/*.xml` (los genera Maven) |
| Cobertura | `app/target/site/jacoco/jacoco.xml`; los mínimos se leen del `pom.xml` |
| Mutación | `app/target/pit-reports/mutations.xml`; el mínimo se lee del `pom.xml` |
| E2E | JSON de Playwright que genera el panel, o `.last-run.json`; si no hay, el job del CI |
| Quality Gate | API pública de SonarCloud |
| Rendimiento y escaneos | Jobs reales de GitHub Actions (y npm audit / sonda si se ejecutaron acá) |
| Pipeline | API pública de GitHub Actions |
| Matriz | `docs/testing/matriz-de-trazabilidad.md`, **verificada** contra los reportes de Surefire |
| Defectos | `docs/testing/registro-de-defectos.md` |

Cada resultado lleva su fecha. Si la evidencia que cumple tiene más de 24 horas se marca **desactualizada**; un fallo viejo nunca se oculta.

### Estados

`Cumple` · `Cumple parcialmente` (pasa, pero hay pruebas omitidas o clases sin ejecutar) · `No cumple` · `Desactualizado` ·
`Sin ejecutar` · `No disponible aquí` (falta Docker, k6, internet…) · `Pendiente` (la herramienta todavía no produjo resultado; hoy SonarCloud).

## Ejecutar pruebas desde el panel

Cada apartado tiene botones «▶ Ejecutar» y el comando exacto para copiar. La guía completa para la terminal está en
[`docs/testing/guia-de-comandos.md`](../docs/testing/guia-de-comandos.md) (se genera con `python qa-dashboard/generar_guia.py`).

Los comandos que atacan una API (E2E, sonda, concurrencia, Newman, k6) necesitan el sistema **local** levantado
(`docker compose up --build`): el panel lo verifica antes y se niega si no responde o si el entorno apunta a otra URL.

## Seguridad del panel

- Escucha **solo** en `127.0.0.1` y valida el encabezado `Host` (contra DNS rebinding).
- **No hay terminal ni ejecución arbitraria.** El navegador solo puede pedir una tarea por su id; el servidor la ejecuta únicamente si
  está en `catalog.json`, con una lista de argumentos fija, sin shell y sin parámetros del usuario.
- Las acciones (POST) exigen un token de sesión que genera el proceso al arrancar y validan el origen.
- Cada tarea recibe solo las variables de entorno de una lista blanca: **ningún token ni clave** (`SONAR_TOKEN`, `JWT_SECRET`, etc.).
- La salida se enmascara (contraseñas, tokens, formas de JWT) antes de mostrarse o guardarse.
- No lee archivos `.env`. Solo sirve archivos de las carpetas de evidencia permitidas (sin salir de ellas).
- ZAP activo y Schemathesis **no** están en el panel: ya vaciaron datos de desarrollo una vez (ver la declaración de IA).

## Límites conocidos

- GitHub permite 60 consultas por hora sin credenciales: el panel consulta como máximo cada 10 minutos y, si GitHub limita o no hay
  internet, muestra la **última consulta guardada** indicando de cuándo es.
- Docker, k6 y Newman no vienen con el proyecto: sin ellos esos apartados figuran como «no disponible aquí» y se muestra el resultado del CI.
- SonarCloud figura como pendiente hasta que el CI lo analice (falta `SONAR_TOKEN`); este panel no maneja tokens.

## Preparación antes de la defensa (15 minutos)

1. **Con internet**, abrí el panel una vez: guarda la última consulta de GitHub y SonarCloud en `qa-dashboard/resultados/_cache` (esa carpeta no se sube a Git,
   así que tiene que hacerse en la computadora que se lleve a la defensa). Si en la sala no hay internet, el panel muestra esos datos indicando de cuándo son.
2. Ejecutá desde el panel, en este orden, lo que quieras mostrar con evidencia fresca: **todas las pruebas del backend** (apartado 1, ~1 min),
   **los 10 criterios SEC** (apartado 3) y **cobertura** (apartado 5). La mutación (apartado 6) tarda varios minutos: conviene correrla antes y mostrar el resultado guardado.
3. Para E2E, sonda y concurrencia hace falta el sistema local levantado (`docker compose up --build`); si el equipo no tiene Docker, esos apartados muestran el
   resultado del CI de GitHub.
4. Comprobá que ningún apartado diga «Sin ejecutar» sin que lo hayas decidido, y probá el **modo defensa** con las flechas del teclado.

## Cambiar o agregar una prueba

Todo vive en `catalog.json` (tareas, apartados, criterios SEC). Después, `python qa-dashboard/generar_guia.py` actualiza la guía.

## Pruebas del propio panel

```powershell
python -m unittest discover -s qa-dashboard/tests -t qa-dashboard
```

Verifican la lista blanca, el filtrado del entorno, el enmascarado, la guardia de URL local, la ejecución y cancelación reales, los
lectores de reportes y el servidor (cabeceras maliciosas, rutas fuera de las carpetas permitidas, ids falsos).
