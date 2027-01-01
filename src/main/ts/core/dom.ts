export const TEMP_MIN = 18.0;
export const TEMP_MAX = 26.0;
export const ALL_DAYS: readonly DayKey[] = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
export const JS_DAY_TO_KEY: readonly DayKey[] = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];
export const DAY_LABELS: Record<DayKey, string> = {
  mon: "Mon",
  tue: "Tue",
  wed: "Wed",
  thu: "Thu",
  fri: "Fri",
  sat: "Sat",
  sun: "Sun"
};

export function errorMessage(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

export function isFiniteNum(value: unknown): value is number {
  return typeof value === "number" && Number.isFinite(value);
}

export function clampPct(value: number): number {
  return Math.max(0, Math.min(100, value));
}

export function timerRunsOnDay(
  timer: { daysOfWeek?: string[] } | null | undefined,
  dayKey: string,
  { defaultAllDays = true }: { defaultAllDays?: boolean } = {}
): boolean {
  if (!Array.isArray(timer?.daysOfWeek) || timer.daysOfWeek.length === 0) {
    return Boolean(defaultAllDays);
  }
  return timer.daysOfWeek.some((d) => String(d).toLowerCase() === dayKey);
}

export const ROOM_SLOT_COUNT = 6;

export const OTHER_ROOM_COLOR: RoomColorInfo = {
  slot: null,
  color: "var(--room-other)",
  colorClass: "timer-room-other"
};

export function roomColorForSlot(index: number): RoomColorInfo {
  const slot = ((index % ROOM_SLOT_COUNT) + ROOM_SLOT_COUNT) % ROOM_SLOT_COUNT;
  return {
    slot,
    color: `var(--room-slot-${slot})`,
    colorClass: `timer-room-slot-${slot}`
  };
}

export function buildRoomColorMap(
  rooms: readonly { id?: string; roomId?: string }[] = [],
  timerTargets: readonly { roomId?: string; id?: string }[] = []
): Map<string, RoomColorInfo> {
  const map = new Map<string, RoomColorInfo>();
  let nextIdx = 0;
  const register = (rawId: unknown) => {
    if (rawId == null) return;
    const id = String(rawId).trim().toLowerCase();
    if (!id || map.has(id)) return;
    map.set(id, roomColorForSlot(nextIdx++));
  };
  for (const r of rooms || []) register(r?.id ?? r?.roomId);
  for (const t of timerTargets || []) register(t?.roomId ?? t?.id);
  return map;
}

export function resolveRoomColor(
  roomId: string | null | undefined,
  roomColorMap: Map<string, RoomColorInfo> | null | undefined,
  fallbackIdx: number | null = null
): RoomColorInfo {
  const id = roomId != null ? String(roomId).trim().toLowerCase() : "";
  if (id && roomColorMap instanceof Map && roomColorMap.has(id)) {
    return roomColorMap.get(id)!;
  }
  if (typeof fallbackIdx === "number" && fallbackIdx >= 0) {
    return roomColorForSlot(fallbackIdx);
  }
  return OTHER_ROOM_COLOR;
}

export const $ = <T extends HTMLElement = HTMLElement>(id: string): T | null =>
  document.getElementById(id) as T | null;

export function escapeHtml(str: unknown): string {
  if (str == null) return "";
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

export function toast(message: string, type: string = "ok"): void {
  const container = $("toast-container");
  if (!container) return;
  const el = document.createElement("div");
  el.className = `toast toast-${type}`;
  el.textContent = message;
  container.appendChild(el);
  setTimeout(() => el.remove(), type === "err" ? 4500 : 2400);
}

export function setPill(
  el: HTMLElement | null,
  cls: string,
  text: unknown,
  { withDot = false }: { withDot?: boolean } = {}
): void {
  if (!el) return;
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

export interface ConnectionStatuses {
  baosOk: boolean;
  knxOk: boolean;
  valloxOk: boolean;
  shellyOk: boolean;
}

function setConnBadge(el: HTMLElement | null, label: string, ok: boolean): void {
  if (!el) return;
  const okKey = ok ? "1" : "0";
  if (el.dataset.connOk === okKey) return;
  el.dataset.connOk = okKey;
  el.className = `pill ${ok ? "pill-ok" : "pill-err"} conn-pill-desktop`;
  const valEl = el.querySelector<HTMLElement>(".conn-val");
  if (valEl) {
    valEl.textContent = ok ? "OK" : "ERR";
    return;
  }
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

export function renderConnectionBadges({ baosOk, knxOk, valloxOk, shellyOk }: ConnectionStatuses): void {
  const allOk = baosOk && knxOk && valloxOk && shellyOk;
  setConnBadge($("badge-baos"), "BAOS", baosOk);
  setConnBadge($("badge-knx"), "KNX", knxOk);
  setConnBadge($("badge-vallox"), "VALLOX", valloxOk);
  if ($("badge-shelly")) {
    setConnBadge($("badge-shelly"), "SHELLY", shellyOk);
  }
  const summary = `BAOS: ${baosOk ? "OK" : "Offline"} · KNX: ${knxOk ? "OK" : "Offline"} · Vallox: ${valloxOk ? "OK" : "Offline"} · Shelly: ${shellyOk ? "OK" : "Offline"}`;
  const group = $("conn-status-group");
  if (group) {
    group.classList.toggle("conn-all-ok", allOk);
    if (allOk) {
      group.setAttribute("tabindex", "0");
      group.setAttribute("aria-label", summary);
    } else {
      group.removeAttribute("tabindex");
      group.removeAttribute("aria-label");
    }
  }
  const mobileBadge = $("badge-conn-mobile");
  if (mobileBadge) {
    if (mobileBadge.querySelector(".dot")) {
      mobileBadge.className = `pill ${allOk ? "pill-ok" : "pill-err"} conn-dot-mobile`;
    } else {
      setPill(mobileBadge, (allOk ? "pill-ok" : "pill-err") + " conn-dot-mobile", "", { withDot: true });
    }
    mobileBadge.title = summary;
    mobileBadge.setAttribute("aria-label", summary);
  }
}

export function fmtTemp(v: unknown): string {
  return typeof v === "number" ? v.toFixed(1) : "—";
}

function readStorage(key: string, fallback: string): string {
  try {
    return localStorage.getItem(key) || fallback;
  } catch {
    return fallback;
  }
}

function writeStorage(key: string, val: string): void {
  try {
    localStorage.setItem(key, val);
  } catch {
    // Ignore storage quota / restricted webview errors
  }
}

const THEME_COLORS: Record<string, string> = {
  dark: "#111312",
  light: "#e2e4df"
};

export function themeColorFor(theme: string): string {
  return theme === "light" ? THEME_COLORS.light : THEME_COLORS.dark;
}

export function applyTheme(theme: string): void {
  const normalized = theme === "light" ? "light" : "dark";
  document.documentElement.setAttribute("data-theme", normalized);
  const meta = document.querySelector<HTMLMetaElement>('meta[name="theme-color"]');
  if (meta) {
    meta.setAttribute("content", themeColorFor(normalized));
  }
}

export function readTabFromUrl(search: string = window.location.search): string | null {
  try {
    const raw = new URLSearchParams(search).get("tab");
    const trimmed = raw?.trim();
    return trimmed || null;
  } catch {
    return null;
  }
}

export function buildTabUrl(tabName: string, href: string = window.location.href): string {
  const url = new URL(href);
  if (!tabName || tabName === "dashboard") {
    url.searchParams.delete("tab");
  } else {
    url.searchParams.set("tab", tabName);
  }
  return url.pathname + url.search + url.hash;
}

let activeTabName = "dashboard";
let tabChangeCallback: ((tabName: string) => void) | null = null;

export function getActiveTab(): string {
  return activeTabName;
}

export function activateTab(
  nextTab: string | undefined,
  { historyMode = "push" }: { historyMode?: "push" | "replace" | "none" } = {}
): void {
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
  const changed = nextTab !== activeTabName;
  if (changed) {
    activeTabName = nextTab;
    tabChangeCallback?.(nextTab);
  }
  if (historyMode !== "none" && typeof window !== "undefined" && window.history) {
    try {
      const nextUrl = buildTabUrl(nextTab);
      const currentUrl = window.location.pathname + window.location.search + window.location.hash;
      if (historyMode === "replace") {
        window.history.replaceState({ tab: nextTab }, "", nextUrl);
      } else if (changed || nextUrl !== currentUrl) {
        window.history.pushState({ tab: nextTab }, "", nextUrl);
      }
    } catch {
      // Ignore History API errors in restricted environments
    }
  }
}

export function initThemeAndTabs({ onTabChange }: { onTabChange?: (tabName: string) => void } = {}): void {
  tabChangeCallback = onTabChange || null;
  const savedTheme = readStorage("knx-theme", "dark");
  applyTheme(savedTheme);

  $("btn-theme")?.addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    applyTheme(next);
    writeStorage("knx-theme", next);
  });

  const initialActive = document.querySelector<HTMLElement>(".tab.active");
  if (initialActive?.dataset?.tab) {
    activeTabName = initialActive.dataset.tab;
  }

  const urlTab = readTabFromUrl();
  if (urlTab && $("tab-" + urlTab) && document.querySelector(`.tab[data-tab="${urlTab}"]`)) {
    activateTab(urlTab, { historyMode: "replace" });
  } else {
    activateTab(activeTabName, { historyMode: "replace" });
  }

  window.addEventListener("popstate", () => {
    const targetTab = readTabFromUrl() || "dashboard";
    if ($("tab-" + targetTab) && document.querySelector(`.tab[data-tab="${targetTab}"]`)) {
      activateTab(targetTab, { historyMode: "none" });
    } else {
      activateTab("dashboard", { historyMode: "none" });
    }
  });

  document.querySelectorAll<HTMLElement>(".tab").forEach((btn) => {
    btn.addEventListener("click", () => {
      activateTab(btn.dataset.tab);
    });
  });
}
