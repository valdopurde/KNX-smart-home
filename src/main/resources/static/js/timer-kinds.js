import { escapeHtml } from "./ui.js";

export const COOLING_MIN_MINUTES = 1;
export const COOLING_MAX_MINUTES = 59;
export const COOLING_DEFAULT_MINUTES = 25;
export const COOLING_DP_KEY = "cooling";

export const VALLOX_TEMP_MIN = 5.0;
export const VALLOX_TEMP_MAX = 18.0;
export const VALLOX_TEMP_DEFAULT = 18.0;
export const VALLOX_TEMP_DP_KEY = "vallox-temp";
export const VALLOX_TEMP_MAX_TIMERS = 2;

export const TIMER_KINDS = {
  baos: {
    collectionEndpoint: "/api/timers",
    itemEndpoint: (id) => `/api/timers/${id}`,
    enabledEndpoint: (id) => `/api/timers/${id}/enabled`,
    editTitle: "Edit Weekly Timer",
    editSubtitle: "Weekly BAOS schedule",
    deleteLocation: "KNX IP BAOS 777",
    isAppTimer: false,
    formatTarget: (t) => (t.roomName ? `${t.roomName} · ${t.targetLabel}` : (t.targetLabel || "—")),
    badgeHtml: (t) => (t.targetGa ? ` <span class="mono" style="color:var(--text-muted)">(${escapeHtml(t.targetGa)})</span>` : "")
  },
  cooling: {
    collectionEndpoint: "/api/cooling-timers",
    itemEndpoint: (id) => `/api/cooling-timers/${id}`,
    enabledEndpoint: (id) => `/api/cooling-timers/${id}/enabled`,
    editTitle: "Edit Cooling Timer",
    editSubtitle: "App-managed Vallox schedule (knx-state.json)",
    deleteLocation: "the local app schedule (knx-state.json)",
    isAppTimer: true,
    formatTarget: (t) => `${t.roomName || "Korter"} · ${t.targetLabel || "Cooling"}`,
    badgeHtml: () => ` <span class="pill pill-cool" style="padding:1px 7px;font-size:0.7rem">App</span>`
  },
  valloxTemp: {
    collectionEndpoint: "/api/vallox-temp-timers",
    itemEndpoint: (id) => `/api/vallox-temp-timers/${id}`,
    enabledEndpoint: (id) => `/api/vallox-temp-timers/${id}/enabled`,
    editTitle: "Edit Vallox Target Temp Timer",
    editSubtitle: "App-managed Vallox schedule (knx-state.json)",
    deleteLocation: "the local app schedule (knx-state.json)",
    isAppTimer: true,
    formatTarget: (t) => `${t.roomName || "Korter"} · ${t.targetLabel || "Vallox Target Temp"}`,
    badgeHtml: () => ` <span class="pill pill-demo" style="padding:1px 7px;font-size:0.7rem">App</span>`
  }
};
