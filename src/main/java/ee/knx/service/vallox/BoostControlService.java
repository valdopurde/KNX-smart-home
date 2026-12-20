package ee.knx.service.vallox;

import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Manages Vallox Boost (BOOST timer) manual starts/extensions and Auto-CO₂ Away/Home/Boost transitions.
 */
final class BoostControlService {

    private final ValloxGatewayService gateway;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Runnable onStateChanged;

    BoostControlService(
            ValloxGatewayService gateway,
            FireplaceMonitorService fireplaceMonitor,
            Runnable onStateChanged
    ) {
        this.gateway = gateway;
        this.fireplaceMonitor = fireplaceMonitor;
        this.onStateChanged = onStateChanged;
    }

    ValloxService.BoostStatus evaluate() {
        return ValloxEvaluator.evaluateBoost(gateway.latestData(), gateway.client().isConnected());
    }

    ValloxService.BoostStatus startBoost(@Nullable Consumer<String> onManualOverride) throws IOException {
        boolean started = gateway.inLock(() -> {
            ValloxService.BoostStatus current = evaluate();
            if (ValloxService.STATE_RUNNING.equals(current.state())) {
                if (onManualOverride != null) {
                    onManualOverride.accept("Boost");
                }
                return false;
            }
            if (!ValloxService.STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(current.disabledReason() != null
                        ? current.disabledReason()
                        : "Vallox ventilation data is missing");
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            gateway.capturePreviousProfileIfIdleLocked(data);
            Map<Integer, Integer> writes = ValloxEvaluator.buildStartBoostWrites(
                    data, ValloxService.BOOST_DURATION_MINUTES);
            ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
            fireplaceMonitor.stopPlugPollingAndResetFailures();
            if (onManualOverride != null) {
                onManualOverride.accept("Boost");
            }
            gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                    String.format(Locale.ROOT,
                            "UI: Start Boost %dmin (fan=%d%%, target=%.1f°C)",
                            ValloxService.BOOST_DURATION_MINUTES,
                            updated.boostSpeedPct(),
                            updated.boostTargetTempC()));
            gateway.recordReadEvent(updated);
            return true;
        });
        if (started) {
            onStateChanged.run();
        }
        return evaluate();
    }

    ValloxService.BoostStatus extendBoost(@Nullable Consumer<String> onManualOverride) throws IOException {
        boolean extended = gateway.inLock(() -> {
            ValloxService.BoostStatus current = evaluate();
            if (!ValloxService.STATE_RUNNING.equals(current.state())) {
                throw new IllegalArgumentException("Boost is not currently running");
            }
            if (!current.canExtend() || current.extendMinutes() <= 0) {
                throw new IllegalArgumentException(
                        "Boost timer is already at maximum (" + ValloxService.BOOST_MAX_MINUTES + " min)");
            }
            int prevMinutes = current.remainingMinutes();
            int addedMinutes = current.extendMinutes();
            int targetMinutes = Math.min(ValloxService.BOOST_MAX_MINUTES, prevMinutes + addedMinutes);
            ValloxProtocol.ValloxData data = gateway.latestData();
            Map<Integer, Integer> writes = ValloxEvaluator.buildStartBoostWrites(data, targetMinutes);
            ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
            if (onManualOverride != null) {
                onManualOverride.accept("Boost extend");
            }
            gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                    String.format(Locale.ROOT,
                            "UI: Extend Boost +%dmin (%dmin -> %dmin)",
                            addedMinutes, prevMinutes, targetMinutes));
            gateway.recordReadEvent(updated);
            return true;
        });
        if (extended) {
            onStateChanged.run();
        }
        return evaluate();
    }

    ValloxService.AutoCo2Outcome applyAutoCo2Decision(
            double co2Ppm, @Nullable BooleanSupplier shouldProceed) throws IOException {
        ValloxService.AutoCo2Outcome outcome = gateway.inLock(() -> {
            if (shouldProceed != null && !shouldProceed.getAsBoolean()) {
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }
            if (!gateway.client().isConnected()) {
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            if (data == null) {
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }
            if (data.isFireplaceActive() || data.extraTimerMinutes() > 0) {
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }

            if (data.isBoostActive()) {
                if (co2Ppm < Co2AutoControlService.AWAY_ENTRY_CO2_PPM) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_AWAY);
                    gateway.setPreviousProfileHomeLocked(false);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Boost -> Away (CO2 %.0f ppm < %.0f)",
                            co2Ppm, Co2AutoControlService.AWAY_ENTRY_CO2_PPM));
                    return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Switched Boost -> Away (CO2 %.1f ppm < %.0f ppm)",
                            co2Ppm, Co2AutoControlService.AWAY_ENTRY_CO2_PPM));
                }
                if (co2Ppm < Co2AutoControlService.EXIT_CO2_PPM) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                    gateway.setPreviousProfileHomeLocked(true);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Boost -> Home (CO2 %.0f ppm < %.0f)",
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                    return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Switched Boost -> Home (CO2 %.1f ppm < %.0f ppm)",
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                }
                if (!data.isBoostIndefinite()
                        && data.boostTimerMinutes() < Co2AutoControlService.EXTEND_THRESHOLD_MINUTES) {
                    int prevMin = data.boostTimerMinutes();
                    int targetMin = Math.min(
                            ValloxService.BOOST_MAX_MINUTES, prevMin + Co2AutoControlService.EXTEND_ADD_MINUTES);
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    if (data.state() != ValloxProtocol.STATE_HOME) {
                        writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                    }
                    writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, targetMin);
                    gateway.setPreviousProfileHomeLocked(true);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Extend Boost +%dmin (%dmin -> %dmin, CO2 %.0f ppm >= %.0f)",
                            Co2AutoControlService.EXTEND_ADD_MINUTES, prevMin, targetMin,
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                    return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Extended Boost +%d min (%d -> %d min, CO2 %.1f ppm >= %.0f ppm)",
                            Co2AutoControlService.EXTEND_ADD_MINUTES, prevMin, targetMin,
                            co2Ppm, Co2AutoControlService.EXIT_CO2_PPM));
                }
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }

            if (co2Ppm > Co2AutoControlService.ENTRY_CO2_PPM) {
                String fromProfile = data.state() == ValloxProtocol.STATE_AWAY ? "Away" : "Home";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                if (data.state() != ValloxProtocol.STATE_HOME) {
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                }
                writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, Co2AutoControlService.INITIAL_BOOST_MINUTES);
                gateway.setPreviousProfileHomeLocked(true);
                gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                        "Auto CO2: %s -> Boost %dmin (CO2 %.0f ppm > %.0f)",
                        fromProfile, Co2AutoControlService.INITIAL_BOOST_MINUTES,
                        co2Ppm, Co2AutoControlService.ENTRY_CO2_PPM));
                return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                        "Auto CO2: Switched %s -> Boost (%d min, CO2 %.1f ppm > %.0f ppm)",
                        fromProfile, Co2AutoControlService.INITIAL_BOOST_MINUTES,
                        co2Ppm, Co2AutoControlService.ENTRY_CO2_PPM));
            }

            if (data.state() == ValloxProtocol.STATE_AWAY) {
                if (co2Ppm >= Co2AutoControlService.AWAY_EXIT_CO2_PPM) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_HOME);
                    gateway.setPreviousProfileHomeLocked(true);
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Auto CO2: Away -> Home (CO2 %.0f ppm >= %.0f)",
                            co2Ppm, Co2AutoControlService.AWAY_EXIT_CO2_PPM));
                    return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                            "Auto CO2: Switched Away -> Home (CO2 %.1f ppm >= %.0f ppm)",
                            co2Ppm, Co2AutoControlService.AWAY_EXIT_CO2_PPM));
                }
                return ValloxService.AutoCo2Outcome.NO_CHANGE;
            }

            if (co2Ppm < Co2AutoControlService.AWAY_ENTRY_CO2_PPM) {
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                writes.put(ValloxProtocol.A_CYC_STATE, ValloxProtocol.STATE_AWAY);
                gateway.setPreviousProfileHomeLocked(false);
                gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                        "Auto CO2: Home -> Away (CO2 %.0f ppm < %.0f)",
                        co2Ppm, Co2AutoControlService.AWAY_ENTRY_CO2_PPM));
                return new ValloxService.AutoCo2Outcome(true, String.format(Locale.ROOT,
                        "Auto CO2: Switched Home -> Away (CO2 %.1f ppm < %.0f ppm)",
                        co2Ppm, Co2AutoControlService.AWAY_ENTRY_CO2_PPM));
            }
            return ValloxService.AutoCo2Outcome.NO_CHANGE;
        });
        if (outcome.changed()) {
            onStateChanged.run();
        }
        return outcome;
    }
}
