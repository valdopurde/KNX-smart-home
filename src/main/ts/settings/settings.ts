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
  vallox: ValloxState = {},
  co2Auto: Co2AutoState = {},
  fireplaceAuto: FireplaceAutoState = {},
  vacationMode: VacationModeState = {},
  heatingFinetune: HeatingFinetuneState = {}
): void {
  renderAutoToggles(co2Auto, fireplaceAuto);
  renderHeatingFinetune(heatingFinetune);
  renderVacationMode(vacationMode);
  renderValloxModes(vallox);
}

export function initSettings(store: Store): void {
  initValloxModes(store);
  initAutoToggles(store);
  initHeatingFinetune(store);
  initVacationMode(store);
}
