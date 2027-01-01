import { apiGet } from "../core/api.ts";
import { $, escapeHtml } from "../core/dom.ts";

const LOGS_POLL_INTERVAL_MS = 5000;
const safeClassToken = (v: unknown): string => String(v || "").replace(/[^A-Za-z0-9_-]/g, "");

interface LogStreamOptions<T> {
  elId: string;
  pauseBtnId: string;
  clearBtnId: string;
  maxItems: number;
  emptyText: string | (() => string);
  renderRowHtml: (entry: T) => string;
  filter?: ((entry: T) => boolean) | null;
}

function createLogStream<T>({
  elId,
  pauseBtnId,
  clearBtnId,
  maxItems,
  emptyText,
  renderRowHtml,
  filter = null
}: LogStreamOptions<T>) {
  let items: T[] = [];
  let paused = false;
  let renderedCount = 0;

  function getVisible(): T[] {
    return filter ? items.filter(filter) : items;
  }

  function renderEmpty(el: HTMLElement): void {
    el.innerHTML = `<div class="log-empty">${escapeHtml(typeof emptyText === "function" ? emptyText() : emptyText)}</div>`;
    renderedCount = 0;
  }

  function renderAll(): void {
    const el = $(elId);
    if (!el) return;
    const visible = getVisible();
    if (!visible.length) {
      renderEmpty(el);
      return;
    }
    el.innerHTML = visible.map(renderRowHtml).join("");
    renderedCount = visible.length;
  }

  function set(list: readonly T[] | undefined, onlyIfEmpty = false): void {
    if (onlyIfEmpty && items.length > 0) return;
    items = Array.isArray(list) ? list.slice(0, maxItems) : [];
    if (!paused) {
      renderAll();
    }
  }

  function prependBatch(list: readonly T[] | undefined): void {
    if (!Array.isArray(list) || !list.length) return;
    const combined = [...list, ...items];
    const evicted = combined.length > maxItems ? combined.slice(maxItems) : [];
    items = combined.slice(0, maxItems);
    if (paused) return;

    const el = $(elId);
    if (!el) return;

    const newVisible = filter ? list.filter(filter) : list;
    const evictedVisibleCount = filter
      ? evicted.reduce((n, item) => n + (filter(item) ? 1 : 0), 0)
      : evicted.length;

    if (!newVisible.length && evictedVisibleCount === 0) {
      return;
    }

    if (
      renderedCount > 0
      && typeof el.insertAdjacentHTML === "function"
      && el.children
      && el.children.length === renderedCount
      && newVisible.length < maxItems
    ) {
      if (newVisible.length > 0) {
        el.insertAdjacentHTML("afterbegin", newVisible.map(renderRowHtml).join(""));
        renderedCount += newVisible.length;
      }
      const targetCount = Math.max(0, renderedCount - evictedVisibleCount);
      while (el.children.length > targetCount) {
        el.lastElementChild?.remove();
      }
      renderedCount = el.children.length;
      if (renderedCount === 0) {
        renderEmpty(el);
      }
      return;
    }

    renderAll();
  }

  function bindControls(): void {
    const pauseBtn = $(pauseBtnId);
    pauseBtn?.addEventListener("click", () => {
      paused = !paused;
      pauseBtn.textContent = paused ? "Resume" : "Pause";
      if (!paused) renderAll();
    });
    $(clearBtnId)?.addEventListener("click", () => {
      items = [];
      renderAll();
    });
  }

  return { set, prependBatch, renderAll, bindControls };
}

let appLogWarnOnly = false;

const telegramStream = createLogStream<TelegramLogEntry>({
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

const valloxStream = createLogStream<ValloxEventLogEntry>({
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

const co2Stream = createLogStream<Co2EventLogEntry>({
  elId: "co2-log",
  pauseBtnId: "btn-pause-co2-log",
  clearBtnId: "btn-clear-co2-log",
  maxItems: 100,
  emptyText: "No CO₂ sensor readings captured yet…",
  renderRowHtml: (e) => {
    if (typeof e.co2Ppm === "number") {
      const co2Text = `${e.co2Ppm.toFixed(1)} ppm`;
      const tempText = typeof e.tempC === "number" ? `${e.tempC.toFixed(2)} °C` : "—";
      const rhText = typeof e.rhPct === "number" ? `${e.rhPct.toFixed(1)} %` : "—";
      return `
        <div class="co2-line">
          <span>${escapeHtml(e.time)}</span>
          <span class="co2-kind-${safeClassToken(e.kind)}">${escapeHtml(e.kind || "RX")}</span>
          <span><strong>CO₂ ${escapeHtml(co2Text)}</strong></span>
          <span>Temp ${escapeHtml(tempText)}</span>
          <span>RH ${escapeHtml(rhText)}</span>
          <span class="co2-details log-muted">${escapeHtml(e.details || "")}</span>
        </div>`;
    }
    return `
      <div class="co2-line">
        <span>${escapeHtml(e.time)}</span>
        <span class="co2-kind-${safeClassToken(e.kind)}">${escapeHtml(e.kind || "ERR")}</span>
        <span class="co2-err-msg">${escapeHtml(e.summary || "")}</span>
        <span class="co2-details log-muted">${escapeHtml(e.details || "")}</span>
      </div>`;
  }
});

const appLogStream = createLogStream<AppLogEntry>({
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

let logsTabActive = false;
let pageVisible = typeof document === "undefined" || document.visibilityState !== "hidden";
let logsLoadedOnce = false;
let logsPollTimer: ReturnType<typeof setInterval> | null = null;
let logsFetchInFlight = false;
let lastBootId: string | null = null;
let cursors = { tgSeq: 0, vxSeq: 0, co2Seq: 0, appSeq: 0 };

function applyFullSnapshot(data: LogsApiResponse): void {
  telegramStream.set(data.telegrams || []);
  valloxStream.set(data.valloxEvents || []);
  co2Stream.set(data.co2Events || []);
  appLogStream.set(data.appLogs || []);
  cursors = {
    tgSeq: typeof data.tgSeq === "number" ? data.tgSeq : 0,
    vxSeq: typeof data.vxSeq === "number" ? data.vxSeq : 0,
    co2Seq: typeof data.co2Seq === "number" ? data.co2Seq : 0,
    appSeq: typeof data.appSeq === "number" ? data.appSeq : 0
  };
  lastBootId = typeof data.bootId === "string" && data.bootId ? data.bootId : null;
  logsLoadedOnce = true;
}

function syncLogsPolling(): Promise<void> {
  if (logsPollTimer) {
    clearInterval(logsPollTimer);
    logsPollTimer = null;
  }
  if (logsTabActive && pageVisible) {
    const pollPromise = pollLogsOnce();
    logsPollTimer = setInterval(pollLogsOnce, LOGS_POLL_INTERVAL_MS);
    return pollPromise;
  }
  return Promise.resolve();
}

async function pollLogsOnce(): Promise<void> {
  if (!logsTabActive || !pageVisible || logsFetchInFlight) return;
  if (typeof document !== "undefined" && document.visibilityState === "hidden") return;
  logsFetchInFlight = true;
  try {
    const url = logsLoadedOnce
      ? `/api/logs?tgSeq=${cursors.tgSeq}&vxSeq=${cursors.vxSeq}&co2Seq=${cursors.co2Seq}&appSeq=${cursors.appSeq}`
      : "/api/logs";
    const data = await apiGet<LogsApiResponse>(url);
    if (!data) return;

    if (!logsLoadedOnce) {
      applyFullSnapshot(data);
      return;
    }

    const nextTgSeq = typeof data.tgSeq === "number" ? data.tgSeq : cursors.tgSeq;
    const nextVxSeq = typeof data.vxSeq === "number" ? data.vxSeq : cursors.vxSeq;
    const nextCo2Seq = typeof data.co2Seq === "number" ? data.co2Seq : cursors.co2Seq;
    const nextAppSeq = typeof data.appSeq === "number" ? data.appSeq : cursors.appSeq;
    const nextBootId = typeof data.bootId === "string" && data.bootId ? data.bootId : null;
    const bootChanged = Boolean(lastBootId && nextBootId && nextBootId !== lastBootId);
    const seqRegressed = nextTgSeq < cursors.tgSeq
      || nextVxSeq < cursors.vxSeq
      || nextCo2Seq < cursors.co2Seq
      || nextAppSeq < cursors.appSeq;

    if (bootChanged || seqRegressed) {
      // A cursored poll after a server restart omits streams whose new seq happens to equal
      // or exceed our pre-restart cursor; re-fetch an un-cursored snapshot for all 4 streams.
      const fullData = await apiGet<LogsApiResponse>("/api/logs");
      if (!fullData) return;
      applyFullSnapshot(fullData);
      return;
    }

    if (Array.isArray(data.telegrams) && data.telegrams.length) {
      telegramStream.prependBatch(data.telegrams);
    }
    if (Array.isArray(data.valloxEvents) && data.valloxEvents.length) {
      valloxStream.prependBatch(data.valloxEvents);
    }
    if (Array.isArray(data.co2Events) && data.co2Events.length) {
      co2Stream.prependBatch(data.co2Events);
    }
    if (Array.isArray(data.appLogs) && data.appLogs.length) {
      appLogStream.prependBatch(data.appLogs);
    }
    cursors = { tgSeq: nextTgSeq, vxSeq: nextVxSeq, co2Seq: nextCo2Seq, appSeq: nextAppSeq };
    if (nextBootId) {
      lastBootId = nextBootId;
    }
  } catch {
    // Transient network error: next 5s poll will retry cleanly
  } finally {
    logsFetchInFlight = false;
  }
}

export function setLogsTabActive(active: boolean): Promise<void> {
  const next = Boolean(active);
  if (next === logsTabActive) {
    return Promise.resolve();
  }
  logsTabActive = next;
  return syncLogsPolling();
}

export function setPageVisible(visible: boolean): Promise<void> {
  const next = Boolean(visible);
  if (next === pageVisible) {
    return Promise.resolve();
  }
  pageVisible = next;
  return syncLogsPolling();
}

export function refreshLogsIfActive(): Promise<void> {
  if (logsTabActive && pageVisible) {
    return pollLogsOnce();
  }
  return Promise.resolve();
}

export function initBusMonitor(): void {
  telegramStream.bindControls();
  valloxStream.bindControls();
  co2Stream.bindControls();
  appLogStream.bindControls();

  const filterBtn = $("btn-filter-app-log");
  filterBtn?.addEventListener("click", () => {
    appLogWarnOnly = !appLogWarnOnly;
    filterBtn.textContent = appLogWarnOnly ? "Warn / Err" : "All Levels";
    appLogStream.renderAll();
  });
}
