import { $, ALL_DAYS, DAY_LABELS, escapeHtml, isRecentTouchScroll } from "./ui.js";

const ROOM_COLORS = {
  vannituba: "#f59e0b",
  elutuba: "#a78bfa",
  magamistuba: "#10b981"
};
const VALLOX_TARGET_ID = "vallox-target";
const ACTUAL_TEMPS_ID = "actual-temps";
const VALLOX_TARGET_COLOR = "#ec4899";
const COOLING_COLOR = "#06b6d4";
const MAX_TEMP_LOG_GAP_SEC = 1200; // split curve if samples are > 20 min apart
const TEMP_LOG_RETENTION_MS = 7 * 24 * 3600 * 1000;
const FALLBACK_COLORS = ["#f59e0b", "#a78bfa", "#10b981", "#ec4899"];
const JS_DAY_TO_KEY = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];

let lastObservedTodayKey = JS_DAY_TO_KEY[new Date().getDay()];
let selectedScheduleDay = lastObservedTodayKey;
const hiddenScheduleRooms = new Set();
let lastScheduleSig = null;
let scheduleSeriesCache = [];
let scheduleCoolingCache = [];
let scheduleScaleCache = null;
let getStateRef = () => null;

function todayDayKey() {
  return JS_DAY_TO_KEY[new Date().getDay()];
}

export function resolveScheduleDay(selectedDay, lastTodayKey, currentTodayKey) {
  if (currentTodayKey !== lastTodayKey) {
    return { selectedDay: currentTodayKey, lastTodayKey: currentTodayKey, rolledOver: true };
  }
  return { selectedDay, lastTodayKey, rolledOver: false };
}

export function invalidateScheduleChart() {
  lastScheduleSig = null;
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

export function buildValloxTempSchedule(valloxInfo, valloxTempTimers, dayKey, isToday, curMin) {
  const currentTarget = typeof valloxInfo?.homeTargetTempC === "number"
    ? valloxInfo.homeTargetTempC
    : (typeof valloxInfo?.targetTempC === "number" ? valloxInfo.targetTempC : null);
  const pseudoRoom = {
    id: VALLOX_TARGET_ID,
    name: "Vallox Target",
    setpoint: currentTarget
  };
  const normalizedTimers = (valloxTempTimers || []).map((t) => ({
    ...t,
    roomId: VALLOX_TARGET_ID,
    dpt: "9.001",
    targetValue: typeof t.targetTempC === "number" ? t.targetTempC : t.targetValue
  }));
  return buildRoomSchedule(pseudoRoom, normalizedTimers, dayKey, isToday, curMin);
}

export function buildCoolingSchedule(coolingTimers, dayKey) {
  const active = (coolingTimers || []).filter((t) =>
    t.enabled === true &&
    typeof t.hour === "number" &&
    typeof t.minute === "number" &&
    typeof t.durationMinutes === "number" &&
    t.durationMinutes > 0
  );
  if (!active.length) return [];

  const windows = [];
  const dayIdx = ALL_DAYS.indexOf(dayKey);
  if (dayIdx >= 0) {
    const prevKey = ALL_DAYS[(dayIdx - 1 + 7) % 7];
    for (const t of active) {
      if (!timerRunsOnDay(t, prevKey)) continue;
      const startMin = t.hour * 60 + t.minute;
      const endMin = startMin + t.durationMinutes;
      if (endMin > 1440) {
        const carryEnd = Math.min(1440, endMin - 1440);
        windows.push({
          id: t.id,
          start: 0,
          end: carryEnd,
          durationMinutes: t.durationMinutes,
          label: t.description || `Cooling #${t.id}`,
          fullRangeLabel: `${DAY_LABELS[prevKey]} ${fmtMinutes(startMin)}–${fmtMinutes(carryEnd)}`,
          isCarryOver: true
        });
      }
    }
  }

  for (const t of active) {
    if (!timerRunsOnDay(t, dayKey)) continue;
    const startMin = Math.max(0, Math.min(1439, t.hour * 60 + t.minute));
    const rawEnd = startMin + t.durationMinutes;
    const endMin = Math.min(1440, rawEnd);
    const rangeEndLabel = rawEnd > 1440 ? `${fmtMinutes(rawEnd - 1440)} (+1d)` : fmtMinutes(endMin);
    windows.push({
      id: t.id,
      start: startMin,
      end: endMin,
      durationMinutes: t.durationMinutes,
      label: t.description || `Cooling #${t.id}`,
      fullRangeLabel: `${fmtMinutes(startMin)}–${rangeEndLabel}`,
      isCarryOver: false
    });
  }

  windows.sort((a, b) => a.start - b.start || a.end - b.end || (a.id || 0) - (b.id || 0));
  return windows;
}

export function coolingAtMinute(coolingWindows, min) {
  if (!Array.isArray(coolingWindows) || !coolingWindows.length) return [];
  return coolingWindows.filter((w) => min >= w.start && min < w.end);
}

export function buildRoomTempSeries(roomTempLog, roomId, dayKey, nowMs = Date.now()) {
  if (!Array.isArray(roomTempLog) || !roomTempLog.length) {
    return { roomId, points: [], runs: [] };
  }
  const targetDayIdx = JS_DAY_TO_KEY.indexOf(dayKey);
  if (targetDayIdx < 0) {
    return { roomId, points: [], runs: [] };
  }
  const nowDate = new Date(nowMs);
  const daysBack = (nowDate.getDay() - targetDayIdx + 7) % 7;
  const targetDate = new Date(nowDate.getFullYear(), nowDate.getMonth(), nowDate.getDate() - daysBack);
  const targetY = targetDate.getFullYear();
  const targetM = targetDate.getMonth();
  const targetD = targetDate.getDate();

  const cutoffSec = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 1000);
  const rawPoints = [];
  for (const entry of roomTempLog) {
    if (!entry || typeof entry.ts !== "number" || entry.ts < cutoffSec) continue;
    const val = entry[roomId];
    if (typeof val !== "number" || Number.isNaN(val)) continue;
    const d = new Date(entry.ts * 1000);
    if (d.getFullYear() !== targetY || d.getMonth() !== targetM || d.getDate() !== targetD) continue;
    const min = d.getHours() * 60 + d.getMinutes();
    rawPoints.push({ ts: entry.ts, min, temp: val });
  }
  rawPoints.sort((a, b) => a.min - b.min || a.ts - b.ts);

  const points = [];
  for (const pt of rawPoints) {
    if (points.length && points[points.length - 1].min === pt.min) {
      points[points.length - 1] = pt;
    } else {
      points.push(pt);
    }
  }

  const runs = [];
  for (const pt of points) {
    if (!runs.length) {
      runs.push([pt]);
      continue;
    }
    const curRun = runs[runs.length - 1];
    const prev = curRun[curRun.length - 1];
    if (Math.abs(pt.ts - prev.ts) > MAX_TEMP_LOG_GAP_SEC || pt.min - prev.min > 20) {
      runs.push([pt]);
    } else {
      curRun.push(pt);
    }
  }

  return { roomId, points, runs };
}

export function polylinePathFromPoints(points, xOf, yOf) {
  if (!Array.isArray(points) || points.length < 2) return "";
  let d = `M ${xOf(points[0].min).toFixed(1)} ${yOf(points[0].temp).toFixed(1)}`;
  for (let i = 1; i < points.length; i++) {
    d += ` L ${xOf(points[i].min).toFixed(1)} ${yOf(points[i].temp).toFixed(1)}`;
  }
  return d;
}

export function loggedTempAtMinute(points, min, maxDistMin = 9) {
  if (!Array.isArray(points) || !points.length) return null;
  let best = null;
  let bestDist = maxDistMin + 0.001;
  for (const pt of points) {
    const dist = Math.abs(pt.min - min);
    if (dist < bestDist) {
      bestDist = dist;
      best = pt;
    }
  }
  return best;
}

function rerenderFromState() {
  const st = getStateRef();
  if (!st) return;
  renderScheduleChart(
    st.rooms || [],
    st.timers || [],
    st.coolingTimers || [],
    st.valloxTempTimers || [],
    st.connections?.vallox || null,
    st.roomTempLog || []
  );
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
      rerenderFromState();
    });
  });
}

export function renderScheduleChart(
  rooms,
  timers,
  coolingTimers = [],
  valloxTempTimers = [],
  valloxInfo = null,
  roomTempLog = []
) {
  const svg = $("schedule-chart");
  const wrap = $("schedule-chart-wrap");
  const legendEl = $("schedule-legend");
  if (!svg || !wrap || !legendEl) return;

  const W = Math.max(320, Math.round(wrap.clientWidth || 820));
  const H = Math.max(200, Math.round(wrap.clientHeight || 260));
  const nowMs = Date.now();
  const today = todayDayKey();
  const dayState = resolveScheduleDay(selectedScheduleDay, lastObservedTodayKey, today);
  selectedScheduleDay = dayState.selectedDay;
  lastObservedTodayKey = dayState.lastTodayKey;
  const isToday = selectedScheduleDay === today;
  const curMin = nowMinutes();
  const cutoffBucket = Math.floor((nowMs - TEMP_LOG_RETENTION_MS) / 600000);

  const sig = JSON.stringify({
    W,
    H,
    day: selectedScheduleDay,
    today,
    nowBucket: isToday ? curMin : -1,
    cutoffBucket,
    hidden: [...hiddenScheduleRooms].sort(),
    rooms: (rooms || []).map((r) => [r.id, r.name, r.setpoint]),
    timers: (timers || [])
      .filter((t) => t.dpt === "9.001")
      .map((t) => [t.id, t.enabled, t.roomId, t.targetValue, t.hour, t.minute, t.second, t.daysOfWeek, t.description]),
    coolingTimers: (coolingTimers || [])
      .map((t) => [t.id, t.enabled, t.durationMinutes, t.hour, t.minute, t.daysOfWeek, t.description]),
    valloxTempTimers: (valloxTempTimers || [])
      .map((t) => [t.id, t.enabled, t.targetTempC, t.hour, t.minute, t.daysOfWeek, t.description]),
    valloxTarget: [valloxInfo?.homeTargetTempC ?? null, valloxInfo?.awayTargetTempC ?? null],
    tempLog: (roomTempLog || []).map((e) => [e.ts, e.vannituba, e.elutuba, e.magamistuba])
  });
  if (sig === lastScheduleSig) return;
  lastScheduleSig = sig;
  svg.setAttribute("viewBox", `0 0 ${W} ${H}`);

  renderScheduleDayPills();

  const actualHidden = hiddenScheduleRooms.has(ACTUAL_TEMPS_ID);
  const series = (rooms || []).map((room, idx) => {
    const color = ROOM_COLORS[room.id] || FALLBACK_COLORS[idx % FALLBACK_COLORS.length];
    const built = buildRoomSchedule(room, timers, selectedScheduleDay, isToday, curMin);
    const tempSeries = buildRoomTempSeries(roomTempLog, room.id, selectedScheduleDay, nowMs);
    return { ...built, tempSeries, color, hidden: hiddenScheduleRooms.has(room.id) };
  });

  const valloxBuilt = buildValloxTempSchedule(valloxInfo, valloxTempTimers, selectedScheduleDay, isToday, curMin);
  if (valloxBuilt.effectiveSegments.length > 0 || valloxBuilt.timerCount > 0) {
    series.push({
      ...valloxBuilt,
      tempSeries: { roomId: VALLOX_TARGET_ID, points: [], runs: [] },
      color: VALLOX_TARGET_COLOR,
      hidden: hiddenScheduleRooms.has(VALLOX_TARGET_ID)
    });
  }
  scheduleSeriesCache = series;

  const coolingWindows = buildCoolingSchedule(coolingTimers, selectedScheduleDay);
  const coolingHidden = hiddenScheduleRooms.has("cooling");
  const enabledCoolingCount = (coolingTimers || []).filter((t) => t.enabled === true).length;
  scheduleCoolingCache = coolingHidden ? [] : coolingWindows;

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
      rerenderFromState();
    });
    legendEl.appendChild(btn);
  }

  const totalDayTempPoints = series.reduce((sum, s) => sum + (s.tempSeries?.points?.length || 0), 0);
  if ((roomTempLog && roomTempLog.length > 0) || totalDayTempPoints > 0) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "legend-chip" + (actualHidden ? " off" : "");
    const daySamples = Math.max(0, ...series.map((s) => s.tempSeries?.points?.length || 0));
    const metaText = daySamples > 0 ? `${daySamples}×10m` : `none ${DAY_LABELS[selectedScheduleDay]}`;
    btn.innerHTML = `
      <span class="legend-dots"></span>
      <span>Actual (7d)</span>
      <span class="legend-meta mono">${escapeHtml(metaText)}</span>
    `;
    btn.addEventListener("click", () => {
      if (hiddenScheduleRooms.has(ACTUAL_TEMPS_ID)) hiddenScheduleRooms.delete(ACTUAL_TEMPS_ID);
      else hiddenScheduleRooms.add(ACTUAL_TEMPS_ID);
      lastScheduleSig = null;
      rerenderFromState();
    });
    legendEl.appendChild(btn);
  }

  if (enabledCoolingCount > 0) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "legend-chip" + (coolingHidden ? " off" : "");
    const dayCount = coolingWindows.length;
    const metaText = dayCount > 0
      ? `${dayCount} run${dayCount === 1 ? "" : "s"}`
      : `none ${DAY_LABELS[selectedScheduleDay]}`;
    btn.innerHTML = `
      <span class="legend-swatch" style="background:${COOLING_COLOR}"></span>
      <span>Cooling</span>
      <span class="legend-meta mono">${escapeHtml(metaText)}</span>
    `;
    btn.addEventListener("click", () => {
      if (hiddenScheduleRooms.has("cooling")) hiddenScheduleRooms.delete("cooling");
      else hiddenScheduleRooms.add("cooling");
      lastScheduleSig = null;
      rerenderFromState();
    });
    legendEl.appendChild(btn);
  }

  const visibleSeries = series.filter((s) =>
    !s.hidden && (s.effectiveSegments.length > 0 || (!actualHidden && (s.tempSeries?.points?.length || 0) > 0))
  );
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
    if (!actualHidden && s.tempSeries?.points) {
      for (const pt of s.tempSeries.points) {
        if (pt.temp < minT) minT = pt.temp;
        if (pt.temp > maxT) maxT = pt.temp;
      }
    }
  }
  if (!Number.isFinite(minT) || !Number.isFinite(maxT)) {
    minT = 18;
    maxT = 25;
  }
  const yMin = Math.max(4, Math.floor(minT - 1));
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

  const ySpan = yMax - yMin;
  const yStep = ySpan > 14 ? 4 : (ySpan > 8 ? 2 : 1);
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

  if (!coolingHidden && coolingWindows.length > 0) {
    for (const cw of coolingWindows) {
      const x1 = xOf(cw.start);
      const x2 = xOf(cw.end);
      const rectW = Math.max(4, x2 - x1);
      parts.push(`<rect x="${x1.toFixed(1)}" y="${padT}" width="${rectW.toFixed(1)}" height="${plotH}" fill="${COOLING_COLOR}" fill-opacity="0.16" rx="3"/>`);
      parts.push(`<rect x="${x1.toFixed(1)}" y="${padT}" width="${rectW.toFixed(1)}" height="4" fill="${COOLING_COLOR}" rx="2"/>`);
      parts.push(`<line x1="${x1.toFixed(1)}" y1="${padT}" x2="${x1.toFixed(1)}" y2="${padT + plotH}" stroke="${COOLING_COLOR}" stroke-width="1.2" stroke-dasharray="3 3" opacity="0.65"/>`);
    }
  }

  if (!visibleSeries.length && (!coolingWindows.length || coolingHidden)) {
    parts.push(`<text class="chart-axis-text" x="${W / 2}" y="${H / 2}" text-anchor="middle">No schedule data visible</text>`);
  } else {
    for (const s of visibleSeries) {
      if (s.effectiveSegments.length > 0) {
        parts.push(`<path d="${areaPathFromSegments(s.effectiveSegments, xOf, yOf, padT + plotH)}" fill="url(#grad-${escapeHtml(s.room.id)})"/>`);
        if (s.effectiveSegments !== s.scheduledSegments) {
          parts.push(`<path d="${stepPathFromSegments(s.scheduledSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="1.5" stroke-dasharray="4 4" opacity="0.45"/>`);
        }
        const dashAttr = s.timerCount === 0 ? ` stroke-dasharray="6 4"` : "";
        parts.push(`<path d="${stepPathFromSegments(s.effectiveSegments, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.5" stroke-linejoin="round" stroke-linecap="round"${dashAttr}/>`);
        for (const ev of s.transitions) {
          parts.push(`<circle cx="${xOf(ev.min).toFixed(1)}" cy="${yOf(ev.temp).toFixed(1)}" r="3.5" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.5"/>`);
        }
      }
      if (!actualHidden && s.tempSeries?.runs?.length) {
        for (const run of s.tempSeries.runs) {
          if (run.length === 1) {
            parts.push(`<circle cx="${xOf(run[0].min).toFixed(1)}" cy="${yOf(run[0].temp).toFixed(1)}" r="3" fill="${s.color}" stroke="var(--bg-elev)" stroke-width="1.2"/>`);
          } else {
            parts.push(`<path d="${polylinePathFromPoints(run, xOf, yOf)}" fill="none" stroke="${s.color}" stroke-width="2.2" stroke-dasharray="2 4.5" stroke-linecap="round" stroke-linejoin="round" opacity="0.95"/>`);
          }
        }
        const lastPt = s.tempSeries.points[s.tempSeries.points.length - 1];
        if (lastPt) {
          parts.push(`<circle cx="${xOf(lastPt.min).toFixed(1)}" cy="${yOf(lastPt.temp).toFixed(1)}" r="3.4" fill="var(--bg-elev)" stroke="${s.color}" stroke-width="2"/>`);
        }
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

    const actualHidden = hiddenScheduleRooms.has(ACTUAL_TEMPS_ID);
    const visible = scheduleSeriesCache.filter((s) =>
      !s.hidden && (s.effectiveSegments.length > 0 || (!actualHidden && (s.tempSeries?.points?.length || 0) > 0))
    );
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
    for (const cw of scheduleCoolingCache) {
      const d = Math.abs(cw.start - min);
      if (d < bestSnapDist) {
        bestSnapDist = d;
        snapped = cw.start;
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
        if (!actualHidden && s.tempSeries?.points?.length) {
          const logged = loggedTempAtMinute(s.tempSeries.points, min);
          if (logged) {
            items.push(`<circle cx="${xOf(logged.min).toFixed(1)}" cy="${yOf(logged.temp).toFixed(1)}" r="4.8" fill="var(--bg-elev)" stroke="${s.color}" stroke-width="2.4"/>`);
          }
        }
      }
      hoverLayer.innerHTML = items.join("");
      hoverLayer.style.display = "";
    }

    const rowsHtml = visible.map((s) => {
      const seg = valueAtMinute(s.effectiveSegments, min);
      const logged = !actualHidden && s.tempSeries?.points?.length
        ? loggedTempAtMinute(s.tempSeries.points, min)
        : null;
      if (!seg && !logged) return "";
      let valText;
      if (logged && seg) {
        valText = `${logged.temp.toFixed(1)}° · set ${seg.temp.toFixed(1)}°`;
      } else if (logged) {
        valText = `${logged.temp.toFixed(1)} °C (actual)`;
      } else {
        valText = `${seg.temp.toFixed(1)} °C`;
      }
      const srcParts = [];
      if (logged) srcParts.push(`Logged ${fmtMinutes(logged.min)}`);
      if (seg) srcParts.push(seg.label);
      return `
        <div class="st-row">
          <span class="st-room"><span class="legend-swatch" style="background:${s.color}"></span>${escapeHtml(s.room.name)}</span>
          <span class="st-val">${escapeHtml(valText)}</span>
        </div>
        <div class="st-src">${escapeHtml(srcParts.join(" · "))}</div>
      `;
    }).join("");

    const activeCooling = coolingAtMinute(scheduleCoolingCache, min);
    const coolingHtml = activeCooling.map((cw) => `
      <div class="st-row">
        <span class="st-room"><span class="legend-swatch" style="background:${COOLING_COLOR}"></span>Cooling</span>
        <span class="st-val">${cw.durationMinutes} min</span>
      </div>
      <div class="st-src">${escapeHtml(cw.label)} (${escapeHtml(cw.fullRangeLabel)})</div>
    `).join("");

    tt.innerHTML = `<div class="st-time">${DAY_LABELS[selectedScheduleDay]} · ${fmtMinutes(min)}</div>${rowsHtml}${coolingHtml}`;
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

  const CHART_TOUCH_THRESHOLD_PX = 10;
  let touchGesture = null; // { pointerId, startX, startY, mode: "pending" | "scrub" | "scroll" }

  wrap.addEventListener("pointerdown", (e) => {
    if (e.pointerType !== "touch") {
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
      updateHover(e.clientX);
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
      updateHover(e.clientX);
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
    if (e.pointerType === "touch" && !wrap.contains(e.target)) {
      clearHover();
    }
  }, { passive: true });

  window.addEventListener("scroll", () => {
    if (isRecentTouchScroll()) clearHover();
  }, { passive: true });

  if (typeof ResizeObserver !== "undefined") {
    new ResizeObserver(() => {
      rerenderFromState();
    }).observe(wrap);
  }
}
