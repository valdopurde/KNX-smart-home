import { apiDelete, apiPost, apiPut } from "./api.js";
import { $, ALL_DAYS, DAY_LABELS, escapeHtml, TEMP_MAX, TEMP_MIN, toast } from "./ui.js";

const COOLING_MIN_MINUTES = 1;
const COOLING_MAX_MINUTES = 59;
const COOLING_DEFAULT_MINUTES = 25;
const COOLING_DP_KEY = "cooling";

const COOLING_DATAPOINT = {
  kind: "cooling",
  dpId: COOLING_DP_KEY,
  label: "Cooling",
  dpt: "cooling-min",
  minMinutes: COOLING_MIN_MINUTES,
  maxMinutes: COOLING_MAX_MINUTES
};

const DEFAULT_TIMER_TARGETS = [
  { roomId: "vannituba", name: "Vannituba", englishName: "Bathroom", datapoints: [{ dpId: 5, ga: "5/1/7", label: "Temperature Setpoint", dpt: "9.001" }] },
  { roomId: "elutuba", name: "Elutuba", englishName: "Living Room", datapoints: [{ dpId: 8, ga: "5/2/2", label: "Temperature Setpoint", dpt: "9.001" }] },
  { roomId: "magamistuba", name: "Magamistuba", englishName: "Bedroom", datapoints: [{ dpId: 11, ga: "5/3/2", label: "Temperature Setpoint", dpt: "9.001" }] },
  {
    roomId: "apartment",
    name: "Korter",
    englishName: "Apartment",
    datapoints: [
      { dpId: 1, ga: "5/0/2", label: "All Rooms (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" },
      { dpId: 19, ga: "5/0/3", label: "Ventilatsioon (Away / Home)", dpt: "1.xxx", trueLabel: "Home", falseLabel: "Away" }
    ]
  }
];

let getStateRef = () => null;
let lastTimersJson = null;
let pendingDeleteTimer = null;
let editingTimerId = null;
let editingTimerKind = null; // "baos" | "cooling" | null
let addTimerRoomId = "vannituba";
let addTimerBoolValue = true;

function getDatapointKey(dp) {
  return dp && dp.kind === "cooling" ? COOLING_DP_KEY : String(dp?.dpId ?? "");
}

function getTimerTargets() {
  const state = getStateRef();
  const base = (state && Array.isArray(state.timerTargets) && state.timerTargets.length)
    ? state.timerTargets
    : DEFAULT_TIMER_TARGETS;
  return base.map((t) => {
    if (t.roomId !== "apartment") return t;
    const dps = Array.isArray(t.datapoints) ? t.datapoints : [];
    if (dps.some((d) => d.kind === "cooling")) return t;
    return { ...t, datapoints: [...dps, COOLING_DATAPOINT] };
  });
}

function getAvailableDatapoints(target) {
  const dps = target?.datapoints || [];
  if (editingTimerKind === "cooling") {
    return dps.filter((d) => d.kind === "cooling");
  }
  if (editingTimerKind === "baos") {
    return dps.filter((d) => d.kind !== "cooling");
  }
  return dps;
}

function renderDayChips(days) {
  const set = new Set(days.map((d) => String(d).toLowerCase()));
  if (set.size === 7) {
    return `<span class="day-chip on">Every day</span>`;
  }
  if (set.size === 5 && ["mon", "tue", "wed", "thu", "fri"].every((d) => set.has(d))) {
    return `<span class="day-chip on">Weekdays</span>`;
  }
  if (set.size === 2 && set.has("sat") && set.has("sun")) {
    return `<span class="day-chip on">Weekends</span>`;
  }
  if (set.size === 0) {
    return `<span class="day-chip">—</span>`;
  }
  return `<div class="day-chips">${ALL_DAYS.filter((d) => set.has(d))
    .map((d) => `<span class="day-chip on">${DAY_LABELS[d]}</span>`)
    .join("")}</div>`;
}

function getSelectedTimerTarget() {
  const targets = getTimerTargets();
  return targets.find((t) => t.roomId === addTimerRoomId) || targets[0];
}

function getSelectedTimerDatapoint() {
  const target = getSelectedTimerTarget();
  const dps = getAvailableDatapoints(target);
  if (dps.length <= 1) {
    return dps[0] || null;
  }
  const selVal = $("timer-dp-select").value;
  return dps.find((d) => getDatapointKey(d) === selVal) || dps[0];
}

function setAddTimerBoolValue(val) {
  addTimerBoolValue = val;
  $("btn-timer-bool-true").className = "seg-btn" + (val ? " active-home" : "");
  $("btn-timer-bool-false").className = "seg-btn" + (!val ? " active-away" : "");
}

function updateAddTimerValueUI(presetValue = undefined) {
  const dp = getSelectedTimerDatapoint();
  if (!dp) return;
  const tempWrap = $("timer-val-temp-wrap");
  const durWrap = $("timer-val-duration-wrap");
  const boolWrap = $("timer-val-bool-wrap");
  const valLabel = $("timer-val-label");

  if (dp.kind === "cooling") {
    tempWrap.classList.add("hidden");
    boolWrap.classList.add("hidden");
    durWrap.classList.remove("hidden");
    if (valLabel) {
      valLabel.textContent = "Duration (1–59 min)";
      valLabel.setAttribute("for", "timer-dur-val");
    }
    const rawMin = presetValue === undefined ? COOLING_DEFAULT_MINUTES : Math.round(Number(presetValue));
    const clamped = Number.isNaN(rawMin)
      ? COOLING_DEFAULT_MINUTES
      : Math.min(COOLING_MAX_MINUTES, Math.max(COOLING_MIN_MINUTES, rawMin));
    $("timer-dur-val").value = String(clamped);
  } else if (dp.dpt === "9.001") {
    tempWrap.classList.remove("hidden");
    durWrap.classList.add("hidden");
    boolWrap.classList.add("hidden");
    if (valLabel) {
      valLabel.textContent = "Target Value";
      valLabel.setAttribute("for", "timer-temp-val");
    }
    let rawVal = typeof presetValue === "number" ? presetValue : Number(presetValue);
    if (presetValue === undefined || Number.isNaN(rawVal)) {
      const state = getStateRef();
      const room = (state?.rooms || []).find((r) => r.id === addTimerRoomId);
      rawVal = typeof room?.setpoint === "number" ? room.setpoint : 21.5;
    }
    const clamped = Math.min(TEMP_MAX, Math.max(TEMP_MIN, rawVal));
    $("timer-temp-val").value = clamped.toFixed(1);
  } else {
    tempWrap.classList.add("hidden");
    durWrap.classList.add("hidden");
    boolWrap.classList.remove("hidden");
    if (valLabel) {
      valLabel.textContent = "Target Value";
      valLabel.removeAttribute("for");
    }
    $("btn-timer-bool-true").textContent = dp.trueLabel || "Home";
    $("btn-timer-bool-false").textContent = dp.falseLabel || "Away";
    const boolVal = presetValue === undefined ? true : Boolean(presetValue);
    setAddTimerBoolValue(boolVal);
  }
}

function updateAddTimerDatapointUI(presetDpKey = null, presetValue = undefined) {
  const target = getSelectedTimerTarget();
  const dps = getAvailableDatapoints(target);
  const staticEl = $("timer-dp-static");
  const selectEl = $("timer-dp-select");

  if (dps.length === 1) {
    const dp = dps[0];
    if (dp.kind === "cooling") {
      staticEl.innerHTML = `<span>${escapeHtml(dp.label)} (Vallox · App Timer)</span><span class="mono" style="color:var(--cool);font-size:0.78rem">A_CYC_EXTRA_TIMER</span>`;
    } else {
      staticEl.innerHTML = `<span>${escapeHtml(dp.label)}</span><span class="mono" style="color:var(--text-muted);font-size:0.78rem">DP ${dp.dpId} · ${escapeHtml(dp.ga)}</span>`;
    }
    staticEl.classList.remove("hidden");
    selectEl.classList.add("hidden");
  } else {
    staticEl.classList.add("hidden");
    selectEl.classList.remove("hidden");
    selectEl.innerHTML = dps
      .map((dp) => {
        const key = escapeHtml(getDatapointKey(dp));
        const text = dp.kind === "cooling"
          ? `${escapeHtml(dp.label)} (Vallox · App Timer)`
          : `${escapeHtml(dp.label)} (DP ${dp.dpId} · ${escapeHtml(dp.ga)})`;
        return `<option value="${key}">${text}</option>`;
      })
      .join("");
    if (presetDpKey != null && dps.some((dp) => getDatapointKey(dp) === String(presetDpKey))) {
      selectEl.value = String(presetDpKey);
    }
  }

  updateAddTimerValueUI(presetValue);
}

function renderAddTimerRoomPills() {
  let targets = getTimerTargets();
  if (editingTimerKind === "cooling") {
    targets = targets.filter((t) => t.roomId === "apartment");
  }
  const wrap = $("timer-room-pills");
  wrap.innerHTML = "";
  for (const t of targets) {
    const btn = document.createElement("button");
    btn.type = "button";
    btn.className = "room-pill" + (t.roomId === addTimerRoomId ? " active" : "");
    btn.textContent = t.name;
    btn.addEventListener("click", () => {
      addTimerRoomId = t.roomId;
      renderAddTimerRoomPills();
      updateAddTimerDatapointUI();
    });
    wrap.appendChild(btn);
  }
}

function setSelectedDays(days) {
  const set = new Set(days);
  $("timer-days-grid").querySelectorAll(".day-pill").forEach((btn) => {
    btn.classList.toggle("active", set.has(btn.dataset.day));
  });
}

function getSelectedDays() {
  const days = [];
  $("timer-days-grid").querySelectorAll(".day-pill.active").forEach((btn) => {
    days.push(btn.dataset.day);
  });
  return days;
}

function openAddTimerModal(preferredRoomId) {
  const targets = getTimerTargets();
  editingTimerId = null;
  editingTimerKind = null;
  addTimerRoomId = targets.some((t) => t.roomId === preferredRoomId)
    ? preferredRoomId
    : targets[0].roomId;

  $("add-timer-title").textContent = "Add Weekly Timer";
  $("add-timer-subtitle").textContent = "Created active · Starts immediately";
  $("btn-submit-add-timer").textContent = "Create Timer";
  $("timer-name").value = "";
  $("timer-time").value = "07:00";
  setSelectedDays(ALL_DAYS);
  renderAddTimerRoomPills();
  updateAddTimerDatapointUI();
  $("modal-add-timer").classList.remove("hidden");
  setTimeout(() => $("timer-name").focus(), 20);
}

function openEditTimerModal(timer) {
  const isCooling = timer.kind === "cooling";
  const targets = getTimerTargets();
  editingTimerId = timer.id;
  editingTimerKind = isCooling ? "cooling" : "baos";

  if (isCooling) {
    addTimerRoomId = "apartment";
  } else {
    let matchedTarget = targets.find((t) => t.roomId === timer.roomId);
    if (!matchedTarget && timer.targetDpId != null) {
      matchedTarget = targets.find((t) => (t.datapoints || []).some((dp) => dp.kind !== "cooling" && dp.dpId === timer.targetDpId));
    }
    addTimerRoomId = matchedTarget ? matchedTarget.roomId : targets[0].roomId;
  }

  $("add-timer-title").textContent = isCooling ? "Edit Cooling Timer" : "Edit Weekly Timer";
  $("add-timer-subtitle").textContent = isCooling ? "App-managed Vallox schedule (knx-state.json)" : "Weekly BAOS schedule";
  $("btn-submit-add-timer").textContent = "Save Changes";
  $("timer-name").value = timer.description || "";

  const hh = String(timer.hour != null ? timer.hour : 7).padStart(2, "0");
  const mm = String(timer.minute != null ? timer.minute : 0).padStart(2, "0");
  $("timer-time").value = `${hh}:${mm}`;

  const days = Array.isArray(timer.daysOfWeek) && timer.daysOfWeek.length ? timer.daysOfWeek : ALL_DAYS;
  setSelectedDays(days);
  renderAddTimerRoomPills();
  updateAddTimerDatapointUI(isCooling ? COOLING_DP_KEY : timer.targetDpId, isCooling ? timer.durationMinutes : timer.targetValue);
  $("modal-add-timer").classList.remove("hidden");
  setTimeout(() => $("timer-name").focus(), 20);
}

function closeAddTimerModal() {
  editingTimerId = null;
  editingTimerKind = null;
  $("modal-add-timer").classList.add("hidden");
}

function openDeleteTimerModal(timer) {
  pendingDeleteTimer = timer;
  const name = timer.description || ("Timer #" + timer.id);
  const detail = `${timer.timeFormatted || "—"} · ${timer.formattedValue || timer.targetValue}`;
  const locationText = timer.kind === "cooling"
    ? "the local app schedule (knx-state.json)"
    : "KNX IP BAOS 777";
  $("delete-timer-msg").innerHTML = `Delete timer <strong>${escapeHtml(name)}</strong> (${escapeHtml(detail)})? This will permanently remove it from ${locationText}.`;
  $("modal-delete-timer").classList.remove("hidden");
}

function closeDeleteTimerModal() {
  pendingDeleteTimer = null;
  $("modal-delete-timer").classList.add("hidden");
}

export function renderTimers(baosTimers, coolingTimers = []) {
  const combined = [
    ...(baosTimers || []).map((t) => ({ ...t, kind: "baos" })),
    ...(coolingTimers || []).map((t) => ({ ...t, kind: "cooling" }))
  ];

  $("timers-tab-count").textContent = String(combined.length);
  const serialized = JSON.stringify(combined);
  if (serialized === lastTimersJson) {
    return;
  }
  lastTimersJson = serialized;

  const tbody = $("timers-table-body");
  tbody.innerHTML = "";
  if (!combined.length) {
    tbody.innerHTML = `<tr><td colspan="7" style="color:var(--text-muted)">No timers configured yet. Click "+ Add Timer" to create one.</td></tr>`;
    return;
  }

  for (const t of combined) {
    const isCooling = t.kind === "cooling";
    const tr = document.createElement("tr");
    if (!t.enabled) tr.classList.add("timer-row-disabled");

    const targetText = isCooling
      ? `${t.roomName || "Korter"} · ${t.targetLabel || "Cooling"}`
      : (t.roomName ? `${t.roomName} · ${t.targetLabel}` : (t.targetLabel || "—"));
    const badgeHtml = isCooling
      ? ` <span class="pill pill-cool" style="padding:1px 7px;font-size:0.7rem">App</span>`
      : (t.targetGa ? ` <span class="mono" style="color:var(--text-muted)">(${escapeHtml(t.targetGa)})</span>` : "");

    const timeText = t.timeFormatted || "—";
    let fullTimeTitle;
    if (isCooling) {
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
          <span class="switch-track"></span>
        </label>
      </td>
      <td><strong>${escapeHtml(t.description || "Timer #" + t.id)}</strong></td>
      <td>${escapeHtml(targetText)}${badgeHtml}</td>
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

    const toggle = tr.querySelector('input[type="checkbox"]');
    toggle.addEventListener("change", async () => {
      const nextEnabled = toggle.checked;
      toggle.disabled = true;
      const endpoint = isCooling
        ? `/api/cooling-timers/${t.id}/enabled`
        : `/api/timers/${t.id}/enabled`;
      try {
        await apiPost(endpoint, { enabled: nextEnabled });
        toast(`Timer "${t.description || t.id}" ${nextEnabled ? "enabled" : "disabled"}`);
      } catch (e) {
        toggle.checked = !nextEnabled;
        toast(e.message, "err");
      } finally {
        toggle.disabled = false;
      }
    });

    tr.querySelector('[data-action="edit"]').addEventListener("click", () => openEditTimerModal(t));
    tr.querySelector('[data-action="delete"]').addEventListener("click", () => openDeleteTimerModal(t));

    tbody.appendChild(tr);
  }
}

export function initTimers(getState) {
  getStateRef = getState;

  $("btn-open-add-timer").addEventListener("click", () => openAddTimerModal("vannituba"));
  $("btn-close-add-timer").addEventListener("click", closeAddTimerModal);
  $("btn-cancel-add-timer").addEventListener("click", closeAddTimerModal);
  $("modal-add-timer").addEventListener("click", (e) => {
    if (e.target === $("modal-add-timer")) closeAddTimerModal();
  });

  $("timer-dp-select").addEventListener("change", () => updateAddTimerValueUI());
  $("btn-timer-bool-true").addEventListener("click", () => setAddTimerBoolValue(true));
  $("btn-timer-bool-false").addEventListener("click", () => setAddTimerBoolValue(false));

  $("btn-timer-temp-down").addEventListener("click", () => {
    const inp = $("timer-temp-val");
    const cur = Number(inp.value) || 21.0;
    inp.value = Math.max(TEMP_MIN, Math.round((cur - 0.5) * 2) / 2).toFixed(1);
  });
  $("btn-timer-temp-up").addEventListener("click", () => {
    const inp = $("timer-temp-val");
    const cur = Number(inp.value) || 21.0;
    inp.value = Math.min(TEMP_MAX, Math.round((cur + 0.5) * 2) / 2).toFixed(1);
  });

  $("btn-timer-dur-down").addEventListener("click", () => {
    const inp = $("timer-dur-val");
    const cur = Math.round(Number(inp.value)) || COOLING_DEFAULT_MINUTES;
    inp.value = String(Math.max(COOLING_MIN_MINUTES, cur - 1));
  });
  $("btn-timer-dur-up").addEventListener("click", () => {
    const inp = $("timer-dur-val");
    const cur = Math.round(Number(inp.value)) || COOLING_DEFAULT_MINUTES;
    inp.value = String(Math.min(COOLING_MAX_MINUTES, cur + 1));
  });

  $("timer-days-grid").querySelectorAll(".day-pill").forEach((btn) => {
    btn.addEventListener("click", () => btn.classList.toggle("active"));
  });

  document.querySelectorAll("[data-day-preset]").forEach((btn) => {
    btn.addEventListener("click", () => {
      const p = btn.dataset.dayPreset;
      if (p === "all") setSelectedDays(ALL_DAYS);
      else if (p === "weekdays") setSelectedDays(["mon", "tue", "wed", "thu", "fri"]);
      else if (p === "weekends") setSelectedDays(["sat", "sun"]);
    });
  });

  $("form-add-timer").addEventListener("submit", async (e) => {
    e.preventDefault();
    const name = $("timer-name").value.trim();
    const days = getSelectedDays();
    const dp = getSelectedTimerDatapoint();
    const timeStr = $("timer-time").value || "";
    const parts = timeStr.split(":");
    const hour = Number(parts[0]);
    const minute = Number(parts[1]);

    if (!name) {
      toast("Please enter a timer name", "err");
      return;
    }
    if (!days.length) {
      toast("Select at least one day of the week", "err");
      return;
    }
    if (!dp || Number.isNaN(hour) || Number.isNaN(minute)) {
      toast("Please enter a valid time (HH:MM)", "err");
      return;
    }

    const submitBtn = $("btn-submit-add-timer");
    submitBtn.disabled = true;
    const isEdit = editingTimerId !== null;
    try {
      if (dp.kind === "cooling") {
        const durationMinutes = Math.round(Number($("timer-dur-val").value));
        if (Number.isNaN(durationMinutes)
            || durationMinutes < COOLING_MIN_MINUTES
            || durationMinutes > COOLING_MAX_MINUTES) {
          toast(`Cooling duration must be between ${COOLING_MIN_MINUTES} and ${COOLING_MAX_MINUTES} minutes`, "err");
          return;
        }
        const payload = { name, durationMinutes, days, hour, minute };
        if (isEdit) {
          await apiPut(`/api/cooling-timers/${editingTimerId}`, payload);
        } else {
          await apiPost("/api/cooling-timers", payload);
        }
      } else {
        let value;
        if (dp.dpt === "9.001") {
          value = Number($("timer-temp-val").value);
          if (Number.isNaN(value) || value < TEMP_MIN || value > TEMP_MAX) {
            toast(`Temperature must be between ${TEMP_MIN.toFixed(1)} and ${TEMP_MAX.toFixed(1)} °C`, "err");
            return;
          }
          value = Math.round(value * 10) / 10;
        } else {
          value = addTimerBoolValue;
        }
        const payload = { name, dpId: dp.dpId, value, days, hour, minute };
        if (isEdit) {
          await apiPut(`/api/timers/${editingTimerId}`, payload);
        } else {
          await apiPost("/api/timers", payload);
        }
      }
      closeAddTimerModal();
      toast(isEdit ? `Timer "${name}" updated` : `Timer "${name}" created`);
    } catch (err) {
      toast(err.message, "err");
    } finally {
      submitBtn.disabled = false;
    }
  });

  $("btn-close-delete-timer").addEventListener("click", closeDeleteTimerModal);
  $("btn-cancel-delete-timer").addEventListener("click", closeDeleteTimerModal);
  $("modal-delete-timer").addEventListener("click", (e) => {
    if (e.target === $("modal-delete-timer")) closeDeleteTimerModal();
  });
  $("btn-confirm-delete-timer").addEventListener("click", async () => {
    if (!pendingDeleteTimer) return;
    const t = pendingDeleteTimer;
    const btn = $("btn-confirm-delete-timer");
    btn.disabled = true;
    const endpoint = t.kind === "cooling" ? `/api/cooling-timers/${t.id}` : `/api/timers/${t.id}`;
    try {
      await apiDelete(endpoint);
      closeDeleteTimerModal();
      toast(`Deleted timer "${t.description || t.id}"`);
    } catch (err) {
      toast(err.message, "err");
    } finally {
      btn.disabled = false;
    }
  });

  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape") {
      closeAddTimerModal();
      closeDeleteTimerModal();
    }
  });
}
