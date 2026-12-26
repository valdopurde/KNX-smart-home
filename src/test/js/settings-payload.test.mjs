import { describe, it } from "node:test";
import assert from "node:assert/strict";
import { MODE_DEFS, buildModeSettingsPayload, fieldShouldApply } from "../../main/resources/static/js/settings/vallox-modes.js";

const coolingDef = MODE_DEFS.find((d) => d.id === "cooling");
const fanField = coolingDef.fields.find((f) => f.key === "fanSpeedPct");
const tempField = coolingDef.fields.find((f) => f.key === "targetTempC");

describe("Vallox settings Cooling profile payload diffing", () => {
  it("uses a single fanSpeedPct slider targeting both extract and supply registers", () => {
    assert.deepEqual(fanField.liveKeys, ["extraExtractFanPct", "extraSupplyFanPct"]);
  });

  it("does not emit fanSpeedPct when live extract/supply are uneven and only targetTempC was edited", () => {
    const vallox = { extraExtractFanPct: 54, extraSupplyFanPct: 46, extraTargetTempC: 5.0 };
    const st = {
      draft: { fanSpeedPct: 50, targetTempC: 7.5 },
      touchedFields: new Set(["targetTempC"])
    };

    assert.equal(fieldShouldApply(fanField, st.draft.fanSpeedPct, false, vallox), false);
    assert.deepEqual(buildModeSettingsPayload(coolingDef, st, vallox), {
      mode: "cooling",
      targetTempC: 7.5
    });
  });

  it("emits fanSpeedPct when the user adjusts the single slider on default 48/48 registers", () => {
    const vallox = { extraExtractFanPct: 48, extraSupplyFanPct: 48, extraTargetTempC: 5.0 };
    const st = {
      draft: { fanSpeedPct: 55, targetTempC: 5.0 },
      touchedFields: new Set(["fanSpeedPct"])
    };

    assert.deepEqual(buildModeSettingsPayload(coolingDef, st, vallox), {
      mode: "cooling",
      fanSpeedPct: 55
    });
  });

  it("emits fanSpeedPct when the user explicitly touches the slider to equalize uneven live registers", () => {
    const vallox = { extraExtractFanPct: 54, extraSupplyFanPct: 46, extraTargetTempC: 5.0 };
    const st = {
      draft: { fanSpeedPct: 48, targetTempC: 5.0 },
      touchedFields: new Set(["fanSpeedPct"])
    };

    assert.deepEqual(buildModeSettingsPayload(coolingDef, st, vallox), {
      mode: "cooling",
      fanSpeedPct: 48
    });
  });
});

describe("Vallox settings Boost mode payload diffing", () => {
  const boostDef = MODE_DEFS.find((d) => d.id === "boost");

  it("defines fanSpeedPct (20513) and targetTempC (20514) fields", () => {
    assert.ok(boostDef, "boost MODE_DEF should exist");
    const boostFan = boostDef.fields.find((f) => f.key === "fanSpeedPct");
    const boostTemp = boostDef.fields.find((f) => f.key === "targetTempC");
    assert.equal(boostFan.liveKey, "boostSpeedPct");
    assert.equal(boostFan.min, 10);
    assert.equal(boostFan.max, 100);
    assert.equal(boostTemp.liveKey, "boostTargetTempC");
    assert.equal(boostTemp.min, 5);
    assert.equal(boostTemp.max, 18);
  });

  it("emits only modified Boost fields", () => {
    const vallox = { boostSpeedPct: 74, boostTargetTempC: 15.0 };
    const st = {
      draft: { fanSpeedPct: 80, targetTempC: 15.0 },
      touchedFields: new Set(["fanSpeedPct"])
    };
    assert.deepEqual(buildModeSettingsPayload(boostDef, st, vallox), {
      mode: "boost",
      fanSpeedPct: 80
    });

    const stBoth = {
      draft: { fanSpeedPct: 80, targetTempC: 16.5 },
      touchedFields: new Set(["fanSpeedPct", "targetTempC"])
    };
    assert.deepEqual(buildModeSettingsPayload(boostDef, stBoth, vallox), {
      mode: "boost",
      fanSpeedPct: 80,
      targetTempC: 16.5
    });
  });
});
