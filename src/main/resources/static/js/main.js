import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, setPill, toast } from "./ui.js";
import { initDashboard, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule-chart.js";
import { applyRoomTempLogUpdate } from "./schedule-data.js";
import { initSettings, renderSettings } from "./settings.js";
import { initTimers, renderTimers } from "./timers.js";
import { renderGatewayInfo } from "./gateway-info.js";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive } from "./bus-monitor.js";

let state = null;
let pendingRoomTempLogUpdates = [];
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

function renderState(nextState) {
  stateVersion++;
  let mergedState = nextState;
  if (nextState && nextState.roomTempLog === undefined) {
    let baseLog = state?.roomTempLog || [];
    for (const pending of pendingRoomTempLogUpdates) {
      baseLog = applyRoomTempLogUpdate(baseLog, pending);
    }
    if (baseLog.length > 0 || state?.roomTempLog) {
      mergedState = { ...nextState, roomTempLog: baseLog };
    }
  } else if (nextState && Array.isArray(nextState.roomTempLog) && pendingRoomTempLogUpdates.length > 0) {
    let mergedLog = nextState.roomTempLog;
    for (const pending of pendingRoomTempLogUpdates) {
      mergedLog = applyRoomTempLogUpdate(mergedLog, pending);
    }
    mergedState = { ...nextState, roomTempLog: mergedLog };
  }
  pendingRoomTempLogUpdates = [];
  state = mergedState;
  const baos = mergedState.connections?.baosRest || {};
  const tunnel = mergedState.connections?.knxTunnel || {};
  const vallox = mergedState.connections?.vallox || {};
  const shelly = mergedState.connections?.shelly || {};
  const server = mergedState.server || {};

  $("badge-demo").classList.toggle("hidden", mergedState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(mergedState.apartment || {});
  renderRooms(mergedState.rooms || []);
  renderScheduleChartFromState(mergedState);
  renderTimers(mergedState.timers || [], mergedState.coolingTimers || [], mergedState.valloxTempTimers || []);
  renderSettings(vallox);
  renderGatewayInfo(baos, tunnel, vallox, shelly, server);
}

async function loadInitial() {
  if (hasReceivedSseState) {
    return;
  }
  try {
    const data = await apiGet("/api/state?slim=1");
    // Avoid clobbering newer live state if SSE already delivered the initial snapshot
    if (hasReceivedSseState) {
      return;
    }
    renderState(data);
  } catch (e) {
    if (!hasReceivedSseState) {
      toast("Failed to load initial state: " + e.message, "err");
    }
  }
}

initTouchScrollGuard();
initThemeAndTabs({
  onTabChange(tabName) {
    setLogsTabActive(tabName === "bus");
  }
});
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
  renderGatewayInfo(
    state.connections.baosRest || {},
    state.connections.knxTunnel || {},
    mergedVallox,
    state.connections.shelly || {},
    state.server || {}
  );
});
initTimers(getState);
initBusMonitor();

const refreshBtn = $("btn-refresh");
refreshBtn.addEventListener("click", async () => {
  if (refreshBtn.disabled) return;
  refreshBtn.disabled = true;
  try {
    await apiPost("/api/ga/read", {});
    refreshLogsIfActive();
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
      renderState(data);
    },
    onRoomTempLog(data) {
      lastSseActivityAtMs = Date.now();
      if (!data) return;
      if (state) {
        const nextLog = applyRoomTempLogUpdate(state.roomTempLog || [], data);
        if (nextLog !== state.roomTempLog) {
          state = { ...state, roomTempLog: nextLog };
          renderScheduleChartFromState(state);
        }
      } else {
        pendingRoomTempLogUpdates.push(data);
      }
    }
  });
}

async function refreshStateAfterWake() {
  invalidateScheduleChart();
  if (state) {
    renderScheduleChartFromState(state);
  }
  refreshLogsIfActive();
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
      const data = await apiGet("/api/state?slim=1");
      // Discard stale /api/state if a newer SSE state arrived while this request was in flight.
      if (stateVersion !== versionBeforeFetch) {
        return;
      }
      const nextTs = data?.timestamp ? Date.parse(data.timestamp) : Number.NaN;
      const curTs = state?.timestamp ? Date.parse(state.timestamp) : Number.NaN;
      if (Number.isFinite(nextTs) && Number.isFinite(curTs) && nextTs < curTs) {
        return;
      }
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
