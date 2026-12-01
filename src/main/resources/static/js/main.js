import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, setPill, toast } from "./ui.js";
import { initDashboard, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule-chart.js";
import { initSettings, renderSettings } from "./settings.js";
import { initTimers, renderTimers } from "./timers.js";
import { renderGatewayInfo } from "./gateway-info.js";
import {
  initBusMonitor,
  pushAppLog,
  pushTelegram,
  pushValloxEvent,
  setAppLogs,
  setTelegrams,
  setValloxEvents
} from "./bus-monitor.js";

let state = null;
let pendingRoomTempLog = null;
let sseLost = false;
let hasReceivedSseState = false;
let stateVersion = 0;
let lastSseActivityAtMs = 0;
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

function syncLogsFromSnapshot(data, onlyIfEmpty) {
  if (Array.isArray(data.telegrams)) {
    setTelegrams(data.telegrams, onlyIfEmpty);
  }
  if (Array.isArray(data.valloxEvents)) {
    setValloxEvents(data.valloxEvents, onlyIfEmpty);
  }
  if (Array.isArray(data.appLogs)) {
    setAppLogs(data.appLogs, onlyIfEmpty);
  }
}

function renderState(nextState) {
  stateVersion++;
  let mergedState = nextState;
  if (nextState && nextState.roomTempLog === undefined) {
    const fallbackLog = pendingRoomTempLog || state?.roomTempLog;
    if (fallbackLog) {
      mergedState = { ...nextState, roomTempLog: fallbackLog };
    }
  }
  pendingRoomTempLog = null;
  state = mergedState;
  const baos = mergedState.connections?.baosRest || {};
  const tunnel = mergedState.connections?.knxTunnel || {};
  const vallox = mergedState.connections?.vallox || {};

  $("badge-demo").classList.toggle("hidden", mergedState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(mergedState.apartment || {});
  renderRooms(mergedState.rooms || []);
  renderScheduleChartFromState(mergedState);
  renderTimers(mergedState.timers || [], mergedState.coolingTimers || [], mergedState.valloxTempTimers || []);
  renderSettings(vallox);
  renderGatewayInfo(baos, tunnel, vallox);
}

async function loadInitial() {
  if (hasReceivedSseState) {
    return;
  }
  try {
    const data = await apiGet("/api/state");
    // Avoid clobbering newer live state/logs if SSE already delivered the initial snapshot
    if (hasReceivedSseState) {
      return;
    }
    syncLogsFromSnapshot(data, true);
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
initSettings(getState, (updatedValloxFields) => {
  if (!state?.connections?.vallox) return;
  const mergedVallox = { ...state.connections.vallox, ...updatedValloxFields };
  state = {
    ...state,
    connections: {
      ...state.connections,
      vallox: mergedVallox
    }
  };
  renderSettings(mergedVallox);
  renderGatewayInfo(state.connections.baosRest || {}, state.connections.knxTunnel || {}, mergedVallox);
});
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
    renderScheduleChartFromState(state);
  }
}, 60000);

function startSse() {
  if (esRef) {
    esRef.onopen = null;
    esRef.onerror = null;
    try {
      esRef.close();
    } catch {
      // ignore
    }
  }
  esRef = connectSse({
    onOpen() {
      lastSseActivityAtMs = Date.now();
      sseLost = false;
      if (state) {
        updateConnectionBadges();
      }
    },
    onError() {
      sseLost = true;
      updateConnectionBadges();
    },
    onPing() {
      lastSseActivityAtMs = Date.now();
      if (sseLost) {
        sseLost = false;
        if (state) updateConnectionBadges();
      }
    },
    onState(data) {
      lastSseActivityAtMs = Date.now();
      hasReceivedSseState = true;
      sseLost = false;
      // Full snapshots (initial connect / reconnect) include log arrays; resync to close any disconnect gaps.
      syncLogsFromSnapshot(data, false);
      renderState(data);
    },
    onRoomTempLog(data) {
      lastSseActivityAtMs = Date.now();
      if (!Array.isArray(data?.roomTempLog)) return;
      if (state) {
        state = { ...state, roomTempLog: data.roomTempLog };
        renderScheduleChartFromState(state);
      } else {
        pendingRoomTempLog = data.roomTempLog;
      }
    },
    onTelegram(rec) {
      lastSseActivityAtMs = Date.now();
      pushTelegram(rec);
    },
    onValloxEvent(rec) {
      lastSseActivityAtMs = Date.now();
      pushValloxEvent(rec);
    },
    onAppLog(rec) {
      lastSseActivityAtMs = Date.now();
      pushAppLog(rec);
    }
  });
}

async function refreshStateAfterWake() {
  invalidateScheduleChart();
  if (state) {
    renderScheduleChartFromState(state);
  }
  const stale = lastSseActivityAtMs > 0 && (Date.now() - lastSseActivityAtMs > 45000);
  // On mobile sleep/network handoff, EventSource may stay stuck in OPEN on a dead TCP socket:
  // force-recreate SSE when closed, lost, or stale so the server pushes a fresh snapshot.
  if (!esRef || esRef.readyState === EventSource.CLOSED || sseLost || stale) {
    startSse();
  }
  if ((stale || sseLost) && !wakeFetchInFlight) {
    wakeFetchInFlight = true;
    const versionBeforeFetch = stateVersion;
    try {
      const data = await apiGet("/api/state");
      // Discard stale /api/state if a newer SSE state arrived while this request was in flight.
      if (stateVersion !== versionBeforeFetch) {
        return;
      }
      const nextTs = data?.timestamp ? Date.parse(data.timestamp) : Number.NaN;
      const curTs = state?.timestamp ? Date.parse(state.timestamp) : Number.NaN;
      if (Number.isFinite(nextTs) && Number.isFinite(curTs) && nextTs < curTs) {
        return;
      }
      syncLogsFromSnapshot(data, false);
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

startSse();
setTimeout(loadInitial, 300);
