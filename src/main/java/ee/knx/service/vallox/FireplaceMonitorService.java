package ee.knx.service.vallox;

import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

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

    record PlugReading(double watts, Instant pollAt) {}

    record PlugSnapshot(boolean connected, @Nullable PlugReading lastReading, @Nullable String error) {
        static final PlugSnapshot EMPTY = new PlugSnapshot(false, null, null);

        @Nullable Double watts() {
            return lastReading != null ? lastReading.watts() : null;
        }

        @Nullable String pollAtIso() {
            return lastReading != null ? lastReading.pollAt().toString() : null;
        }
    }

    private final ValloxGatewayService gateway;
    private final @Nullable SmartPlugClient smartPlugClient;
    private final Runnable onStateChanged;
    /**
     * Lightweight I/O-free lock guarding plug polling/ping futures, generation, failure count,
     * and snapshot updates. Never acquires {@code gateway.lock} while held (lock order is
     * strictly {@code gateway.lock -> plugLock}) so snapshot reads and passive pings never
     * stall behind blocking Vallox WebSocket I/O.
     */
    private final Object plugLock = new Object();
    private final ScheduledExecutorService plugScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "shelly-plug-poller");
        t.setDaemon(true);
        return t;
    });

    private volatile PlugSnapshot plugSnapshot = PlugSnapshot.EMPTY;
    private int consecutivePlugFailures = 0;
    private @Nullable ScheduledFuture<?> plugPollFuture = null;
    private @Nullable ScheduledFuture<?> plugPingFuture = null;
    private long fireplaceMonitorGeneration = 0L;
    private boolean closed = false;

    FireplaceMonitorService(
            ValloxGatewayService gateway,
            @Nullable SmartPlugClient smartPlugClient,
            Runnable onStateChanged
    ) {
        this.gateway = gateway;
        this.smartPlugClient = smartPlugClient;
        this.onStateChanged = onStateChanged;
    }

    @Nullable SmartPlugClient smartPlugClient() {
        return smartPlugClient;
    }

    PlugSnapshot plugSnapshot() {
        return plugSnapshot;
    }

    boolean isPlugConnected() {
        return plugSnapshot.connected();
    }

    @Nullable Double lastPlugWatts() {
        return plugSnapshot.watts();
    }

    @Nullable String lastPlugError() {
        return plugSnapshot.error();
    }

    void startPeriodicPing(long initialDelay, long period, TimeUnit unit) {
        if (smartPlugClient == null) {
            return;
        }
        synchronized (plugLock) {
            if (closed || plugScheduler.isShutdown()) {
                return;
            }
            if (plugPingFuture != null) {
                plugPingFuture.cancel(false);
            }
            plugPingFuture = plugScheduler.scheduleWithFixedDelay(
                    this::pingSmartPlugQuietly, initialDelay, period, unit);
        }
    }

    void pingSmartPlugQuietly() {
        try {
            pingSmartPlug();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Unexpected error in Shelly smart plug ping: " + ex.getMessage());
        }
    }

    /**
     * Passive health ping against the Shelly smart plug (used by the 4-hour periodic schedule
     * and manual refresh). Never modifies Vallox Fireplace state or failure counters.
     */
    void pingSmartPlug() {
        if (smartPlugClient == null || (isPlugPollingActive() && isPlugConnected())) {
            return;
        }
        try {
            SmartPlugClient.PlugStatus plug = smartPlugClient.readStatus();
            boolean updated;
            synchronized (plugLock) {
                if (closed || (isPlugPollingLocked() && this.plugSnapshot.connected())) {
                    updated = false;
                } else {
                    this.plugSnapshot = new PlugSnapshot(
                            true, new PlugReading(plug.activePowerWatts(), Instant.now()), null);
                    updated = true;
                }
            }
            if (updated) {
                LOG.info(String.format(Locale.ROOT,
                        "Shelly smart plug ping OK (%.1f W, output=%s) at %s",
                        plug.activePowerWatts(), plug.output(), smartPlugClient.baseUrl()));
                onStateChanged.run();
            }
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            boolean updated;
            synchronized (plugLock) {
                if (closed || (isPlugPollingLocked() && this.plugSnapshot.connected())) {
                    updated = false;
                } else {
                    PlugSnapshot cur = this.plugSnapshot;
                    this.plugSnapshot = new PlugSnapshot(false, cur.lastReading(), err);
                    updated = true;
                }
            }
            if (updated) {
                LOG.log(Level.WARNING, "Shelly smart plug ping failed: " + err);
                onStateChanged.run();
            }
        }
    }

    boolean isPlugPollingActive() {
        synchronized (plugLock) {
            return isPlugPollingLocked();
        }
    }

    private boolean isPlugPollingLocked() {
        return plugPollFuture != null && !plugPollFuture.isCancelled() && !plugPollFuture.isDone();
    }

    ValloxService.FireplaceStatus evaluate() {
        return ValloxEvaluator.evaluateFireplace(
                gateway.latestData(),
                gateway.client().isConnected(),
                this.plugSnapshot);
    }

    /**
     * Synchronizes Shelly plug monitoring after a background Vallox READ_TABLES poll.
     * Returns true if monitoring was newly started for an externally activated Fireplace session.
     */
    boolean syncAfterPollLocked(ValloxProtocol.@Nullable ValloxData prev, ValloxProtocol.ValloxData next) {
        if (next.isFireplaceActive() && smartPlugClient != null) {
            boolean needsStart;
            synchronized (plugLock) {
                needsStart = !closed && plugPollFuture == null;
            }
            if (needsStart) {
                gateway.capturePreviousProfileIfIdleLocked(prev != null ? prev : next);
                synchronized (plugLock) {
                    if (!closed && plugPollFuture == null) {
                        PlugSnapshot cur = this.plugSnapshot;
                        this.plugSnapshot = new PlugSnapshot(cur.connected(), cur.lastReading(), null);
                        this.consecutivePlugFailures = 0;
                        startPlugPollingLocked();
                        if (!cur.connected()) {
                            scheduleImmediatePingIfPeriodicLocked();
                        }
                        return true;
                    }
                }
            }
            return false;
        }
        synchronized (plugLock) {
            if (plugPollFuture != null) {
                stopPlugPollingAndResetFailuresLocked();
            }
        }
        return false;
    }

    ValloxService.FireplaceStatus startFireplace() throws IOException {
        boolean started = gateway.inLock(() -> {
            ValloxService.FireplaceStatus current = evaluate();
            if (ValloxService.STATE_RUNNING.equals(current.state())) {
                return false;
            }
            if (!ValloxService.STATE_ENABLED.equals(current.state())) {
                throw new IllegalArgumentException(current.disabledReason() != null
                        ? current.disabledReason()
                        : "Vallox ventilation data is missing");
            }
            ValloxProtocol.ValloxData data = gateway.latestData();
            gateway.capturePreviousProfileIfIdleLocked(data);
            int duration = ValloxEvaluator.resolveFireplaceDuration(data);
            Map<Integer, Integer> writes = new LinkedHashMap<>();
            if (data != null && data.extraTimerMinutes() > 0) {
                writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
            }
            if (data != null && data.isBoostActive()) {
                writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
            }
            writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, duration);
            gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                    "UI: Start Fireplace %dmin (sup=%d%%, ext=%d%%)",
                    duration,
                    data != null ? data.fireplaceSupplyFanPct() : 0,
                    data != null ? data.fireplaceExtractFanPct() : 0));
            if (smartPlugClient != null) {
                synchronized (plugLock) {
                    PlugSnapshot cur = this.plugSnapshot;
                    this.plugSnapshot = new PlugSnapshot(cur.connected(), cur.lastReading(), null);
                    this.consecutivePlugFailures = 0;
                    startPlugPollingLocked();
                    if (!cur.connected()) {
                        scheduleImmediatePingIfPeriodicLocked();
                    }
                }
            }
            return true;
        });
        if (started) {
            onStateChanged.run();
        }
        return evaluate();
    }

    ValloxService.FireplaceStatus startFireplaceFromApi() throws IOException {
        gateway.inLockVoid(() -> {
            ValloxProtocol.ValloxData data = gateway.ensureDataLocked();
            executeStartFireplaceFromApiLocked(data);
        });
        onStateChanged.run();
        return evaluate();
    }

    ValloxService.FireplaceApiOutcome startFireplaceFromApiWithOutdoorGuard() throws IOException {
        String blockReason = gateway.<@Nullable String>inLock(() -> {
            ValloxProtocol.ValloxData data = gateway.ensureDataLocked();
            String reason = ValloxEvaluator.checkFireplaceApiOutdoorTemp(data);
            if (reason != null) {
                return reason;
            }
            executeStartFireplaceFromApiLocked(data);
            return null;
        });
        if (blockReason != null) {
            LOG.info("Ignored API Fireplace ON command: " + blockReason);
            gateway.recordEvent("RX", "API_IGNORED", "Fireplace ON", blockReason);
            return new ValloxService.FireplaceApiOutcome(evaluate(), false, blockReason);
        }
        onStateChanged.run();
        return new ValloxService.FireplaceApiOutcome(evaluate(), true, null);
    }

    private void executeStartFireplaceFromApiLocked(ValloxProtocol.ValloxData data) throws IOException {
        gateway.capturePreviousProfileIfIdleLocked(data);
        Map<Integer, Integer> writes = new LinkedHashMap<>();
        if (data.extraTimerMinutes() > 0) {
            writes.put(ValloxProtocol.A_CYC_EXTRA_TIMER, 0);
        }
        if (data.isBoostActive()) {
            writes.put(ValloxProtocol.A_CYC_BOOST_TIMER, 0);
        }
        writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, ValloxService.API_FIREPLACE_DURATION_MINUTES);
        gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                "API: Start Fireplace %dmin (sup=%d%%, ext=%d%%, 1m plug poll)",
                ValloxService.API_FIREPLACE_DURATION_MINUTES,
                data.fireplaceSupplyFanPct(),
                data.fireplaceExtractFanPct()));
        synchronized (plugLock) {
            PlugSnapshot cur = this.plugSnapshot;
            this.plugSnapshot = new PlugSnapshot(smartPlugClient != null, cur.lastReading(), null);
            this.consecutivePlugFailures = 0;
            startPlugPollingLocked();
        }
    }

    ValloxService.FireplaceStatus stopFireplaceFromApi() throws IOException {
        return exitFireplaceAndRestorePreviousProfile("API OFF", null);
    }

    void pollSmartPlugForFireplace() {
        SmartPlugClient plugClient = this.smartPlugClient;
        Long monitorGen;
        synchronized (plugLock) {
            if (closed || !gateway.isFireplaceActive() || plugClient == null) {
                stopPlugPollingAndResetFailuresLocked();
                monitorGen = null;
            } else {
                monitorGen = this.fireplaceMonitorGeneration;
            }
        }
        if (monitorGen == null || plugClient == null) {
            return;
        }

        SmartPlugClient.PlugStatus plug;
        try {
            plug = plugClient.readStatus();
        } catch (Exception ex) {
            Integer failures;
            synchronized (plugLock) {
                if (closed || this.fireplaceMonitorGeneration != monitorGen) {
                    failures = null;
                } else if (!gateway.isFireplaceActive()) {
                    stopPlugPollingAndResetFailuresLocked();
                    failures = null;
                } else {
                    PlugSnapshot cur = this.plugSnapshot;
                    this.plugSnapshot = new PlugSnapshot(false, cur.lastReading(), ex.getMessage());
                    failures = ++this.consecutivePlugFailures;
                }
            }
            if (failures == null) {
                return;
            }
            LOG.log(Level.WARNING, "Shelly smart plug poll failed (" + failures + "/"
                    + ValloxService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES + "): " + ex.getMessage());
            gateway.recordEvent("ERR", "PLUG_POLL",
                    "Shelly poll failed (" + failures + "/" + ValloxService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES + ")",
                    ex.getMessage());
            if (failures >= ValloxService.SMART_PLUG_MAX_CONSECUTIVE_FAILURES) {
                try {
                    exitFireplaceAndRestorePreviousProfile(
                            "Shelly unreachable (" + failures + " consecutive failures)", monitorGen);
                } catch (IOException stopEx) {
                    LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace after Shelly failures: " + stopEx.getMessage());
                    onStateChanged.run();
                }
                return;
            }
            onStateChanged.run();
            return;
        }

        boolean stillActive;
        synchronized (plugLock) {
            if (closed || this.fireplaceMonitorGeneration != monitorGen) {
                stillActive = false;
            } else {
                this.plugSnapshot = new PlugSnapshot(
                        true, new PlugReading(plug.activePowerWatts(), Instant.now()), null);
                this.consecutivePlugFailures = 0;
                if (!gateway.isFireplaceActive()) {
                    stopPlugPollingLocked();
                    stillActive = false;
                } else {
                    stillActive = true;
                }
            }
        }
        if (!stillActive) {
            return;
        }

        boolean overThreshold = plug.activePowerWatts() > ValloxService.SMART_PLUG_POWER_THRESHOLD_W;
        gateway.recordEvent("RX", "PLUG_POLL",
                String.format(Locale.ROOT, "Shelly %.1f W (%s)",
                        plug.activePowerWatts(), overThreshold ? "> 100W" : "<= 100W"),
                "url=" + plugClient.baseUrl() + " output=" + plug.output());

        if (!overThreshold) {
            try {
                exitFireplaceAndRestorePreviousProfile(
                        String.format(Locale.ROOT, "Shelly %.1f W <= 100W", plug.activePowerWatts()), monitorGen);
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Failed stopping Vallox Fireplace on low smart-plug wattage: " + ex.getMessage());
                onStateChanged.run();
            }
            return;
        }

        gateway.inLockUncheckedVoid(() -> {
            synchronized (plugLock) {
                if (closed || this.fireplaceMonitorGeneration != monitorGen) {
                    return;
                }
                if (!gateway.isFireplaceActive()) {
                    stopPlugPollingLocked();
                    return;
                }
            }
            try {
                ValloxProtocol.ValloxData current = gateway.readTablesLocked();
                gateway.recordReadEvent(current);
                if (current.extraTimerMinutes() == 0
                        && !current.isBoostActive()
                        && !current.isFireplaceIndefinite()
                        && current.fireplaceTimerMinutes() <= ValloxService.FIREPLACE_RENEW_THRESHOLD_MINUTES) {
                    Map<Integer, Integer> writes = new LinkedHashMap<>();
                    writes.put(ValloxProtocol.A_CYC_FIREPLACE_TIMER, ValloxService.API_FIREPLACE_DURATION_MINUTES);
                    LOG.info(String.format(Locale.ROOT,
                            "Vallox Fireplace timer at %dmin while Shelly reads %.1f W (> 100W); renewing for %dmin",
                            current.fireplaceTimerMinutes(), plug.activePowerWatts(),
                            ValloxService.API_FIREPLACE_DURATION_MINUTES));
                    gateway.writeAndRefreshLocked(writes, String.format(Locale.ROOT,
                            "Renew Fireplace %dmin (Shelly %.1f W > 100W)",
                            ValloxService.API_FIREPLACE_DURATION_MINUTES, plug.activePowerWatts()));
                } else if ((current.extraTimerMinutes() > 0 || current.isBoostActive())
                        && !current.isFireplaceActive()) {
                    // Cooling or Boost was started externally after Fireplace hit 0: do not clobber it.
                    stopPlugPollingAndResetFailures();
                }
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "Vallox check/renew during smart plug poll failed: " + ex.getMessage());
                if (!gateway.client().isConnected()) {
                    stopPlugPollingAndResetFailures();
                }
            }
        });
        onStateChanged.run();
    }

    void stopPlugPollingAndResetFailures() {
        synchronized (plugLock) {
            stopPlugPollingAndResetFailuresLocked();
        }
    }

    private void stopPlugPollingAndResetFailuresLocked() {
        this.consecutivePlugFailures = 0;
        stopPlugPollingLocked();
    }

    private ValloxService.FireplaceStatus exitFireplaceAndRestorePreviousProfile(
            String reason, @Nullable Long expectedMonitorGen
    ) throws IOException {
        boolean exited = gateway.inLock(() -> {
            if (expectedMonitorGen != null) {
                synchronized (plugLock) {
                    if (this.fireplaceMonitorGeneration != expectedMonitorGen || !gateway.isFireplaceActive()) {
                        return false;
                    }
                }
            }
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
                try {
                    gateway.writeAndRefreshLocked(writes, "Stop Fireplace (" + reason + ") -> " + profileName);
                } catch (IOException ex) {
                    if (!gateway.client().isConnected()) {
                        stopPlugPollingAndResetFailures();
                    }
                    throw ex;
                }
            }
            // Cancel plug polling after the Vallox write succeeded (or Fireplace is confirmed inactive).
            stopPlugPollingAndResetFailures();
            return true;
        });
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
        if (closed || smartPlugClient == null || plugScheduler.isShutdown()) {
            return;
        }
        plugPollFuture = plugScheduler.scheduleWithFixedDelay(
                this::pollSmartPlugForFireplaceQuietly,
                ValloxService.SMART_PLUG_POLL_INTERVAL_SECONDS,
                ValloxService.SMART_PLUG_POLL_INTERVAL_SECONDS,
                TimeUnit.SECONDS);
    }

    private void stopPlugPollingLocked() {
        this.fireplaceMonitorGeneration++;
        if (plugPollFuture != null) {
            plugPollFuture.cancel(false);
            plugPollFuture = null;
        }
    }

    private void scheduleImmediatePingIfPeriodicLocked() {
        if (closed || plugPingFuture == null || smartPlugClient == null || plugScheduler.isShutdown()) {
            return;
        }
        plugScheduler.execute(this::pingSmartPlugQuietly);
    }

    void close() {
        synchronized (plugLock) {
            closed = true;
            if (plugPingFuture != null) {
                plugPingFuture.cancel(false);
                plugPingFuture = null;
            }
            stopPlugPollingAndResetFailuresLocked();
            plugScheduler.shutdownNow();
        }
        if (smartPlugClient != null) {
            smartPlugClient.close();
        }
    }
}
