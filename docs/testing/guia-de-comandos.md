# Guía de comandos de testing

> Este archivo se **genera** desde `qa-dashboard/catalog.json` (`python qa-dashboard/generar_guia.py`): los comandos son exactamente los que ejecuta el QA Dashboard. No lo edites a mano.

## Antes de empezar

| Necesitás | Para qué | Cómo comprobarlo |
| --- | --- | --- |
| Java 21 o más | Backend, pruebas JUnit, JaCoCo, PIT | `java -version` |
| Node.js | Tienda, Playwright, `npm audit` | `node --version` |
| Python 3 | QA Dashboard, sonda de seguridad y concurrencia | `python --version` |
| Docker (opcional) | Pruebas con MySQL real (Testcontainers) y `docker compose` | `docker --version` |

Los comandos de Maven se ejecutan desde la carpeta `app`. En PowerShell, los argumentos que llevan punto, coma o signo igual (por ejemplo `-Dtest=A,B`) van **entre comillas**, como se ve abajo.

## Abrir el QA Dashboard

```powershell
python qa-dashboard/server.py --abrir
```

Se abre en <http://127.0.0.1:8765> (solo local). Para cerrarlo: `Ctrl+C`.

## Levantar el sistema (solo para E2E, sonda, concurrencia, Newman y k6)

```powershell
docker compose up --build        # MySQL + API (8080) + tienda (5173), un solo comando
```

Sin Docker: dejá corriendo MySQL, `cd app; .\mvnw.cmd spring-boot:run` y, en otra terminal, `cd app/src/app; npm run dev`.

---

## 1. Tests unitarios JUnit

- **Qué se prueba:** La lógica del backend aislada: servicios, controladores, validadores, seguridad y la máquina de estados de la venta, con sus colaboradores simulados.
- **Por qué:** Avisan en segundos si un cambio rompió una regla de negocio, sin base de datos ni red. Son la primera red de seguridad antes de integrar.
- **Herramienta:** JUnit 5, Mockito y AssertJ, ejecutados por Maven Surefire
- **Resultado esperado:** 0 fallos y 0 errores en todas las clases de prueba. Las pruebas que necesitan Docker pueden figurar como omitidas.
- **Reporte:** Carpeta de reportes Surefire (XML): `app/target/surefire-reports`

**Todas las pruebas del backend**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B test "-Djacoco.append=false"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B test "-Djacoco.append=false"
```

> Genera los reportes de Surefire y actualiza el informe de cobertura de JaCoCo. Las pruebas que necesitan Docker se omiten si Docker no está.

---

## 2. Tests de integración

- **Qué se prueba:** El sistema con piezas reales: un broker Artemis real embebido, la pasarela SOAP real contra un servidor simulado y, cuando hay Docker, MySQL real.
- **Por qué:** Los simulacros no tienen carreras, timeouts ni colas: hay defectos que solo aparecen con el componente de verdad (la sobreventa de stock fue uno).
- **Herramienta:** JUnit 5 con Artemis embebido, servidor HTTP local y Testcontainers (MySQL)
- **Resultado esperado:** Todas las clases ejecutadas con 0 fallos. Una clase omitida por falta de Docker se informa como omitida, nunca como aprobada.
- **Reporte:** Carpeta de reportes Surefire (XML): `app/target/surefire-reports`

**Pruebas de integración (broker real, SOAP, base de datos)**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=BrokerResilienceTest,BrokerSecurityTest,VentaEventsJmsTest,RepositoriosMySqlTest,PagosSoapTest"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B test "-Djacoco.skip=true" "-Dtest=BrokerResilienceTest,BrokerSecurityTest,VentaEventsJmsTest,RepositoriosMySqlTest,PagosSoapTest"
```

> RepositoriosMySqlTest usa MySQL real con Testcontainers: sin Docker queda omitida y se muestra como tal.

---

## 3. Los 10 criterios SEC de seguridad

- **Qué se prueba:** Diez criterios de seguridad escritos como DADO / CUANDO / ENTONCES: autenticación, tokens, roles, aislamiento de datos, pasarela SOAP, mensajería, DTOs y logs.
- **Por qué:** Cada criterio es una promesa de seguridad verificable: un test que falla si alguien rompe la regla. Los hallazgos documentan qué queda como riesgo aceptado.
- **Herramienta:** JUnit 5, MockMvc y Logback (captura de logs), con un broker Artemis real en SEC-I02
- **Resultado esperado:** Los 10 tests pasan. Los hallazgos se declaran (no se ocultan).
- **Reporte:** Carpeta de reportes Surefire (XML): `app/target/surefire-reports`

**Los 10 criterios SEC**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=LoginRateLimitSec01Test,PasswordStorageSec02Test,JwtAccessSec03HttpTest,RefreshRevocationSec04Test,RoleAccessSec05Test,OrderIsolationSec06Test,SoapTimeoutSecI01Test,MessagingDataProtectionSecI02Test,ProfileDtoSecD01Test,AuthLogsSecD02Test"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B test "-Djacoco.skip=true" "-Dtest=LoginRateLimitSec01Test,PasswordStorageSec02Test,JwtAccessSec03HttpTest,RefreshRevocationSec04Test,RoleAccessSec05Test,OrderIsolationSec06Test,SoapTimeoutSecI01Test,MessagingDataProtectionSecI02Test,ProfileDtoSecD01Test,AuthLogsSecD02Test"
```

---

## 4. Tests E2E con Playwright

- **Qué se prueba:** Recorridos completos con un navegador real: catálogo, compra de invitado, pago rechazado, ingreso, administración, ayuda, responsive y accesibilidad.
- **Por qué:** Prueban lo que ve la persona usuaria, de la tienda a la base de datos. Detectan fallas de integración que las pruebas unitarias no pueden ver.
- **Herramienta:** Playwright (Chromium) y axe-core para accesibilidad
- **Resultado esperado:** Todas las pruebas pasan, sin reintentos (una prueba inestable tiene que verse, no taparse).
- **Reporte:** Reporte HTML de Playwright: `app/src/app/playwright-report/index.html`

**E2E con Playwright (navegador real)**

PowerShell (Windows):

```powershell
cd app/src/app; npx playwright test "--reporter=list,json,html"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app/src/app && npx playwright test "--reporter=list,json,html"
```

> ⚠ Crea pedidos y usuarios de prueba en la base LOCAL. Necesita la tienda (5173), la API (8080) y MySQL levantados por vos.

---

## 5. Reportes de cobertura JaCoCo

- **Qué se prueba:** Qué porcentaje de líneas y de ramas de la capa de negocio (services y pagos) ejecutan las pruebas.
- **Por qué:** Un código que ninguna prueba ejecuta no está protegido. El build falla si la cobertura baja de los mínimos, así no se degrada sin que nadie lo note.
- **Herramienta:** JaCoCo (plugin de Maven)
- **Resultado esperado:** Líneas ≥ {lineas}% y ramas ≥ {ramas}% en la capa de negocio (umbrales leídos del pom.xml).
- **Reporte:** Informe HTML de JaCoCo: `app/target/site/jacoco/index.html`

**Pruebas + control de cobertura (JaCoCo)**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B verify "-Djacoco.append=false"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B verify "-Djacoco.append=false"
```

> Es lo mismo que corre el CI: falla si la cobertura de la capa de negocio baja de los mínimos del pom.xml.

---

## 6. Mutation testing con PIT

- **Qué se prueba:** PIT cambia el código de la capa de negocio (invierte condiciones, cambia límites, borra llamadas) y comprueba que al menos un test lo detecte.
- **Por qué:** La cobertura mide qué código se ejecuta, no si los tests verifican algo. La mutación mide si los tests realmente notan un error.
- **Herramienta:** PIT (Pitest) con el plugin de JUnit 5
- **Resultado esperado:** Puntaje de mutación ≥ {mutacion}% (umbral leído del pom.xml).
- **Reporte:** Informe HTML de PIT: `app/target/pit-reports/index.html`

**Pruebas de mutación (PIT)**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B test-compile org.pitest:pitest-maven:mutationCoverage
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B test-compile org.pitest:pitest-maven:mutationCoverage
```

> Tarda varios minutos: cambia el código de la capa de negocio y comprueba que algún test falle.

---

## 7. Quality Gate de SonarCloud

- **Qué se prueba:** El análisis estático de calidad y seguridad del código: bugs, vulnerabilidades, code smells, duplicación y cobertura sobre el código nuevo.
- **Por qué:** La entrega final exige el Quality Gate aprobado. Es una segunda opinión automática e independiente de nuestros propios tests.
- **Herramienta:** SonarCloud, ejecutado por el CI con un token (el panel solo lee el resultado público)
- **Resultado esperado:** Quality Gate en estado OK.

_Este apartado no se ejecuta con un comando: el panel consulta una fuente en línea o un documento del repositorio._

---

## 8. Pruebas de rendimiento

- **Qué se prueba:** 50 usuarios simultáneos durante 5 minutos sobre catálogo, login y checkout.
- **Por qué:** Un sistema que pasa todos los tests pero se cae con carga real no sirve. Esto mide la latencia (p95) y la tasa de errores.
- **Herramienta:** k6 (en el CI se ejecuta con Docker)
- **Resultado esperado:** p95 < 500 ms y errores < 1 %. El job del CI termina en verde.

**Carga con k6 (50 usuarios, 5 minutos)**

PowerShell (Windows):

```powershell
cd app/tests-api; k6 run -e "VUS=50" -e "DURATION=5m" "--summary-export=qa-dashboard/resultados/k6/carga.json" app/tests-api/carga.k6.js
```

Bash (Linux, macOS o Git Bash):

```bash
cd app/tests-api && k6 run -e "VUS=50" -e "DURATION=5m" "--summary-export=qa-dashboard/resultados/k6/carga.json" app/tests-api/carga.k6.js
```

> ⚠ Genera carga real sobre la API LOCAL durante 5 minutos.

---

## 9. Resiliencia SOAP y Artemis

- **Qué se prueba:** Qué pasa cuando la pasarela de pagos no responde (timeout de 5 s), cuando el broker falla, cuando un mensaje se repite o va a la cola de mensajes muertos.
- **Por qué:** En producción las cosas fallan. Lo importante es que no se confirme un pago por error, no se pierdan eventos ni quede un pedido inconsistente.
- **Herramienta:** JUnit 5 con una pasarela SOAP simulada y un broker Artemis real; la sonda de seguridad para la cola de mensajes muertos
- **Resultado esperado:** Todas las clases con 0 fallos; el timeout configurado es de 5 s y se respeta.
- **Reporte:** Carpeta de reportes Surefire (XML): `app/target/surefire-reports`

**Resiliencia de SOAP y Artemis**

PowerShell (Windows):

```powershell
cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=SoapTimeoutSecI01Test,PagosSoapTest,BrokerResilienceTest,BrokerSecurityTest,VentaEventsJmsTest"
```

Bash (Linux, macOS o Git Bash):

```bash
cd app && ./mvnw -B test "-Djacoco.skip=true" "-Dtest=SoapTimeoutSecI01Test,PagosSoapTest,BrokerResilienceTest,BrokerSecurityTest,VentaEventsJmsTest"
```

> Incluye una pasarela SOAP simulada que no responde (espera los 5 s reales del timeout).

**Sonda de seguridad y resiliencia de la API**

PowerShell (Windows):

```powershell
python app/tests-api/sonda_seguridad.py sonda-resultado.json
```

Bash (Linux, macOS o Git Bash):

```bash
python3 app/tests-api/sonda_seguridad.py sonda-resultado.json
```

> ⚠ Ataca la API LOCAL con datos ficticios (BOLA, JWT alterado, inyección, XXE, fuerza bruta). Nunca contra la API publicada.

**Concurrencia de stock (12 compradores)**

PowerShell (Windows):

```powershell
python app/tests-api/concurrencia_stock.py
```

Bash (Linux, macOS o Git Bash):

```bash
python3 app/tests-api/concurrencia_stock.py
```

> ⚠ Modifica el stock de un producto de la base LOCAL para comprobar que no se vende de más.

---

## 10. Escaneos de seguridad

- **Qué se prueba:** Búsqueda de secretos en todo el historial, dependencias vulnerables, escaneo de la API y de la tienda, contrato contra el OpenAPI y accesibilidad.
- **Por qué:** Las vulnerabilidades también vienen de afuera: librerías con fallas conocidas o un secreto subido por error. Se revisan solas, incluso sin cambios de código.
- **Herramienta:** gitleaks, Trivy, npm audit, OWASP ZAP, Schemathesis y Lighthouse (en el CI); npm audit y la sonda se pueden correr localmente
- **Resultado esperado:** Los jobs del CI terminan en verde. Localmente, npm audit sin vulnerabilidades altas ni críticas en producción.

**Dependencias de la tienda (npm audit)**

PowerShell (Windows):

```powershell
cd app/src/app; npm audit "--omit=dev" --json
```

Bash (Linux, macOS o Git Bash):

```bash
cd app/src/app && npm audit "--omit=dev" --json
```

> Consulta el registro de npm (necesita internet). Código 1 significa «se encontraron vulnerabilidades»: la ejecución fue válida.

**Sonda de seguridad y resiliencia de la API**

PowerShell (Windows):

```powershell
python app/tests-api/sonda_seguridad.py sonda-resultado.json
```

Bash (Linux, macOS o Git Bash):

```bash
python3 app/tests-api/sonda_seguridad.py sonda-resultado.json
```

> ⚠ Ataca la API LOCAL con datos ficticios (BOLA, JWT alterado, inyección, XXE, fuerza bruta). Nunca contra la API publicada.

---

## 11. Pipeline de GitHub Actions

- **Qué se prueba:** Los workflows que compilan, prueban y escanean cada cambio, y su historial reciente.
- **Por qué:** Garantiza que lo que se entrega pasó las mismas pruebas en una máquina limpia, no solo en la de quien lo escribió. El tag de la entrega sale de un CI en verde.
- **Herramienta:** GitHub Actions (ci.yml y seguridad.yml)
- **Resultado esperado:** El último run de la rama principal termina en verde.

_Este apartado no se ejecuta con un comando: el panel consulta una fuente en línea o un documento del repositorio._

---

## 12. Matriz de trazabilidad

- **Qué se prueba:** Qué historia de usuario cubre cada prueba: historia → requisito → casos → pruebas automatizadas.
- **Por qué:** Demuestra que cada funcionalidad prometida tiene pruebas y que ninguna prueba citada es inventada: el panel verifica cada una contra la última ejecución.
- **Herramienta:** docs/testing/matriz-de-trazabilidad.md, verificada contra los reportes de Surefire
- **Resultado esperado:** Cada prueba citada existe y pasa en la última ejecución.
- **Reporte:** Matriz de trazabilidad (markdown): `docs/testing/matriz-de-trazabilidad.md`

_Este apartado no se ejecuta con un comando: el panel consulta una fuente en línea o un documento del repositorio._

---

## 13. Registro de defectos

- **Qué se prueba:** Los defectos encontrados y cerrados con su causa raíz, y los que siguen abiertos con su mitigación.
- **Por qué:** La honestidad del informe es una condición eliminatoria: ningún defecto conocido puede quedar sin reportar.
- **Herramienta:** docs/testing/registro-de-defectos.md
- **Resultado esperado:** 0 defectos bloqueantes o críticos abiertos y como máximo 3 mayores con workaround (criterio de la rúbrica).
- **Reporte:** Registro de defectos (markdown): `docs/testing/registro-de-defectos.md`

_Este apartado no se ejecuta con un comando: el panel consulta una fuente en línea o un documento del repositorio._

---

## Los 10 criterios de seguridad, uno por uno

| Criterio | Test | Comando (PowerShell) |
| --- | --- | --- |
| **SEC-W01** Límite de intentos de autenticación | `LoginRateLimitSec01Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=LoginRateLimitSec01Test"` |
| **SEC-W02** Almacenamiento seguro de contraseñas | `PasswordStorageSec02Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=PasswordStorageSec02Test"` |
| **SEC-W03** Vencimiento y validación de access tokens JWT | `JwtAccessSec03HttpTest` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=JwtAccessSec03HttpTest"` |
| **SEC-W04** Revocación del refresh token tras el logout | `RefreshRevocationSec04Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=RefreshRevocationSec04Test"` |
| **SEC-W05** Control de acceso según el rol | `RoleAccessSec05Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=RoleAccessSec05Test"` |
| **SEC-W06** Aislamiento de pedidos entre clientes | `OrderIsolationSec06Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=OrderIsolationSec06Test"` |
| **SEC-I01** Fallas de la integración SOAP de pagos | `SoapTimeoutSecI01Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=SoapTimeoutSecI01Test"` |
| **SEC-I02** Protección de datos en la mensajería Artemis | `MessagingDataProtectionSecI02Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=MessagingDataProtectionSecI02Test"` |
| **SEC-D01** Exposición mínima de datos mediante DTOs | `ProfileDtoSecD01Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=ProfileDtoSecD01Test"` |
| **SEC-D02** Secretos en los logs | `AuthLogsSecD02Test` | `cd app; .\mvnw.cmd -B test "-Djacoco.skip=true" "-Dtest=AuthLogsSecD02Test"` |

Cada criterio y sus hallazgos están en `docs/testing/` y en la pestaña «Los 10 criterios SEC» del panel.
