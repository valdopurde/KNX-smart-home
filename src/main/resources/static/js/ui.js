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

export function getActiveTab() {
  return activeTabName;
}

export function initThemeAndTabs({ onTabChange } = {}) {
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
      const nextTab = btn.dataset.tab;
      document.querySelectorAll(".tab").forEach((b) => {
        b.classList.remove("active");
        b.setAttribute("aria-selected", "false");
      });
      document.querySelectorAll(".tab-panel").forEach((p) => p.classList.remove("active"));
      btn.classList.add("active");
      btn.setAttribute("aria-selected", "true");
      $("tab-" + nextTab).classList.add("active");
      if (nextTab !== activeTabName) {
        activeTabName = nextTab;
        onTabChange?.(nextTab);
      }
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

export function normalizeUiHash(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed === "__UI_HASH__") return null;
  return trimmed;
}

export function normalizeUiVersion(raw) {
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  return trimmed || null;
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
  const versionWrapEl = $("ui-update-version-wrap");
  const versionEl = $("ui-update-version");
  const reloadBtn = $("btn-reload-ui-update");
  const laterBtn = $("btn-later-ui-update");
  const closeBtn = $("btn-close-ui-update");

  let clientHash = normalizeUiHash(
    document.querySelector('meta[name="ui-version"]')?.getAttribute("content")
  );
  let latestServerHash = null;
  let dismissedHash = null;
  let reloading = false;

  function hide() {
    modal?.classList.add("hidden");
  }

  function dismiss() {
    if (reloading) return;
    dismissedHash = latestServerHash;
    hide();
  }

  async function hardRefresh() {
    if (reloading) return;
    reloading = true;
    if (reloadBtn) {
      reloadBtn.disabled = true;
      reloadBtn.textContent = "Refreshing…";
    }
    if (laterBtn) laterBtn.disabled = true;
    if (closeBtn) closeBtn.disabled = true;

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
  laterBtn?.addEventListener("click", dismiss);
  closeBtn?.addEventListener("click", dismiss);
  modal?.addEventListener("click", (e) => {
    if (e.target === modal) dismiss();
  });
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && modal && !modal.classList.contains("hidden")) {
      dismiss();
    }
  });

  return {
    checkServerUiHash(rawServerHash, rawServerVersion = null) {
      const serverHash = normalizeUiHash(rawServerHash);
      if (!serverHash) return;
      latestServerHash = serverHash;
      if (!clientHash) {
        clientHash = serverHash;
        return;
      }
      if (clientHash === serverHash) {
        hide();
        return;
      }
      if (shouldShowUiUpdate(clientHash, serverHash, dismissedHash)) {
        const serverVersion = normalizeUiVersion(rawServerVersion);
        if (versionWrapEl && versionEl) {
          if (serverVersion) {
            versionEl.textContent = serverVersion;
            versionWrapEl.classList.remove("hidden");
          } else {
            versionEl.textContent = "";
            versionWrapEl.classList.add("hidden");
          }
        }
        modal?.classList.remove("hidden");
      }
    }
  };
}
