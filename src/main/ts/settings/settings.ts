import { initAutoToggles, renderAutoToggles } from "./auto-toggles.ts";
import { initHeatingFinetune, renderHeatingFinetune } from "./heating-finetune.ts";
import { initVacationMode, renderVacationMode } from "./vacation-mode.ts";
import { initValloxModes, renderValloxModes } from "./vallox-modes.ts";

export { MODE_DEFS, buildModeSettingsPayload, fieldShouldApply } from "./vallox-modes.ts";
export { clampFinetuneTarget, classifyFinetuneMae } from "./heating-finetune.ts";
export {
  formatVacationDuration,
  parseLocalDateTimeInput,
  refreshPastVacationDraftDates,
  validateVacationDraft
} from "./vacation-mode.ts";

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
