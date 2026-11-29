import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, initTouchScrollGuard, setPill, toast } from "./ui.js";
import { initDashboard, refreshRelativeTimes, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, renderScheduleChart } from "./schedule-chart.js";
import { initSettings, renderSettings } from "./settings.js";
import { initTimers, renderTimers } from "./timers.js";
import {
  initBusMonitor,
  pushAppLog,
  pushTelegram,
  pushValloxEvent,
  renderBaosInfo,
  renderGaTable,
  setAppLogs,
  setTelegrams,
  setValloxEvents
} from "./bus-monitor.js";

let state = null;
let sseLost = false;
const getState = () => state;

function updateConnectionBadges() {
  const baos = state?.connections?.baosRest || {};
  const tunnel = state?.connections?.knxTunnel || {};
  const vallox = state?.connections?.vallox || {};
  const baosOk = !sseLost && Boolean(baos.connected);
  const knxOk = !sseLost && Boolean(tunnel.connected);
  const valloxOk = !sseLost && Boolean(vallox.connected);
  setPill($("badge-baos"), baosOk ? "pill-ok" : "pill-err", `<span class="dot"></span>BAOS REST`);
  setPill($("badge-knx"), knxOk ? "pill-ok" : "pill-err", `<span class="dot"></span>KNX Bus`);
  setPill($("badge-vallox"), valloxOk ? "pill-ok" : "pill-err", `<span class="dot"></span>Vallox`);
}

function renderState(nextState) {
  state = nextState;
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
  renderGaTable(nextState.groupAddresses || []);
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

loadInitial();
connectSse({
  onOpen() {
    sseLost = false;
    updateConnectionBadges();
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
