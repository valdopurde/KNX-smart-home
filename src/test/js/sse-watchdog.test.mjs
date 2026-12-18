import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { isSseActivityStale } from "../../main/resources/static/js/core/api.js";

describe("SSE visible-tab watchdog staleness check", () => {
  it("returns false when neither activity nor start timestamp is recorded", () => {
    assert.equal(isSseActivityStale(0, 0, 100_000, 50_000), false);
  });

  it("stays fresh while heartbeats or events arrive within the threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 110_000, 50_000), false);
    assert.equal(isSseActivityStale(90_000, 10_000, 140_000, 50_000), false);
  });

  it("flags silent drops when no activity arrives beyond the threshold", () => {
    assert.equal(isSseActivityStale(90_000, 10_000, 140_001, 50_000), true);
  });

  it("uses startedAtMs after reconnect so a newly started stream is not immediately re-flagged", () => {
    // Previous activity was 2 minutes ago, but reconnect just started 5s ago
    assert.equal(isSseActivityStale(10_000, 125_000, 130_000, 50_000), false);
    // If the reconnected stream never opens or receives pings for > 50s, it becomes stale again
    assert.equal(isSseActivityStale(10_000, 125_000, 175_001, 50_000), true);
  });
});
