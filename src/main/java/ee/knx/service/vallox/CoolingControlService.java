package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.model.CoolingTimer;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages Vallox Cooling (EXTRA timer) eligibility checks, manual/timer starts,
 * and heating safety auto-stop.
 */
final class CoolingControlService {

    private static final Logger LOG = Logger.getLogger(CoolingControlService.class.getName());

    private final ValloxGatewayService gateway;
    private final FireplaceMonitorService fireplaceMonitor;
    private final Map<String, GaValueState> states;
    private final Map<String, String> discoveredRoomNames;
    private final Runnable onStateChanged;

    CoolingControlService(
            ValloxGatewayService gateway,
            FireplaceMonitorService fireplaceMonitor,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames,
            Runnable onStateChanged
    ) {
        this.gateway = gateway;
        this.fireplaceMonitor = fireplaceMonitor;
        this.states = states;
        this.discoveredRoomNames = discoveredRoomNames;
        this.onStateChanged = onStateChanged;
    }

    ValloxService.CoolingStatus evaluate() {
        return ValloxEvaluator.evaluateCooling(
                gateway.latestData(), gateway.client().isConnected(), states, discoveredRoomNames);
    }

    ValloxService.CoolingStatus startCooling(int durationMinutes, String sourceLabel) throws IOException {
        validateDuration(durationMinutes);
        boolean started = gateway.inLock(() -> {
            ValloxService.CoolingStatus current = evaluate();
            if (ValloxService.STATE_RUNNING.equals(current.state())) {
                return false;
            }
            if (!ValloxService.STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(String.join(" · ", current.disabledReasons()));
            }
            executeStartCoolingLocked(durationMinutes, sourceLabel);
            return true;
        });
        if (started) {
            onStateChanged.run();
        }
        return evaluate();
    }

    ValloxService.CoolingStatus extendCooling(String sourceLabel) throws IOException {
        boolean extended = gateway.inLock(() -> {
            ValloxService.CoolingStatus current = evaluate();
            if (!ValloxService.STATE_RUNNING.equals(current.state())) {
                throw new IllegalArgumentException("Cooling is not currently running");
            }
            if (!current.canExtend() || current.extendMinutes() <= 0) {
                if (current.indefinite() || current.remainingMinutes() >= ValloxService.COOLING_MAX_MINUTES) {
                    throw new IllegalArgumentException(
                            "Cooling timer is already at maximum (" + ValloxService.COOLING_MAX_MINUTES + " min)");
                }
                java.util.List<String> blockers = ValloxEvaluator.collectEligibilityReasons(
                        gateway.latestData(), gateway.client().isConnected(), false, states, discoveredRoomNames);
                throw new IllegalArgumentException(blockers.isEmpty()
                        ? "Cooling cannot be extended right now"
                        : String.join(" · ", blockers));
            }
            int prevMinutes = current.remainingMinutes();
            int addedMinutes = current.extendMinutes();
            int targetMinutes = Math.min(ValloxService.COOLING_MAX_MINUTES, prevMinutes + addedMinutes);
            ValloxProtocol.ValloxData data = gateway.latestData();
            Map<Integer, Integer> writes = ValloxEvaluator.buildStartCoolingWrites(data, targetMinutes);
            ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
            gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                    String.format(Locale.ROOT,
                            "%s: Extend Cooling +%dmin (%dmin -> %dmin)",
                            sourceLabel, addedMinutes, prevMinutes, targetMinutes));
            gateway.recordReadEvent(updated);
            if (ValloxEvaluator.anyRoomHeating(states)) {
                stopCoolingIfHeatingLocked("a room entered heating mode during cooling extend");
            }
            return true;
        });
        if (extended) {
            onStateChanged.run();
        }
        return evaluate();
    }

    ValloxService.TimerTriggerOutcome startCoolingFromTimer(
            String timerName, int durationMinutes, boolean notifyOnChange
    ) throws IOException {
        validateDuration(durationMinutes);
        ValloxService.TimerTriggerOutcome outcome = gateway.inLock(() -> {
            ValloxService.CoolingStatus current = evaluate();
            if (ValloxService.STATE_RUNNING.equals(current.state())) {
                String msg = "Already running (" + current.remainingMinutes() + " min left)";
                gateway.recordEvent("RX", "TIMER_SKIP", "Timer '" + timerName + "'", msg);
                return new ValloxService.TimerTriggerOutcome(false, msg);
            }
            if (!ValloxService.STATE_ENABLED.equals(current.state())) {
                String msg = String.join(" · ", current.disabledReasons());
                gateway.recordEvent("RX", "TIMER_SKIP", "Timer '" + timerName + "'", msg);
                return new ValloxService.TimerTriggerOutcome(false, msg);
            }
            boolean keptRunning = executeStartCoolingLocked(durationMinutes, "Timer '" + timerName + "'");
            if (!keptRunning) {
                return new ValloxService.TimerTriggerOutcome(false, "Stopped: a room entered heating mode");
            }
            return new ValloxService.TimerTriggerOutcome(true, "Started " + durationMinutes + " min");
        });
        if (notifyOnChange && outcome.started()) {
            onStateChanged.run();
        }
        return outcome;
    }

    boolean enforceSafetyStopIfHeating() {
        if (!ValloxEvaluator.anyRoomHeating(states)) {
            return false;
        }
        return stopCoolingAndRestorePreviousProfile("a room entered heating mode");
    }

    boolean stopCoolingAndRestorePreviousProfile(String reason) {
        boolean stopped = gateway.inLockUnchecked(() -> stopCoolingIfHeatingLocked(reason));
        if (stopped) {
            onStateChanged.run();
        }
        return stopped;
    }

    private boolean stopCoolingIfHeatingLocked(String reason) {
        ValloxProtocol.ValloxData data = gateway.latestData();
        if (!gateway.client().isConnected() || data == null || data.extraTimerMinutes() <= 0
                || !ValloxEvaluator.anyRoomHeating(states)) {
            return false;
        }
        boolean restoreHome = gateway.resolvePreviousProfileHome(data);
        int targetState = restoreHome ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
        String profileName = restoreHome ? "Home" : "Away";
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
        writes.put(ValloxProtocol.A_CYC_STATE, targetState);
        try {
            LOG.info("Stopping Vallox Cooling (" + reason + "), restoring profile=" + profileName);
            gateway.writeAndRefreshLocked(writes, "Safety stop (" + reason + ") -> " + profileName);
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed stopping Vallox extra timer: " + ex.getMessage());
            return false;
        }
    }

    private boolean executeStartCoolingLocked(int durationMinutes, String sourceLabel) throws IOException {
        ValloxProtocol.ValloxData data = gateway.latestData();
        gateway.capturePreviousProfileIfIdleLocked(data);

        Map<Integer, Integer> writes = ValloxEvaluator.buildStartCoolingWrites(data, durationMinutes);
        ValloxProtocol.ValloxData updated = gateway.writeAndRefreshLocked(writes, null);
        fireplaceMonitor.stopPlugPollingAndResetFailures();
        gateway.recordEvent("TX", "WRITE_DATA", ValloxGatewayService.formatWriteSummary(writes),
                String.format(Locale.ROOT,
                        "%s: Start Cooling %dmin (target=%.1f°C, sup=%d%%, ext=%d%%)",
                        sourceLabel, durationMinutes,
                        updated.extraTargetTempC(),
                        updated.extraSupplyFanPct(),
                        updated.extraExtractFanPct()));
        gateway.recordReadEvent(updated);
        if (ValloxEvaluator.anyRoomHeating(states)) {
            stopCoolingIfHeatingLocked("a room entered heating mode during cooling start");
            return false;
        }
        return true;
    }

    private static void validateDuration(int durationMinutes) {
        if (durationMinutes < CoolingTimer.MIN_DURATION_MINUTES
                || durationMinutes > CoolingTimer.MAX_DURATION_MINUTES) {
            throw new IllegalArgumentException("Cooling duration must be between "
                    + CoolingTimer.MIN_DURATION_MINUTES + " and "
                    + CoolingTimer.MAX_DURATION_MINUTES + " minutes");
        }
    }
}
