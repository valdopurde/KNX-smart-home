import { describe, it } from "node:test";
import assert from "node:assert/strict";
import {
  HEATING_EUR_PER_MINUTE,
  VALLOX_HEATING_EUR_PER_KWH,
  buildMonthlyCostSeries,
  formatAxisEur,
  formatHeatingMinutesDisplay,
  formatValloxHeatingDisplay
} from "../../main/resources/static/js/views/cost-chart.js";
import {
  formatCo2SensorDisplay,
  formatServerDisplay,
  formatUptime,
  formatValloxFaultDiagnostics,
  formatValloxFilterDisplay,
  formatValloxHeatExchangerEfficiency,
  renderGatewayInfo
} from "../../main/resources/static/js/views/gateway-info.js";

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

    assert.equal(res.badgeClass, "pill-ok hidden");
    assert.equal(res.badgeText, "Connected");
    const byKey = Object.fromEntries(res.rows);
    assert.equal("Sensor" in byKey, false);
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

    assert.equal(res.badgeClass, "pill-muted hidden");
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

describe("Vallox card heat exchanger efficiency display", () => {
  it("calculates combined efficiency as the average of supply and exhaust efficiency with hover breakdown", () => {
    const res = formatValloxHeatExchangerEfficiency({
      cellState: 0,
      cellStateLabel: "Heat recovery",
      outdoorAirTempC: 11.5,
      extractAirTempC: 22.2,
      supplyCellAirTempC: 21.4,
      supplyAirTempC: 21.3,
      exhaustAirTempC: 12.6
    });

    assert.equal(res.label, "91.1 %");
    assert.equal(res.tooltip, "Supply Efficiency: 92.5 %\nExhaust Efficiency: 89.7 %");
  });

  it("prefers post-cell supply air temp over post-heater supply air temp and falls back to supplyAirTempC", () => {
    const withCellTemp = formatValloxHeatExchangerEfficiency({
      cellState: 0,
      outdoorAirTempC: 0.0,
      extractAirTempC: 20.0,
      supplyCellAirTempC: 16.0,
      supplyAirTempC: 19.0,
      exhaustAirTempC: 4.0
    });
    assert.equal(withCellTemp.label, "80.0 %");
    assert.equal(withCellTemp.tooltip, "Supply Efficiency: 80.0 %\nExhaust Efficiency: 80.0 %");

    const fallbackSupply = formatValloxHeatExchangerEfficiency({
      cellState: 0,
      outdoorAirTempC: 0.0,
      extractAirTempC: 20.0,
      supplyAirTempC: 17.0,
      exhaustAirTempC: 5.0
    });
    assert.equal(fallbackSupply.label, "80.0 %");
    assert.equal(fallbackSupply.tooltip, "Supply Efficiency: 85.0 %\nExhaust Efficiency: 75.0 %");
  });

  it("handles cool recovery mode when outdoor air is warmer than extract air", () => {
    const res = formatValloxHeatExchangerEfficiency({
      cellState: 1,
      cellStateLabel: "Cool recovery",
      outdoorAirTempC: 28.0,
      extractAirTempC: 22.0,
      supplyCellAirTempC: 23.2,
      exhaustAirTempC: 26.8
    });

    assert.equal(res.label, "80.0 %");
    assert.equal(res.tooltip, "Supply Efficiency: 80.0 %\nExhaust Efficiency: 80.0 %");
  });

  it("shows dash without tooltip when cell is in bypass mode", () => {
    const byCode = formatValloxHeatExchangerEfficiency({
      cellState: 2,
      cellStateLabel: "Bypass",
      outdoorAirTempC: 11.5,
      extractAirTempC: 22.2,
      supplyCellAirTempC: 12.0,
      exhaustAirTempC: 21.8
    });
    assert.equal(byCode.label, "—");
    assert.equal(byCode.tooltip, "");
    assert.equal(byCode.efficiencyPct, null);

    const byLabel = formatValloxHeatExchangerEfficiency({
      cellStateLabel: "Bypass",
      outdoorAirTempC: 11.5,
      extractAirTempC: 22.2,
      supplyCellAirTempC: 12.0,
      exhaustAirTempC: 21.8
    });
    assert.equal(byLabel.label, "—");
    assert.equal(byLabel.tooltip, "");
  });

  it("shows dash without tooltip when temperatures are missing or deltaT < 1 °C, and clamps 0..100%", () => {
    const missing = formatValloxHeatExchangerEfficiency({ cellState: 0, outdoorAirTempC: 5.0 });
    assert.equal(missing.label, "—");
    assert.equal(missing.tooltip, "");

    const tinyDelta = formatValloxHeatExchangerEfficiency({
      cellState: 0,
      outdoorAirTempC: 21.5,
      extractAirTempC: 22.0,
      supplyCellAirTempC: 21.9,
      exhaustAirTempC: 21.6
    });
    assert.equal(tinyDelta.label, "—");
    assert.equal(tinyDelta.tooltip, "");

    const clamped = formatValloxHeatExchangerEfficiency({
      cellState: 0,
      outdoorAirTempC: 10.0,
      extractAirTempC: 20.0,
      supplyCellAirTempC: 21.0,
      exhaustAirTempC: 22.0
    });
    assert.equal(clamped.label, "50.0 %");
    assert.equal(clamped.tooltip, "Supply Efficiency: 100.0 %\nExhaust Efficiency: 0.0 %");
    assert.equal(clamped.cls, "is-eff-low");
    assert.equal(missing.cls, "");
    assert.equal(tinyDelta.cls, "");
  });

  it("assigns efficiency color classes at >=80 (good), 75..<80 (warn), and <75 (low)", () => {
    const makeSample = (pct) => formatValloxHeatExchangerEfficiency({
      cellState: 0,
      outdoorAirTempC: 0.0,
      extractAirTempC: 100.0,
      supplyCellAirTempC: pct,
      exhaustAirTempC: 100.0 - pct
    });

    assert.equal(makeSample(91.1).cls, "is-eff-good");
    assert.equal(makeSample(80.0).cls, "is-eff-good");
    assert.equal(makeSample(79.96).cls, "is-eff-good"); // displays as 80.0 %
    assert.equal(makeSample(79.9).cls, "is-eff-warn");
    assert.equal(makeSample(77.5).cls, "is-eff-warn");
    assert.equal(makeSample(75.0).cls, "is-eff-warn");
    assert.equal(makeSample(74.96).cls, "is-eff-warn"); // displays as 75.0 %
    assert.equal(makeSample(74.9).cls, "is-eff-low");
    assert.equal(makeSample(62.0).cls, "is-eff-low");

    const bypass = formatValloxHeatExchangerEfficiency({
      cellState: 2,
      cellStateLabel: "Bypass",
      outdoorAirTempC: 0.0,
      extractAirTempC: 20.0,
      supplyCellAirTempC: 16.0,
      exhaustAirTempC: 4.0
    });
    assert.equal(bypass.cls, "");
  });

  it("renders Cell Efficiency under Vallox General with color class, tooltip in recovery, and dash in bypass", () => {
    const prevDocument = globalThis.document;
    const elements = new Map();
    const makeEl = () => ({ className: "", textContent: "", innerHTML: "" });
    for (const id of [
      "info-baos-badge",
      "info-tunnel-badge",
      "info-vallox-badge",
      "baos-info-dl",
      "tunnel-info-dl",
      "monthly-cost-chart",
      "cost-chart-sub",
      "info-shelly-badge",
      "shelly-info-dl",
      "info-co2-badge",
      "co2-info-dl",
      "server-info-dl",
      "info-vallox-endpoint",
      "vallox-general-grid",
      "vallox-modes-grid"
    ]) {
      elements.set(id, makeEl());
    }
    globalThis.document = { getElementById: (id) => elements.get(id) ?? null };
    try {
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          profile: "Home",
          cellState: 0,
          cellStateLabel: "Heat recovery",
          outdoorAirTempC: 11.5,
          extractAirTempC: 22.2,
          supplyCellAirTempC: 21.4,
          supplyAirTempC: 21.3,
          exhaustAirTempC: 12.6
        }
      );
      const recoveryHtml = elements.get("vallox-general-grid").innerHTML;
      assert.match(recoveryHtml, /Cell Efficiency/);
      assert.match(recoveryHtml, /<div class="vallox-stat-val is-eff-good">/);
      assert.match(recoveryHtml, /data-tooltip="Supply Efficiency: 92\.5 %\nExhaust Efficiency: 89\.7 %"/);
      assert.match(recoveryHtml, />91\.1 %<\/span>/);

      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          profile: "Home",
          cellState: 0,
          cellStateLabel: "Heat recovery",
          outdoorAirTempC: 0.0,
          extractAirTempC: 20.0,
          supplyCellAirTempC: 15.5,
          exhaustAirTempC: 4.5
        }
      );
      assert.match(elements.get("vallox-general-grid").innerHTML, /<div class="vallox-stat-val is-eff-warn">.*>77\.5 %<\/span>/s);

      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          profile: "Home",
          cellState: 0,
          cellStateLabel: "Heat recovery",
          outdoorAirTempC: 0.0,
          extractAirTempC: 20.0,
          supplyCellAirTempC: 14.0,
          exhaustAirTempC: 6.0
        }
      );
      assert.match(elements.get("vallox-general-grid").innerHTML, /<div class="vallox-stat-val is-eff-low">.*>70\.0 %<\/span>/s);

      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          profile: "Cooling (20m)",
          cellState: 2,
          cellStateLabel: "Bypass",
          outdoorAirTempC: 11.5,
          extractAirTempC: 22.2,
          supplyCellAirTempC: 12.0,
          supplyAirTempC: 12.0,
          exhaustAirTempC: 21.8
        }
      );
      const bypassHtml = elements.get("vallox-general-grid").innerHTML;
      assert.match(bypassHtml, /<div class="vallox-stat-label">Cell Efficiency<\/div>\s*<div class="vallox-stat-val ">—<\/div>/);
      assert.doesNotMatch(bypassHtml, /Supply Efficiency:/);
    } finally {
      globalThis.document = prevDocument;
    }
  });
});

describe("Info tab Server card display", () => {
  it("formats uptime across seconds, minutes, hours, and days", () => {
    assert.equal(formatUptime(0), "0s");
    assert.equal(formatUptime(45), "45s");
    assert.equal(formatUptime(60), "1m");
    assert.equal(formatUptime(3599), "59m");
    assert.equal(formatUptime(3600), "1h 0m");
    assert.equal(formatUptime(6 * 3600 + 22 * 60 + 5), "6h 22m");
    assert.equal(formatUptime(14 * 86400 + 6 * 3600 + 22 * 60), "14d 6h 22m");
    assert.equal(formatUptime(-1), "—");
    assert.equal(formatUptime(null), "—");
  });

  it("formats Endpoint, Clients, CPU Temp, Uptime, and Free Memory rows without UI Build", () => {
    const rows = formatServerDisplay({
      endpoint: "192.168.0.105",
      clients: 2,
      uiHash: "a1b2c3d4e5f60708",
      cpuTempC: 47.2,
      uptimeSeconds: 14 * 86400 + 6 * 3600 + 22 * 60,
      freeMemoryMb: 612,
      totalMemoryMb: 923
    });

    assert.deepEqual(rows, [
      { label: "Endpoint", value: "192.168.0.105" },
      { label: "Clients", value: "2" },
      { label: "CPU Temp", value: "47.2 °C" },
      { label: "Uptime", value: "14d 6h 22m" },
      { label: "Free Memory", value: "612 / 923 MB" }
    ]);
  });

  it("falls back cleanly when endpoint, host metrics, or total memory are unavailable", () => {
    const partial = formatServerDisplay({
      endpoint: "   ",
      clients: 1,
      uiHash: "deadbeef12345678",
      cpuTempC: null,
      uptimeSeconds: null,
      freeMemoryMb: 512,
      totalMemoryMb: null
    });
    const byLabel = Object.fromEntries(partial.map((r) => [r.label, r.value]));
    assert.equal(byLabel["Endpoint"], "—");
    assert.equal(byLabel["UI Build"], undefined);
    assert.equal(byLabel["CPU Temp"], "—");
    assert.equal(byLabel["Uptime"], "—");
    assert.equal(byLabel["Free Memory"], "512 MB");

    const empty = formatServerDisplay({});
    const emptyByLabel = Object.fromEntries(empty.map((r) => [r.label, r.value]));
    assert.equal(emptyByLabel["Endpoint"], "—");
    assert.equal(emptyByLabel["Clients"], "—");
    assert.equal(emptyByLabel["UI Build"], undefined);
    assert.equal(emptyByLabel["CPU Temp"], "—");
    assert.equal(emptyByLabel["Uptime"], "—");
    assert.equal(emptyByLabel["Free Memory"], "—");
  });

  it("renders server endpoint, clients, CPU temp, uptime, and free memory into server-info-dl", () => {
    const prevDocument = globalThis.document;
    const elements = new Map();
    const makeEl = () => ({ className: "", textContent: "", innerHTML: "" });
    for (const id of [
      "info-baos-badge",
      "info-tunnel-badge",
      "info-vallox-badge",
      "baos-info-dl",
      "tunnel-info-dl",
      "monthly-cost-chart",
      "cost-chart-sub",
      "info-shelly-badge",
      "shelly-info-dl",
      "info-co2-badge",
      "co2-info-dl",
      "server-info-dl",
      "info-vallox-endpoint",
      "vallox-general-grid",
      "vallox-modes-grid"
    ]) {
      elements.set(id, makeEl());
    }
    globalThis.document = { getElementById: (id) => elements.get(id) ?? null };
    try {
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        { connected: true },
        { connected: true },
        {
          endpoint: "192.168.0.105",
          clients: 3,
          uiHash: "0123456789abcdef",
          cpuTempC: 48.5,
          uptimeSeconds: 3 * 86400 + 4 * 3600 + 15 * 60,
          freeMemoryMb: 598,
          totalMemoryMb: 923
        },
        { connected: true }
      );
      const html = elements.get("server-info-dl").innerHTML;
      assert.ok(html.startsWith("<dt>Endpoint</dt><dd>192.168.0.105</dd>"), `Expected Endpoint as first row, got: ${html}`);
      assert.match(html, /<dt>Clients<\/dt><dd>3<\/dd>/);
      assert.doesNotMatch(html, /UI Build/);
      assert.doesNotMatch(html, /0123456789abcdef/);
      assert.match(html, /<dt>CPU Temp<\/dt><dd>48\.5 °C<\/dd>/);
      assert.match(html, /<dt>Uptime<\/dt><dd>3d 4h 15m<\/dd>/);
      assert.match(html, /<dt>Free Memory<\/dt><dd>598 \/ 923 MB<\/dd>/);
    } finally {
      globalThis.document = prevDocument;
    }
  });
});

describe("Vallox card filter reminder and fault diagnostics display", () => {
  it("formats remaining filter days, overdue state, reminder off, and missing filter metadata", () => {
    const upcoming = formatValloxFilterDisplay({
      filterChangedDate: "2026-11-09",
      filterNextChangeDate: "2027-02-07",
      filterChangeIntervalDays: 90,
      remainingFilterDays: 57,
      filterReminderEnabled: true,
      filterChangeDue: false
    });
    assert.equal(upcoming.label, "57 days");
    assert.equal(upcoming.cls, "");
    assert.equal(upcoming.tooltip, "Last changed: 2026-11-09\nNext change: 2027-02-07\nInterval: 90 days");

    const due = formatValloxFilterDisplay({
      filterChangedDate: "2026-05-31",
      filterNextChangeDate: "2026-11-27",
      filterChangeIntervalDays: 180,
      remainingFilterDays: 0,
      filterReminderEnabled: true,
      filterChangeDue: true
    });
    assert.equal(due.label, "Change due");
    assert.equal(due.cls, "is-warn");
    assert.match(due.tooltip, /Next change: 2026-11-27/);

    const off = formatValloxFilterDisplay({
      filterChangedDate: "2026-05-31",
      filterNextChangeDate: "2026-11-27",
      filterChangeIntervalDays: 180,
      remainingFilterDays: 0,
      filterReminderEnabled: false,
      filterChangeDue: false
    });
    assert.equal(off.label, "Reminder off");
    assert.equal(off.cls, "");

    assert.equal(formatValloxFilterDisplay({}).label, "—");
  });

  it("sorts active faults before historical faults and renders detailed fault diagnostics in Vallox Info card", () => {
    const diag = formatValloxFaultDiagnostics({
      connected: true,
      limpMode: true,
      hasActiveFault: true,
      faults: [
        {
          slot: 0,
          code: 23,
          message: "Low supply air temperature",
          severity: 2,
          severityLabel: "Mild",
          severe: false,
          status: 2,
          statusLabel: "Solved",
          active: false,
          solved: true,
          count: 1,
          firstDate: "2026-11-15",
          lastDate: "2026-11-15"
        },
        {
          slot: 1,
          code: 1,
          message: "Extract air fan",
          severity: 1,
          severityLabel: "Severe",
          severe: true,
          status: 1,
          statusLabel: "Active",
          active: true,
          solved: false,
          count: 3,
          firstDate: "2026-12-10",
          lastDate: "2026-12-12"
        }
      ]
    });

    assert.equal(diag.hasActiveFault, true);
    assert.equal(diag.activeCount, 1);
    assert.equal(diag.items.length, 2);
    assert.equal(diag.items[0].code, 1);
    assert.equal(diag.items[0].statusClass, "pill-err");
    assert.equal(diag.items[1].code, 23);
    assert.equal(diag.items[1].statusClass, "pill-muted");

    const prevDocument = globalThis.document;
    const elements = new Map();
    const makeEl = () => ({ className: "", textContent: "", innerHTML: "" });
    for (const id of [
      "info-baos-badge",
      "info-tunnel-badge",
      "info-vallox-badge",
      "baos-info-dl",
      "tunnel-info-dl",
      "monthly-cost-chart",
      "cost-chart-sub",
      "info-shelly-badge",
      "shelly-info-dl",
      "info-co2-badge",
      "co2-info-dl",
      "server-info-dl",
      "info-vallox-endpoint",
      "vallox-general-grid",
      "vallox-faults-section",
      "vallox-modes-grid"
    ]) {
      elements.set(id, makeEl());
    }
    globalThis.document = { getElementById: (id) => elements.get(id) ?? null };
    try {
      // Healthy Vallox
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          filterChangedDate: "2026-11-09",
          filterNextChangeDate: "2027-02-07",
          filterChangeIntervalDays: 90,
          remainingFilterDays: 57,
          filterReminderEnabled: true,
          filterChangeDue: false,
          limpMode: false,
          hasActiveFault: false,
          faults: []
        }
      );
      assert.match(elements.get("vallox-general-grid").innerHTML, />57 days<\/span>/);
      assert.match(elements.get("vallox-faults-section").innerHTML, /No active or recorded faults/);

      // Faulty Vallox with limp mode + active and solved faults
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        {
          connected: true,
          filterChangedDate: "2026-05-31",
          filterNextChangeDate: "2026-11-27",
          filterChangeIntervalDays: 180,
          remainingFilterDays: 0,
          filterReminderEnabled: true,
          filterChangeDue: true,
          limpMode: true,
          hasActiveFault: true,
          faults: [
            {
              slot: 0,
              code: 1,
              message: "Extract air fan",
              severity: 1,
              severityLabel: "Severe",
              severe: true,
              status: 1,
              statusLabel: "Active",
              active: true,
              solved: false,
              count: 3,
              firstDate: "2026-12-10",
              lastDate: "2026-12-12"
            }
          ]
        }
      );
      assert.match(elements.get("vallox-general-grid").innerHTML, /Change due/);
      const faultHtml = elements.get("vallox-faults-section").innerHTML;
      assert.match(faultHtml, /Critical Fault/);
      assert.match(faultHtml, /Extract air fan/);
      assert.match(faultHtml, /#1/);
      assert.match(faultHtml, /Severe/);
      assert.match(faultHtml, /Active/);
      assert.match(faultHtml, /Occurrences: 3 · First: 2026-12-10 · Latest: 2026-12-12/);
    } finally {
      globalThis.document = prevDocument;
    }
  });
});

describe("Info tab card status pills visibility", () => {
  it("hides OK/non-error status pills and Vallox mode Active pills, showing pills only on error", () => {
    const prevDocument = globalThis.document;
    const elements = new Map();
    const makeEl = () => ({ className: "", textContent: "", innerHTML: "" });
    for (const id of [
      "info-baos-badge",
      "info-tunnel-badge",
      "info-vallox-badge",
      "baos-info-dl",
      "tunnel-info-dl",
      "monthly-cost-chart",
      "cost-chart-sub",
      "info-shelly-badge",
      "shelly-info-dl",
      "info-co2-badge",
      "co2-info-dl",
      "server-info-dl",
      "info-vallox-endpoint",
      "vallox-general-grid",
      "vallox-faults-section",
      "vallox-modes-grid"
    ]) {
      elements.set(id, makeEl());
    }
    globalThis.document = { getElementById: (id) => elements.get(id) ?? null };
    try {
      // All healthy / active mode -> all 5 card badges hidden, no Active pill on Vallox mode cards
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        { connected: true, state: 0, profile: "Home" },
        { connected: true, polling: false, error: null },
        {},
        { connected: true, error: null }
      );
      assert.equal(elements.get("info-vallox-badge").className, "pill pill-ok hidden");
      assert.equal(elements.get("info-shelly-badge").className, "pill pill-ok hidden");
      assert.equal(elements.get("info-co2-badge").className, "pill pill-ok hidden");
      assert.equal(elements.get("info-baos-badge").className, "pill pill-ok hidden");
      assert.equal(elements.get("info-tunnel-badge").className, "pill pill-ok hidden");
      const modesHtml = elements.get("vallox-modes-grid").innerHTML;
      assert.match(modesHtml, /vallox-mode-card is-active/);
      assert.doesNotMatch(modesHtml, /class="pill /);
      assert.doesNotMatch(modesHtml, /Active/);

      // Non-error Shelly polling & CO2 waiting -> still hidden
      renderGatewayInfo(
        { connected: true },
        { connected: true },
        { connected: true, boostActive: true, boostTimerMinutes: 15 },
        { connected: true, polling: true, error: null },
        {},
        { connected: false, error: null }
      );
      assert.equal(elements.get("info-shelly-badge").className, "pill pill-ok hidden");
      assert.equal(elements.get("info-co2-badge").className, "pill pill-muted hidden");
      assert.doesNotMatch(elements.get("vallox-modes-grid").innerHTML, /class="pill /);

      // Error / offline states -> all 5 card badges shown as Offline error pills
      renderGatewayInfo(
        { connected: false, error: "Connection refused" },
        { connected: false, error: "Timeout" },
        { connected: false, error: "WS closed" },
        { connected: false, error: "HTTP 500" },
        {},
        { connected: false, error: "I2C read failed" }
      );
      for (const id of [
        "info-vallox-badge",
        "info-shelly-badge",
        "info-co2-badge",
        "info-baos-badge",
        "info-tunnel-badge"
      ]) {
        assert.equal(elements.get(id).className, "pill pill-err", `${id} should be visible on error`);
        assert.equal(elements.get(id).textContent, "Offline", `${id} should show Offline on error`);
      }
    } finally {
      globalThis.document = prevDocument;
    }
  });
});
