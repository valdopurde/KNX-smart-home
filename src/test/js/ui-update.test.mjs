import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { collectReloadAssetUrls, normalizeUiHash, normalizeUiVersion, shouldShowUiUpdate } from "../../main/resources/static/js/ui.js";

describe("UI update version check", () => {
  it("normalizes placeholder and blank hashes to null", () => {
    assert.equal(normalizeUiHash(null), null);
    assert.equal(normalizeUiHash(""), null);
    assert.equal(normalizeUiHash("   "), null);
    assert.equal(normalizeUiHash("__UI_HASH__"), null);
    assert.equal(normalizeUiHash(" a1b2c3d4 "), "a1b2c3d4");
  });

  it("normalizes UI version labels regardless of whether version number changed", () => {
    assert.equal(normalizeUiVersion(null), null);
    assert.equal(normalizeUiVersion("   "), null);
    assert.equal(normalizeUiVersion(" v1.5 "), "v1.5");
  });

  it("prompts only when client and server hashes differ and server hash was not dismissed", () => {
    assert.equal(shouldShowUiUpdate("aaaa1111", "aaaa1111", null), false);
    assert.equal(shouldShowUiUpdate(null, "bbbb2222", null), false);
    assert.equal(shouldShowUiUpdate("aaaa1111", null, null), false);
    assert.equal(shouldShowUiUpdate("aaaa1111", "bbbb2222", null), true);
    assert.equal(shouldShowUiUpdate("aaaa1111", "bbbb2222", "bbbb2222"), false);
    // A newer deploy after dismissing an earlier one prompts again
    assert.equal(shouldShowUiUpdate("aaaa1111", "cccc3333", "bbbb2222"), true);
  });

  it("collects deduplicated same-origin CSS/JS URLs (both bare and versioned) plus root", () => {
    const urls = collectReloadAssetUrls("http://server.local", [
      "http://server.local/css/base.css?v=1111",
      "http://server.local/js/main.js?v=1111",
      "http://server.local/js/dashboard.js",
      "http://server.local/api/state?slim=1",
      "https://example.com/js/external.js",
      "/css/views.css?v=1111"
    ]);
    assert.deepEqual(urls, [
      "/",
      "/css/base.css",
      "/css/base.css?v=1111",
      "/js/main.js",
      "/js/main.js?v=1111",
      "/js/dashboard.js",
      "/css/views.css",
      "/css/views.css?v=1111"
    ]);
  });
});
