import { TEMP_MAX, TEMP_MIN } from "../core/dom.ts";

export const SEG_METER_COUNT = 16;

const LCD_SEG_POLYS: Record<string, string> = {
  a: "5.2,2.2 22.8,2.2 19.8,6.2 8.2,6.2",
  b: "23.8,3.2 25.8,5.2 25.8,20.8 23.2,22.2 20.8,19.8 20.8,7.0",
  c: "23.2,23.8 25.8,25.2 25.8,40.8 23.8,42.8 20.8,39.0 20.8,26.2",
  d: "8.2,39.8 19.8,39.8 22.8,43.8 5.2,43.8",
  e: "4.8,23.8 7.2,26.2 7.2,39.0 4.2,42.8 2.2,40.8 2.2,25.2",
  f: "4.2,3.2 7.2,7.0 7.2,19.8 4.8,22.2 2.2,20.8 2.2,5.2",
  g: "6.0,23.0 8.5,20.7 19.5,20.7 22.0,23.0 19.5,25.3 8.5,25.3"
};
const LCD_SEG_KEYS = ["a", "b", "c", "d", "e", "f", "g"] as const;
const LCD_DIGIT_MAP: Record<string, string> = {
  "0": "abcdef",
  "1": "bc",
  "2": "abdeg",
  "3": "abcdg",
  "4": "bcfg",
  "5": "acdfg",
  "6": "acdefg",
  "7": "abc",
  "8": "abcdefg",
  "9": "abcdfg",
  "-": "g",
  " ": ""
};
const LCD_UNIT_SVG = `<svg class="seg-unit" viewBox="0 0 32 46" aria-hidden="true"><path class="seg-lit" fill-rule="evenodd" d="M2,4 H10 V12 H2 Z M4.5,6.5 H7.5 V9.5 H4.5 Z"/><polygon class="seg-lit" points="14.5,6 28.5,6 26.2,9.5 16.8,9.5"/><polygon class="seg-lit" points="16.8,38.5 26.2,38.5 28.5,42 14.5,42"/><polygon class="seg-lit" points="13.8,7.2 16.6,10.4 16.6,22.2 14.4,23.5 12,22 12,9"/><polygon class="seg-lit" points="14.4,24.5 16.6,25.8 16.6,37.6 13.8,40.8 12,39 12,26"/></svg>`;
const LCD_PRESENCE_BOX_PATH = "M7.5,25.5 H1.5 V1.5 H25.5 V25.5 H19.5";
const LCD_PRESENCE_MAN_SVG = `<circle cx="13.5" cy="8.4" r="2.1"/>`
  + `<path d="M10.8,11.6 H16.2 C16.9,11.6 17.4,12.1 17.4,12.8 V18.2 H16.0 V13.7 H15.5 V20.0 H15.3 V30.0 H14.0 V20.9 H13.0 V30.0 H11.7 V20.0 H11.5 V13.7 H11.0 V18.2 H9.6 V12.8 C9.6,12.1 10.1,11.6 10.8,11.6 Z"/>`;
const LCD_HEATING_WAVES_PATH =
  "M6,21.8 C3.2,18.2 8.8,14.6 6,11.0 C3.6,8.0 8.2,5.6 6.4,3.4"
  + " M14,21.8 C11.2,18.2 16.8,14.6 14,11.0 C11.6,8.0 16.2,5.6 14.4,3.4"
  + " M22,21.8 C19.2,18.2 24.8,14.6 22,11.0 C19.6,8.0 24.2,5.6 22.4,3.4";
const SETPOINT_ICON_SVG = `<svg class="setpoint-icon-svg" viewBox="0 0 18 16" aria-hidden="true">`
  + `<path class="setpoint-icon-stem" d="M4,2.6 A1.5,1.5 0 0 1 7,2.6 V9.1 A3.1,3.1 0 1 1 4,9.1 Z"/>`
  + `<line class="setpoint-icon-mercury" x1="5.5" y1="5.8" x2="5.5" y2="11.8"/>`
  + `<circle class="setpoint-icon-bulb" cx="5.5" cy="11.8" r="1.35"/>`
  + `<polygon class="setpoint-icon-pointer" points="10.1,5.8 15.2,3.1 15.2,8.5"/>`
  + `</svg>`;

export function renderSetpointIconSvg(): string {
  return SETPOINT_ICON_SVG;
}

export function calcSegmentFillCount(
  value: unknown,
  min = TEMP_MIN,
  max = TEMP_MAX,
  count = SEG_METER_COUNT
): number {
  if (typeof value !== "number" || !Number.isFinite(value) || max <= min || count <= 0) return 0;
  return Math.max(0, Math.min(count, Math.round(((value - min) / (max - min)) * count)));
}

export function renderSegMeterCells(count = SEG_METER_COUNT): string {
  let html = "";
  for (let i = 0; i < count; i++) {
    html += `<span class="seg-meter-cell" data-seg-idx="${i}"></span>`;
  }
  return html;
}

export function updateSegMeter(card: Element | null | undefined, value: unknown, isHeating: boolean): void {
  const meter = card?.querySelector?.('[data-field="segMeter"]');
  if (!meter) return;
  const filled = calcSegmentFillCount(value);
  meter.classList.toggle("is-heat", Boolean(isHeating));
  meter.setAttribute("data-filled", String(filled));
  const cells = meter.children || [];
  for (let i = 0; i < cells.length; i++) {
    cells[i].classList.toggle("is-lit", i < filled);
  }
}

function renderLcdChar(ch: string): string {
  if (ch === ".") {
    return `<svg class="seg-dot" viewBox="0 0 7 46" aria-hidden="true"><rect class="seg-lit" x="1.4" y="39.4" width="4.4" height="4.4"/></svg>`;
  }
  const lit = LCD_DIGIT_MAP[ch] ?? "";
  const polys = LCD_SEG_KEYS.map((k) => (
    `<polygon class="${lit.includes(k) ? "seg-lit" : "seg-ghost"}" points="${LCD_SEG_POLYS[k]}"/>`
  )).join("");
  return `<svg class="seg-digit" viewBox="0 0 28 46" aria-hidden="true">${polys}</svg>`;
}

export function renderLcdTempHtml(val: unknown): string {
  const str = typeof val === "number" && Number.isFinite(val) ? val.toFixed(1) : "--.-";
  return str.split("").map(renderLcdChar).join("") + LCD_UNIT_SVG;
}

export function renderLcdHeatingHtml(heatingState: boolean | null | undefined): string {
  const cls = heatingState === true ? "lcd-heating-lit" : "lcd-heating-ghost";
  return `<svg class="lcd-heating-svg" viewBox="0 0 28 30.5" aria-hidden="true">`
    + `<g class="${cls}">`
    + `<path class="lcd-heating-waves" d="${LCD_HEATING_WAVES_PATH}"/>`
    + `<line class="lcd-heating-base" x1="2" y1="26.2" x2="26" y2="26.2"/>`
    + `</g>`
    + `</svg>`;
}

export function updateLcdHeating(el: Element | null, heatingState: boolean | null | undefined): void {
  if (!el) return;
  const stateKey = heatingState === true ? "on" : (heatingState === false ? "off" : "unknown");
  const label = heatingState === true
    ? "Heating: on"
    : (heatingState === false ? "Heating: off" : "Heating: unavailable");
  el.setAttribute("aria-label", label);
  if (el.getAttribute("data-state") === stateKey && el.innerHTML) return;
  el.setAttribute("data-state", stateKey);
  el.innerHTML = renderLcdHeatingHtml(heatingState);
}

export function renderLcdPresenceHtml(homeState: boolean | null | undefined): string {
  const homeCls = homeState === true ? "lcd-presence-lit" : "lcd-presence-ghost";
  const awayCls = homeState === false ? "lcd-presence-lit" : "lcd-presence-ghost";
  return `<svg class="lcd-presence-svg" viewBox="0 0 46 30.5" aria-hidden="true">`
    + `<path class="lcd-presence-box" d="${LCD_PRESENCE_BOX_PATH}"/>`
    + `<g class="lcd-presence-home ${homeCls}">${LCD_PRESENCE_MAN_SVG}</g>`
    + `<g class="lcd-presence-away ${awayCls}" transform="translate(27,-2.6)">${LCD_PRESENCE_MAN_SVG}</g>`
    + `</svg>`;
}

export function updateLcdPresence(el: Element | null, homeState: boolean | null | undefined): void {
  if (!el) return;
  const stateKey = homeState === true ? "home" : (homeState === false ? "away" : "unknown");
  const label = homeState === true ? "Mode: Home" : (homeState === false ? "Mode: Away" : "Mode: unavailable");
  el.setAttribute("aria-label", label);
  if (el.getAttribute("data-state") === stateKey && el.innerHTML) return;
  el.setAttribute("data-state", stateKey);
  el.innerHTML = renderLcdPresenceHtml(homeState);
}

export function updateLcdTemp(el: Element | null, val: number | null | undefined, sensorLabel: string): void {
  if (!el) return;
  const hasVal = typeof val === "number" && Number.isFinite(val);
  const key = hasVal ? val.toFixed(1) : "--.-";
  el.setAttribute("aria-label", hasVal ? `${sensorLabel}: ${key} °C` : `${sensorLabel}: unavailable`);
  if (el.getAttribute("data-lcd-val") === key) return;
  el.setAttribute("data-lcd-val", key);
  el.innerHTML = renderLcdTempHtml(val);
}

export function renderJogTriangleSvg(direction: "up" | "down", gradId: string): string {
  const isDown = direction === "down";
  const shadow = isDown ? "2,7 28,7 15,29" : "15,6.5 28,28.5 2,28.5";
  const skirt = isDown ? "2,5 28,5 15,27" : "15,4.5 28,26.5 2,26.5";
  const face = isDown ? "2,2 28,2 15,23.5" : "15,2 28,23.5 2,23.5";
  const bevel = isDown
    ? `<line class="jog-tri-hi" x1="3.8" y1="3.2" x2="26.2" y2="3.2"/>`
    : `<polyline class="jog-tri-hi" points="4,22.2 15,4 26,22.2"/>`;
  return `<svg class="jog-tri-svg" viewBox="0 0 30 28" aria-hidden="true">`
    + `<defs><linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">`
    + `<stop class="jog-stop-top" offset="0%"/>`
    + `<stop class="jog-stop-bot" offset="100%"/>`
    + `</linearGradient></defs>`
    + `<polygon class="jog-tri-shadow" points="${shadow}"/>`
    + `<polygon class="jog-tri-skirt" points="${skirt}"/>`
    + `<polygon class="jog-tri-face" fill="url(#${gradId})" points="${face}"/>`
    + bevel
    + `</svg>`;
}

export function renderRoundModeSvg(gradId: string): string {
  return `<svg class="room-mode-svg" viewBox="0 0 30 28" aria-hidden="true">`
    + `<defs><linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1">`
    + `<stop class="jog-stop-top" offset="0%"/>`
    + `<stop class="jog-stop-bot" offset="100%"/>`
    + `</linearGradient></defs>`
    + `<circle class="room-mode-shadow" cx="15" cy="17.5" r="11.5"/>`
    + `<circle class="room-mode-skirt" cx="15" cy="15.5" r="11.5"/>`
    + `<g class="room-mode-cap">`
    + `<circle class="room-mode-face" fill="url(#${gradId})" cx="15" cy="13" r="11.5"/>`
    + `<path class="room-mode-hi" d="M6.6,9.2 A9.8,9.8 0 0 1 23.4,9.2"/>`
    + `</g>`
    + `</svg>`;
}
