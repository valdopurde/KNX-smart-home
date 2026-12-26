import { initAutoToggles, renderAutoToggles } from "./auto-toggles.js";
import { initHeatingFinetune, renderHeatingFinetune } from "./heating-finetune.js";
import { initVacationMode, renderVacationMode } from "./vacation-mode.js";
import { initValloxModes, renderValloxModes } from "./vallox-modes.js";

export { MODE_DEFS, buildModeSettingsPayload, fieldShouldApply } from "./vallox-modes.js";
export { clampFinetuneTarget, classifyFinetuneMae } from "./heating-finetune.js";
export {
  formatVacationDuration,
  parseLocalDateTimeInput,
  refreshPastVacationDraftDates,
  validateVacationDraft
} from "./vacation-mode.js";

export function renderSettings(
  vallox = {},
  co2Auto = {},
  fireplaceAuto = {},
  vacationMode = {},
  heatingFinetune = {}
) {
  renderAutoToggles(co2Auto, fireplaceAuto);
  renderHeatingFinetune(heatingFinetune);
  renderVacationMode(vacationMode);
  renderValloxModes(vallox);
}

export function initSettings(store) {
  initValloxModes(store);
  initAutoToggles(store);
  initHeatingFinetune(store);
  initVacationMode(store);
}
