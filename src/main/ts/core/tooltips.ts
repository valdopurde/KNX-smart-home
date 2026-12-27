import { isRecentTouchScroll, TOUCH_DRAG_PX } from "./touch-guard.ts";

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

  function hideTooltip(target?) {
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
