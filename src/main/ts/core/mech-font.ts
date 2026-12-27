import { escapeHtml } from "./dom.ts";

// Split-Blade Robotics Wide Tech (Crazy 5) vector font for room & Vallox titles.
// Pure inline SVG paths — zero external font dependencies, identical rendering offline.

const MECH_GLYPHS: Record<string, { w: number; d: string; accent?: string }> = {
  A: { w: 18, d: "M0.5,15 L3,1 H15 L17.5,15 H14.8 L12.8,4.4 H5.2 L3.2,15 Z", accent: "M6,9.5 H12 V12.4 H6 Z" },
  B: { w: 17, d: "M0.5,1 H14.5 L16.5,3.6 V6.2 L14.2,7.8 L16.5,9.6 V12.4 L14.5,15 H0.5 Z M3.4,4.2 V6.7 H13 V4.2 Z M3.4,9.3 V11.8 H13.2 V9.3 Z" },
  C: { w: 16, d: "M3,1 H15.5 V4.4 H3.5 V11.6 H15.5 V15 H3 L0.5,12.2 V3.8 Z" },
  D: { w: 17, d: "M0.5,1 H13.5 L16.5,4 V12 L13.5,15 H0.5 Z M3.5,4.4 V11.6 H12.4 L13.5,10.5 V5.5 L12.4,4.4 Z" },
  E: { w: 16, d: "M0.5,1 H15.5 V4.4 H3.2 V11.6 H15.5 V15 H0.5 Z", accent: "M5.4,6.6 H13.8 V9.4 H5.4 Z" },
  F: { w: 16, d: "M0.5,1 H15.5 V4.4 H3.4 V15 H0.5 Z", accent: "M5.4,6.6 H13.2 V9.4 H5.4 Z" },
  G: { w: 17, d: "M2.8,1 H16.5 V4.4 H3.4 V11.6 H13.6 V9.4 H8.5 V6.6 H16.5 V15 H2.8 L0.5,12.2 V3.8 Z" },
  H: { w: 17, d: "M0.5,1 H3.5 V15 H0.5 Z M13.5,1 H16.5 V15 H13.5 Z", accent: "M5.2,6.6 H11.8 V9.4 H5.2 Z" },
  I: { w: 8, d: "M0.5,1 H7.5 V4.2 H5.2 V11.8 H7.5 V15 H0.5 V11.8 H2.8 V4.2 H0.5 Z" },
  J: { w: 16, d: "M12.5,1 H15.5 V12.2 L13,15 H2.8 L0.5,12.2 V10 H3.5 V11.6 H12.5 Z" },
  K: { w: 17, d: "M0.5,1 H3.5 V15 H0.5 Z M12,1 H16 L8.5,8 L16.2,15 H12 L5.2,8.4 V7.6 Z" },
  L: { w: 15, d: "M0.5,1 H3.4 V11.6 H14.5 V15 H0.5 Z" },
  M: { w: 20, d: "M0.5,1 H5.2 L10,8.2 L14.8,1 H19.5 V15 H16.6 V5.2 L11.4,12.5 H8.6 L3.4,5.2 V15 H0.5 Z" },
  N: { w: 17, d: "M0.5,1 H4.8 L13.6,10.8 V1 H16.5 V15 H12.2 L3.4,5.2 V15 H0.5 Z" },
  O: { w: 17, d: "M3,1 H14 L16.5,3.8 V12.2 L14,15 H3 L0.5,12.2 V3.8 Z M3.5,4.4 V11.6 H13.5 V4.4 Z" },
  P: { w: 17, d: "M0.5,1 H14 L16.5,3.6 V7.6 L14,10.2 H3.5 V15 H0.5 Z M3.5,4.2 V7 H13 V4.2 Z" },
  Q: { w: 17, d: "M3,1 H14 L16.5,3.8 V12.2 L14,15 H3 L0.5,12.2 V3.8 Z M3.5,4.4 V11.6 H13.5 V4.4 Z", accent: "M10.5,10.2 H13.5 L16.6,15 H13.4 Z" },
  R: { w: 17, d: "M0.5,1 H14 L16.5,3.6 V7.2 L14,9.8 H3.5 V15 H0.5 Z M3.5,4.2 V6.8 H13 V4.2 Z M10.2,9.8 H13.6 L16.5,15 H13 Z" },
  S: { w: 17, d: "M2.8,1 H16.5 V4.4 H3.6 V6.6 H14.2 L16.5,9.2 V12.4 L14.2,15 H0.5 V11.6 H13.4 V9.4 H2.8 L0.5,6.8 V3.6 Z" },
  T: { w: 17, d: "M0.5,1 H16.5 V4.4 H0.5 Z M7,6 H10 V15 H7 Z" },
  U: { w: 17, d: "M0.5,1 H3.4 V11.6 H13.6 V1 H16.5 V12.2 L14,15 H3 L0.5,12.2 Z" },
  V: { w: 18, d: "M0.5,1 H4 L9,11.6 L14,1 H17.5 L11.2,15 H6.8 Z" },
  W: { w: 20, d: "M0.5,1 H3.5 L5.6,11.2 L8.8,3.6 H11.2 L14.4,11.2 L16.5,1 H19.5 L16.2,15 H12.6 L10,8.2 L7.4,15 H3.8 Z" },
  X: { w: 17, d: "M0.5,1 H4.5 L16.5,15 H12.5 Z M12.5,1 H16.5 L11.4,6.9 L9.3,4.6 Z M5.6,9.1 L7.7,11.4 L4.5,15 H0.5 Z" },
  Y: { w: 17, d: "M0.5,1 H4.2 L8.5,7.2 L12.8,1 H16.5 L10.2,9.8 V15 H6.8 V9.8 Z" },
  Z: { w: 17, d: "M0.5,1 H16.5 V4.4 L5.2,11.6 H16.5 V15 H0.5 V11.6 L11.8,4.4 H0.5 Z" },
  "0": { w: 16, d: "M2.8,1 H13.2 L15.5,3.8 V12.2 L13.2,15 H2.8 L0.5,12.2 V3.8 Z M3.4,4.2 V11.8 H12.6 V4.2 Z", accent: "M6.2,6.8 H9.8 V9.2 H6.2 Z" },
  "1": { w: 13, d: "M2.5,1 H9.5 V11.8 H12.5 V15 H1.5 V11.8 H6.2 V4.2 H2.5 Z" },
  "2": { w: 16, d: "M0.5,1 H13.2 L15.5,3.5 V7.4 L13.2,9.6 H3.6 V11.8 H15.5 V15 H0.5 V8.8 L2.8,6.6 H12.4 V4.2 H0.5 Z" },
  "3": { w: 16, d: "M0.5,1 H13.2 L15.5,3.5 V6.2 L13.4,7.8 L15.5,9.6 V12.5 L13.2,15 H0.5 V11.8 H12.4 V9.4 H5 V6.6 H12.4 V4.2 H0.5 Z" },
  "4": { w: 16, d: "M0.5,1 H3.6 V7 H11.8 V1 H15 V15 H11.8 V10 H0.5 Z" },
  "5": { w: 16, d: "M0.5,1 H15.2 V4.2 H3.6 V6.6 H13.2 L15.5,8.8 V12.5 L13.2,15 H0.5 V11.8 H12.4 V9.4 H0.5 Z" },
  "6": { w: 16, d: "M3,1 H14.8 V4.2 H3.6 V6.6 H13.2 L15.5,8.8 V12.4 L13.2,15 H2.8 L0.5,12.4 V3.8 Z M3.5,9.4 V11.8 H12.6 V9.4 Z" },
  "7": { w: 16, d: "M0.5,1 H15.5 V4.2 L7.8,15 H4.2 L11.5,4.2 H0.5 Z" },
  "8": { w: 16, d: "M2.8,1 H13.2 L15.5,3.5 V6.2 L13.5,7.8 L15.5,9.5 V12.5 L13.2,15 H2.8 L0.5,12.5 V9.5 L2.5,7.8 L0.5,6.2 V3.5 Z M3.5,4.2 V6.6 H12.5 V4.2 Z M3.5,9.4 V11.8 H12.5 V9.4 Z" },
  "9": { w: 16, d: "M2.8,1 H13.2 L15.5,3.6 V12.2 L13,15 H1.2 V11.8 H12.4 V9.4 H2.8 L0.5,7.2 V3.6 Z M3.4,4.2 V6.6 H12.5 V4.2 Z" },
  "₂": { w: 11, d: "M0.5,6.5 H8.8 L10.5,8.2 V10.8 L8.8,12.2 H2.8 V13.4 H10.5 V15.5 H0.5 V11.4 L2.2,10.1 H8.1 V8.6 H0.5 Z" },
  "Ä": { w: 18, d: "M0.5,15 L3,3.8 H15 L17.5,15 H14.8 L13,6.6 H5 L3.2,15 Z", accent: "M5,0.6 H8 V2.6 H5 Z M10,0.6 H13 V2.6 H10 Z M6.2,10.2 H11.8 V12.6 H6.2 Z" },
  "Ö": { w: 17, d: "M3,3.8 H14 L16.5,6 V12.6 L14,15 H3 L0.5,12.6 V6 Z M3.5,6.6 V12.2 H13.5 V6.6 Z", accent: "M4.5,0.6 H7.5 V2.6 H4.5 Z M9.5,0.6 H12.5 V2.6 H9.5 Z" },
  "Ü": { w: 17, d: "M0.5,3.8 H3.4 V12 H13.6 V3.8 H16.5 V12.6 L14,15 H3 L0.5,12.6 Z", accent: "M4.5,0.6 H7.5 V2.6 H4.5 Z M9.5,0.6 H12.5 V2.6 H9.5 Z" },
  "Õ": { w: 17, d: "M3,3.8 H14 L16.5,6 V12.6 L14,15 H3 L0.5,12.6 V6 Z M3.5,6.6 V12.2 H13.5 V6.6 Z", accent: "M3.5,1.2 H9.5 L10.5,2.2 H13.5 V0.8 H10.8 L9.8,0 H3.5 Z" },
  "-": { w: 11, d: "M1,6.6 H10 V9.4 H1 Z" },
  "/": { w: 14, d: "M9.5,1 H12.5 L4.5,15 H1.5 Z" },
  ".": { w: 6, d: "M1.2,11.6 H4.6 V15 H1.2 Z" }
};

export function renderMechTitleHtml(text: unknown): string {
  const words = String(text ?? "").trim().toUpperCase().split(/\s+/).filter(Boolean);
  return words.map((word) => {
    let glyphs = "";
    for (const ch of word) {
      const g = MECH_GLYPHS[ch];
      if (!g) {
        glyphs += `<span class="mech-fallback" aria-hidden="true">${escapeHtml(ch)}</span>`;
        continue;
      }
      glyphs += `<svg class="mech-glyph" viewBox="0 0 ${g.w} 16" aria-hidden="true">`
        + `<path fill-rule="evenodd" d="${g.d}"/>`
        + (g.accent ? `<path class="mech-cut" d="${g.accent}"/>` : "")
        + `</svg>`;
    }
    return `<span class="mech-word" aria-hidden="true">${glyphs}</span>`;
  }).join("");
}

export function updateMechTitle(el: Element | null, text: unknown): void {
  if (!el) return;
  const label = String(text ?? "").trim();
  if (el.getAttribute("data-mech-text") === label) return;
  el.setAttribute("data-mech-text", label);
  el.setAttribute("aria-label", label);
  el.innerHTML = renderMechTitleHtml(label);
}

export function initMechTitles(root: Document | Element = document): void {
  if (!root?.querySelectorAll) return;
  for (const el of root.querySelectorAll("[data-mech-title]")) {
    const label = el.getAttribute("data-mech-title") || el.textContent || "";
    updateMechTitle(el, label);
  }
}
