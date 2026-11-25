import { apiDelete, apiPost, apiPut } from "./api.js";
import { $, ALL_DAYS, DAY_LABELS, escapeHtml, TEMP_MAX, TEMP_MIN, toast } from "./ui.js";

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
let addTimerRoomId = "vannituba";
let addTimerBoolValue = true;

function getTimerTargets() {
  const state = getStateRef();
  if (state && Array.isArray(state.timerTargets) && state.timerTargets.length) {
    return state.timerTargets;
  }
  return DEFAULT_TIMER_TARGETS;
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
  const dps = target.datapoints || [];
  if (dps.length <= 1) {
    return dps[0] || null;
  }
  const selVal = Number($("timer-dp-select").value);
  return dps.find((d) => d.dpId === selVal) || dps[0];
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
  const boolWrap = $("timer-val-bool-wrap");

  if (dp.dpt === "9.001") {
    tempWrap.classList.remove("hidden");
    boolWrap.classList.add("hidden");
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
    boolWrap.classList.remove("hidden");
    $("btn-timer-bool-true").textContent = dp.trueLabel || "Home";
    $("btn-timer-bool-false").textContent = dp.falseLabel || "Away";
    const boolVal = presetValue === undefined ? true : Boolean(presetValue);
    setAddTimerBoolValue(boolVal);
  }
}

function updateAddTimerDatapointUI(presetDpId = null, presetValue = undefined) {
  const target = getSelectedTimerTarget();
  const dps = target.datapoints || [];
  const staticEl = $("timer-dp-static");
  const selectEl = $("timer-dp-select");

  if (dps.length === 1) {
    const dp = dps[0];
    staticEl.innerHTML = `<span>${escapeHtml(dp.label)}</span><span class="mono" style="color:var(--text-muted);font-size:0.78rem">DP ${dp.dpId} · ${escapeHtml(dp.ga)}</span>`;
    staticEl.classList.remove("hidden");
    selectEl.classList.add("hidden");
  } else {
    staticEl.classList.add("hidden");
    selectEl.classList.remove("hidden");
    selectEl.innerHTML = dps
      .map((dp) => `<option value="${dp.dpId}">${escapeHtml(dp.label)} (DP ${dp.dpId} · ${escapeHtml(dp.ga)})</option>`)
      .join("");
    if (presetDpId != null && dps.some((dp) => dp.dpId === presetDpId)) {
      selectEl.value = String(presetDpId);
    }
  }

  updateAddTimerValueUI(presetValue);
}

function renderAddTimerRoomPills() {
  const targets = getTimerTargets();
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
  const targets = getTimerTargets();
  editingTimerId = timer.id;

  let matchedTarget = targets.find((t) => t.roomId === timer.roomId);
  if (!matchedTarget && timer.targetDpId != null) {
    matchedTarget = targets.find((t) => (t.datapoints || []).some((dp) => dp.dpId === timer.targetDpId));
  }
  addTimerRoomId = matchedTarget ? matchedTarget.roomId : targets[0].roomId;

  $("add-timer-title").textContent = "Edit Weekly Timer";
  $("add-timer-subtitle").textContent = "Weekly schedule";
  $("btn-submit-add-timer").textContent = "Save Changes";
  $("timer-name").value = timer.description || "";

  const hh = String(timer.hour != null ? timer.hour : 7).padStart(2, "0");
  const mm = String(timer.minute != null ? timer.minute : 0).padStart(2, "0");
  $("timer-time").value = `${hh}:${mm}`;

  const days = Array.isArray(timer.daysOfWeek) && timer.daysOfWeek.length ? timer.daysOfWeek : ALL_DAYS;
  setSelectedDays(days);
  renderAddTimerRoomPills();
  updateAddTimerDatapointUI(timer.targetDpId, timer.targetValue);
  $("modal-add-timer").classList.remove("hidden");
  setTimeout(() => $("timer-name").focus(), 20);
}

function closeAddTimerModal() {
  editingTimerId = null;
  $("modal-add-timer").classList.add("hidden");
}

function openDeleteTimerModal(timer) {
  pendingDeleteTimer = timer;
  const name = timer.description || ("Timer #" + timer.id);
  const detail = `${timer.timeFormatted || "—"} · ${timer.formattedValue || timer.targetValue}`;
  $("delete-timer-msg").innerHTML = `Delete timer <strong>${escapeHtml(name)}</strong> (${escapeHtml(detail)})? This will permanently remove it from KNX IP BAOS 777.`;
  $("modal-delete-timer").classList.remove("hidden");
}

function closeDeleteTimerModal() {
  pendingDeleteTimer = null;
  $("modal-delete-timer").classList.add("hidden");
}

export function renderTimers(timers) {
  $("timers-tab-count").textContent = String(timers.length);
  const serialized = JSON.stringify(timers);
  if (serialized === lastTimersJson) {
    return;
  }
  lastTimersJson = serialized;

  const tbody = $("timers-table-body");
  tbody.innerHTML = "";
  if (!timers.length) {
    tbody.innerHTML = `<tr><td colspan="7" style="color:var(--text-muted)">No timers configured on BAOS 777. Click "+ Add Timer" to create one.</td></tr>`;
    return;
  }

  for (const t of timers) {
    const tr = document.createElement("tr");
    if (!t.enabled) tr.classList.add("timer-row-disabled");

    const targetText = t.roomName
      ? `${t.roomName} · ${t.targetLabel}`
      : (t.targetLabel || "—");
    const gaSuffix = t.targetGa ? ` <span class="mono" style="color:var(--text-muted)">(${escapeHtml(t.targetGa)})</span>` : "";

    const timeText = t.timeFormatted || "—";
    const fullTimeTitle = (t.timeFormatted && typeof t.second === "number")
      ? `${t.timeFormatted}:${String(t.second).padStart(2, "0")}`
      : timeText;

    tr.innerHTML = `
      <td>
        <label class="switch" title="${t.enabled ? "Disable timer" : "Enable timer"}">
          <input type="checkbox" ${t.enabled ? "checked" : ""} aria-label="Toggle timer ${escapeHtml(t.description || t.id)}">
          <span class="switch-track"></span>
        </label>
      </td>
      <td><strong>${escapeHtml(t.description || "Timer #" + t.id)}</strong></td>
      <td>${escapeHtml(targetText)}${gaSuffix}</td>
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
      try {
        await apiPost(`/api/timers/${t.id}/enabled`, { enabled: nextEnabled });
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

    const submitBtn = $("btn-submit-add-timer");
    submitBtn.disabled = true;
    const payload = { name, dpId: dp.dpId, value, days, hour, minute };
    const isEdit = editingTimerId !== null;
    try {
      if (isEdit) {
        await apiPut(`/api/timers/${editingTimerId}`, payload);
      } else {
        await apiPost("/api/timers", payload);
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
    try {
      await apiDelete(`/api/timers/${t.id}`);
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
