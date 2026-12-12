export const TEMP_MIN = 18.0;
export const TEMP_MAX = 26.0;
export const ALL_DAYS = ["mon", "tue", "wed", "thu", "fri", "sat", "sun"];
export const DAY_LABELS = {
  mon: "Mon",
  tue: "Tue",
  wed: "Wed",
  thu: "Thu",
  fri: "Fri",
  sat: "Sat",
  sun: "Sun"
};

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

export const $ = (id) => document.getElementById(id);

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

export function initThemeAndTabs({ onTabChange } = {}) {
  tabChangeCallback = onTabChange || null;
  const savedTheme = readStorage("knx-theme", "dark");
  document.documentElement.setAttribute("data-theme", savedTheme);

  $("btn-theme").addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    writeStorage("knx-theme", next);
  });

  const initialActive = document.querySelector(".tab.active");
  if (initialActive?.dataset?.tab) {
    activeTabName = initialActive.dataset.tab;
  }

  document.querySelectorAll(".tab").forEach((btn) => {
    btn.addEventListener("click", () => {
      activateTab(btn.dataset.tab);
    });
  });
}

let activeTooltipUpdater = null;

export function refreshActiveTooltip() {
  activeTooltipUpdater?.();
}

const TOOLTIP_LONG_PRESS_MS = 350;
const TOOLTIP_FOCUS_SUPPRESS_MS = 400;
const INTERACTIVE_ACTION_SELECTOR = "button, a, input, select, textarea, label";

function closestTooltipEl(target) {
  const el = target?.nodeType === 3 ? target.parentElement : target;
  return el?.closest?.("[data-tooltip]") || null;
}

function isTouchTooltipTarget(el) {
  if (!el) return false;
  return !el.closest?.(INTERACTIVE_ACTION_SELECTOR);
}

export function initFloatingTooltips({ longPressMs = TOOLTIP_LONG_PRESS_MS } = {}) {
  const tooltipEl = document.createElement("div");
  tooltipEl.className = "floating-tooltip hidden";
  tooltipEl.setAttribute("role", "tooltip");
  document.body.appendChild(tooltipEl);

  let tooltipTarget = null;
  let activeTouch = null;
  let suppressFocusTarget = null;
  let suppressFocusUntil = 0;

  function clearActiveTouch() {
    if (activeTouch?.timerId != null) {
      clearTimeout(activeTouch.timerId);
    }
    activeTouch = null;
  }

  function showTooltip(target) {
    if (!target || !target.isConnected) {
      hideTooltip();
      return;
    }
    const text = target.getAttribute("data-tooltip");
    if (!text) {
      hideTooltip(target);
      return;
    }
    tooltipTarget = target;
    tooltipEl.textContent = text;
    tooltipEl.classList.remove("hidden");
    const rect = target.getBoundingClientRect();
    const ttRect = tooltipEl.getBoundingClientRect();
    const left = Math.max(8, Math.min(window.innerWidth - ttRect.width - 8, rect.left + rect.width / 2 - ttRect.width / 2));
    const top = rect.top > ttRect.height + 12 ? rect.top - ttRect.height - 8 : rect.bottom + 8;
    tooltipEl.style.left = `${Math.round(left)}px`;
    tooltipEl.style.top = `${Math.round(top)}px`;
  }

  function hideTooltip(target) {
    if (!target || target === tooltipTarget) {
      tooltipTarget = null;
      tooltipEl.classList.add("hidden");
    }
  }

  activeTooltipUpdater = () => {
    if (tooltipTarget) showTooltip(tooltipTarget);
  };

  document.addEventListener("pointerover", (e) => {
    if (e.pointerType === "touch") return;
    const el = closestTooltipEl(e.target);
    if (el) showTooltip(el);
  });
  document.addEventListener("pointerout", (e) => {
    if (e.pointerType === "touch") return;
    const el = closestTooltipEl(e.target);
    if (el && !el.contains(e.relatedTarget)) hideTooltip(el);
  });

  document.addEventListener("pointerdown", (e) => {
    if (e.pointerType !== "touch") return;
    const el = closestTooltipEl(e.target);
    if (!isTouchTooltipTarget(el)) {
      clearActiveTouch();
      if (tooltipTarget) hideTooltip();
      return;
    }
    // Cancel pending gesture on multi-touch (e.g. pinch-zoom)
    if (activeTouch && activeTouch.pointerId !== e.pointerId) {
      clearActiveTouch();
      return;
    }
    clearActiveTouch();
    const wasOpenAtStart = tooltipTarget === el;
    const gesture = {
      pointerId: e.pointerId,
      target: el,
      startX: e.clientX ?? 0,
      startY: e.clientY ?? 0,
      moved: false,
      wasOpenAtStart,
      openedByLongPress: false,
      timerId: null
    };
    if (!wasOpenAtStart) {
      gesture.timerId = setTimeout(() => {
        if (activeTouch !== gesture || gesture.moved || isRecentTouchScroll()) return;
        gesture.timerId = null;
        gesture.openedByLongPress = true;
        showTooltip(el);
      }, longPressMs);
    }
    activeTouch = gesture;
  }, { passive: true });

  document.addEventListener("pointermove", (e) => {
    if (e.pointerType !== "touch" || !activeTouch || e.pointerId !== activeTouch.pointerId) return;
    if (activeTouch.moved) return;
    const dx = (e.clientX ?? 0) - activeTouch.startX;
    const dy = (e.clientY ?? 0) - activeTouch.startY;
    if (Math.hypot(dx, dy) > TOUCH_DRAG_PX) {
      activeTouch.moved = true;
      if (activeTouch.timerId != null) {
        clearTimeout(activeTouch.timerId);
        activeTouch.timerId = null;
      }
    }
  }, { passive: true });

  document.addEventListener("pointerup", (e) => {
    if (e.pointerType !== "touch" || !activeTouch || e.pointerId !== activeTouch.pointerId) return;
    const gesture = activeTouch;
    clearActiveTouch();
    if (gesture.moved || isRecentTouchScroll()) return;
    if (gesture.openedByLongPress) {
      return;
    }
    if (gesture.wasOpenAtStart) {
      hideTooltip(gesture.target);
      suppressFocusTarget = gesture.target;
      suppressFocusUntil = Date.now() + TOOLTIP_FOCUS_SUPPRESS_MS;
      if (document.activeElement === gesture.target) {
        gesture.target.blur?.();
      }
    } else {
      showTooltip(gesture.target);
    }
  }, { passive: true });

  document.addEventListener("pointercancel", (e) => {
    if (e.pointerType !== "touch" || !activeTouch || e.pointerId !== activeTouch.pointerId) return;
    clearActiveTouch();
  }, { passive: true });

  document.addEventListener("contextmenu", (e) => {
    const el = closestTooltipEl(e.target);
    if (!isTouchTooltipTarget(el)) return;
    if (activeTouch?.target === el && !activeTouch.moved) {
      if (activeTouch.timerId != null) {
        clearTimeout(activeTouch.timerId);
        activeTouch.timerId = null;
      }
      activeTouch.openedByLongPress = true;
      showTooltip(el);
      e.preventDefault();
    } else if (tooltipTarget === el) {
      e.preventDefault();
    }
  });

  document.addEventListener("focusin", (e) => {
    const el = closestTooltipEl(e.target);
    if (!el) return;
    if (el === suppressFocusTarget && Date.now() < suppressFocusUntil) return;
    showTooltip(el);
  });
  document.addEventListener("focusout", (e) => {
    const el = closestTooltipEl(e.target);
    if (el) hideTooltip(el);
  });

  const onScroll = () => {
    clearActiveTouch();
    hideTooltip();
  };
  window.addEventListener("scroll", onScroll, { passive: true });
  document.addEventListener("scroll", onScroll, { passive: true, capture: true });
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") hideTooltip();
  });
}

const TOUCH_DRAG_PX = 10;
const SCROLL_CLICK_COOLDOWN_MS = 280;

let touchStartX = 0;
let touchStartY = 0;
let touchMoved = false;
let isTouchSession = false;
let lastTouchDragAt = 0;
let lastTouchScrollAt = 0;

export function isRecentTouchScroll(now = Date.now()) {
  return (now - lastTouchDragAt) < SCROLL_CLICK_COOLDOWN_MS
    || (now - lastTouchScrollAt) < SCROLL_CLICK_COOLDOWN_MS;
}

/**
 * Global touch-scroll guard: suppresses accidental click/toggle activation on any button,
 * switch, tab, or control during a touch drag or shortly after touch/momentum scrolling.
 * Desktop mouse interactions are unaffected.
 */
export function initTouchScrollGuard() {
  document.addEventListener("pointerdown", (e) => {
    if (e.pointerType === "mouse" || e.pointerType === "pen") {
      isTouchSession = false;
      touchMoved = false;
    }
  }, { passive: true, capture: true });

  document.addEventListener("touchstart", (e) => {
    isTouchSession = true;
    touchMoved = false;
    if (e.touches.length > 1) {
      touchMoved = true;
      lastTouchDragAt = Date.now();
      return;
    }
    const t = e.touches[0];
    if (t) {
      touchStartX = t.clientX;
      touchStartY = t.clientY;
    }
  }, { passive: true, capture: true });

  document.addEventListener("touchmove", (e) => {
    if (touchMoved) {
      lastTouchDragAt = Date.now();
      return;
    }
    const t = e.touches[0];
    if (!t) return;
    const dx = t.clientX - touchStartX;
    const dy = t.clientY - touchStartY;
    if (Math.hypot(dx, dy) > TOUCH_DRAG_PX) {
      touchMoved = true;
      lastTouchDragAt = Date.now();
    }
  }, { passive: true, capture: true });

  document.addEventListener("touchend", () => {
    if (touchMoved) {
      lastTouchDragAt = Date.now();
    }
    touchMoved = false;
  }, { passive: true, capture: true });

  document.addEventListener("touchcancel", () => {
    lastTouchDragAt = Date.now();
    touchMoved = false;
  }, { passive: true, capture: true });

  const onScroll = () => {
    if (isTouchSession) {
      lastTouchScrollAt = Date.now();
    }
  };
  window.addEventListener("scroll", onScroll, { passive: true });
  document.addEventListener("scroll", onScroll, { passive: true, capture: true });

  document.addEventListener("click", (e) => {
    if (!isTouchSession || e.detail === 0) return;
    if (touchMoved || isRecentTouchScroll()) {
      e.preventDefault();
      e.stopImmediatePropagation();
    }
  }, true);
}

export function normalizeUiHash(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed === "__UI_HASH__") return null;
  return trimmed;
}

export function shouldShowUiUpdate(clientHash, serverHash, dismissedHash = null) {
  const c = normalizeUiHash(clientHash);
  const s = normalizeUiHash(serverHash);
  if (!c || !s) return false;
  if (c === s) return false;
  return normalizeUiHash(dismissedHash) !== s;
}

export function collectReloadAssetUrls(origin, resourceUrls = []) {
  const urls = new Set(["/"]);
  for (const raw of resourceUrls) {
    if (typeof raw !== "string" || !raw) continue;
    try {
      const parsed = new URL(raw, origin);
      if (parsed.origin !== origin) continue;
      if (!parsed.pathname.startsWith("/css/") && !parsed.pathname.startsWith("/js/")) continue;
      urls.add(parsed.pathname);
      if (parsed.search) {
        urls.add(parsed.pathname + parsed.search);
      }
    } catch {
      // ignore malformed URLs
    }
  }
  return [...urls];
}

export function initUiUpdateModal({ onBeforeReload } = {}) {
  const modal = $("modal-ui-update");
  const reloadBtn = $("btn-reload-ui-update");

  let clientHash = normalizeUiHash(
    document.querySelector('meta[name="ui-version"]')?.getAttribute("content")
  );
  let reloading = false;

  function hide() {
    modal?.classList.add("hidden");
  }

  async function hardRefresh() {
    if (reloading) return;
    reloading = true;
    if (reloadBtn) {
      reloadBtn.disabled = true;
      reloadBtn.textContent = "Refreshing…";
    }

    try {
      onBeforeReload?.();
    } catch {
      // ignore
    }

    try {
      const resourceUrls = [];
      if (typeof performance !== "undefined" && typeof performance.getEntriesByType === "function") {
        for (const entry of performance.getEntriesByType("resource")) {
          if (entry?.name) resourceUrls.push(entry.name);
        }
      }
      document.querySelectorAll('link[rel="stylesheet"][href], script[src]').forEach((el) => {
        const ref = el.getAttribute("href") || el.getAttribute("src");
        if (ref) resourceUrls.push(ref);
      });
      const toReload = collectReloadAssetUrls(window.location.origin, resourceUrls);
      const revalidate = Promise.allSettled(
        toReload.map((u) => fetch(u, { cache: "reload", credentials: "same-origin" }))
      );
      await Promise.race([
        revalidate,
        new Promise((resolve) => setTimeout(resolve, 2500))
      ]);
    } catch {
      // Proceed to reload even if cache revalidation fails
    }

    window.location.reload();
  }

  reloadBtn?.addEventListener("click", hardRefresh);

  return {
    checkServerUiHash(rawServerHash) {
      const serverHash = normalizeUiHash(rawServerHash);
      if (!serverHash) return;
      if (!clientHash) {
        clientHash = serverHash;
        return;
      }
      if (clientHash === serverHash) {
        hide();
        return;
      }
      if (shouldShowUiUpdate(clientHash, serverHash, null)) {
        modal?.classList.remove("hidden");
      }
    }
  };
}
