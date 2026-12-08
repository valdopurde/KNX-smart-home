import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { formatHeatingMinutesDisplay } from "../../main/resources/static/js/gateway-info.js";

describe("KNX card heating minutes display", () => {
  it("shows current month minutes and previous three months in hover tooltip", () => {
    const res = formatHeatingMinutesDisplay({
      heatingMinutesMonth: "2026-12",
      heatingMinutesCurrentMonth: 485,
      heatingMinutesByMonth: {
        "2026-08": 999,
        "2026-09": 610,
        "2026-10": 1180,
        "2026-11": 1420,
        "2026-12": 485
      }
    });

    assert.equal(res.label, "485 min");
    assert.equal(res.tooltip, "2026-11: 1420 min\n2026-10: 1180 min\n2026-09: 610 min");
  });

  it("handles year rollover and fills unrecorded previous months with 0 min", () => {
    const res = formatHeatingMinutesDisplay({
      heatingMinutesMonth: "2027-02",
      heatingMinutesCurrentMonth: 0,
      heatingMinutesByMonth: {
        "2026-12": 1800
      }
    });

    assert.equal(res.label, "0 min");
    assert.equal(res.tooltip, "2027-01: 0 min\n2026-12: 1800 min\n2026-11: 0 min");
  });
});
