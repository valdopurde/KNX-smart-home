export const TEMP_MIN = 18.0;
export const TEMP_MAX = 26.0;
export const ALL_DAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
export const JS_DAY_TO_KEY = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];
export const DAY_LABELS = {
  mon: "Mon",
  tue: "Tue",
  wed: "Wed",
  thu: "Thu",
  fri: "Fri",
  sat: "Sat",
  sun: "Sun"
};

export function isFiniteNum(value) {
  return typeof value === "number" && Number.isFinite(value);
}

export function clampPct(value) {
  return Math.max(0, Math.min(100, value));
}

export function timerRunsOnDay(timer, dayKey, { defaultAllDays = true } = {}) {
  if (!Array.isArray(timer?.daysOfWeek) || timer.daysOfWeek.length === 0) {
    return Boolean(defaultAllDays);
  }
  return timer.daysOfWeek.some((d) => String(d).toLowerCase() === dayKey);
}

export const ROOM_SLOT_COUNT = 6;

export const OTHER_ROOM_COLOR = {
  slot: null,
  color: "var(--room-other)",
  colorClass: "timer-room-other"
};

export function roomColorForSlot(index) {
  const slot = ((index % ROOM_SLOT_COUNT) + ROOM_SLOT_COUNT) % ROOM_SLOT_COUNT;
  return {
    slot,
    color: `var(--room-slot-${slot})`,
    colorClass: `timer-room-slot-${slot}`
  };
}

export function buildRoomColorMap(rooms = [], timerTargets = []) {
  const map = new Map();
  let nextIdx = 0;
  const register = (rawId) => {
    if (rawId == null) return;
    const id = String(rawId).trim().toLowerCase();
    if (!id || map.has(id)) return;
    map.set(id, roomColorForSlot(nextIdx++));
  };
  for (const r of rooms || []) register(r?.id ?? r?.roomId);
  for (const t of timerTargets || []) register(t?.roomId ?? t?.id);
  return map;
}

export function resolveRoomColor(roomId, roomColorMap, fallbackIdx = null) {
  const id = roomId != null ? String(roomId).trim().toLowerCase() : "";
  if (id && roomColorMap instanceof Map && roomColorMap.has(id)) {
    return roomColorMap.get(id);
  }
  if (typeof fallbackIdx === "number" && fallbackIdx >= 0) {
    return roomColorForSlot(fallbackIdx);
  }
  return OTHER_ROOM_COLOR;
}

export const $ = (id): any => document.getElementById(id);

export function escapeHtml(str) {
  if (str == null) return "";
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

export function toast(message, type = "ok") {
  const container = $("toast-container");
  const el = document.createElement("div");
  el.className = `toast toast-${type}`;
  el.textContent = message;
  container.appendChild(el);
  setTimeout(() => el.remove(), type === "err" ? 4500 : 2400);
}

export function setPill(el, cls, text, { withDot = false } = {}) {
  el.className = "pill " + cls;
  if (withDot) {
    el.textContent = "";
    const dot = document.createElement("span");
    dot.className = "dot";
    el.appendChild(dot);
    if (text) {
      el.appendChild(document.createTextNode(String(text)));
    }
  } else {
    el.textContent = text == null ? "" : String(text);
  }
}

export function fmtTemp(v) {
  return typeof v === "number" ? v.toFixed(1) : "—";
}

function readStorage(key, fallback) {
  try {
    return localStorage.getItem(key) || fallback;
  } catch {
    return fallback;
  }
}

function writeStorage(key, val) {
  try {
    localStorage.setItem(key, val);
  } catch {
    // Ignore storage quota / restricted webview errors
  }
}

let activeTabName = "dashboard";
let tabChangeCallback = null;

export function getActiveTab() {
  return activeTabName;
}

export function activateTab(nextTab) {
  if (!nextTab) return;
  const targetPanel = $("tab-" + nextTab);
  const targetBtn = document.querySelector(`.tab[data-tab="${nextTab}"]`);
  if (!targetPanel || !targetBtn) return;
  document.querySelectorAll(".tab").forEach((b) => {
    b.classList.remove("active");
    b.setAttribute("aria-selected", "false");
  });
  document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
  targetBtn.classList.add("active");
  targetBtn.setAttribute("aria-selected", "true");
  targetPanel.classList.add("active");
  if (nextTab !== activeTabName) {
    activeTabName = nextTab;
    tabChangeCallback?.(nextTab);
  }
}

export function initThemeAndTabs({ onTabChange }: any = {}) {
  tabChangeCallback = onTabChange || null;
  const savedTheme = readStorage("knx-theme", "dark");
  document.documentElement.setAttribute("data-theme", savedTheme);

  $("btn-theme").addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    writeStorage("knx-theme", next);
  });

  const initialActive: any = document.querySelector(".tab.active");
  if (initialActive?.dataset?.tab) {
    activeTabName = initialActive.dataset.tab;
  }

  document.querySelectorAll(".tab").forEach((btn: any) => {
    btn.addEventListener("click", () => {
      activateTab(btn.dataset.tab);
    });
  });
}
