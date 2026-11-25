import { $, ALL_DAYS, DAY_LABELS, escapeHtml } from "./ui.js";

const ROOM_COLORS = {
  vannituba: "#f59e0b",
  elutuba: "#38bdf8",
  magamistuba: "#10b981"
};
const FALLBACK_COLORS = ["#f59e0b", "#38bdf8", "#10b981", "#a78bfa"];
const JS_DAY_TO_KEY = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];

let selectedScheduleDay = JS_DAY_TO_KEY[new Date().getDay()];
const hiddenScheduleRooms = new Set();
let lastScheduleSig = null;
let scheduleSeriesCache = [];
let scheduleScaleCache = null;
let getStateRef = () => null;

function todayDayKey() {
  return JS_DAY_TO_KEY[new Date().getDay()];
}

function nowMinutes() {
  const d = new Date();
  return d.getHours() * 60 + d.getMinutes();
}

export function fmtMinutes(min) {
  const clamped = Math.max(0, Math.min(1440, Math.round(min)));
  if (clamped === 1440) return "24:00";
  const h = Math.floor(clamped / 60);
  const m = clamped % 60;
  return `${String(h).padStart(2, "0")}:${String(m).padStart(2, "0")}`;
}

function timerRunsOnDay(t, dayKey) {
  if (!Array.isArray(t.daysOfWeek) || t.daysOfWeek.length === 0) return true;
  return t.daysOfWeek.some((d) => String(d).toLowerCase() === dayKey);
}

function timerSortKey(t) {
  return (t.hour || 0) * 3600 + (t.minute || 0) * 60 + (typeof t.second === "number" ? t.second : 0);
}

export function buildRoomSchedule(room, allTimers, dayKey, isToday, curMin) {
  const roomTimers = (allTimers || []).filter((t) =>
    t.enabled === true &&
    t.roomId === room.id &&
    t.dpt === "9.001" &&
    typeof t.targetValue === "number" &&
    typeof t.hour === "number" &&
    typeof t.minute === "number"
  );

  if (!roomTimers.length) {
    const sp = typeof room.setpoint === "number" ? room.setpoint : null;
    const segs = sp != null
      ? [{ start: 0, end: 1440, temp: sp, label: "No active timers (constant)", isManual: false }]
      : [];
    return { room, timerCount: 0, scheduledSegments: segs, effectiveSegments: segs, transitions: [] };
  }

  const dayIdx = ALL_DAYS.indexOf(dayKey);
  let initialTemp = typeof room.setpoint === "number" ? room.setpoint : roomTimers[0].targetValue;
  let initialLabel = "Carry-over";
  for (let offset = 1; offset <= 7; offset++) {
    const prevKey = ALL_DAYS[(dayIdx - offset + 7) % 7];
    const prevTimers = roomTimers.filter((t) => timerRunsOnDay(t, prevKey));
    if (prevTimers.length) {
      prevTimers.sort((a, b) => timerSortKey(a) - timerSortKey(b));
      const lastPrev = prevTimers[prevTimers.length - 1];
      initialTemp = lastPrev.targetValue;
      initialLabel = `${lastPrev.description || "Timer"} (${DAY_LABELS[prevKey]} ${fmtMinutes(lastPrev.hour * 60 + lastPrev.minute)})`;
      break;
    }
  }

  const dayTimers = roomTimers
    .filter((t) => timerRunsOnDay(t, dayKey))
    .sort((a, b) => timerSortKey(a) - timerSortKey(b));

  const dedupEvents = [];
  for (const t of dayTimers) {
    const min = Math.max(0, Math.min(1439, t.hour * 60 + t.minute));
    const ev = { min, temp: t.targetValue, label: t.description || `Timer #${t.id}` };
    if (dedupEvents.length && dedupEvents[dedupEvents.length - 1].min === min) {
      dedupEvents[dedupEvents.length - 1] = ev;
    } else {
      dedupEvents.push(ev);
    }
  }

  const scheduled = [];
  let curStart = 0;
  let curTemp = initialTemp;
  let curLabel = initialLabel;
  for (const ev of dedupEvents) {
    if (ev.min > curStart) {
      scheduled.push({ start: curStart, end: ev.min, temp: curTemp, label: curLabel, isManual: false });
    }
    curStart = ev.min;
    curTemp = ev.temp;
    curLabel = `${ev.label} (${fmtMinutes(ev.min)})`;
  }
  if (curStart < 1440) {
    scheduled.push({ start: curStart, end: 1440, temp: curTemp, label: curLabel, isManual: false });
  }

  let effective = scheduled;
  if (isToday && typeof room.setpoint === "number") {
    const activeIdx = scheduled.findIndex((seg) => curMin >= seg.start && curMin < seg.end);
    if (activeIdx >= 0 && Math.abs(room.setpoint - scheduled[activeIdx].temp) >= 0.05) {
      const seg = scheduled[activeIdx];
      const nextSegs = [];
      for (let i = 0; i < scheduled.length; i++) {
        if (i !== activeIdx) {
          nextSegs.push(scheduled[i]);
        } else {
          if (curMin > seg.start) nextSegs.push({ ...seg, end: curMin });
          const untilText = seg.end < 1440 ? `Manual override until ${fmtMinutes(seg.end)}` : "Manual override";
          nextSegs.push({ start: curMin, end: seg.end, temp: room.setpoint, label: untilText, isManual: true });
        }
      }
      effective = nextSegs;
    }
  }

  return {
    room,
    timerCount: roomTimers.length,
    scheduledSegments: scheduled,
    effectiveSegments: effective,
    transitions: dedupEvents
  };
}

export function stepPathFromSegments(segments, xOf, yOf) {
  if (!segments.length) return "";
  let d = `M ${xOf(segments[0].start).toFixed(1)} ${yOf(segments[0].temp).toFixed(1)}`;
  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i];
    if (i > 0) d += ` L ${xOf(seg.start).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
    d += ` L ${xOf(seg.end).toFixed(1)} ${yOf(seg.temp).toFixed(1)}`;
  }
  return d;
}

export function areaPathFromSegments(segments, xOf, yOf, baseY) {
  if (!segments.length) return "";
  const line = stepPathFromSegments(segments, xOf, yOf);
  const lastEnd = xOf(segments[segments.length - 1].end).toFixed(1);
  const firstStart = xOf(segments[0].start).toFixed(1);
  return `${line} L ${lastEnd} ${baseY.toFixed(1)} L ${firstStart} ${baseY.toFixed(1)} Z`;
}

export function valueAtMinute(segments, min) {
  if (!segments.length) return null;
  for (const seg of segments) {
    if (min >= seg.start && min < seg.end) return seg;
  }
  return segments[segments.length - 1];
}

function renderScheduleDayPills() {
  const wrap = $("schedule-day-pills");
  if (!wrap) return;
  const today = todayDayKey();
  wrap.innerHTML = ALL_DAYS.map((d) => {
    const cls = [
      "schedule-day-btn",
      d === selectedScheduleDay ? "active" : "",
      d === today ? "is-today" : ""
    ].filter(Boolean).join(" ");
    return `<button type="button" class="${cls}" data-sched-day="${d}" title="${d === today ? DAY_LABELS[d] + " (Today)" : DAY_LABELS[d]}">${DAY_LABELS[d]}</button>`;
  }).join("");
  wrap.querySelectorAll("[data-sched-day]").forEach((btn) => {
    btn.addEventListener("click", () => {
      selectedScheduleDay = btn.dataset.schedDay;
      lastScheduleSig = null;
      const st = getStateRef();
      if (st) renderScheduleChart(st.rooms || [], st.timers || []);
    });
  });
}

export function renderScheduleChart(rooms, timers) {
  const svg = $("schedule-chart");
  const wrap = $("schedule-chart-wrap");
  const legendEl = $("schedule-legend");
  if (!svg || !wrap || !legendEl) return;

  const W = Math.max(320, Math.round(wrap.clientWidth || 820));
  const H = Math.max(200, Math.round(wrap.clientHeight || 260));
  const today = todayDayKey();
  const isToday = selectedScheduleDay === today;
  const curMin = nowMinutes();

  const sig = JSON.stringify({
    W,
    H,
    day: selectedScheduleDay,
    today,
    nowBucket: isToday ? curMin : -1,
    hidden: [...hiddenScheduleRooms].sort(),
    rooms: (rooms || []).map((r) => [r.id, r.name, r.setpoint]),
    timers: (timers || [])
      .filter((t) => t.dpt === "9.001")
      .map((t) => [t.id, t.enabled, t.roomId, t.targetValue, t.hour, t.minute, t.second, t.daysOfWeek, t.description])
  });
  if (sig === lastScheduleSig) return;
  lastScheduleSig = sig;
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);

  renderScheduleDayPills();

  const series = (rooms || []).map((room, idx) => {
    const color = ROOM_COLORS[room.id] || FALLBACK_COLORS[idx % FALLBACK_COLORS.length];
    const built = buildRoomSchedule(room, timers, selectedScheduleDay, isToday, curMin);
    return { ...built, color, hidden: hiddenScheduleRooms.has(room.id) };
  });
  scheduleSeriesCache = series;

  legendEl.innerHTML = "";
  for (const s of series) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "legend-chip" + (s.hidden ? " off" : "");
    const spText = typeof s.room.setpoint === "number" ? `${s.room.setpoint.toFixed(1)}°` : "—";
    const metaText = s.timerCount > 0 ? `${spText} · ${s.timerCount} timer${s.timerCount === 1 ? "" : "s"}` : `${spText} · constant`;
    btn.innerHTML = `
      <span class="legend-swatch" style="background:${s.color}"></span>
      <span>${escapeHtml(s.room.name)}</span>
      <span class="legend-meta mono">${escapeHtml(metaText)}</span>
    `;
    btn.addEventListener("click", () => {
      if (hiddenScheduleRooms.has(s.room.id)) hiddenScheduleRooms.delete(s.room.id);
      else hiddenScheduleRooms.add(s.room.id);
      lastScheduleSig = null;
      const st = getStateRef();
      renderScheduleChart(st?.rooms || [], st?.timers || []);
    });
    legendEl.appendChild(btn);
  }

  const visibleSeries = series.filter((s) => !s.hidden && s.effectiveSegments.length > 0);
  const padL = 40;
  const padR = 14;
  const padT = 20;
  const padB = 26;
  const plotW = W - padL - padR;
  const plotH = H - padT - padB;

  let minT = Infinity;
  let maxT = -Infinity;
  for (const s of visibleSeries) {
    for (const seg of [...s.scheduledSegments, ...s.effectiveSegments]) {
      if (seg.temp < minT) minT = seg.temp;
      if (seg.temp > maxT) maxT = seg.temp;
    }
  }
  if (!Number.isFinite(minT) || !Number.isFinite(maxT)) {
    minT = 18;
    maxT = 25;
  }
  const yMin = Math.max(10, Math.floor(minT - 1));
  const yMax = Math.min(35, Math.max(yMin + 2, Math.ceil(maxT + 1)));

  const xOf = (min) => padL + (min / 1440) * plotW;
  const yOf = (temp) => padT + ((yMax - temp) / (yMax - yMin)) * plotH;
  scheduleScaleCache = { W, H, padL, padR, padT, padB, plotW, plotH, yMin, yMax, xOf, yOf };

  const parts = ["<defs>"];
  for (const s of series) {
    parts.push(`
      <linearGradient id="grad-${escapeHtml(s.room.id)}" x1="0" y1="0" x2="0" y2="1">
        <stop offset="0%" stop-color="${s.color}" stop-opacity="0.16"/>
        <stop offset="100%" stop-color="${s.color}" stop-opacity="0.01"/>
      </linearGradient>
    `);
  }
  parts.push("</defs>");

  const yStep = (yMax - yMin) > 8 ? 2 : 1;
  for (let t = yMin; t <= yMax; t += yStep) {
    const y = yOf(t).toFixed(1);
    parts.push(`<line class="chart-grid" x1="${padL}" y1="${y}" x2="${W - padR}" y2="${y}"/>`);
    parts.push(`<text class="chart-axis-text" x="${padL - 8}" y="${(Number(y) + 4).toFixed(1)}" text-anchor="end">${t}°</text>`);
  }

  const hourStep = W < 460 ? 6 : 3;
  for (let h = 0; h <= 24; h += hourStep) {
    const x = xOf(h * 60).toFixed(1);
    parts.push(`<line class="chart-grid" x1="${x}" y1="${padT}" x2="${x}" y2="${padT + plotH}"/>`);
    const anchor = h === 0 ? "start" : (h === 24 ? "end" : "middle");
    parts.push(`<text class="chart-axis-text" x="${x}" y="${H - 7}" text-anchor="${anchor}">${String(h).padStart(2, "0")}:00</text>`);
  }

  if (!visibleSeries.length) {
    parts.push(`<text class="chart-axis-text" x="${W / 2}" y="${H / 2}" text-anchor="middle">No room setpoint data visible</text>`);
  } else {
    for (const s of visibleSeries) {
      parts.push(`<path d="${areaPathFromSegments(s.effectiveSegments, xOf, yOf, padT + plotH)}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);
      if (s.effectiveSegments !== s.scheduledSegments) {
        parts.push(`<path d="${stepPathFromSegments(s.scheduledSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
      }
      const dashAttr = s.timerCount === 0 ? ` stroke-dasharray="6 4"` : "";
      parts.push(`<path d="${stepPathFromSegments(s.effectiveSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.6" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);
      for (const ev of s.transitions) {
        parts.push(`<circle cx="${xOf(ev.min).toFixed(1)}" cy="${yOf(ev.temp).toFixed(1)}" r="3.6" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"/>`);
      }
    }
  }

  if (isToday) {
    const nowX = xOf(curMin).toFixed(1);
    parts.push(`<line class="chart-now-line" x1="${nowX}" y1="${padT}" x2="${nowX}" y2="${padT + plotH}"/>`);
    parts.push(`<text class="chart-now-tag" x="${nowX}" y="${padT - 5}" text-anchor="middle">NOW ${fmtMinutes(curMin)}</text>`);
    for (const s of visibleSeries) {
      const seg = valueAtMinute(s.effectiveSegments, curMin);
      if (seg) {
        parts.push(`<circle cx="${nowX}" cy="${yOf(seg.temp).toFixed(1)}" r="4.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="2"/>`);
      }
    }
  }

  parts.push(`<g id="chart-hover-layer" style="display:none"></g>`);
  svg.innerHTML = parts.join("");
}

export function initScheduleChart(getState) {
  getStateRef = getState;
  const wrap = $("schedule-chart-wrap");
  const svg = $("schedule-chart");
  const tt = $("schedule-tooltip");
  if (!wrap || !svg || !tt) return;

  function updateHover(clientX) {
    if (!scheduleScaleCache || !scheduleSeriesCache.length) return;
    const rect = svg.getBoundingClientRect();
    if (rect.width <= 0) return;
    const { W, padL, padT, plotW, plotH, xOf, yOf } = scheduleScaleCache;
    const svgX = ((clientX - rect.left) / rect.width) * W;
    const clampedX = Math.max(padL, Math.min(padL + plotW, svgX));
    let min = ((clampedX - padL) / plotW) * 1440;

    const visible = scheduleSeriesCache.filter((s) => !s.hidden && s.effectiveSegments.length > 0);
    let snapped = Math.round(min / 5) * 5;
    let bestSnapDist = 11;
    for (const s of visible) {
      for (const ev of s.transitions) {
        const d = Math.abs(ev.min - min);
        if (d < bestSnapDist) {
          bestSnapDist = d;
          snapped = ev.min;
        }
      }
    }
    min = Math.max(0, Math.min(1439, snapped));

    const hoverLayer = svg.querySelector("#chart-hover-layer");
    if (hoverLayer) {
      const hx = xOf(min).toFixed(1);
      const items = [`<line class="chart-crosshair" x1="${hx}" y1="${padT}" x2="${hx}" y2="${padT + plotH}"/>`];
      for (const s of visible) {
        const seg = valueAtMinute(s.effectiveSegments, min);
        if (seg) {
          items.push(`<circle cx="${hx}" cy="${yOf(seg.temp).toFixed(1)}" r="5" fill="${s.color}" stroke="#ffffff" stroke-width="2"/>`);
        }
      }
      hoverLayer.innerHTML = items.join("");
      hoverLayer.style.display = "";
    }

    const rowsHtml = visible.map((s) => {
      const seg = valueAtMinute(s.effectiveSegments, min);
      if (!seg) return "";
      return `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch" style="background:${s.color}"></span>${escapeHtml(s.room.name)}</span>
          <span class="st-val">${seg.temp.toFixed(1)} °C</span>
        </div>
        <div class="st-src">${escapeHtml(seg.label)}</div>
      `;
    }).join("");

    tt.innerHTML = `<div class="st-time">${DAY_LABELS[selectedScheduleDay]} · ${fmtMinutes(min)}</div>${rowsHtml}`;
    tt.classList.remove("hidden");

    const relX = clientX - rect.left;
    const ttW = tt.offsetWidth || 200;
    const placeLeft = relX > rect.width * 0.58;
    const leftPx = placeLeft ? Math.max(8, relX - ttW - 14) : Math.min(rect.width - ttW - 8, relX + 14);
    tt.style.left = `${Math.round(leftPx)}px`;
  }

  function clearHover() {
    const hoverLayer = svg.querySelector("#chart-hover-layer");
    if (hoverLayer) hoverLayer.style.display = "none";
    tt.classList.add("hidden");
  }

  wrap.addEventListener("pointermove", (e) => updateHover(e.clientX));
  wrap.addEventListener("pointerdown", (e) => updateHover(e.clientX));
  wrap.addEventListener("pointerleave", clearHover);

  if (typeof ResizeObserver !== "undefined") {
    new ResizeObserver(() => {
      const st = getStateRef();
      if (st) renderScheduleChart(st.rooms || [], st.timers || []);
    }).observe(wrap);
  }
}
