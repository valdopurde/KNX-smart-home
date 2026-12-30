package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Pure stateless rules for Vallox Cooling, Boost, and Fireplace status evaluation,
 * profile register diffing, and change detection.
 */
final class ValloxEvaluator {

    private static final double EPSILON = 1e-6;

    private ValloxEvaluator() {}

    static Map<Integer, Integer> buildStartCoolingWrites(ValloxProtocol.@Nullable ValloxData data, int durationMinutes) {
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        if (data == null || !data.extraTimerEnabled()) {
            writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER_ENABLED, 1);
        }
        if (data != null && data.isBoostActive()) {
            writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
        }
        if (data != null && data.isFireplaceActive()) {
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
        }
        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, durationMinutes);
        return writes;
    }

    static Map<Integer, Integer> buildStartBoostWrites(ValloxProtocol.@Nullable ValloxData data, int durationMinutes) {
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        if (data != null && data.extraTimerMinutes() > 0) {
            writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
        }
        if (data != null && data.isFireplaceActive()) {
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
        }
        writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, durationMinutes);
        return writes;
    }

    static Map<Integer, Integer> buildModeSettingsWrites(
            ValloxProtocol.ValloxData data,
            String normalizedMode,
            @Nullable Integer fanSpeedPct,
            @Nullable Integer extractFanPct,
            @Nullable Integer supplyFanPct,
            @Nullable Double targetTempC
    ) {
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        switch (normalizedMode) {
            case "home" -> {
                if (fanSpeedPct != null) {
                    int pct = validateFanPct("Home fan speed", fanSpeedPct, 10, 100);
                    if (data.homeSpeedPct() != pct) {
                        writes.put(ValloxProtocol.A_CYC_HOME_SPEED_SETTING, pct);
                    }
                }
                if (targetTempC != null) {
                    double t = ValloxProtocol.validateAndRoundTargetTempC(targetTempC);
                    if (Math.abs(data.homeTargetTempC() - t) > 0.05) {
                        writes.put(ValloxProtocol.A_CYC_HOME_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                    }
                }
            }
            case "away" -> {
                if (fanSpeedPct != null) {
                    int pct = validateFanPct("Away fan speed", fanSpeedPct, 10, 100);
                    if (data.awaySpeedPct() != pct) {
                        writes.put(ValloxProtocol.A_CYC_AWAY_SPEED_SETTING, pct);
                    }
                }
                if (targetTempC != null) {
                    double t = ValloxProtocol.validateAndRoundTargetTempC(targetTempC);
                    if (Math.abs(data.awayTargetTempC() - t) > 0.05) {
                        writes.put(ValloxProtocol.A_CYC_AWAY_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                    }
                }
            }
            case "boost" -> {
                if (fanSpeedPct != null) {
                    int pct = validateFanPct("Boost fan speed", fanSpeedPct, 10, 100);
                    if (data.boostSpeedPct() != pct) {
                        writes.put(ValloxProtocol.A_CYC_BOOST_SPEED_SETTING, pct);
                    }
                }
                if (targetTempC != null) {
                    double t = ValloxProtocol.validateAndRoundTargetTempC(targetTempC);
                    if (Math.abs(data.boostTargetTempC() - t) > 0.05) {
                        writes.put(ValloxProtocol.A_CYC_BOOST_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                    }
                }
            }
            case "cooling" -> {
                if (fanSpeedPct != null) {
                    int pct = validateFanPct("Cooling fan speed", fanSpeedPct, 10, 100);
                    if (data.extraExtractFanPct() != pct) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_EXTR_FAN, pct);
                    }
                    if (data.extraSupplyFanPct() != pct) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_SUPP_FAN, pct);
                    }
                } else {
                    if (extractFanPct != null) {
                        int pct = validateFanPct("Cooling extract fan", extractFanPct, 10, 100);
                        if (data.extraExtractFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_EXTRA_EXTR_FAN, pct);
                        }
                    }
                    if (supplyFanPct != null) {
                        int pct = validateFanPct("Cooling supply fan", supplyFanPct, 10, 100);
                        if (data.extraSupplyFanPct() != pct) {
                            writes.put(ValloxProtocol.A_CYC_EXTRA_SUPP_FAN, pct);
                        }
                    }
                }
                if (targetTempC != null) {
                    double t = ValloxProtocol.validateAndRoundTargetTempC(targetTempC);
                    if (Math.abs(data.extraTargetTempC() - t) > 0.05) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_AIR_TEMP_TARGET, ValloxProtocol.celsiusToCentiKelvin(t));
                    }
                }
            }
            case "fireplace" -> {
                if (extractFanPct != null || supplyFanPct != null) {
                    int nextExtract = extractFanPct != null
                            ? validateFanPct("Fireplace extract fan", extractFanPct, 0, 100)
                            : data.fireplaceExtractFanPct();
                    int nextSupply = supplyFanPct != null
                            ? validateFanPct("Fireplace supply fan", supplyFanPct, 0, 100)
                            : data.fireplaceSupplyFanPct();
                    if (nextSupply <= 0 || nextExtract > nextSupply) {
                        throw new IllegalArgumentException(
                                "Fireplace mode requires positive pressure "
                                        + "(supply fan must be > 0% and >= extract fan)");
                    }
                    if (extractFanPct != null && data.fireplaceExtractFanPct() != nextExtract) {
                        writes.put(ValloxProtocol.A_CYC_FIREPLACE_EXTR_FAN, nextExtract);
                    }
                    if (supplyFanPct != null && data.fireplaceSupplyFanPct() != nextSupply) {
                        writes.put(ValloxProtocol.A_CYC_FIREPLACE_SUPP_FAN, nextSupply);
                    }
                }
            }
            default -> throw new IllegalArgumentException(
                    "Unknown Vallox mode: " + normalizedMode + " (expected home, away, boost, cooling, or fireplace)");
        }
        return writes;
    }

    static ValloxModels.CoolingStatus evaluateCooling(
            ValloxProtocol.@Nullable ValloxData vallox,
            boolean valloxConnected,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        if (valloxConnected && vallox != null && vallox.extraTimerMinutes() > 0) {
            boolean indefinite = vallox.isExtraIndefinite();
            int mins = vallox.extraTimerMinutes();
            int extendMinutes = 0;
            if (!indefinite && mins < ValloxService.COOLING_MAX_MINUTES) {
                List<String> blockers = collectEligibilityReasons(
                        vallox, valloxConnected, false, states, discoveredRoomNames);
                if (blockers.isEmpty()) {
                    extendMinutes = Math.min(
                            ValloxService.COOLING_EXTEND_INCREMENT_MINUTES,
                            ValloxService.COOLING_MAX_MINUTES - mins);
                }
            }
            boolean canExtend = extendMinutes > 0;
            String label;
            if (indefinite) {
                label = "Cooling";
            } else if (canExtend) {
                label = "Cooling " + mins + "min | +" + extendMinutes;
            } else {
                label = "Cooling " + mins + "min";
            }
            return new ValloxModels.CoolingStatus(
                    ValloxService.STATE_RUNNING, mins, indefinite, label, List.of(), canExtend, extendMinutes);
        }

        List<String> reasons = collectEligibilityReasons(
                vallox, valloxConnected, true, states, discoveredRoomNames);

        String defaultLabel = "Cooling " + ValloxService.COOLING_DURATION_MINUTES + "min";
        if (reasons.isEmpty()) {
            return new ValloxModels.CoolingStatus(
                    ValloxService.STATE_ENABLED, 0, false, defaultLabel, List.of(), false, 0);
        }
        return new ValloxModels.CoolingStatus(
                ValloxService.STATE_DISABLED, 0, false, defaultLabel, List.copyOf(reasons), false, 0);
    }

    static List<String> collectEligibilityReasons(
            ValloxProtocol.@Nullable ValloxData vallox,
            boolean valloxConnected,
            boolean checkCellBypass,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        List<String> reasons = new ArrayList<>();
        if (!valloxConnected || vallox == null) {
            reasons.add("Vallox ventilation data is missing");
        } else {
            if (checkCellBypass && vallox.isBypass()) {
                reasons.add("Vallox is already in bypass (cooling) mode");
            }
            if (vallox.outdoorAirTempC() + EPSILON < ValloxService.MIN_OUTDOOR_TEMP_C) {
                reasons.add(String.format(Locale.ROOT,
                        "Outdoor temp (%.1f °C) must be ≥ %.1f °C",
                        vallox.outdoorAirTempC(), ValloxService.MIN_OUTDOOR_TEMP_C));
            }
        }

        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            checkRoom(rd, states, discoveredRoomNames, reasons);
        }
        return reasons;
    }

    static ValloxModels.BoostStatus evaluateBoost(
            ValloxProtocol.@Nullable ValloxData vallox,
            boolean valloxConnected
    ) {
        String defaultLabel = "Boost " + ValloxService.BOOST_DURATION_MINUTES + "min";
        if (!valloxConnected || vallox == null) {
            return new ValloxModels.BoostStatus(
                    ValloxService.STATE_DISABLED, 0, false, defaultLabel,
                    "Vallox ventilation data is missing", false, 0);
        }
        if (vallox.isBoostActive()) {
            boolean indefinite = vallox.isBoostIndefinite();
            int mins = vallox.boostTimerMinutes();
            int extendMinutes = 0;
            if (!indefinite && mins < ValloxService.BOOST_MAX_MINUTES) {
                extendMinutes = Math.min(
                        ValloxService.BOOST_EXTEND_INCREMENT_MINUTES,
                        ValloxService.BOOST_MAX_MINUTES - mins);
            }
            boolean canExtend = extendMinutes > 0;
            String label;
            if (indefinite) {
                label = "Boost";
            } else if (canExtend) {
                label = "Boost " + mins + "min | +" + extendMinutes;
            } else {
                label = "Boost " + mins + "min";
            }
            return new ValloxModels.BoostStatus(
                    ValloxService.STATE_RUNNING, mins, indefinite, label, null, canExtend, extendMinutes);
        }
        return new ValloxModels.BoostStatus(
                ValloxService.STATE_ENABLED, 0, false, defaultLabel, null, false, 0);
    }

    static ValloxModels.FireplaceStatus evaluateFireplace(
            ValloxProtocol.@Nullable ValloxData vallox,
            boolean valloxConnected,
            FireplaceMonitorService.PlugSnapshot plug
    ) {
        int configured = resolveFireplaceDuration(vallox);
        Double lastPlugWatts = plug.watts();
        String lastPlugPollAt = plug.pollAtIso();
        String lastPlugError = plug.error();
        if (!valloxConnected || vallox == null) {
            return new ValloxModels.FireplaceStatus(ValloxService.STATE_DISABLED, 0, false, configured,
                    "Fireplace", "Vallox ventilation data is missing",
                    lastPlugWatts, lastPlugPollAt, lastPlugError);
        }
        if (vallox.isFireplaceActive()) {
            boolean indefinite = vallox.isFireplaceIndefinite();
            int mins = vallox.fireplaceTimerMinutes();
            String label = indefinite ? "Fireplace" : ("Fireplace " + mins + "min");
            return new ValloxModels.FireplaceStatus(ValloxService.STATE_RUNNING, mins, indefinite, configured,
                    label, null, lastPlugWatts, lastPlugPollAt, lastPlugError);
        }
        return new ValloxModels.FireplaceStatus(ValloxService.STATE_ENABLED, 0, false, configured,
                "Fireplace", null, lastPlugWatts, lastPlugPollAt, lastPlugError);
    }

    static @Nullable String checkFireplaceApiOutdoorTemp(ValloxProtocol.@Nullable ValloxData data) {
        if (data == null || !Double.isFinite(data.outdoorAirTempC())) {
            return "Outdoor temperature data is missing";
        }
        double outdoorTempC = data.outdoorAirTempC() == 0.0 ? 0.0 : data.outdoorAirTempC();
        if (outdoorTempC <= ValloxService.FIREPLACE_API_MIN_OUTDOOR_TEMP_C + EPSILON) {
            return String.format(Locale.ROOT,
                    "Outdoor temp (%.1f °C) must be > %.1f °C",
                    outdoorTempC, ValloxService.FIREPLACE_API_MIN_OUTDOOR_TEMP_C);
        }
        return null;
    }

    static int resolveFireplaceDuration(ValloxProtocol.@Nullable ValloxData data) {
        if (data != null && data.fireplaceTimeMinutes() > 0 && data.fireplaceTimeMinutes() <= 480) {
            return data.fireplaceTimeMinutes();
        }
        return ValloxService.DEFAULT_FIREPLACE_DURATION_MINUTES;
    }

    static boolean anyRoomHeating(Map<String, GaValueState> states) {
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            if (Boolean.TRUE.equals(GaValueState.boolVal(states, rd.heatingGa()))) {
                return true;
            }
        }
        return false;
    }

    static String formatProfileLabel(ValloxProtocol.ValloxData d) {
        if (d.isExtraIndefinite()) {
            return "Cooling";
        }
        if (d.extraTimerMinutes() > 0) {
            return "Cooling (" + d.extraTimerMinutes() + "m)";
        }
        if (d.isBoostIndefinite()) {
            return "Boost";
        }
        if (d.isBoostActive()) {
            return "Boost (" + d.boostTimerMinutes() + "m)";
        }
        if (d.isFireplaceIndefinite()) {
            return "Fireplace";
        }
        if (d.isFireplaceActive()) {
            return "Fireplace (" + d.fireplaceTimerMinutes() + "m)";
        }
        return d.state() == ValloxProtocol.STATE_HOME ? "Home" : "Away";
    }

    static boolean hasMeaningfulChange(
            ValloxProtocol.@Nullable ValloxData a, ValloxProtocol.@Nullable ValloxData b) {
        if (a == null || b == null) return true;
        return a.state() != b.state()
                || a.extraTimerMinutes() != b.extraTimerMinutes()
                || a.boostTimerMinutes() != b.boostTimerMinutes()
                || a.extraTimerEnabled() != b.extraTimerEnabled()
                || a.fireplaceTimerMinutes() != b.fireplaceTimerMinutes()
                || a.fireplaceTimeMinutes() != b.fireplaceTimeMinutes()
                || a.fireplaceExtractFanPct() != b.fireplaceExtractFanPct()
                || a.fireplaceSupplyFanPct() != b.fireplaceSupplyFanPct()
                || a.homeSpeedPct() != b.homeSpeedPct()
                || a.awaySpeedPct() != b.awaySpeedPct()
                || a.boostSpeedPct() != b.boostSpeedPct()
                || a.extraExtractFanPct() != b.extraExtractFanPct()
                || a.extraSupplyFanPct() != b.extraSupplyFanPct()
                || a.cellState() != b.cellState()
                || a.fanSpeedPct() != b.fanSpeedPct()
                || a.ioHeater() != b.ioHeater()
                || a.supplyHeatingAdjustMode() != b.supplyHeatingAdjustMode()
                || Double.compare(a.outdoorAirTempC(), b.outdoorAirTempC()) != 0
                || Double.compare(a.supplyAirTempC(), b.supplyAirTempC()) != 0
                || Double.compare(a.supplyCellAirTempC(), b.supplyCellAirTempC()) != 0
                || Double.compare(a.extractAirTempC(), b.extractAirTempC()) != 0
                || Double.compare(a.exhaustAirTempC(), b.exhaustAirTempC()) != 0
                || Double.compare(a.homeTargetTempC(), b.homeTargetTempC()) != 0
                || Double.compare(a.awayTargetTempC(), b.awayTargetTempC()) != 0
                || Double.compare(a.boostTargetTempC(), b.boostTargetTempC()) != 0
                || Double.compare(a.extraTargetTempC(), b.extraTargetTempC()) != 0
                || a.rhPct() != b.rhPct()
                || a.remainingFilterDays() != b.remainingFilterDays()
                || a.filterChangeIntervalDays() != b.filterChangeIntervalDays()
                || a.filterReminderDisabled() != b.filterReminderDisabled()
                || !Objects.equals(a.filterChangedDate(), b.filterChangedDate())
                || a.isFilterChangeDue() != b.isFilterChangeDue()
                || a.limpMode() != b.limpMode()
                || a.totalFaultCount() != b.totalFaultCount()
                || !Objects.equals(a.faults(), b.faults());
    }

    private static int validateFanPct(String label, int pct, int min, int max) {
        if (pct < min || pct > max) {
            throw new IllegalArgumentException(label + " must be between " + min + "% and " + max + "%");
        }
        return pct;
    }

    private static void checkRoom(
            GroupAddressRegistry.RoomDescriptor rd,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            List<String> reasons
    ) {
        RoomId room = rd.room();
        GroupAddressRegistry.SecondaryControllerGAs secondary = rd.secondary();
        boolean hasFloor = secondary != null;
        String name = discoveredRoomNames.getOrDefault(room.id(), room.displayName());

        Boolean heating = GaValueState.boolVal(states, rd.heatingGa());
        if (heating == null) {
            reasons.add(name + " heating status is missing");
        } else if (heating) {
            reasons.add(name + " is in heating mode");
        }

        Double air = GaValueState.doubleVal(states, rd.airTempGa());
        Double floor = secondary != null ? GaValueState.doubleVal(states, secondary.floorTempGa()) : null;
        Double sp = GaValueState.doubleVal(states, rd.setpointGa());

        if (air == null) {
            reasons.add(name + " air temperature is missing");
        }
        if (hasFloor && floor == null) {
            reasons.add(name + " floor temperature is missing");
        }
        if (sp == null) {
            reasons.add(name + " setpoint is missing");
        }
        if (air == null || sp == null || (hasFloor && floor == null)) {
            return;
        }

        double checkTemp = (hasFloor && floor != null) ? Math.min(air, floor) : air;
        double minRequired = sp + ValloxService.MIN_TEMP_ABOVE_SETPOINT_C;
        if (checkTemp + EPSILON < minRequired) {
            String sensorLabel = hasFloor ? "lower temp" : "temp";
            reasons.add(String.format(Locale.ROOT,
                    "%s %s (%.1f °C) must be ≥ %.1f °C (setpoint %.1f °C + 1.0°)",
                    name, sensorLabel, checkTemp, minRequired, sp));
        }
    }
}
