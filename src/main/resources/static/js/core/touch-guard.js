export const TOUCH_DRAG_PX = 10;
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
