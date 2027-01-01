import { DAY_LABELS, escapeHtml } from "../core/dom.ts";
import { isRecentTouchScroll } from "../core/touch-guard.ts";
import {
  booleanWindowAtMinute,
  cellBypassWindowAtMinute,
  fmtMinutes,
  loggedBucketAtMinute,
  loggedCellStateAtMinute,
  loggedCo2AtMinute,
  loggedFanPctAtMinute,
  loggedTempAtMinute,
  valueAtMinute,
  type BooleanLogWindow,
  type CellBypassPoint,
  type Co2Point,
  type FanPctPoint,
  type ValloxHeatingPoint
} from "./schedule-data.ts";
import {
  CO2_PPM_COLOR,
  FAN_PCT_COLOR,
  FINETUNE_COLOR,
  HEAT_RECOVERY_COLOR,
  type ScheduleScale,
  type ScheduleSeriesItem
} from "./schedule-svg.ts";

const CHART_TOUCH_THRESHOLD_PX = 10;

export interface ScheduleHoverContext {
  scale: ScheduleScale | null;
  selectedDay: DayKey;
  actualHidden: boolean;
  visible: ScheduleSeriesItem[];
  actualCoolingWindows: BooleanLogWindow[];
  cellPoints: CellBypassPoint[];
  valloxHeatingWindows: BooleanLogWindow[];
  valloxHeatingPoints: ValloxHeatingPoint[];
  fanPctPoints: FanPctPoint[];
  co2Points: Co2Point[];
}

export interface ScheduleHoverController {
  refreshHover: () => boolean;
  clearHover: () => void;
}

interface ChartTouchGesture {
  pointerId: number;
  startX: number;
  startY: number;
  mode: "pending" | "scroll" | "scrub";
}

function snapMinuteToFeatures(
  rawMin: number,
  visible: readonly ScheduleSeriesItem[],
  actualCoolingWindows: readonly BooleanLogWindow[],
  valloxHeatingWindows: readonly BooleanLogWindow[]
): number {
  let snapped = Math.round(rawMin / 5) * 5;
  let bestSnapDist = 11;
  for (const s of visible) {
    for (const ev of s.transitions) {
      const d = Math.abs(ev.min - rawMin);
      if (d < bestSnapDist) {
        bestSnapDist = d;
        snapped = ev.min;
      }
    }
    if (s.finetuneCutoff) {
      const d = Math.abs(s.finetuneCutoff.min - rawMin);
      if (d < bestSnapDist) {
        bestSnapDist = d;
        snapped = s.finetuneCutoff.min;
      }
    }
  }
  const snapWindowList = (windows: readonly BooleanLogWindow[]) => {
    for (const aw of windows) {
      const ds = Math.abs(aw.start - rawMin);
      if (ds < bestSnapDist) {
        bestSnapDist = ds;
        snapped = aw.start;
      }
      const de = Math.abs(aw.end - rawMin);
      if (de < bestSnapDist) {
        bestSnapDist = de;
        snapped = aw.end;
      }
    }
  };
  snapWindowList(actualCoolingWindows);
  snapWindowList(valloxHeatingWindows);
  return Math.max(0, Math.min(1439, snapped));
}

export function createScheduleHoverController({
  wrap,
  svg,
  tooltip,
  getContext
}: {
  wrap: HTMLElement;
  svg: Element;
  tooltip: HTMLElement;
  getContext: () => ScheduleHoverContext;
}): ScheduleHoverController {
  let lastHoverClientX: number | null = null;
  let lastRenderedMin: number | null = null;
  let lastLeftPx: number | null = null;
  let cachedRect: { left: number; width: number } | null = null;
  let cachedTooltipWidth = 0;
  let hoverRafId = 0;
  let pendingClientX: number | null = null;
  let touchGesture: ChartTouchGesture | null = null;
  const hasResizeObserver = typeof ResizeObserver === "function";

  function positionTooltip(clientX: number, rect: { left: number; width: number }): void {
    const relX = clientX - rect.left;
    const ttW = cachedTooltipWidth || (!hasResizeObserver ? tooltip.offsetWidth : 0) || 200;
    const placeLeft = relX > rect.width * 0.58;
    const leftPx = Math.round(
      placeLeft
        ? Math.max(8, relX - ttW - 14)
        : Math.max(8, Math.min(rect.width - ttW - 8, relX + 14))
    );
    if (leftPx !== lastLeftPx) {
      lastLeftPx = leftPx;
      tooltip.style.transform = `translate3d(${leftPx}px, 0, 0)`;
    }
  }

  if (hasResizeObserver) {
    new ResizeObserver((entries) => {
      const entry = entries[entries.length - 1];
      if (!entry) return;
      const boxWidth = entry.borderBoxSize?.[0]?.inlineSize;
      const nextWidth = typeof boxWidth === "number" && boxWidth > 0
        ? boxWidth
        : (entry.contentRect?.width || 0);
      if (nextWidth > 0 && Math.abs(nextWidth - cachedTooltipWidth) >= 1) {
        cachedTooltipWidth = nextWidth;
        if (lastHoverClientX !== null && cachedRect) {
          positionTooltip(lastHoverClientX, cachedRect);
        }
      }
    }).observe(tooltip);
  }

  function cancelPendingHover(): void {
    if (hoverRafId && typeof cancelAnimationFrame === "function") {
      cancelAnimationFrame(hoverRafId);
    }
    hoverRafId = 0;
    pendingClientX = null;
  }

  function clearHover(): void {
    cancelPendingHover();
    lastHoverClientX = null;
    lastRenderedMin = null;
    lastLeftPx = null;
    cachedRect = null;
    const hoverLayer = svg.querySelector<SVGElement>("#chart-hover-layer");
    if (hoverLayer) hoverLayer.style.display = "none";
    tooltip.classList.add("hidden");
  }

  function readSvgRect(): { left: number; width: number } | null {
    if (cachedRect && cachedRect.width > 0) {
      return cachedRect;
    }
    const rect = svg.getBoundingClientRect();
    if (rect.width <= 0) {
      cachedRect = null;
      return null;
    }
    cachedRect = { left: rect.left, width: rect.width };
    return cachedRect;
  }

  function updateHover(clientX: number, forceRebuild = false): void {
    const ctx = getContext();
    const {
      scale,
      selectedDay,
      actualHidden,
      visible,
      actualCoolingWindows,
      cellPoints,
      valloxHeatingWindows,
      valloxHeatingPoints,
      fanPctPoints,
      co2Points
    } = ctx;
    if (!scale) return;
    const rect = readSvgRect();
    if (!rect) return;

    if (
      !visible.length &&
      !actualCoolingWindows.length &&
      !cellPoints.length &&
      !valloxHeatingWindows.length &&
      !valloxHeatingPoints.length &&
      !fanPctPoints.length &&
      !co2Points.length
    ) {
      clearHover();
      return;
    }

    lastHoverClientX = clientX;
    const { W, padL, padT, plotW, plotH, xOf, yOf, yOfPct, yOfCo2 } = scale;
    const svgX = ((clientX - rect.left) / rect.width) * W;
    const clampedX = Math.max(padL, Math.min(padL + plotW, svgX));
    const rawMin = ((clampedX - padL) / plotW) * 1440;
    const min = snapMinuteToFeatures(rawMin, visible, actualCoolingWindows, valloxHeatingWindows);

    if (!forceRebuild && min === lastRenderedMin) {
      positionTooltip(clientX, rect);
      return;
    }
    lastRenderedMin = min;

    const hx = xOf(min).toFixed(1);
    const hoverItems = [`<line class="chart-crosshair" x1="${hx}" y1="${padT}" x2="${hx}" y2="${padT + plotH}"/>`];
    const rowParts: string[] = [];
    const finetuneParts: string[] = [];

    for (const s of visible) {
      const seg = valueAtMinute(s.effectiveSegments, min);
      const logged = !actualHidden && s.tempSeries?.points?.length
        ? loggedTempAtMinute(s.tempSeries.points, min)
        : null;
      const cutoff = s.finetuneCutoff || null;
      const isCutOff = Boolean(cutoff && min >= cutoff.min);

      if (seg) {
        const opacityAttr = isCutOff ? ` opacity="0.6"` : "";
        hoverItems.push(`<circle cx="${hx}" cy="${yOf(seg.temp).toFixed(1)}" r="5" fill="${s.color}" stroke="#ffffff" stroke-width="2"${opacityAttr}/>`);
      }
      if (logged) {
        hoverItems.push(`<circle cx="${xOf(logged.min).toFixed(1)}" cy="${yOf(logged.temp).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${s.color}" stroke-width="2.4"/>`);
      }

      if (seg || logged) {
        let valText: string;
        if (isCutOff && seg) {
          valText = logged ? `${logged.temp.toFixed(1)}° · Away` : "Away";
        } else if (logged && seg) {
          valText = `${logged.temp.toFixed(1)}° · set ${seg.temp.toFixed(1)}°`;
        } else if (logged) {
          valText = `${logged.temp.toFixed(1)} °C (actual)`;
        } else {
          valText = `${seg!.temp.toFixed(1)} °C`;
        }
        const srcParts: string[] = [];
        if (logged) srcParts.push(`Logged ${fmtMinutes(logged.min)}`);
        if (seg) {
          srcParts.push(isCutOff ? `BAOS ${seg.temp.toFixed(1)}° (cut off)` : seg.label);
        }
        rowParts.push(`
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch" style="background:${s.color}"></span>${escapeHtml(s.room.name)}</span>
          <span class="st-val">${escapeHtml(valText)}</span>
        </div>
        <div class="st-src">${escapeHtml(srcParts.join(" · "))}</div>
      `);
      }

      if (cutoff && min >= cutoff.min) {
        const statusVal = cutoff.triggered ? "Away" : "Scheduled";
        let desc: string;
        if (cutoff.isSkip) {
          desc = cutoff.triggered
            ? `Skipped heating at ${cutoff.timeLabel}`
            : `Skip heating at ${cutoff.timeLabel}`;
        } else {
          desc = `${s.room.name} → Away at ${cutoff.timeLabel}`;
          if (cutoff.triggered && cutoff.timeLabel !== cutoff.scheduledTimeLabel) {
            desc += ` (sched ${cutoff.scheduledTimeLabel})`;
          }
        }
        finetuneParts.push(`
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch" style="background:${FINETUNE_COLOR}"></span>Finetune Control</span>
          <span class="st-val">${escapeHtml(statusVal)}</span>
        </div>
        <div class="st-src">${escapeHtml(desc)}</div>
      `);
      }
    }

    const fanPt = loggedFanPctAtMinute(fanPctPoints, min);
    if (fanPt && yOfPct) {
      hoverItems.push(`<circle cx="${xOf(fanPt.min).toFixed(1)}" cy="${yOfPct(fanPt.pct).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${FAN_PCT_COLOR}" stroke-width="2.4"/>`);
    }
    const co2Pt = loggedCo2AtMinute(co2Points, min);
    if (co2Pt && yOfCo2) {
      hoverItems.push(`<circle cx="${xOf(co2Pt.min).toFixed(1)}" cy="${yOfCo2(co2Pt.ppm).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${CO2_PPM_COLOR}" stroke-width="2.4"/>`);
    }

    const hoverLayer = svg.querySelector<SVGElement>("#chart-hover-layer");
    if (hoverLayer) {
      hoverLayer.innerHTML = hoverItems.join("");
      hoverLayer.style.display = "";
    }

    const cellPt = loggedCellStateAtMinute(cellPoints, min);
    const activeBypass = cellBypassWindowAtMinute(actualCoolingWindows, min);
    let actualCoolingHtml = "";
    if (cellPt) {
      if (cellPt.bypass) {
        const rangeInfo = activeBypass ? ` · ${activeBypass.fullRangeLabel} (${activeBypass.durationMinutes} min)` : "";
        actualCoolingHtml = `
          <div class="st-row">
            <span class="st-room"><span class="legend-swatch-striped"></span>Cell (Actual)</span>
            <span class="st-val">Bypass (Cooling)</span>
          </div>
          <div class="st-src">Logged ${fmtMinutes(cellPt.min)}${escapeHtml(rangeInfo)}</div>
        `;
      } else {
        actualCoolingHtml = `
          <div class="st-row">
            <span class="st-room"><span class="legend-swatch" style="background:${HEAT_RECOVERY_COLOR}"></span>Cell (Actual)</span>
            <span class="st-val">Heat Recovery</span>
          </div>
          <div class="st-src">Logged ${fmtMinutes(cellPt.min)}</div>
        `;
      }
    }

    const heatingPt = loggedBucketAtMinute(valloxHeatingPoints, min);
    const activeHeating = booleanWindowAtMinute(valloxHeatingWindows, min);
    let valloxHeatingHtml = "";
    if (heatingPt && heatingPt.heating) {
      const rangeInfo = activeHeating ? ` · ${activeHeating.fullRangeLabel} (${activeHeating.durationMinutes} min)` : "";
      valloxHeatingHtml = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-striped-red"></span>Vallox Heating</span>
          <span class="st-val">Heating ON</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(heatingPt.min)}${escapeHtml(rangeInfo)}</div>
      `;
    }

    let fanPctHtml = "";
    if (fanPt) {
      fanPctHtml = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-fan"></span>Fan %</span>
          <span class="st-val">${Math.round(fanPt.pct)}%</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(fanPt.min)}</div>
      `;
    }

    let co2Html = "";
    if (co2Pt) {
      co2Html = `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch-co2"></span>CO₂</span>
          <span class="st-val">${Math.round(co2Pt.ppm)} ppm</span>
        </div>
        <div class="st-src">Logged ${fmtMinutes(co2Pt.min)}</div>
      `;
    }

    tooltip.innerHTML = `<div class="st-time">${DAY_LABELS[selectedDay]} · ${fmtMinutes(min)}</div>${rowParts.join("")}${finetuneParts.join("")}${fanPctHtml}${co2Html}${actualCoolingHtml}${valloxHeatingHtml}`;
    tooltip.classList.remove("hidden");
    positionTooltip(clientX, rect);
  }

  function scheduleHover(clientX: number): void {
    pendingClientX = clientX;
    if (typeof requestAnimationFrame !== "function") {
      const x = pendingClientX;
      pendingClientX = null;
      if (x !== null) updateHover(x);
      return;
    }
    if (hoverRafId) return;
    hoverRafId = requestAnimationFrame(() => {
      hoverRafId = 0;
      const x = pendingClientX;
      pendingClientX = null;
      if (x !== null) {
        updateHover(x);
      }
    });
  }

  wrap.addEventListener("pointerdown", (e) => {
    if (e.pointerType !== "touch") {
      cancelPendingHover();
      cachedRect = null;
      updateHover(e.clientX);
      return;
    }
    touchGesture = {
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      mode: "pending"
    };
  });

  wrap.addEventListener("pointermove", (e) => {
    if (e.pointerType !== "touch") {
      scheduleHover(e.clientX);
      return;
    }
    if (!touchGesture || touchGesture.pointerId !== e.pointerId) return;
    if (touchGesture.mode === "scroll") return;

    const dx = Math.abs(e.clientX - touchGesture.startX);
    const dy = Math.abs(e.clientY - touchGesture.startY);
    if (touchGesture.mode === "pending") {
      if (dy > CHART_TOUCH_THRESHOLD_PX && dy >= dx) {
        touchGesture.mode = "scroll";
        clearHover();
        return;
      }
      if (dx > CHART_TOUCH_THRESHOLD_PX && dx > dy * 1.2) {
        touchGesture.mode = "scrub";
      } else {
        return;
      }
    }
    if (touchGesture.mode === "scrub") {
      scheduleHover(e.clientX);
    }
  });

  wrap.addEventListener("pointerup", (e) => {
    if (e.pointerType !== "touch") return;
    if (!touchGesture || touchGesture.pointerId !== e.pointerId) return;
    const g = touchGesture;
    touchGesture = null;
    if (g.mode === "pending" && !isRecentTouchScroll()) {
      const dx = Math.abs(e.clientX - g.startX);
      const dy = Math.abs(e.clientY - g.startY);
      if (Math.hypot(dx, dy) <= CHART_TOUCH_THRESHOLD_PX) {
        cancelPendingHover();
        cachedRect = null;
        updateHover(e.clientX);
      }
    }
  });

  wrap.addEventListener("pointercancel", (e) => {
    if (touchGesture && touchGesture.pointerId === e.pointerId) {
      touchGesture = null;
    }
    clearHover();
  });

  wrap.addEventListener("pointerleave", (e) => {
    if (e.pointerType !== "touch") clearHover();
  });

  document.addEventListener("pointerdown", (e) => {
    if (e.pointerType === "touch" && !wrap.contains(e.target as Node | null)) {
      clearHover();
    }
  }, { passive: true });

  window.addEventListener("scroll", () => {
    cachedRect = null;
    if (isRecentTouchScroll()) clearHover();
  }, { passive: true });

  window.addEventListener("resize", () => {
    cachedRect = null;
  }, { passive: true });

  return {
    refreshHover() {
      cancelPendingHover();
      cachedRect = null;
      lastRenderedMin = null;
      lastLeftPx = null;
      if (lastHoverClientX !== null) {
        updateHover(lastHoverClientX, true);
        return true;
      }
      return false;
    },
    clearHover
  };
}
