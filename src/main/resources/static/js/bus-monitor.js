import { $, escapeHtml } from "./ui.js";

const safeClassToken = (v) => String(v || "").replace(/[^A-Za-z0-9_-]/g, "");

function createLogStream({ elId, pauseBtnId, clearBtnId, maxItems, emptyText, renderRowHtml, filter = null }) {
  let items = [];
  let paused = false;

  function getVisible() {
    return filter ? items.filter(filter) : items;
  }

  function renderEmpty(el) {
    el.innerHTML = `<div class="log-empty">${escapeHtml(typeof emptyText === "function" ? emptyText() : emptyText)}</div>`;
  }

  function renderAll() {
    const el = $(elId);
    if (!el) return;
    const visible = getVisible();
    if (!visible.length) {
      renderEmpty(el);
      return;
    }
    el.innerHTML = visible.map(renderRowHtml).join("");
  }

  function set(list, onlyIfEmpty = false) {
    if (onlyIfEmpty && items.length > 0) return;
    items = Array.isArray(list) ? list.slice(0, maxItems) : [];
    if (!paused) {
      renderAll();
    }
  }

  function push(rec) {
    items.unshift(rec);
    if (items.length > maxItems) items.pop();
    if (paused) return;
    if (filter && !filter(rec)) return;
    const el = $(elId);
    if (!el) return;
    if (el.firstElementChild?.classList.contains("log-empty")) {
      el.innerHTML = "";
    }
    const tpl = document.createElement("template");
    tpl.innerHTML = renderRowHtml(rec).trim();
    const node = tpl.content.firstElementChild;
    if (node) {
      el.prepend(node);
      while (el.children.length > maxItems) {
        el.lastElementChild.remove();
      }
    }
  }

  function bindControls() {
    $(pauseBtnId)?.addEventListener("click", () => {
      paused = !paused;
      $(pauseBtnId).textContent = paused ? "Resume" : "Pause";
      if (!paused) renderAll();
    });
    $(clearBtnId)?.addEventListener("click", () => {
      items = [];
      renderAll();
    });
  }

  return { set, push, renderAll, bindControls };
}

let appLogWarnOnly = false;

const telegramStream = createLogStream({
  elId: "telegram-log",
  pauseBtnId: "btn-pause-log",
  clearBtnId: "btn-clear-log",
  maxItems: 100,
  emptyText: "No KNX telegrams captured yet…",
  renderRowHtml: (t) => `
    <div class="tg-line">
      <span>${escapeHtml(t.time)}</span>
      <span class="tg-kind-${safeClassToken(t.kind)}">${escapeHtml(t.kind)}</span>
      <span>${escapeHtml(t.source)} → ${escapeHtml(t.destination)}</span>
      <span class="tg-apci">${escapeHtml(t.apci)}</span>
      <span><strong>${escapeHtml(t.decoded || "")}</strong></span>
      <span class="tg-label log-muted">${escapeHtml(t.label || "")}</span>
    </div>`
});

const valloxStream = createLogStream({
  elId: "vallox-log",
  pauseBtnId: "btn-pause-vallox-log",
  clearBtnId: "btn-clear-vallox-log",
  maxItems: 100,
  emptyText: "No Vallox WebSocket events captured yet…",
  renderRowHtml: (e) => `
    <div class="vx-line">
      <span>${escapeHtml(e.time)}</span>
      <span class="vx-kind-${safeClassToken(e.kind)}">${escapeHtml(e.kind)}</span>
      <span class="vx-cmd">${escapeHtml(e.command || "")}</span>
      <span><strong>${escapeHtml(e.summary || "")}</strong></span>
      <span class="vx-details log-muted">${escapeHtml(e.details || "")}</span>
    </div>`
});

const appLogStream = createLogStream({
  elId: "app-log",
  pauseBtnId: "btn-pause-app-log",
  clearBtnId: "btn-clear-app-log",
  maxItems: 200,
  emptyText: () => (appLogWarnOnly ? "No warnings or errors logged yet…" : "No server logs captured yet…"),
  filter: (e) => !appLogWarnOnly || e.level === "WARNING" || e.level === "SEVERE",
  renderRowHtml: (e) => `
    <div class="app-log-line">
      <span>${escapeHtml(e.time)}</span>
      <span class="app-lvl-${safeClassToken(e.level || "INFO")}">${escapeHtml(e.level || "INFO")}</span>
      <span class="app-log-logger log-muted">${escapeHtml(e.logger || "app")}</span>
      <span class="app-log-msg">${escapeHtml(e.message || "")}</span>
    </div>`
});

export const setTelegrams = telegramStream.set;
export const pushTelegram = telegramStream.push;
export const setValloxEvents = valloxStream.set;
export const pushValloxEvent = valloxStream.push;
export const setAppLogs = appLogStream.set;
export const pushAppLog = appLogStream.push;

export function initBusMonitor() {
  telegramStream.bindControls();
  valloxStream.bindControls();
  appLogStream.bindControls();

  $("btn-filter-app-log")?.addEventListener("click", () => {
    appLogWarnOnly = !appLogWarnOnly;
    $("btn-filter-app-log").textContent = appLogWarnOnly ? "Warn / Err" : "All Levels";
    appLogStream.renderAll();
  });
}
