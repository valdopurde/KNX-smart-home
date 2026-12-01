import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, setPill, toast } from "./ui.js";
import { initDashboard, refreshRelativeTimes, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChart } from "./schedule-chart.js";
import { initSettings, renderSettings } from "./settings.js";
import { initTimers, renderTimers } from "./timers.js";
import {
  initBusMonitor,
  pushAppLog,
  pushTelegram,
  pushValloxEvent,
  renderBaosInfo,
  setAppLogs,
  setTelegrams,
  setValloxEvents
} from "./bus-monitor.js";

let state = null;
let sseLost = false;
let hasOpenedSseOnce = false;
let lastStateAtMs = 0;
let esRef = null;
let wakeFetchInFlight = false;
const getState = () => state;

function updateConnectionBadges() {
  const baos = state?.connections?.baosRest || {};
  const tunnel = state?.connections?.knxTunnel || {};
  const vallox = state?.connections?.vallox || {};
  const baosOk = !sseLost && Boolean(baos.connected);
  const knxOk = !sseLost && Boolean(tunnel.connected);
  const valloxOk = !sseLost && Boolean(vallox.connected);
  const allOk = baosOk && knxOk && valloxOk;
  setPill($("badge-baos"), (baosOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", `<span class="dot"></span>BAOS`);
  setPill($("badge-knx"), (knxOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", `<span class="dot"></span>KNX`);
  setPill($("badge-vallox"), (valloxOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", `<span class="dot"></span>Vallox`);
  const mobileBadge = $("badge-conn-mobile");
  if (mobileBadge) {
    setPill(mobileBadge, (allOk ? "pill-ok" : "pill-err") + " conn-dot-mobile", `<span class="dot"></span>`);
    const summary = `BAOS: ${baosOk ? "OK" : "Offline"} · KNX: ${knxOk ? "OK" : "Offline"} · Vallox: ${valloxOk ? "OK" : "Offline"}`;
    mobileBadge.title = summary;
    mobileBadge.setAttribute("aria-label", summary);
  }
}

function renderState(nextState) {
  state = nextState;
  lastStateAtMs = Date.now();
  const baos = nextState.connections?.baosRest || {};
  const tunnel = nextState.connections?.knxTunnel || {};
  const vallox = nextState.connections?.vallox || {};

  $("badge-demo").classList.toggle("hidden", nextState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(nextState.apartment || {});
  renderRooms(nextState.rooms || []);
  renderScheduleChart(
    nextState.rooms || [],
    nextState.timers || [],
    nextState.coolingTimers || [],
    nextState.valloxTempTimers || [],
    vallox,
    nextState.roomTempLog || []
  );
  renderTimers(nextState.timers || [], nextState.coolingTimers || [], nextState.valloxTempTimers || []);
  renderSettings(vallox);
  renderBaosInfo(baos, tunnel, vallox);
}

async function loadInitial() {
  try {
    const data = await apiGet("/api/state");
    setTelegrams(data.telegrams || []);
    setValloxEvents(data.valloxEvents || []);
    setAppLogs(data.appLogs || []);
    renderState(data);
  } catch (e) {
    toast("Failed to load initial state: " + e.message, "err");
  }
}

initTouchScrollGuard();
initThemeAndTabs();
initFloatingTooltips();
initDashboard(getState);
initScheduleChart(getState);
initSettings(getState);
initTimers(getState);
initBusMonitor();

$("btn-refresh").addEventListener("click", async () => {
  try {
    await apiPost("/api/ga/read", {});
    toast("Refreshed BAOS REST state");
  } catch (e) {
    toast(e.message, "err");
  }
});

setInterval(() => {
  refreshRelativeTimes();
  if (state) {
    renderScheduleChart(
      state.rooms || [],
      state.timers || [],
      state.coolingTimers || [],
      state.valloxTempTimers || [],
      state.connections?.vallox || null,
      state.roomTempLog || []
    );
  }
}, 60000);

function startSse() {
  if (esRef) {
    try {
      esRef.close();
    } catch {
      // ignore
    }
  }
  esRef = connectSse({
    onOpen() {
      const isReconnect = hasOpenedSseOnce;
      hasOpenedSseOnce = true;
      sseLost = false;
      updateConnectionBadges();
      if (isReconnect) {
        refreshStateAfterWake(true);
      }
    },
    onError() {
      sseLost = true;
      updateConnectionBadges();
    },
    onState(data) {
      sseLost = false;
      if (Array.isArray(data.telegrams)) {
        setTelegrams(data.telegrams, true);
      }
      if (Array.isArray(data.valloxEvents)) {
        setValloxEvents(data.valloxEvents, true);
      }
      if (Array.isArray(data.appLogs)) {
        setAppLogs(data.appLogs, true);
      }
      renderState(data);
    },
    onTelegram(rec) {
      pushTelegram(rec);
    },
    onValloxEvent(rec) {
      pushValloxEvent(rec);
    },
    onAppLog(rec) {
      pushAppLog(rec);
    }
  });
}

async function refreshStateAfterWake(fromSseOpen = false) {
  refreshRelativeTimes();
  invalidateScheduleChart();
  if (state) {
    renderScheduleChart(
      state.rooms || [],
      state.timers || [],
      state.coolingTimers || [],
      state.valloxTempTimers || [],
      state.connections?.vallox || null,
      state.roomTempLog || []
    );
  }
  if (!fromSseOpen && esRef && esRef.readyState === EventSource.CLOSED) {
    startSse();
  }
  const stale = Date.now() - lastStateAtMs > 65000;
  if ((stale || sseLost || fromSseOpen) && !wakeFetchInFlight) {
    wakeFetchInFlight = true;
    try {
      const data = await apiGet("/api/state");
      invalidateScheduleChart();
      renderState(data);
    } catch {
      // SSE or next retry will recover when network finishes waking
    } finally {
      wakeFetchInFlight = false;
    }
  }
}

document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible") {
    refreshStateAfterWake(false);
  }
});

window.addEventListener("pageshow", (e) => {
  if (e.persisted) {
    refreshStateAfterWake(false);
  }
});

window.addEventListener("online", () => {
  refreshStateAfterWake(false);
});

loadInitial();
startSse();
