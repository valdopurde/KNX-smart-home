import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, setPill, toast } from "./ui.js";
import { initDashboard, renderApartment, renderRooms } from "./dashboard.js";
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
let hasReceivedSseState = false;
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
  setPill($("badge-baos"), (baosOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", "BAOS", { withDot: true });
  setPill($("badge-knx"), (knxOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", "KNX", { withDot: true });
  setPill($("badge-vallox"), (valloxOk ? "pill-ok" : "pill-err") + " conn-pill-desktop", "Vallox", { withDot: true });
  const mobileBadge = $("badge-conn-mobile");
  if (mobileBadge) {
    setPill(mobileBadge, (allOk ? "pill-ok" : "pill-err") + " conn-dot-mobile", "", { withDot: true });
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
    // Avoid clobbering newer live state/logs if SSE already delivered the initial snapshot
    if (hasReceivedSseState) {
      return;
    }
    setTelegrams(data.telegrams || [], true);
    setValloxEvents(data.valloxEvents || [], true);
    setAppLogs(data.appLogs || [], true);
    renderState(data);
  } catch (e) {
    if (!hasReceivedSseState) {
      toast("Failed to load initial state: " + e.message, "err");
    }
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

const refreshBtn = $("btn-refresh");
refreshBtn.addEventListener("click", async () => {
  if (refreshBtn.disabled) return;
  refreshBtn.disabled = true;
  try {
    await apiPost("/api/ga/read", {});
    toast("Refreshed BAOS & Vallox state");
  } catch (e) {
    toast(e.message, "err");
  } finally {
    refreshBtn.disabled = false;
  }
});

setInterval(() => {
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
      sseLost = false;
      updateConnectionBadges();
    },
    onError() {
      sseLost = true;
      updateConnectionBadges();
    },
    onState(data) {
      hasReceivedSseState = true;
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
      invalidateScheduleChart();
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

async function refreshStateAfterWake() {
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
  const stale = Date.now() - lastStateAtMs > 65000;
  // On mobile sleep/network handoff, EventSource may stay stuck in OPEN on a dead TCP socket:
  // force-recreate SSE when closed, lost, or stale so the server pushes a fresh snapshot.
  if (!esRef || esRef.readyState === EventSource.CLOSED || sseLost || stale) {
    startSse();
  }
  if ((stale || sseLost) && !wakeFetchInFlight) {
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
    refreshStateAfterWake();
  }
});

window.addEventListener("pageshow", (e) => {
  if (e.persisted) {
    refreshStateAfterWake();
  }
});

window.addEventListener("online", () => {
  refreshStateAfterWake();
});

loadInitial();
startSse();
