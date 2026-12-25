import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { isSseActivityStale } from "../../main/resources/static/js/core/api.js";

describe("SSE visible-tab watchdog staleness check", () => {
  it("returns false when neither activity nor start timestamp is recorded", () => {
    assert.equal(isSseActivityStale(0, 0, 200_000), false);
  });

  it("stays fresh while 60s heartbeats or events arrive within the default 150s threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 150_000), false);
    assert.equal(isSseActivityStale(90_000, 10_000, 240_000), false);
  });

  it("flags silent drops when no activity arrives beyond the default 150s threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 240_001), true);
  });

  it("uses startedAtMs after reconnect so a newly started stream is not immediately re-flagged", () => {
    // Previous activity was 3 minutes ago, but reconnect just started 5s ago
    assert.equal(isSseActivityStale(10_000, 190_000, 195_000), false);
    // If the reconnected stream never opens or receives pings for > 150s, it becomes stale again
    assert.equal(isSseActivityStale(10_000, 190_000, 340_001), true);
  });

  it("respects custom staleness thresholds when provided", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 140_000, 50_000), false);
    assert.equal(isSseActivityStale(90_000, 10_000, 140_001, 50_000), true);
  });
});
