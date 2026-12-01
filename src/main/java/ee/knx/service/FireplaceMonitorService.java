package ee.knx.service;

import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxProtocol;

import java.io.IOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Manages Vallox Fireplace mode lifecycle and 1-minute Shelly Plug S Gen3 load supervision,
 * including generation-guarded polling, automatic renewal while load > 100W, and profile restoration.
 */
final class FireplaceMonitorService {

    private static final Logger LOG = Logger.getLogger(FireplaceMonitorService.class.getName());

    private final ValloxGatewayService gateway;
    private final SmartPlugClient smartPlugClient;
    private final Runnable onStateChanged;
    private final ScheduledExecutorService plugScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shelly-plug-poller");
        t.setDaemon(true);
        return t;
    });

    private volatile Double lastPlugWatts = null;
    private volatile Instant lastPlugPollAt = null;
    private volatile String lastPlugError = null;
    private volatile int consecutivePlugFailures = 0;
    private ScheduledFuture<?> plugPollFuture = null;
    private long fireplaceMonitorGeneration = 0L;

    FireplaceMonitorService(
            ValloxGatewayService gateway,
            SmartPlugClient smartPlugClient,
            Runnable onStateChanged
    ) {
        this.gateway = gateway;
        this.smartPlugClient = smartPlugClient;
        this.onStateChanged = onStateChanged;
    }

    SmartPlugClient smartPlugClient() {
        return smartPlugClient;
    }

    Double lastPlugWatts() {
        return lastPlugWatts;
    }

    Instant lastPlugPollAt() {
        return lastPlugPollAt;
    }

    String lastPlugError() {
        return lastPlugError;
    }

    boolean isPlugPollingActive() {
        gateway.lock().lock();
        try {
            return plugPollFuture != null && !plugPollFuture.isCancelled() && !plugPollFuture.isDone();
        } finally {
            gateway.lock().unlock();
        }
    }

    CoolingService.FireplaceStatus evaluate() {
        return CoolingEvaluator.evaluateFireplace(
                gateway.latestData(),
                gateway.client().isConnected(),
                this.lastPlugWatts,
                this.lastPlugPollAt != null ? this.lastPlugPollAt.toString() : null,
                this.lastPlugError);
    }

    /**
     * Synchronizes Shelly plug monitoring after a background Vallox READ_TABLES poll.
     * Returns true if monitoring was newly started for an externally activated Fireplace session.
     */
    boolean syncAfterPollLocked(ValloxProtocol.ValloxData prev, ValloxProtocol.ValloxData next) {
        if (next.isFireplaceActive() && smartPlugClient != null && plugPollFuture == null) {
            gateway.capturePreviousProfileIfIdleLocked(prev != null ? prev : next);
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            startPlugPollingLocked();
            return true;
        }
        if (!next.isFireplaceActive() && plugPollFuture != null) {
            stopPlugPollingAndResetFailuresLocked();
        }
        return false;
    }

    CoolingService.FireplaceStatus startFireplace() throws IOException {
        gateway.lock().lock();
        try {
            CoolingService.FireplaceStatus current = evaluate();
            if (CoolingService.STATE_RUNNING.equals(current.state())) {
                return current;
            }
            if (!CoolingService.STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(current.disabledReason() != null
                        ? current.disabledReason()
                        : "Vallox ventilation data is missing");
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            gateway.capturePreviousProfileIfIdleLocked(data);
            int duration = CoolingEvaluator.resolveFireplaceDuration(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data != null && data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, duration);
            gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                    "UI: Start Fireplace %dmin (sup=%d%%, ext=%d%%)",
                    duration,
                    data != null ? data.fireplaceSupplyFanPct() : 0,
                    data != null ? data.fireplaceExtractFanPct() : 0));
            if (smartPlugClient != null) {
                this.lastPlugError = null;
                this.consecutivePlugFailures = 0;
                startPlugPollingLocked();
            }
        } finally {
            gateway.lock().unlock();
        }
        onStateChanged.run();
        return evaluate();
    }

    CoolingService.FireplaceStatus startFireplaceFromApi() throws IOException {
        gateway.lock().lock();
        try {
            ValloxProtocol.ValloxData data = gateway.ensureDataLocked();
            gateway.capturePreviousProfileIfIdleLocked(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, CoolingService.API_FIREPLACE_DURATION_MINUTES);
            gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                    "API: Start Fireplace %dmin (sup=%d%%, ext=%d%%, 1m plug poll)",
                    CoolingService.API_FIREPLACE_DURATION_MINUTES,
                    data.fireplaceSupplyFanPct(),
                    data.fireplaceExtractFanPct()));
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            startPlugPollingLocked();
        } finally {
            gateway.lock().unlock();
        }
        onStateChanged.run();
        return evaluate();
    }

    CoolingService.FireplaceStatus stopFireplaceFromApi() throws IOException {
        return exitFireplaceAndRestorePreviousProfile("API OFF", null);
    }

    void pollSmartPlugForFireplace() {
        long monitorGen;
        gateway.lock().lock();
        try {
            if (!gateway.isFireplaceActive() || smartPlugClient == null) {
                stopPlugPollingAndResetFailuresLocked();
                return;
            }
            monitorGen = this.fireplaceMonitorGeneration;
        } finally {
            gateway.lock().unlock();
        }

        SmartPlugClient.PlugStatus plug;
        try {
            plug = smartPlugClient.readStatus();
        } catch (Exception ex) {
            int failures;
            gateway.lock().lock();
            try {
                if (this.fireplaceMonitorGeneration != monitorGen) {
                    return;
                }
                if (!gateway.isFireplaceActive()) {
                    stopPlugPollingAndResetFailuresLocked();
                    return;
                }
                this.lastPlugError = ex.getMessage();
                failures = ++this.consecutivePlugFailures;
            } finally {
                gateway.lock().unlock();
            }
            LOG.log(Level.WARNING, "Shelly smart plug poll failed (" + failures + "/"
                    + CoolingService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES + "): " + ex.getMessage());
            gateway.recordEvent("ERR", "PLUG_POLL",
                    "Shelly poll failed (" + failures + "/" + CoolingService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES + ")",
                    ex.getMessage());
            if (failures >= CoolingService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES) {
                try {
                    exitFireplaceAndRestorePreviousProfile(
                            "Shelly unreachable (" + failures + " consecutive failures)", monitorGen);
                } catch (IOException stopEx) {
                    LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace after Shelly failures: " + stopEx.getMessage());
                }
                return;
            }
            onStateChanged.run();
            return;
        }

        gateway.lock().lock();
        try {
            if (this.fireplaceMonitorGeneration != monitorGen) {
                return;
            }
            this.lastPlugWatts = plug.activePowerWatts();
            this.lastPlugPollAt = Instant.now();
            this.lastPlugError = null;
            this.consecutivePlugFailures = 0;
            if (!gateway.isFireplaceActive()) {
                stopPlugPollingLocked();
                return;
            }
        } finally {
            gateway.lock().unlock();
        }

        boolean overThreshold = plug.activePowerWatts() > CoolingService.SMART_PLUG_POWER_THRESHOLD_W;
        gateway.recordEvent("RX", "PLUG_POLL",
                String.format(Locale.ROOT, "Shelly %.1f W (%s)",
                        plug.activePowerWatts(), overThreshold ? "> 100W" : "<= 100W"),
                "url=" + smartPlugClient.baseUrl() + " output=" + plug.output());

        if (!overThreshold) {
            try {
                exitFireplaceAndRestorePreviousProfile(
                        String.format(Locale.ROOT, "Shelly %.1f W <= 100W", plug.activePowerWatts()), monitorGen);
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace on low smart-plug wattage: " + ex.getMessage());
            }
            return;
        }

        gateway.lock().lock();
        try {
            if (this.fireplaceMonitorGeneration != monitorGen) {
                return;
            }
            if (!gateway.isFireplaceActive()) {
                stopPlugPollingLocked();
                return;
            }
            try {
                ValloxProtocol.ValloxData current = gateway.readTablesLocked();
                gateway.recordReadEvent(current);
                if (!current.isFireplaceIndefinite()
                        && current.fireplaceTimerMinutes() <= CoolingService.FIREPLACE_RENEW_THRESHOLD_MINUTES) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    if (current.extraTimerMinutes() > 0) {
                        writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
                    }
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, CoolingService.API_FIREPLACE_DURATION_MINUTES);
                    LOG.info(String.format(Locale.ROOT,
                            "Vallox Fireplace timer at %dmin while Shelly reads %.1f W (> 100W); renewing for %dmin",
                            current.fireplaceTimerMinutes(), plug.activePowerWatts(),
                            CoolingService.API_FIREPLACE_DURATION_MINUTES));
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Renew Fireplace %dmin (Shelly %.1f W > 100W)",
                            CoolingService.API_FIREPLACE_DURATION_MINUTES, plug.activePowerWatts()));
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Vallox check/renew during smart plug poll failed: " + ex.getMessage());
            }
        } finally {
            gateway.lock().unlock();
        }
        onStateChanged.run();
    }

    void stopPlugPollingAndResetFailuresLocked() {
        this.consecutivePlugFailures = 0;
        stopPlugPollingLocked();
    }

    private CoolingService.FireplaceStatus exitFireplaceAndRestorePreviousProfile(
            String reason, Long expectedMonitorGen
    ) throws IOException {
        boolean exited = false;
        gateway.lock().lock();
        try {
            if (expectedMonitorGen != null
                    && (this.fireplaceMonitorGeneration != expectedMonitorGen || !gateway.isFireplaceActive())) {
                return evaluate();
            }
            exited = true;
            stopPlugPollingAndResetFailuresLocked();
            ValloxProtocol.ValloxData data = gateway.latestData();
            if (data == null) {
                try {
                    data = gateway.readTablesLocked();
                } catch (IOException ignored) {
                    // Proceed below if unavailable
                }
            }
            if (data != null && data.isFireplaceActive()) {
                boolean restoreHome = gateway.resolvePreviousProfileHome(data);
                int targetState = restoreHome ? ValloxProtocol.STATE_HOME : ValloxProtocol.STATE_AWAY;
                String profileName = restoreHome ? "Home" : "Away";
                Map<Integer, Integer> writes = new LinkedHashMap<>();
                writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0);
                writes.put(ValloxProtocol.A_CYC_STATE, targetState);
                LOG.info("Stopping Vallox Fireplace (" + reason + "), restoring profile=" + profileName);
                gateway.writeAndRefreshLocked(writes, "Stop Fireplace (" + reason + ") -> " + profileName);
            }
        } finally {
            gateway.lock().unlock();
        }
        if (exited) {
            onStateChanged.run();
        }
        return evaluate();
    }

    private void pollSmartPlugForFireplaceQuietly() {
        try {
            pollSmartPlugForFireplace();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Unexpected error in smart plug poller: " + ex.getMessage());
        }
    }

    private void startPlugPollingLocked() {
        stopPlugPollingLocked();
        if (smartPlugClient == null || plugScheduler.isShutdown()) {
            return;
        }
        plugPollFuture = plugScheduler.scheduleWithFixedDelay(
                this::pollSmartPlugForFireplaceQuietly,
                CoolingService.SMART_PLUG_POLL_INTERVAL_SECONDS,
                CoolingService.SMART_PLUG_POLL_INTERVAL_SECONDS,
                TimeUnit.SECONDS);
    }

    private void stopPlugPollingLocked() {
        this.fireplaceMonitorGeneration++;
        if (plugPollFuture != null) {
            plugPollFuture.cancel(false);
            plugPollFuture = null;
        }
    }

    void close() {
        gateway.lock().lock();
        try {
            stopPlugPollingAndResetFailuresLocked();
        } finally {
            gateway.lock().unlock();
        }
        plugScheduler.shutdownNow();
        if (smartPlugClient != null) {
            smartPlugClient.close();
        }
    }
}
