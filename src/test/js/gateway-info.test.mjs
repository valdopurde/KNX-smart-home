import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { HEATING_EUR_PER_MINUTE, formatHeatingMinutesDisplay } from "../../main/resources/static/js/gateway-info.js";

describe("KNX card heating minutes display", () => {
  it("shows current month minutes, estimated cost, and previous three months in hover tooltips", () => {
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

    assert.equal(HEATING_EUR_PER_MINUTE, 0.001225);
    assert.equal(res.label, "485 min");
    assert.equal(res.tooltip, "2026-11: 1420 min\n2026-10: 1180 min\n2026-09: 610 min");
    assert.equal(res.costLabel, "0.59 €");
    assert.equal(res.costTooltip, "2026-11: 1.74 €\n2026-10: 1.45 €\n2026-09: 0.75 €");
  });

  it("handles year rollover and fills unrecorded previous months with 0 min / 0.00 €", () => {
    const res = formatHeatingMinutesDisplay({
      heatingMinutesMonth: "2027-02",
      heatingMinutesCurrentMonth: 0,
      heatingMinutesByMonth: {
        "2026-12": 1800
      }
    });

    assert.equal(res.label, "0 min");
    assert.equal(res.tooltip, "2027-01: 0 min\n2026-12: 1800 min\n2026-11: 0 min");
    assert.equal(res.costLabel, "0.00 €");
    assert.equal(res.costTooltip, "2027-01: 0.00 €\n2026-12: 2.21 €\n2026-11: 0.00 €");
  });
});
