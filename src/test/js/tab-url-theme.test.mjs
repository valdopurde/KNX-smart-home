import { describe, it } from "node:test";
import assert from "node:assert/strict";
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
});
