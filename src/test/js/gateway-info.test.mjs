import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  HEATING_EUR_PER_MINUTE,
  VALLOX_HEATING_EUR_PER_KWH,
  buildMonthlyCostSeries,
  formatAxisEur,
  formatCo2SensorDisplay,
  formatHeatingMinutesDisplay,
  formatValloxHeatingDisplay
} from "../../main/resources/static/js/gateway-info.js";

describe("KNX card heating hours display", () => {
  it("converts current month and previous three months from minutes to hours with estimated cost in hover tooltips", () => {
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
    assert.equal(res.label, "8.1 h");
    assert.equal(res.tooltip, "2026-11: 23.7 h\n2026-10: 19.7 h\n2026-09: 10.2 h");
    assert.equal(res.costLabel, "0.59 €");
    assert.equal(res.costTooltip, "2026-11: 1.74 €\n2026-10: 1.45 €\n2026-09: 0.75 €");
  });

  it("handles year rollover and fills unrecorded previous months with 0.0 h / 0.00 €", () => {
    const res = formatHeatingMinutesDisplay({
      heatingMinutesMonth: "2027-02",
      heatingMinutesCurrentMonth: 0,
      heatingMinutesByMonth: {
        "2026-12": 1800
      }
    });

    assert.equal(res.label, "0.0 h");
    assert.equal(res.tooltip, "2027-01: 0.0 h\n2026-12: 30.0 h\n2026-11: 0.0 h");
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

describe("Info tab monthly estimated heating cost chart", () => {
  it("sums KNX and Vallox monthly cost estimates with breakdown tooltips and nice Y-axis scale", () => {
    const series = buildMonthlyCostSeries(
      {
        heatingMinutesMonth: "2026-12",
        heatingMinutesByMonth: {
          "2026-09": 610,
          "2026-10": 1180,
          "2026-11": 1420,
          "2026-12": 485
        }
      },
      {
        heatingWattMinutesMonth: "2026-12",
        heatingWattMinutesByMonth: {
          "2026-09": 185400,
          "2026-10": 412800,
          "2026-11": 648000,
          "2026-12": 216000
        }
      }
    );

    assert.equal(series.currentMonth, "2026-12");
    assert.deepEqual(series.months.map((m) => m.ym), ["2026-09", "2026-10", "2026-11", "2026-12"]);
    assert.deepEqual(series.months.map((m) => m.label), ["Sep", "Oct", "Nov", "Dec"]);
    assert.equal(series.months[2].knxEur.toFixed(2), "1.74");
    assert.equal(series.months[2].valloxEur.toFixed(2), "2.14");
    assert.equal(series.months[2].totalEur.toFixed(2), "3.88");
    assert.equal(
      series.months[2].tooltip,
      "2026-11\nTotal: 3.88 €\nKNX: 1.74 € (23.7 h)\nVallox: 2.14 € (10.80 kWh)"
    );
    assert.equal(series.months[3].isCurrent, true);
    assert.equal(series.months[2].isCurrent, false);
    assert.equal(series.totalEur.toFixed(2), "9.35");
    assert.ok(series.maxEur >= series.months[2].totalEur);
    assert.equal(series.maxEur, series.yStep * 4);
  });

  it("fills gaps across year rollover, includes year suffix, and caps window to maxMonths", () => {
    const series = buildMonthlyCostSeries(
      {
        heatingMinutesMonth: "2027-02",
        heatingMinutesByMonth: {
          "2025-11": 100,
          "2026-11": 1000
        }
      },
      {
        heatingWattMinutesMonth: "2027-02",
        heatingWattMinutesByMonth: {
          "2027-01": 120000
        }
      },
      12
    );

    assert.equal(series.months.length, 12);
    assert.equal(series.months[0].ym, "2026-03");
    assert.equal(series.months[11].ym, "2027-02");
    assert.equal(series.months[0].label, "Mar '26");
    assert.equal(series.months[10].label, "Jan '27");
    assert.equal(series.months[8].knxMinutes, 1000);
    assert.equal(series.months[8].valloxWattMinutes, 0);
    assert.equal(series.months[9].totalEur, 0);
    assert.equal(series.months[10].knxMinutes, 0);
    assert.equal(series.months[10].valloxWattMinutes, 120000);
    assert.equal(series.months[10].totalEur.toFixed(2), "0.40");
  });

  it("handles all-zero history with a clean default 1 € scale and 4-month window", () => {
    const series = buildMonthlyCostSeries(
      { heatingMinutesMonth: "2026-12", heatingMinutesByMonth: {} },
      { heatingWattMinutesMonth: "2026-12", heatingWattMinutesByMonth: {} }
    );

    assert.equal(series.months.length, 4);
    assert.equal(series.maxEur, 1);
    assert.equal(series.yStep, 0.25);
    assert.equal(series.totalEur, 0);
  });

  it("formats fractional Y-axis steps like 2.5 € with 1 decimal place instead of uneven rounded integers", () => {
    // 6531 min * 0.001225 ≈ 8.00 € -> rawStep = 2.24 -> nice yStep = 2.5, maxEur = 10
    const series = buildMonthlyCostSeries(
      {
        heatingMinutesMonth: "2026-12",
        heatingMinutesByMonth: { "2026-12": 6531 }
      },
      { heatingWattMinutesMonth: "2026-12", heatingWattMinutesByMonth: {} }
    );

    assert.equal(series.yStep, 2.5);
    assert.equal(series.maxEur, 10);
    const ticks = [0, 1, 2, 3, 4].map((i) => formatAxisEur(i * series.yStep, series.yStep));
    assert.deepEqual(ticks, ["0.0 €", "2.5 €", "5.0 €", "7.5 €", "10.0 €"]);
    assert.equal(formatAxisEur(0.5, 0.25), "0.50 €");
    assert.equal(formatAxisEur(4, 2), "4 €");
  });
});

describe("Info tab CO2 sensor card display", () => {
  it("formats connected SCD30 sensor latest reading (CO2, temperature, humidity)", () => {
    const res = formatCo2SensorDisplay({
      connected: true,
      source: "SCD30 /dev/i2c-1",
      co2Ppm: 612.4,
      tempC: 22.15,
      rhPct: 44.3,
      lastReadAt: "2026-12-12T08:15:30Z",
      error: null
    });

    assert.equal(res.badgeClass, "pill-ok");
    assert.equal(res.badgeText, "Connected");
    const byKey = Object.fromEntries(res.rows);
    assert.equal(byKey["Sensor"], "SCD30 /dev/i2c-1");
    assert.equal(byKey["CO₂"], "612.4 ppm");
    assert.equal(byKey["Temperature"], "22.15 °C");
    assert.equal(byKey["Humidity"], "44.3 %");
    assert.notEqual(byKey["Last Read"], "—");
    assert.equal(byKey["Last Error"], "None");
  });

  it("shows Waiting state with dashes before the first sensor read completes", () => {
    const res = formatCo2SensorDisplay({
      connected: false,
      source: "SCD30 /dev/i2c-1",
      co2Ppm: null,
      tempC: null,
      rhPct: null,
      lastReadAt: null,
      error: null
    });

    assert.equal(res.badgeClass, "pill-muted");
    assert.equal(res.badgeText, "Waiting");
    const byKey = Object.fromEntries(res.rows);
    assert.equal(byKey["CO₂"], "—");
    assert.equal(byKey["Temperature"], "—");
    assert.equal(byKey["Humidity"], "—");
    assert.equal(byKey["Last Read"], "—");
    assert.equal(byKey["Last Error"], "None");
  });

  it("shows Offline badge and error while retaining the last successful reading", () => {
    const res = formatCo2SensorDisplay({
      connected: false,
      source: "SCD30 /dev/i2c-1",
      co2Ppm: 740.0,
      tempC: 21.8,
      rhPct: 45.0,
      lastReadAt: "2026-12-12T08:10:00Z",
      error: "I2C read timeout"
    });

    assert.equal(res.badgeClass, "pill-err");
    assert.equal(res.badgeText, "Offline");
    const byKey = Object.fromEntries(res.rows);
    assert.equal(byKey["CO₂"], "740.0 ppm");
    assert.equal(byKey["Temperature"], "21.80 °C");
    assert.equal(byKey["Humidity"], "45.0 %");
    assert.equal(byKey["Last Error"], "I2C read timeout");
  });
});
