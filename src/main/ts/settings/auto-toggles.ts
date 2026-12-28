import { apiPost } from "../core/api.ts";
import { $, errorMessage, toast } from "../core/dom.ts";

let storeRef: Store | null = null;

interface AutoToggleConfig<K extends "co2Auto" | "fireplaceAuto"> {
  toggleId: string;
  endpoint: string;
  label: string;
  sliceKey: K;
  renderAfter: () => void;
}

function createAutoToggleController<K extends "co2Auto" | "fireplaceAuto">({
  toggleId,
  endpoint,
  label,
  sliceKey,
  renderAfter
}: AutoToggleConfig<K>) {
  let saving = false;
  let bound = false;

  function bind(): void {
    if (bound) return;
    const toggle = $<HTMLInputElement>(toggleId);
    if (!toggle) return;
    bound = true;
    toggle.addEventListener("change", async () => {
      if (saving) return;
      const nextEnabled = Boolean(toggle.checked);
      saving = true;
      toggle.disabled = true;
      try {
        const res = await apiPost<NonNullable<ApartmentState[K]> & ApiOkResponse>(endpoint, { enabled: nextEnabled });
        storeRef?.update((prev) => ({
          ...prev,
          apartment: { ...(prev.apartment || {}), [sliceKey]: res }
        }), ["apartment"]);
        toast(`${label} ${nextEnabled ? "enabled" : "disabled"}`);
      } catch (e) {
        toggle.checked = !nextEnabled;
        toast(errorMessage(e), "err");
      } finally {
        saving = false;
        toggle.disabled = false;
        renderAfter();
      }
    });
  }

  return {
    bind,
    isSaving: () => saving
  };
}

const co2AutoToggle = createAutoToggleController({
  toggleId: "toggle-co2-auto",
  endpoint: "/api/apartment/co2-auto",
  label: "Automatic CO₂ mode control",
  sliceKey: "co2Auto",
  renderAfter: () => renderCo2AutoCard(storeRef?.getState()?.apartment?.co2Auto || {})
});

const fireplaceAutoToggle = createAutoToggleController({
  toggleId: "toggle-fireplace-auto",
  endpoint: "/api/apartment/fireplace-auto",
  label: "Automatic Fireplace mode",
  sliceKey: "fireplaceAuto",
  renderAfter: () => renderFireplaceAutoCard(storeRef?.getState()?.apartment?.fireplaceAuto || {})
});

export function renderCo2AutoCard(co2Auto: Co2AutoState = {}): void {
  const enabled = Boolean(co2Auto.enabled);
  const paused = enabled && Boolean(co2Auto.paused);
  const toggle = $<HTMLInputElement>("toggle-co2-auto");
  if (toggle && !co2AutoToggle.isSaving()) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
  const sw = $("switch-co2-auto");
  if (sw) {
    sw.classList?.toggle("is-paused", paused);
    if (paused) {
      sw.setAttribute?.("title", co2Auto.pillLabel || "Auto (Paused)");
    } else {
      sw.removeAttribute?.("title");
    }
  }
}

export function renderFireplaceAutoCard(fireplaceAuto: FireplaceAutoState = {}): void {
  const enabled = fireplaceAuto.enabled !== false;
  const toggle = $<HTMLInputElement>("toggle-fireplace-auto");
  if (toggle && !fireplaceAutoToggle.isSaving()) {
    toggle.checked = enabled;
    toggle.disabled = false;
  }
}

export function renderAutoToggles(co2Auto: Co2AutoState = {}, fireplaceAuto: FireplaceAutoState = {}): void {
  co2AutoToggle.bind();
  fireplaceAutoToggle.bind();
  renderCo2AutoCard(co2Auto);
  renderFireplaceAutoCard(fireplaceAuto);
}

export function initAutoToggles(store: Store): void {
  storeRef = store;
  co2AutoToggle.bind();
  fireplaceAutoToggle.bind();
}
