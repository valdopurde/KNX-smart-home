import { apiGet, apiPost, connectSse, isSseActivityStale, notifySseDisconnect } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, initUiUpdateModal, setPill, toast } from "./ui.js";
import { initMechTitles } from "./mech-font.js";
import { initDashboard, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, invalidateScheduleChart, renderScheduleChartFromState } from "./schedule-chart.js";
import { applyRoomTempLogUpdate } from "./schedule-data.js";
import { initSettings, renderSettings } from "./settings.js";
import { initTimers, renderTimersFromState } from "./timers.js";
import { renderGatewayInfo } from "./gateway-info.js";
import { initBusMonitor, refreshLogsIfActive, setLogsTabActive, setPageVisible } from "./bus-monitor.js";

const SSE_WAKE_STALE_MS = 45_000;
const SSE_WATCHDOG_CHECK_MS = 20_000;
const SSE_WATCHDOG_STALE_MS = 50_000;

let state = null;
let pendingRoomTempLogUpdates = [];
let sseLost = false;
let hasReceivedSseState = false;
let stateVersion = 0;
let lastSseActivityAtMs = 0;
let sseStartedAtMs = 0;
let esRef = null;
let activeClientId = null;
let initialLoadTimer = null;
let wakeFetchInFlight = false;
const getState = () => state;

function isTabVisible() {
  return document.visibilityState !== "hidden";
}

function generateClientId() {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return crypto.randomUUID();
  }
  return `c-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

function setConnBadge(el, label, ok) {
  if (!el) return;
  el.className = `pill ${ok ? "pill-ok" : "pill-err"} conn-pill-desktop`;
  el.textContent = "";
  const name = document.createElement("span");
  name.className = "conn-name";
  name.textContent = `${label}:`;
  const val = document.createElement("span");
  val.className = "conn-val";
  val.textContent = ok ? "OK" : "ERR";
  el.appendChild(name);
  el.appendChild(val);
}

function updateConnectionBadges() {
  const baos = state?.connections?.baosRest || {};
  const tunnel = state?.connections?.knxTunnel || {};
  const vallox = state?.connections?.vallox || {};
  const shelly = state?.connections?.shelly || {};
  const baosOk = !sseLost && Boolean(baos.connected);
  const knxOk = !sseLost && Boolean(tunnel.connected);
  const valloxOk = !sseLost && Boolean(vallox.connected);
  const shellyOk = !sseLost && Boolean(shelly.connected);
  const allOk = baosOk && knxOk && valloxOk && shellyOk;
  setConnBadge($("badge-baos"), "BAOS", baosOk);
  setConnBadge($("badge-knx"), "KNX", knxOk);
  setConnBadge($("badge-vallox"), "VALLOX", valloxOk);
  if ($("badge-shelly")) {
    setConnBadge($("badge-shelly"), "SHELLY", shellyOk);
  }
  const mobileBadge = $("badge-conn-mobile");
  if (mobileBadge) {
    setPill(mobileBadge, (allOk ? "pill-ok" : "pill-err") + " conn-dot-mobile", "", { withDot: true });
    const summary = `BAOS: ${baosOk ? "OK" : "Offline"} · KNX: ${knxOk ? "OK" : "Offline"} · Vallox: ${valloxOk ? "OK" : "Offline"} · Shelly: ${shellyOk ? "OK" : "Offline"}`;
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
  const co2 = mergedState.connections?.co2 || {};
  const server = mergedState.server || {};

  uiUpdate.checkServerUiHash(server.uiHash);
  $("badge-demo").classList.toggle("hidden", mergedState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(mergedState.apartment || {}, vallox, mergedState.mode, co2);
  renderRooms(mergedState.rooms || []);
  renderScheduleChartFromState(mergedState);
  renderTimersFromState(mergedState);
  renderSettings(
    vallox,
    mergedState.apartment?.co2Auto || {},
    mergedState.apartment?.fireplaceAuto || {}
  );
  renderGatewayInfo(baos, tunnel, vallox, shelly, server, co2);
}

async function loadInitial() {
  if (hasReceivedSseState || !isTabVisible()) {
    return;
  }
  try {
    const data = await apiGet("/api/state?slim=1");
    // Avoid clobbering newer live state if SSE already delivered the initial snapshot
    if (hasReceivedSseState || !isTabVisible()) {
      return;
    }
    renderState(data);
  } catch (e) {
    if (!hasReceivedSseState && isTabVisible()) {
      toast("Failed to load initial state: " + e.message, "err");
    }
  }
}

initTouchScrollGuard();
const uiUpdate = initUiUpdateModal({
  onBeforeReload: () => stopSse({ notifyServer: true })
});
initThemeAndTabs({
  onTabChange(tabName) {
    setLogsTabActive(tabName === "bus");
    if (tabName === "timers" && state) {
      renderTimersFromState(state);
    }
  }
});
initFloatingTooltips();
initMechTitles();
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
  renderApartment(state.apartment || {}, mergedVallox, state.mode, state.connections?.co2);
  renderSettings(
    mergedVallox,
    state.apartment?.co2Auto || {},
    state.apartment?.fireplaceAuto || {}
  );
  renderGatewayInfo(
    state.connections.baosRest || {},
    state.connections.knxTunnel || {},
    mergedVallox,
    state.connections.shelly || {},
    state.server || {},
    state.connections.co2 || {}
  );
}, (updatedCo2Auto) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    co2Auto: updatedCo2Auto
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderApartment(nextApartment, state.connections?.vallox, state.mode);
  renderSettings(
    state.connections?.vallox || {},
    updatedCo2Auto,
    nextApartment.fireplaceAuto || {}
  );
}, (updatedFireplaceAuto) => {
  if (!state) return;
  const nextApartment = {
    ...(state.apartment || {}),
    fireplaceAuto: updatedFireplaceAuto
  };
  state = {
    ...state,
    apartment: nextApartment
  };
  renderSettings(
    state.connections?.vallox || {},
    nextApartment.co2Auto || {},
    updatedFireplaceAuto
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
  if (state && isTabVisible()) {
    renderScheduleChartFromState(state);
    renderTimersFromState(state);
  }
}, 60000);

function checkSseWatchdog() {
  if (!isTabVisible()) {
    return;
  }
  const closed = !esRef || esRef.readyState === EventSource.CLOSED;
  const stale = isSseActivityStale(lastSseActivityAtMs, sseStartedAtMs, Date.now(), SSE_WATCHDOG_STALE_MS);
  if (!closed && !stale) {
    return;
  }
  sseLost = true;
  updateConnectionBadges();
  startSse();
}

setInterval(checkSseWatchdog, SSE_WATCHDOG_CHECK_MS);

function stopSse({ notifyServer = true } = {}) {
  if (initialLoadTimer) {
    clearTimeout(initialLoadTimer);
    initialLoadTimer = null;
  }
  const prevCid = activeClientId;
  activeClientId = null;
  sseStartedAtMs = 0;
  if (esRef) {
    esRef.onopen = null;
    esRef.onerror = null;
    try {
      esRef.close();
    } catch {
      // ignore
    }
    esRef = null;
  }
  if (notifyServer && prevCid) {
    notifySseDisconnect(prevCid);
  }
}

function startSse() {
  if (!isTabVisible()) {
    stopSse();
    return;
  }
  stopSse({ notifyServer: true });
  const cid = generateClientId();
  activeClientId = cid;
  sseStartedAtMs = Date.now();
  esRef = connectSse({
    clientId: cid,
    onOpen() {
      if (activeClientId !== cid) return;
      lastSseActivityAtMs = Date.now();
      sseLost = false;
      if (state) {
        updateConnectionBadges();
      }
    },
    onError() {
      if (activeClientId !== cid) return;
      if (!isTabVisible()) {
        stopSse();
        return;
      }
      sseLost = true;
      updateConnectionBadges();
    },
    onPing() {
      if (activeClientId !== cid) return;
      lastSseActivityAtMs = Date.now();
      if (sseLost) {
        sseLost = false;
        if (state) updateConnectionBadges();
      }
    },
    onState(data) {
      if (activeClientId !== cid) return;
      lastSseActivityAtMs = Date.now();
      hasReceivedSseState = true;
      sseLost = false;
      renderState(data);
    },
    onRoomTempLog(data) {
      if (activeClientId !== cid) return;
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

function pauseForBackground() {
  setPageVisible(false);
  stopSse({ notifyServer: true });
}

async function refreshStateAfterWake() {
  if (!isTabVisible()) {
    pauseForBackground();
    return;
  }
  setPageVisible(true);
  invalidateScheduleChart();
  if (state) {
    renderScheduleChartFromState(state);
    renderTimersFromState(state);
  }
  const stale = lastSseActivityAtMs > 0 && (Date.now() - lastSseActivityAtMs > SSE_WAKE_STALE_MS);
  const needsReconnect = !esRef || esRef.readyState === EventSource.CLOSED || sseLost || stale;
  if (needsReconnect) {
    startSse();
  }
  if ((needsReconnect || !hasReceivedSseState) && !wakeFetchInFlight) {
    // Only fall back to a one-shot REST fetch if SSE was already lost or hasn't delivered quickly.
    if (sseLost || !hasReceivedSseState) {
      wakeFetchInFlight = true;
      const versionBeforeFetch = stateVersion;
      try {
        const data = await apiGet("/api/state?slim=1");
        if (!isTabVisible() || stateVersion !== versionBeforeFetch) {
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
}

document.addEventListener("visibilitychange", () => {
  if (isTabVisible()) {
    refreshStateAfterWake();
  } else {
    pauseForBackground();
  }
});

window.addEventListener("pagehide", () => {
  pauseForBackground();
});

window.addEventListener("pageshow", (e) => {
  if (e.persisted && isTabVisible()) {
    refreshStateAfterWake();
  }
});

window.addEventListener("online", () => {
  if (isTabVisible()) {
    refreshStateAfterWake();
  }
});

if (isTabVisible()) {
  setPageVisible(true);
  startSse();
  initialLoadTimer = setTimeout(loadInitial, 300);
} else {
  setPageVisible(false);
}
