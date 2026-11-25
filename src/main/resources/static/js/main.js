import { apiGet, apiPost, connectSse } from "./api.js";
import { $, initFloatingTooltips, initThemeAndTabs, setPill, toast } from "./ui.js";
import { initDashboard, refreshRelativeTimes, renderApartment, renderRooms } from "./dashboard.js";
import { initScheduleChart, renderScheduleChart } from "./schedule-chart.js";
import { initTimers, renderTimers } from "./timers.js";
import { initBusMonitor, pushTelegram, renderBaosInfo, renderGaTable, setTelegrams } from "./bus-monitor.js";

let state = null;
let sseLost = false;
const getState = () => state;

function updateConnectionBadges() {
  const baos = state?.connections?.baosRest || {};
  const tunnel = state?.connections?.knxTunnel || {};
  const baosOk = !sseLost && Boolean(baos.connected);
  const knxOk = !sseLost && Boolean(tunnel.connected);
  setPill($("badge-baos"), baosOk ? "pill-ok" : "pill-err", `<span class="dot"></span>BAOS REST`);
  setPill($("badge-knx"), knxOk ? "pill-ok" : "pill-err", `<span class="dot"></span>KNX Bus`);
}

function renderState(nextState) {
  state = nextState;
  const baos = nextState.connections?.baosRest || {};
  const tunnel = nextState.connections?.knxTunnel || {};

  $("badge-demo").classList.toggle("hidden", nextState.mode !== "demo");
  updateConnectionBadges();

  renderApartment(nextState.apartment || {});
  renderRooms(nextState.rooms || []);
  renderScheduleChart(nextState.rooms || [], nextState.timers || []);
  renderTimers(nextState.timers || []);
  renderGaTable(nextState.groupAddresses || []);
  renderBaosInfo(baos, tunnel);
}

async function loadInitial() {
  try {
    const data = await apiGet("/api/state");
    setTelegrams(data.telegrams || []);
    renderState(data);
  } catch (e) {
    toast("Failed to load initial state: " + e.message, "err");
  }
}

initThemeAndTabs();
initFloatingTooltips();
initDashboard(getState);
initScheduleChart(getState);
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
  if (state) renderScheduleChart(state.rooms || [], state.timers || []);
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
    renderState(data);
  },
  onTelegram(rec) {
    pushTelegram(rec);
  }
});
