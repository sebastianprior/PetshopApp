"use strict";
/* QA Dashboard de PetshopApp. Todo el contenido se arma con nodos DOM (textContent): los datos que vienen de archivos o de
   GitHub nunca se interpretan como HTML. El único dato "de sesión" es el token del <meta>, que se manda solo en las acciones. */

const TOKEN = document.querySelector('meta[name="qa-token"]').content;
const ICON = { cumple: "✓", no_cumple: "✕", parcial: "◐", desactualizado: "⏱", sin_ejecutar: "○", no_disponible: "⊘", pendiente: "◌" };
const ESTADO_AYUDA = [
  ["cumple", "Cumple", "El resultado real alcanza lo esperado y la evidencia es reciente."],
  ["parcial", "Cumple parcialmente", "Pasa, pero algo no se pudo verificar (pruebas omitidas por falta de Docker, clases sin ejecutar)."],
  ["no_cumple", "No cumple", "Hay fallos o no se alcanza el umbral."],
  ["desactualizado", "Desactualizado", "Hay evidencia que cumple, pero tiene más de 24 horas: conviene volver a ejecutar."],
  ["sin_ejecutar", "Sin ejecutar", "Todavía no hay evidencia. Nunca se muestra un valor inventado."],
  ["no_disponible", "No disponible aquí", "No se puede consultar o ejecutar en este equipo (falta Docker, k6, internet...)."],
  ["pendiente", "Pendiente", "La herramienta todavía no produjo ningún resultado (hoy: SonarCloud, falta el token en el CI)."],
];

const $ = (selector, root = document) => root.querySelector(selector);
const main = $("#principal");
let overview = null;
let defense = false;
let shell = "powershell";
let activeRun = null;      // { id, timer }

function h(tag, attrs, ...kids) {
  const el = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs || {})) {
    if (value == null || value === false) continue;
    if (key === "class") el.className = value;
    else if (key.startsWith("on")) el.addEventListener(key.slice(2), value);
    else el.setAttribute(key, value === true ? "" : value);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid == null || kid === false) continue;
    el.append(kid.nodeType ? kid : document.createTextNode(String(kid)));
  }
  return el;
}

async function api(path, options = {}) {
  const headers = options.method === "POST" ? { "X-QA-Token": TOKEN } : {};
  const response = await fetch(path, { ...options, headers });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw Object.assign(new Error(data.error || `Error ${response.status}`), { status: response.status });
  return data;
}

const fmtDate = (iso) => (iso ? new Date(iso).toLocaleString("es-AR", { day: "2-digit", month: "2-digit", year: "numeric", hour: "2-digit", minute: "2-digit" }) : "—");
const badge = (estado, text, big) => h("span", { class: `badge s-${estado}${big ? " big" : ""}` }, ICON[estado] || "", " ", text);

// ------------------------------------------------------------------ cabecera y menú

async function loadEnv() {
  try {
    const info = await api("/api/info");
    const chip = (text, on) => h("span", { class: `chip ${on === true ? "on" : on === false ? "off" : ""}` }, text);
    $("#env").replaceChildren(
      info.rama ? chip(`⎇ ${info.rama}${info.commit ? " · " + info.commit : ""}`) : null,
      chip(info.java ? `Java: ${info.java.slice(0, 34)}` : "Java no encontrado", !!info.java),
      chip(info.node ? `Node ${info.node}` : "Node no encontrado", !!info.node),
      chip(`Python ${info.python}`, true),
      chip("Docker", info.docker), chip("k6", info.k6), chip("Newman", info.newman),
    );
  } catch { /* la cabecera es informativa */ }
}

function renderNav(currentId) {
  const side = $("#side");
  const items = overview ? overview.secciones : [];
  side.replaceChildren(
    h("a", { class: "nav-item", href: "#/", "aria-current": currentId === "" ? "page" : null }, h("span", { class: "nav-num" }, "⌂"), "Inicio"),
    h("h2", null, "Apartados"),
    ...items.map((s) => h("a", { class: "nav-item", href: `#/s/${s.id}`, "aria-current": currentId === s.id ? "page" : null },
      h("span", { class: "nav-num" }, s.numero), h("span", { class: `dot s-${s.estado}`, title: s.estado_texto }), s.titulo)),
    h("h2", null, "Documentos"),
    h("a", { class: "nav-item", href: "/evidencia/docs/guia-de-comandos.md", target: "_blank", rel: "noopener" }, h("span", { class: "nav-num" }, "›_"), "Guía de comandos"),
  );
}

// ------------------------------------------------------------------ inicio

function renderHome() {
  renderNav("");
  const total = overview.secciones.length;
  const order = ["cumple", "parcial", "desactualizado", "sin_ejecutar", "no_disponible", "pendiente", "no_cumple"];
  main.replaceChildren(
    h("section", { class: "hero" },
      h("div", null, h("h1", null, "Estado de la calidad de PetshopApp"),
        h("p", null, "Cada apartado muestra qué se prueba, con qué herramienta, cuál es el comando real, qué se esperaba y qué resultado dio la última ejecución real. ",
          "Nada de lo que ves está simulado: si no hay evidencia, dice «sin ejecutar».")),
      h("div", { class: "meter", role: "img", "aria-label": "Distribución de estados" },
        order.map((estado) => overview.conteo[estado] ? h("span", { class: `s-${estado}`, style: `flex:${overview.conteo[estado]}`, title: `${overview.conteo[estado]} ${estado}` }) : null)),
      h("div", { class: "counts" }, order.filter((e) => overview.conteo[e]).map((e) =>
        h("div", { class: `count s-${e}` }, h("b", null, overview.conteo[e]), " ", ESTADO_AYUDA.find((x) => x[0] === e)[1]))),
      h("p", { class: "small muted" }, `${total} apartados · datos leídos el ${fmtDate(overview.generado)}`)),
    h("div", { class: "grid" }, overview.secciones.map((s) =>
      h("a", { class: `card s-${s.estado}`, href: `#/s/${s.id}` },
        h("div", { class: "card-top" }, h("span", { class: "card-num" }, `Apartado ${s.numero}`), badge(s.estado, s.estado_texto)),
        h("h3", null, s.titulo), h("div", { class: "card-res" }, s.resumen),
        h("div", { class: "card-meta" }, s.fuente ? `${s.fuente}${s.fecha ? " · " + fmtDate(s.fecha) : ""}${s.antiguedad ? " (" + s.antiguedad + ")" : ""}` : "Sin evidencia")))),
    h("section", { class: "legend solo-detalle" }, h("h2", null, "Qué significa cada estado"),
      h("dl", null, ESTADO_AYUDA.map(([estado, text, help]) => [h("dt", null, badge(estado, text)), h("dd", null, help)]))),
  );
}

// ------------------------------------------------------------------ detalle de un apartado

const block = (n, title, content, cls = "") => h("section", { class: `block ${cls}` }, h("h2", null, h("span", { class: "n" }, n), title), content);
const kv = (rows) => h("table", { class: "kv" }, h("tbody", null, rows.map(([k, v]) => h("tr", null, h("td", null, k), h("td", null, String(v))))));

function commandBlock(command) {
  const code = h("pre", { class: "code" });
  const show = () => { code.textContent = command[shell]; };
  const tab = (id, label) => h("button", { type: "button", "aria-pressed": String(shell === id), onclick: (e) => {
    shell = id; show(); e.target.parentElement.querySelectorAll("button").forEach((b) => b.setAttribute("aria-pressed", String(b === e.target)));
  } }, label);
  show();
  const run = h("button", { class: "btn primary small", type: "button", disabled: !command.disponible, onclick: () => runTask(command) }, "▶ Ejecutar");
  const copy = h("button", { class: "btn small", type: "button", onclick: async (e) => {
    try { await navigator.clipboard.writeText(command[shell]); e.target.textContent = "¡Copiado!"; setTimeout(() => { e.target.textContent = "Copiar"; }, 1500); } catch { e.target.textContent = "Seleccioná y copiá a mano"; }
  } }, "Copiar");
  const last = command.ultima_ejecucion;
  return h("div", { class: "cmd" },
    h("div", { class: "cmd-head" }, h("strong", null, command.titulo), h("div", { class: "tabs" }, tab("powershell", "PowerShell"), tab("bash", "Bash")), run, copy),
    code,
    command.nota ? h("div", { class: "note" }, command.nota) : null,
    command.advertencia ? h("div", { class: "warn" }, "⚠ " + command.advertencia) : null,
    !command.disponible ? h("div", { class: "unavailable" }, "No se puede ejecutar ahora: " + command.motivo) : null,
    last ? h("div", { class: "last-run" }, `Última ejecución desde el panel: ${last.estado} (código ${last.codigo_salida}) · ${fmtDate(last.inicio)} · ${last.duracion_s} s`) : null);
}

function resultBlock(d) {
  const o = d.obtenido;
  return [h("div", { class: "result-big" }, o.resumen),
    h("div", { class: "source" }, `Fuente: ${o.fuente || "—"}${o.fecha ? " · " + fmtDate(o.fecha) + (o.antiguedad ? " (" + o.antiguedad + ")" : "") : ""}`),
    o.metricas.length ? kv(o.metricas) : null];
}

function evidenceBlock(d) {
  const items = d.evidencia.map((e) => h("li", null,
    e.url ? h("a", { href: e.url, target: "_blank", rel: "noopener" }, e.etiqueta) : h("span", null, e.etiqueta),
    h("span", { class: "mono muted" }, e.ruta_local), e.existe ? (e.fecha ? h("span", { class: "small muted" }, fmtDate(e.fecha)) : null) : h("span", { class: "small muted" }, "(todavía no existe)")));
  const ci = d.extra && d.extra.ci ? d.extra.ci.filas.filter((r) => r.url).map((r) => h("li", null, h("a", { href: r.url, target: "_blank", rel: "noopener" }, `GitHub Actions: ${r.job}`), h("span", { class: "small muted" }, r.detalle || ""))) : [];
  const sonar = d.extra && d.extra.url ? [h("li", null, h("a", { href: d.extra.url, target: "_blank", rel: "noopener" }, "Proyecto en SonarCloud"))] : [];
  const all = [...items, ...ci, ...sonar];
  return all.length ? h("ul", { class: "links" }, all) : h("p", { class: "muted" }, "Este apartado no genera archivos de reporte propios.");
}

async function renderSection(id) {
  main.replaceChildren(h("p", { class: "muted" }, "Leyendo la evidencia real…"));
  let d;
  try { d = await api(`/api/seccion/${id}`); } catch (e) { main.replaceChildren(h("p", null, "No se pudo cargar el apartado: " + e.message)); return; }
  renderNav(id);
  const index = overview.secciones.findIndex((s) => s.id === id);
  $("#defense-pos").textContent = `Apartado ${d.numero} de ${overview.secciones.length}`;
  main.replaceChildren(
    h("div", { class: "crumbs" }, h("a", { href: "#/" }, "Inicio"), " › ", `Apartado ${d.numero}`),
    h("div", { class: "detail-head" }, h("h1", null, d.titulo), badge(d.estado, d.estado_texto, true)),
    d.guion ? h("div", { class: "script" }, h("strong", null, "Para la defensa"), d.guion) : null,
    h("div", { class: "blocks" },
      block(1, "Qué se prueba", h("p", null, d.que)),
      block(2, "Por qué se prueba", h("p", null, d.por_que)),
      block(3, "Herramienta utilizada", h("p", null, d.herramienta)),
      block(5, "Resultado esperado", h("p", null, d.esperado)),
      d.comandos.length ? block(4, "Comando real de ejecución", d.comandos.map(commandBlock), "wide") : block(4, "Comando real de ejecución", h("p", { class: "muted" }, "Este apartado no se ejecuta desde acá: se consulta una fuente en línea o un documento.")),
      block(6, "Resultado realmente obtenido", resultBlock(d), "wide"),
      block(7, "Reporte y evidencia", evidenceBlock(d)),
      block(8, "Estado de cumplimiento", [badge(d.estado, d.estado_texto, true), h("p", { style: "margin-top:10px" }, d.explicacion)], `status-block s-${d.estado}`),
    ),
    renderExtra(d, id),
  );
  main.focus({ preventScroll: true });
  window.scrollTo({ top: 0 });
  window.__defenseIndex = index;
}

// ------------------------------------------------------------------ tablas específicas de cada apartado

function renderExtra(d, id) {
  const x = d.extra || {};
  const parts = [];
  if (x.criterios) parts.push(secTable(x.criterios));
  if (x.clases) parts.push(h("h2", { class: "subhead" }, "Detalle por clase de prueba"), classTable(x.clases));
  if (x.fallidas && x.fallidas.length) parts.push(h("h2", { class: "subhead" }, "Clases con fallos"), h("p", null, x.fallidas.join(", ")));
  if (x.omitidas && x.omitidas.length) parts.push(h("h2", { class: "subhead" }, "Pruebas omitidas y por qué"), simpleTable(["Clase", "Motivo informado"], x.omitidas.map((o) => [o.clase, o.motivos.join("; ") || "sin motivo"])));
  if (x.ci && x.ci.filas && x.ci.filas.length) parts.push(h("h2", { class: "subhead" }, "Resultado en GitHub Actions"), ciTable(x.ci.filas));
  if (x.ci && x.ci.error) parts.push(h("p", { class: "unavailable" }, "GitHub Actions no se pudo consultar: " + x.ci.error));
  if (x.local && x.local.length) parts.push(h("h2", { class: "subhead" }, "Ejecuciones locales"), simpleTable(["Prueba", "Estado", "Resultado", "Fecha"], x.local.map((r) => [r.nombre, badge(r.estado, ICON[r.estado] ? r.estado.replace("_", " ") : r.estado), r.detalle, fmtDate(r.fecha)])));
  if (x.runs) parts.push(h("h2", { class: "subhead" }, "Últimos runs"), runsTable(x.runs));
  if (x.condiciones && x.condiciones.length) parts.push(h("h2", { class: "subhead" }, "Condiciones del Quality Gate"), simpleTable(["Métrica", "Estado", "Valor", "Umbral"], x.condiciones.map((c) => [c.metrica, c.estado, c.valor, c.umbral])));
  if (x.filas && id === "matriz") parts.push(matrizTable(x.filas));
  if (x.cerrados) parts.push(defectosTables(x));
  return h("div", { class: "solo-detalle" }, parts);
}

const simpleTable = (headers, rows) => h("div", { class: "table-wrap" }, h("table", null,
  h("thead", null, h("tr", null, headers.map((t) => h("th", null, t)))), h("tbody", null, rows.map((r) => h("tr", null, r.map((c) => h("td", null, c == null ? "—" : c)))))));

function classTable(rows) {
  return simpleTable(["Clase", "Estado", "Pruebas", "Ejecutadas", "Fallos", "Omitidas", "Última ejecución", "Detalle"], rows.map((r) => [
    h("span", { class: "mono" }, r.clase), badge(r.estado, r.estado.replace("_", " ")), r.tests ?? "—", r.ejecutados ?? "—", (r.fallos ?? 0) + (r.errores ?? 0) || (r.tests == null ? "—" : 0),
    r.omitidos ?? "—", fmtDate(r.fecha), r.detalle || ""]));
}

function secTable(criterios) {
  const tbody = h("tbody");
  criterios.forEach((c) => {
    const detail = h("tr", { class: "sec-detail", hidden: true }, h("td", { colspan: 7 },
      h("div", { class: "gwt" }, h("b", null, "DADO"), h("span", null, c.dado), h("b", null, "CUANDO"), h("span", null, c.cuando), h("b", null, "ENTONCES"), h("span", null, c.entonces)),
      h("strong", null, "Hallazgos declarados"), h("ul", { class: "findings" }, c.hallazgos.map((t) => h("li", null, t))),
      h("div", { class: "small muted" }, "Test: ", h("span", { class: "mono" }, c.archivo || c.clase), " · Veredicto del informe de auditoría: ", h("strong", null, c.veredicto_informe)),
      h("pre", { class: "code", style: "margin-top:8px" }, c.comando),
      c.detalle ? h("div", { class: "note" }, c.detalle) : null));
    const row = h("tr", { class: "sec-row", tabindex: 0, "aria-expanded": "false", onclick: () => { detail.hidden = !detail.hidden; row.setAttribute("aria-expanded", String(!detail.hidden)); },
      onkeydown: (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); row.click(); } } },
      h("td", null, h("strong", null, c.id)), h("td", null, c.titulo), h("td", { class: "mono small" }, c.clase), h("td", null, badge(c.estado, c.estado.replace("_", " "))),
      h("td", null, c.tests == null ? "—" : `${c.tests} pruebas · ${c.fallos} fallos`), h("td", null, fmtDate(c.fecha)), h("td", { class: "muted small" }, "▾ ver"));
    tbody.append(row, detail);
  });
  return h("div", null, h("h2", { class: "subhead" }, "Los 10 criterios (tocá una fila para ver DADO/CUANDO/ENTONCES, hallazgos y comando)"),
    h("div", { class: "table-wrap" }, h("table", null, h("thead", null, h("tr", null, ["Criterio", "Qué garantiza", "Clase de test", "Estado", "Resultado", "Última ejecución", ""].map((t) => h("th", null, t)))), tbody)));
}

function ciTable(rows) {
  return simpleTable(["Workflow", "Job", "Estado", "Detalle", "Fecha"], rows.map((r) => [r.workflow, r.job, badge(r.estado, r.resultado || r.estado.replace("_", " ")),
    r.url ? h("a", { href: r.url, target: "_blank", rel: "noopener" }, r.detalle || "ver en GitHub") : (r.detalle || ""), fmtDate(r.fecha)]));
}

function runsTable(runs) {
  return simpleTable(["Workflow", "Rama", "Commit", "Resultado", "Mensaje", "Fecha"], runs.slice(0, 14).map((r) => [r.workflow, r.rama, h("span", { class: "mono" }, r.sha),
    badge(r.resultado === "success" ? "cumple" : r.resultado ? "no_cumple" : "sin_ejecutar", r.resultado || r.estado), h("a", { href: r.url, target: "_blank", rel: "noopener" }, r.mensaje || "ver run"), fmtDate(r.fecha)]));
}

function matrizTable(rows) {
  const filter = h("input", { class: "filter", type: "search", placeholder: "Filtrar por historia, requisito o prueba…", "aria-label": "Filtrar la matriz" });
  const tbody = h("tbody", null, rows.map((r) => {
    const chips = r.verificacion.map((v) => h("span", { class: `t-chip s-${v.estado}`, title: v.estado }, v.clase));
    const others = [...r.frontend.map((f) => "F: " + f), ...r.e2e].map((t) => h("span", { class: "t-chip", title: "No verificable desde los reportes de Surefire" }, t));
    return h("tr", null, h("td", null, h("strong", null, r.hu)), h("td", null, r.requisito), h("td", { class: "small" }, r.casos), h("td", null, h("div", { class: "chips" }, chips, others, r.manual ? h("span", { class: "t-chip" }, "manual") : null)), h("td", null, badge(r.estado, r.estado.replace("_", " "))));
  }));
  filter.addEventListener("input", () => { const q = filter.value.toLowerCase(); tbody.querySelectorAll("tr").forEach((tr) => { tr.hidden = !tr.textContent.toLowerCase().includes(q); }); });
  return h("div", null, h("h2", { class: "subhead" }, "Historias de usuario y sus pruebas (cada prueba de backend se verifica contra Surefire)"), filter,
    h("div", { class: "table-wrap" }, h("table", null, h("thead", null, h("tr", null, ["Historia", "Requisito", "Casos", "Pruebas", "Estado"].map((t) => h("th", null, t)))), tbody)));
}

function defectosTables(x) {
  const sev = (s) => (/cr[ií]t|bloq/i.test(s) ? "no_cumple" : /mayor/i.test(s) ? "parcial" : "sin_ejecutar");
  return h("div", null,
    h("h2", { class: "subhead" }, `Defectos abiertos (${x.abiertos.length})`),
    simpleTable(["Severidad", "Descripción", "Mitigación"], x.abiertos.map((d) => [badge(sev(d.severidad), d.severidad), d.descripcion, d.mitigacion])),
    h("h2", { class: "subhead" }, `Defectos cerrados (${x.cerrados.length})`),
    simpleTable(["ID", "Severidad", "Defecto", "Causa raíz", "Cierre"], x.cerrados.map((d) => [h("strong", null, d.id), badge(sev(d.severidad), d.severidad), d.descripcion, d.causa, d.cierre])));
}

// ------------------------------------------------------------------ ejecución de tareas y consola

async function runTask(command) {
  if (command.advertencia && !confirm(command.advertencia + "\n\n¿Ejecutar de todos modos?")) return;
  const panel = $("#console");
  panel.hidden = false;
  $("#console-title").textContent = command.titulo;
  $("#console-body").textContent = "";
  setConsoleState("iniciando…");
  try {
    const run = await api(`/api/tareas/${command.tarea}/ejecutar`, { method: "POST" });
    followRun(run.id, command);
  } catch (e) {
    $("#console-body").textContent = "No se pudo iniciar: " + e.message;
    setConsoleState(e.status === 409 ? "ocupado" : e.status === 412 ? "no disponible" : "error");
  }
}

function setConsoleState(text) { $("#console-state").textContent = text; }

function followRun(runId, command) {
  if (activeRun) clearInterval(activeRun.timer);
  let next = 0;
  const body = $("#console-body");
  $("#console-cancel").hidden = false;
  $("#console-cancel").onclick = () => api(`/api/ejecuciones/${runId}/cancelar`, { method: "POST" }).catch(() => {});
  setConsoleState("en curso");
  const tick = async () => {
    try {
      const snap = await api(`/api/ejecuciones/${runId}?desde=${next}`);
      if (snap.lineas.length) {
        const stick = body.scrollTop + body.clientHeight >= body.scrollHeight - 30;
        body.append(document.createTextNode(snap.lineas.join("\n") + "\n"));
        if (stick) body.scrollTop = body.scrollHeight;
      }
      next = snap.siguiente;
      if (snap.estado !== "en_curso") {
        clearInterval(activeRun.timer);
        $("#console-cancel").hidden = true;
        setConsoleState(`${snap.estado} · código ${snap.codigo_salida ?? "—"}`);
        await refreshAll(true);
      }
    } catch { clearInterval(activeRun.timer); setConsoleState("sin conexión con el panel"); }
  };
  activeRun = { id: runId, timer: setInterval(tick, 900) };
  tick();
}

$("#console-close").addEventListener("click", () => { $("#console").hidden = true; });

// ------------------------------------------------------------------ navegación y arranque

function currentId() { const m = location.hash.match(/^#\/s\/([a-z0-9_-]+)/); return m ? m[1] : ""; }

async function route() {
  document.body.classList.remove("nav-open");
  $("#side").classList.remove("open");
  $("#menu-btn").setAttribute("aria-expanded", "false");
  const id = currentId();
  if (!overview) return;
  if (!id) { renderHome(); window.scrollTo({ top: 0 }); } else await renderSection(id);
}

async function refreshAll(keepScroll) {
  const y = window.scrollY;
  if (!overview) main.replaceChildren(h("p", { class: "muted" }, "Leyendo toda la evidencia real (reportes, GitHub y SonarCloud)… la primera vez puede tardar unos segundos."));
  $("#refresh-btn").disabled = true;
  try { overview = await api("/api/estado"); } catch (e) { main.replaceChildren(h("p", null, "No se pudo leer el estado: " + e.message)); }
  $("#refresh-btn").disabled = false;
  await route();
  if (keepScroll) window.scrollTo({ top: y });
}

function step(delta) {
  if (!overview) return;
  const ids = overview.secciones.map((s) => s.id);
  const i = currentId() ? ids.indexOf(currentId()) : -1;
  const target = ids[Math.min(Math.max(i + delta, 0), ids.length - 1)];
  location.hash = `#/s/${target}`;
}

function setDefense(on) {
  defense = on;
  document.body.classList.toggle("defensa", on);
  $("#defense-btn").setAttribute("aria-pressed", String(on));
  $("#defense-bar").hidden = !on;
  if (on && !currentId() && overview) location.hash = `#/s/${overview.secciones[0].id}`;
}

$("#defense-btn").addEventListener("click", () => setDefense(!defense));
$("#prev-btn").addEventListener("click", () => step(-1));
$("#next-btn").addEventListener("click", () => step(1));
$("#refresh-btn").addEventListener("click", () => refreshAll(true));
$("#menu-btn").addEventListener("click", () => { const open = $("#side").classList.toggle("open"); $("#menu-btn").setAttribute("aria-expanded", String(open)); });
document.addEventListener("keydown", (e) => {
  if (!defense || e.target.matches("input, textarea")) return;
  if (e.key === "ArrowRight") step(1);
  if (e.key === "ArrowLeft") step(-1);
  if (e.key === "Escape") setDefense(false);
});
window.addEventListener("hashchange", route);

loadEnv();
refreshAll(false);
