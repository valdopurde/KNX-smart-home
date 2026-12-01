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

export function fmtTime(iso) {
  if (!iso) return "—";
  try {
    return new Date(iso).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", second: "2-digit" });
  } catch {
    return iso;
  }
}

export function fmtRelativeTime(iso) {
  if (!iso) return "—";
  const ts = new Date(iso).getTime();
  if (Number.isNaN(ts)) return "—";
  const diffSec = Math.max(0, Math.floor((Date.now() - ts) / 1000));
  if (diffSec === 0) return "now";
  if (diffSec < 60) return `${diffSec} sec ago`;
  const mins = Math.floor(diffSec / 60);
  if (mins < 60) return mins === 1 ? "1 min ago" : `${mins} mins ago`;
  const hrs = Math.floor(mins / 60);
  if (hrs < 24) return hrs === 1 ? "1 hr ago" : `${hrs} hrs ago`;
  const days = Math.floor(hrs / 24);
  return days === 1 ? "1 day ago" : `${days} days ago`;
}

export function initThemeAndTabs() {
  const savedTheme = localStorage.getItem("knx-theme") || "dark";
  document.documentElement.setAttribute("data-theme", savedTheme);

  $("btn-theme").addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    localStorage.setItem("knx-theme", next);
  });

  document.querySelectorAll(".tab").forEach((btn) => {
    btn.addEventListener("click", () => {
      document.querySelectorAll(".tab").forEach((b) => {
        b.classList.remove("active");
        b.setAttribute("aria-selected", "false");
      });
      document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      btn.setAttribute("aria-selected", "true");
      $("tab-" + btn.dataset.tab).classList.add("active");
    });
  });
}

let activeTooltipUpdater = null;

export function refreshActiveTooltip() {
  activeTooltipUpdater?.();
}

export function initFloatingTooltips() {
  const tooltipEl = document.createElement("div");
  tooltipEl.className = "floating-tooltip hidden";
  tooltipEl.setAttribute("role", "tooltip");
  document.body.appendChild(tooltipEl);

  let tooltipTarget = null;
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
    const el = e.target.closest?.("[data-tooltip]");
    if (el) showTooltip(el);
  });
  document.addEventListener("pointerout", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el && !el.contains(e.relatedTarget)) hideTooltip(el);
  });
  document.addEventListener("focusin", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el) showTooltip(el);
  });
  document.addEventListener("focusout", (e) => {
    const el = e.target.closest?.("[data-tooltip]");
    if (el) hideTooltip(el);
  });
  window.addEventListener("scroll", () => hideTooltip(), { passive: true });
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
