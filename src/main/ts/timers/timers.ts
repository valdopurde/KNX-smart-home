import { apiPost } from "../core/api.ts";
import { $, ALL_DAYS, buildRoomColorMap, DAY_LABELS, errorMessage, escapeHtml, toast } from "../core/dom.ts";
import { getZonedParts, resolveTimeZone } from "../core/time.ts";
import { refreshActiveTooltip } from "../core/tooltips.ts";
import {
  findNextTimerInGroup,
  groupTimersByRoom,
  TIMER_KINDS,
  type NextTimerInfo,
  type TimerRoomGroup
} from "./timer-kinds.ts";
import { initTimerModals, openDeleteTimerModal, openEditTimerModal } from "./timer-modal.ts";

const FINETUNE_CYCLE_START_MIN = 5 * 60 + 29;    // 05:29
const FINETUNE_EVENING_CAPTURE_MIN = 22 * 60 + 59; // 22:59

let lastTimersJson: string | null = null;

export function invalidateTimersView(): void {
  lastTimersJson = null;
}

function formatListNatural(items: readonly string[]): string {
  if (items.length === 0) return "";
  if (items.length === 1) return items[0];
  if (items.length === 2) return `${items[0]} and ${items[1]}`;
  return `${items.slice(0, -1).join(", ")}, and ${items[items.length - 1]}`;
}

export interface TimerSkewWarning {
  show: boolean;
  desktopText: string;
  mobileText: string;
}

/**
 * Evaluates whether editing BAOS room setpoint timers right now can skew today's Heating Finetune
 * 22:59 learning snapshot. Returns `{ show: false }` whenever Heating Finetune is disabled,
 * waiting for its first cycle, already excluded for today, or in the safe overnight window
 * (22:59–05:28).
 */
export function evaluateTimerEditSkewWarning(
  heatingFinetune: HeatingFinetuneState | null = null,
  rooms: readonly RoomState[] = [],
  baosTimers: readonly WeeklyTimer[] = [],
  now: Date = new Date(),
  timeZone?: unknown
): TimerSkewWarning {
  if (!heatingFinetune || heatingFinetune.enabled !== true) {
    return { show: false, desktopText: "", mobileText: "" };
  }
  if (heatingFinetune.waitingForCycle === true || !heatingFinetune.predictionDate) {
    return { show: false, desktopText: "", mobileText: "" };
  }
  if (heatingFinetune.excludeCurrentDay === true) {
    return { show: false, desktopText: "", mobileText: "" };
  }

  const safeNow = now instanceof Date && !Number.isNaN(now.getTime()) ? now : new Date();
  const tz = resolveTimeZone(timeZone);
  const parts = getZonedParts(safeNow, tz);
  const todayStr = `${parts.year}-${String(parts.month).padStart(2, "0")}-${String(parts.day).padStart(2, "0")}`;
  if (heatingFinetune.predictionDate !== todayStr) {
    return { show: false, desktopText: "", mobileText: "" };
  }

  const curMin = parts.hour * 60 + parts.minute;
  if (curMin < FINETUNE_CYCLE_START_MIN || curMin >= FINETUNE_EVENING_CAPTURE_MIN) {
    return { show: false, desktopText: "", mobileText: "" };
  }

  const roomList = Array.isArray(rooms) ? rooms : [];
  const timersList = Array.isArray(baosTimers) ? baosTimers : [];
  const elutubaRoom = roomList.find((r) => r && r.id === "elutuba");
  const elutubaName = elutubaRoom?.name || "Elutuba";

  const otherActiveRoomNames: string[] = [];
  for (const r of roomList) {
    if (!r || !r.id || r.id === "elutuba" || r.home === false) continue;
    const hasEnabledSetpointTimer = timersList.some(
      (t) => t && t.enabled === true && t.dpt === "9.001" && t.roomId === r.id
    );
    if (hasEnabledSetpointTimer) {
      otherActiveRoomNames.push(r.name || r.id);
    }
  }

  const affectedRooms = [elutubaName, ...otherActiveRoomNames];
  const roomsLabel = formatListNatural(affectedRooms);
  const controlPostCutoff = heatingFinetune.controlMode === true
    && heatingFinetune.controlCutoffTriggered === true;

  if (controlPostCutoff) {
    const execTime = heatingFinetune.controlCutoffExecutedTime
      || heatingFinetune.controlCutoffTime
      || heatingFinetune.predictedEndTime
      || "today's cutoff";
    const otherClause = otherActiveRoomNames.length > 0
      ? `already-elapsed ${formatListNatural(otherActiveRoomNames)} timers, `
      : "";
    return {
      show: true,
      desktopText: `Editing ${otherClause}${elutubaName} ramp steps before ${execTime}, or shortening ${elutubaName}'s cutoff earlier than ${execTime}, will skew today's 22:59 learning snapshot (extending ${elutubaName}'s cutoff later is safe). Safe window: 22:59–05:28, or press Exclude today in Settings.`,
      mobileText: `Past timers / ${elutubaName} edits before ${execTime} skew learning · Safe 22:59–05:28`
    };
  }

  return {
    show: true,
    desktopText: `Editing already-elapsed ${roomsLabel} timers for today before 22:59 will retroactively skew today's learning snapshot (future timers not yet fired are safe). Safe window: 22:59–05:28, or press Exclude today in Settings.`,
    mobileText: `Editing past ${roomsLabel} timers before 22:59 skews learning · Safe 22:59–05:28`
  };
}

function renderTimerSkewBanner(
  heatingFinetune: HeatingFinetuneState | null,
  rooms: readonly RoomState[],
  baosTimers: readonly WeeklyTimer[],
  now: Date,
  timeZone: string | null
): void {
  const banner = $("banner-timers-finetune-skew");
  if (!banner) return;
  const info = evaluateTimerEditSkewWarning(heatingFinetune, rooms, baosTimers, now, timeZone);
  banner.classList?.toggle("hidden", !info.show);
  if (!info.show) return;
  const desktopEl = $("banner-timers-finetune-desc");
  const mobileEl = $("banner-timers-finetune-desc-mobile");
  if (desktopEl) desktopEl.textContent = info.desktopText;
  if (mobileEl) mobileEl.textContent = info.mobileText;
}

function renderDayChips(days: readonly string[]): string {
  const set = new Set(days.map((d) => String(d).toLowerCase()));
  if (set.size === 7) return `<span class="day-chip on">Every day</span>`;
  if (set.size === 5 && ["mon", "tue", "wed", "thu", "fri"].every((d) => set.has(d))) {
    return `<span class="day-chip on">Weekdays</span>`;
  }
  if (set.size === 2 && set.has("sat") && set.has("sun")) {
    return `<span class="day-chip on">Weekends</span>`;
  }
  if (set.size === 0) return `<span class="day-chip">—</span>`;
  return `<div class="day-chips">${ALL_DAYS.filter((d) => set.has(d))
    .map((d) => `<span class="day-chip on">${DAY_LABELS[d]}</span>`)
    .join("")}</div>`;
}

function buildNowIndicatorRow(group: TimerRoomGroup, nextInfo: NextTimerInfo): HTMLTableRowElement {
  const nowRow = document.createElement("tr");
  nowRow.className = `timer-now-row ${group.colorClass}`;
  nowRow.dataset.roomKey = group.key;
  const nextLabel = nextInfo.nextDayLabel
    ? `Next ${nextInfo.nextDayLabel}`
    : "Next";
  const ariaLabel = `Current time ${nextInfo.nowFormatted}, next timer ${nextLabel.toLowerCase()} at ${nextInfo.nextTimeFormatted}`;
  nowRow.innerHTML = `
    <td colspan="7">
      <div class="timer-now-track" role="status" aria-label="${escapeHtml(ariaLabel)}">
        <span class="timer-now-badge">
          <span class="timer-now-dot" aria-hidden="true"></span>
          <span class="timer-now-time mono">${escapeHtml(nextInfo.nowFormatted)}</span>
          <span class="timer-now-sep" aria-hidden="true">·</span>
          <span class="timer-now-next">${escapeHtml(nextLabel)} <span class="timer-now-arrow" aria-hidden="true">↓</span></span>
        </span>
      </div>
    </td>
  `;
  return nowRow;
}

export function renderTimers(
  baosTimers: readonly WeeklyTimer[],
  coolingTimers: readonly WeeklyTimer[] = [],
  valloxTempTimers: readonly WeeklyTimer[] = [],
  rooms: readonly RoomState[] = [],
  timerTargets: readonly TimerTarget[] = [],
  now: Date = new Date(),
  timeZone?: unknown,
  heatingFinetune: HeatingFinetuneState | null = null
): void {
  const safeNow = now instanceof Date && !Number.isNaN(now.getTime()) ? now : new Date();
  const tz = resolveTimeZone(timeZone);
  renderTimerSkewBanner(heatingFinetune, rooms, baosTimers, safeNow, tz);

  const combined: WeeklyTimer[] = [
    ...(baosTimers || []).map((t) => ({ ...t, kind: "baos" as const })),
    ...(coolingTimers || []).map((t) => ({ ...t, kind: "cooling" as const })),
    ...(valloxTempTimers || []).map((t) => ({ ...t, kind: "valloxTemp" as const }))
  ];
  const roomColorMap = buildRoomColorMap(rooms, timerTargets);
  const nowParts = getZonedParts(safeNow, tz);
  const nowSig = `${tz || "local"}|${nowParts.year}-${nowParts.month}-${nowParts.day}-${nowParts.hour}:${nowParts.minute}`;

  const serialized = JSON.stringify({
    combined,
    roomOrder: [...roomColorMap.keys()],
    nowSig
  });
  if (serialized === lastTimersJson) return;
  lastTimersJson = serialized;

  const tbody = $("timers-table-body");
  if (!tbody) return;
  tbody.innerHTML = "";
  if (!combined.length) {
    tbody.innerHTML = `<tr><td colspan="7" class="text-muted">No timers configured yet. Click "+ Add Timer" to create one.</td></tr>`;
    return;
  }

  const groups = groupTimersByRoom(combined, roomColorMap);
  for (const group of groups) {
    const groupRow = document.createElement("tr");
    groupRow.className = `timer-group-row ${group.colorClass}`;
    groupRow.dataset.roomKey = group.key;
    const countLabel = group.timers.length === 1 ? "1 timer" : `${group.timers.length} timers`;
    groupRow.innerHTML = `
      <td colspan="7">
        <div class="timer-group-head">
          <span class="timer-room-dot" aria-hidden="true"></span>
          <span class="timer-group-name">${escapeHtml(group.displayName)}</span>
          <span class="timer-group-count">${countLabel}</span>
        </div>
      </td>
    `;
    tbody.appendChild(groupRow);

    const nextInfo = findNextTimerInGroup(group.timers, safeNow, tz);
    const nextIndexSet = new Set(nextInfo ? nextInfo.nextIndices : []);

    group.timers.forEach((t, idx) => {
      if (nextInfo && idx === nextInfo.insertBeforeIndex) {
        tbody.appendChild(buildNowIndicatorRow(group, nextInfo));
      }

      const kindCfg = (t.kind && TIMER_KINDS[t.kind]) || TIMER_KINDS.baos;
      const tr = document.createElement("tr");
      tr.className = `timer-row ${group.colorClass}`;
      tr.dataset.roomKey = group.key;
      if (idx === group.timers.length - 1) tr.classList.add("timer-row-group-end");
      if (!t.enabled) tr.classList.add("timer-row-disabled");
      if (nextInfo && idx === nextInfo.insertBeforeIndex - 1) tr.classList.add("timer-row-before-now");
      if (nextIndexSet.has(idx)) tr.classList.add("timer-row-next");

      const targetLabel = kindCfg.formatTargetLabel(t);
      const badgeHtml = kindCfg.badgeHtml(t);
      const timeText = t.timeFormatted || "—";
      let fullTimeTitle: string;
      if (kindCfg.isAppTimer) {
        fullTimeTitle = t.lastTriggerMessage
          ? `${timeText} · Last run: ${t.lastTriggerMessage}`
          : `${timeText} · App-triggered`;
      } else {
        fullTimeTitle = (t.timeFormatted && typeof t.second === "number")
          ? `${t.timeFormatted}:${String(t.second).padStart(2, "0")}`
          : timeText;
      }

      tr.innerHTML = `
        <td>
          <label class="switch" title="${t.enabled ? "Disable timer" : "Enable timer"}">
            <input type="checkbox" ${t.enabled ? "checked" : ""} aria-label="Toggle timer ${escapeHtml(t.description || t.id)}">
            <span class="switch-flag switch-flag-on" aria-hidden="true">ON</span>
            <span class="switch-flag switch-flag-off" aria-hidden="true">OFF</span>
            <span class="switch-handle" aria-hidden="true">
              <span class="switch-grip"></span>
              <span class="switch-grip"></span>
            </span>
          </label>
        </td>
        <td><strong>${escapeHtml(t.description || "Timer #" + t.id)}</strong></td>
        <td>${escapeHtml(targetLabel)}${badgeHtml}</td>
        <td class="mono"><strong>${escapeHtml(t.formattedValue || String(t.targetValue ?? "—"))}</strong></td>
        <td class="mono"><span class="time-hover" tabindex="0" data-tooltip="${escapeHtml(fullTimeTitle)}" aria-label="${escapeHtml(fullTimeTitle)}">${escapeHtml(timeText)}</span></td>
        <td>${renderDayChips(t.daysOfWeek || [])}</td>
        <td>
          <div class="ga-actions">
            <button type="button" class="small-btn" data-action="edit">Edit</button>
            <button type="button" class="small-btn btn-danger" data-action="delete">Delete</button>
          </div>
        </td>
      `;

      const toggle = tr.querySelector<HTMLInputElement>('input[type="checkbox"]');
      toggle?.addEventListener("change", async () => {
        const nextEnabled = toggle.checked;
        toggle.disabled = true;
        try {
          await apiPost(kindCfg.enabledEndpoint(t.id), { enabled: nextEnabled });
          toast(`Timer "${t.description || t.id}" ${nextEnabled ? "enabled" : "disabled"}`);
        } catch (e) {
          if (toggle.isConnected) toggle.checked = !nextEnabled;
          toast(errorMessage(e), "err");
        } finally {
          if (toggle.isConnected) toggle.disabled = false;
        }
      });

      tr.querySelector('[data-action="edit"]')?.addEventListener("click", () => openEditTimerModal(t));
      tr.querySelector('[data-action="delete"]')?.addEventListener("click", () => openDeleteTimerModal(t));
      tbody.appendChild(tr);
    });
  }
  refreshActiveTooltip();
}

export function renderTimersFromState(
  st: AppState | null | undefined,
  now: Date = new Date(),
  timeZone?: unknown
): void {
  if (!st) return;
  renderTimers(
    st.timers || [],
    st.coolingTimers || [],
    st.valloxTempTimers || [],
    st.rooms || [],
    st.timerTargets || [],
    now,
    timeZone !== undefined ? timeZone : st.server?.timeZone,
    st.apartment?.heatingFinetune || null
  );
}

export function initTimers(getState: () => AppState | null): void {
  initTimerModals(getState);
}
