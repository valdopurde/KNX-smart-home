import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { buildTabUrl, readTabFromUrl, themeColorFor } from "../../main/ts/core/dom.ts";

describe("Tab URL parameter & theme color helpers", () => {
  it("reads trimmed tab name from query string", () => {
    assert.equal(readTabFromUrl(""), null);
    assert.equal(readTabFromUrl("?foo=bar"), null);
    assert.equal(readTabFromUrl("?tab="), null);
    assert.equal(readTabFromUrl("?tab=timers"), "timers");
    assert.equal(readTabFromUrl("?a=1&tab=settings&b=2"), "settings");
  });

  it("builds clean root URL for dashboard and preserves non-dashboard tab param", () => {
    assert.equal(buildTabUrl("dashboard", "http://192.168.0.72/?tab=timers"), "/");
    assert.equal(buildTabUrl("timers", "http://192.168.0.72/"), "/?tab=timers");
    assert.equal(buildTabUrl("bus", "http://192.168.0.72/?tab=timers#top"), "/?tab=bus#top");
    assert.equal(buildTabUrl("dashboard", "http://192.168.0.72/?foo=1&tab=bus"), "/?foo=1");
  });

  it("maps dark and light themes to exact surface colors", () => {
    assert.equal(themeColorFor("dark"), "#111312");
    assert.equal(themeColorFor("light"), "#e2e4df");
    assert.equal(themeColorFor("unknown"), "#111312");
  });

  it("defines light-mode tooltip surface, ink, and shadow tokens for graph and floating tooltips", () => {
    const tokensCss = readFileSync(new URL("../../main/resources/static/css/tokens.css", import.meta.url), "utf8");
    const scheduleCss = readFileSync(new URL("../../main/resources/static/css/schedule.css", import.meta.url), "utf8");
    const componentsCss = readFileSync(new URL("../../main/resources/static/css/components.css", import.meta.url), "utf8");

    const lightBlockMatch = tokensCss.match(/\[data-theme="light"\]\s*\{([\s\S]*?)\}/);
    assert.ok(lightBlockMatch, "tokens.css must define [data-theme=\"light\"]");
    const lightBlock = lightBlockMatch[1];

    const bgMatch = lightBlock.match(/--tooltip-bg:\s*#([0-9a-f]{6})/i);
    const textMatch = lightBlock.match(/--tooltip-text:\s*#([0-9a-f]{6})/i);
    assert.ok(bgMatch, "light theme must define hex --tooltip-bg");
    assert.ok(textMatch, "light theme must define hex --tooltip-text");

    const luma = (hex) => {
      const n = parseInt(hex, 16);
      const r = (n >> 16) & 255;
      const g = (n >> 8) & 255;
      const b = n & 255;
      return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    };
    assert.ok(luma(bgMatch[1]) > 200, "light theme --tooltip-bg must be light");
    assert.ok(luma(textMatch[1]) < 60, "light theme --tooltip-text must be dark");
    assert.match(lightBlock, /--tooltip-shadow:/);

    assert.match(scheduleCss, /\.schedule-tooltip\s*\{[\s\S]*?background:\s*var\(--tooltip-bg\);[\s\S]*?color:\s*var\(--tooltip-text\);[\s\S]*?box-shadow:\s*var\(--tooltip-shadow\);/);
    assert.match(componentsCss, /\.floating-tooltip\s*\{[\s\S]*?background:\s*var\(--tooltip-bg\);[\s\S]*?color:\s*var\(--tooltip-text\);[\s\S]*?box-shadow:\s*var\(--tooltip-shadow\);/);
  });
});
