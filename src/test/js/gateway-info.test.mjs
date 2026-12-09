import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  HEATING_EUR_PER_MINUTE,
  VALLOX_HEATING_EUR_PER_KWH,
  formatHeatingMinutesDisplay,
  formatValloxHeatingDisplay
} from "../../main/resources/static/js/gateway-info.js";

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

describe("Vallox card heating energy display", () => {
  it("converts current month and previous three months from watt-minutes to kWh and calculates cost at 0.19783 €/kWh", () => {
    const res = formatValloxHeatingDisplay({
      heatingWattMinutesMonth: "2026-12",
      heatingWattMinutesCurrentMonth: 216000,
      heatingWattMinutesByMonth: {
        "2026-08": 999999,
        "2026-09": 185400,
        "2026-10": 412800,
        "2026-11": 648000,
        "2026-12": 216000
      }
    });

    assert.equal(VALLOX_HEATING_EUR_PER_KWH, 0.19783);
    assert.equal(res.label, "3.60 kWh");
    assert.equal(res.tooltip, "2026-11: 10.80 kWh\n2026-10: 6.88 kWh\n2026-09: 3.09 kWh");
    assert.equal(res.costLabel, "0.71 €");
    assert.equal(res.costTooltip, "2026-11: 2.14 €\n2026-10: 1.36 €\n2026-09: 0.61 €");
  });

  it("handles year rollover and fills unrecorded previous months with 0.00 kWh / 0.00 €", () => {
    const res = formatValloxHeatingDisplay({
      heatingWattMinutesMonth: "2027-02",
      heatingWattMinutesCurrentMonth: 0,
      heatingWattMinutesByMonth: {
        "2026-12": 60000
      }
    });

    assert.equal(res.label, "0.00 kWh");
    assert.equal(res.tooltip, "2027-01: 0.00 kWh\n2026-12: 1.00 kWh\n2026-11: 0.00 kWh");
    assert.equal(res.costLabel, "0.00 €");
    assert.equal(res.costTooltip, "2027-01: 0.00 €\n2026-12: 0.20 €\n2026-11: 0.00 €");
  });
});
