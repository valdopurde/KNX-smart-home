package ee.knx.service.co2;

import ee.knx.co2.Co2SensorClient;
import ee.knx.json.JsonObject;
import ee.knx.service.SettingsStore;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Automatic Vallox Away/Home/Boost mode control driven by 1-minute SCD30 CO₂ readings.
 *
 * <ul>
 *   <li>Away entry: CO₂ &lt; 450 ppm switches Vallox to Away mode.</li>
 *   <li>Away exit: While in Away mode and CO₂ &ge; 480 ppm (up to 800 ppm), switches Vallox to Home mode.</li>
 *   <li>Boost entry: CO₂ &gt; 800 ppm (in Home or Away) switches Vallox to Boost for 27 min.</li>
 *   <li>Boost extend: While Boost is active with &lt; 5 min remaining and CO₂ &ge; 760 ppm, adds +25 min.</li>
 *   <li>Boost exit: While Boost is active and CO₂ &lt; 760 ppm, returns Vallox to Home mode (or Away if CO₂ &lt; 450 ppm).</li>
 *   <li>Manual override: Manual mode changes pause Auto for 30 min.</li>
 *   <li>Fireplace / Cooling override: Pauses Auto completely until Fireplace / Cooling ends.</li>
 * </ul>
 */
public final class Co2AutoControlService {

    private static final Logger LOG = Logger.getLogger(Co2AutoControlService.class.getName());

    public static final double AWAY_ENTRY_CO2_PPM = 450.0;
    public static final double AWAY_EXIT_CO2_PPM = 480.0;
    public static final double ENTRY_CO2_PPM = 800.0;
    public static final double EXIT_CO2_PPM = 760.0;
    public static final int INITIAL_BOOST_MINUTES = 27;
    public static final int EXTEND_THRESHOLD_MINUTES = 5;
    public static final int EXTEND_ADD_MINUTES = 25;
    public static final int MANUAL_OVERRIDE_PAUSE_MINUTES = 30;

    public enum PauseReason {
        OFFLINE("offline"),
        FIREPLACE("fireplace"),
        COOLING("cooling"),
        MANUAL("manual");

        private final String jsonValue;

        PauseReason(String jsonValue) {
            this.jsonValue = jsonValue;
        }

        public String jsonValue() {
            return jsonValue;
        }

        @Override
        public String toString() {
            return jsonValue;
        }
    }

    public static final String PILL_ACTIVE = "Auto";
    public static final String PILL_PAUSED = "Auto (Paused)";

    @JsonObject
    public record AutoStatus(
            boolean enabled,
            boolean paused,
            @Nullable PauseReason pauseReason,
            int manualPauseRemainingMinutes,
            @Nullable String manualPauseUntil,
            @Nullable String pillLabel
    ) {}

    private final SettingsStore settingsStore;
    private final ValloxService valloxService;
    private final Runnable onStateChanged;
    private final Clock clock;
    private final ReentrantLock stateLock = new ReentrantLock();

    private volatile boolean enabled = false;
    private volatile @Nullable Instant manualPauseUntil = null;
    private boolean manualPauseLogPending = false;

    public Co2AutoControlService(
            SettingsStore settingsStore,
            ValloxService valloxService,
            @Nullable Runnable onStateChanged
    ) {
        this(settingsStore, valloxService, onStateChanged, Clock.systemUTC());
    }

    public Co2AutoControlService(
            SettingsStore settingsStore,
            ValloxService valloxService,
            @Nullable Runnable onStateChanged,
            Clock clock
    ) {
        this.settingsStore = settingsStore;
        this.valloxService = valloxService;
        this.onStateChanged = onStateChanged != null ? onStateChanged : () -> {};
        this.clock = clock;
    }

    public void loadFromStore() {
        boolean restored;
        stateLock.lock();
        try {
            restored = settingsStore.loadCo2AutoEnabled();
            this.enabled = restored;
            this.manualPauseUntil = null;
            this.manualPauseLogPending = false;
        } finally {
            stateLock.unlock();
        }
        if (restored) {
            LOG.info("Restored Auto CO2 mode control state: enabled");
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public AutoStatus setEnabled(boolean nextEnabled) {
        boolean changed;
        stateLock.lock();
        try {
            settingsStore.saveCo2AutoEnabled(nextEnabled);
            changed = this.enabled != nextEnabled || this.manualPauseUntil != null;
            this.enabled = nextEnabled;
            this.manualPauseUntil = null;
            this.manualPauseLogPending = false;
        } finally {
            stateLock.unlock();
        }
        if (changed) {
            LOG.info("Auto CO2 mode control " + (nextEnabled ? "enabled" : "disabled"));
            onStateChanged.run();
        }
        return evaluate();
    }

    /**
     * Pauses automatic control for {@link #MANUAL_OVERRIDE_PAUSE_MINUTES} minutes after a
     * manual mode change while Auto mode is enabled.
     */
    public boolean pauseForManualOverride(@Nullable String reason) {
        Instant until;
        stateLock.lock();
        try {
            if (!enabled) {
                return false;
            }
            until = clock.instant().plusSeconds(MANUAL_OVERRIDE_PAUSE_MINUTES * 60L);
            this.manualPauseUntil = until;
            this.manualPauseLogPending = true;
        } finally {
            stateLock.unlock();
        }
        String suffix = (reason != null && !reason.isBlank()) ? (" (" + reason + ")") : "";
        LOG.info("Auto CO2 paused for " + MANUAL_OVERRIDE_PAUSE_MINUTES
                + " min due to manual mode change" + suffix);
        return true;
    }

    /**
     * Clears an expired manual override pause so the UI pill transitions back from
     * {@code Auto (Paused)} to {@code Auto} promptly.
     */
    public boolean clearExpiredManualPause() {
        boolean expired = false;
        stateLock.lock();
        try {
            if (manualPauseUntil != null && !clock.instant().isBefore(manualPauseUntil)) {
                manualPauseUntil = null;
                if (manualPauseLogPending) {
                    manualPauseLogPending = false;
                    expired = true;
                }
            }
        } finally {
            stateLock.unlock();
        }
        if (expired) {
            LOG.info("Auto CO2 manual override pause expired; resuming automatic control");
        }
        return expired;
    }

    /**
     * Evaluates the current Auto CO₂ state for UI/API snapshots.
     */
    public AutoStatus evaluate() {
        boolean isEnabled;
        Instant pauseUntil;
        stateLock.lock();
        try {
            isEnabled = this.enabled;
            pauseUntil = this.manualPauseUntil;
        } finally {
            stateLock.unlock();
        }
        if (!isEnabled) {
            return new AutoStatus(false, false, null, 0, null, null);
        }

        Instant now = clock.instant();
        boolean valloxConnected = valloxService.client().isConnected();
        ValloxProtocol.ValloxData data = valloxConnected ? valloxService.latestData() : null;
        boolean fireplaceActive = data != null && data.isFireplaceActive();
        boolean coolingActive = data != null && data.extraTimerMinutes() > 0;
        boolean manualActive = false;
        int manualRemainingMin = 0;
        String manualPauseUntilStr = null;
        if (pauseUntil != null && now.isBefore(pauseUntil)) {
            manualActive = true;
            long remSec = Duration.between(now, pauseUntil).getSeconds();
            manualRemainingMin = (int) Math.max(1L, (remSec + 59L) / 60L);
            manualPauseUntilStr = pauseUntil.toString();
        }

        PauseReason pauseReason = null;
        if (!valloxConnected) {
            pauseReason = PauseReason.OFFLINE;
        } else if (fireplaceActive) {
            pauseReason = PauseReason.FIREPLACE;
        } else if (coolingActive) {
            pauseReason = PauseReason.COOLING;
        } else if (manualActive) {
            pauseReason = PauseReason.MANUAL;
        }
        boolean paused = pauseReason != null;
        String pillLabel = paused ? PILL_PAUSED : PILL_ACTIVE;
        return new AutoStatus(
                true,
                paused,
                pauseReason,
                manualRemainingMin,
                manualPauseUntilStr,
                pillLabel
        );
    }

    /**
     * Runs automatic Away/Home/Boost evaluation on each 1-minute CO₂ sensor reading.
     *
     * @return {@code true} if Vallox mode/timer or Auto pause state changed
     */
    public boolean onCo2Reading(Co2SensorClient.@Nullable Co2Reading reading) {
        if (reading == null) {
            return false;
        }
        boolean pauseExpired = clearExpiredManualPause();
        if (!canRunAutomaticControl()) {
            if (pauseExpired) {
                onStateChanged.run();
            }
            return pauseExpired;
        }

        try {
            ValloxService.AutoCo2Outcome outcome = valloxService.applyAutoCo2Decision(
                    reading.co2Ppm(), this::canRunAutomaticControl);
            if (outcome.changed()) {
                if (outcome.logMessage() != null && !outcome.logMessage().isBlank()) {
                    LOG.info(outcome.logMessage());
                }
                onStateChanged.run();
                return true;
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Auto CO2 mode switch failed: " + ex.getMessage());
        }

        if (pauseExpired) {
            onStateChanged.run();
            return true;
        }
        return false;
    }

    private boolean canRunAutomaticControl() {
        stateLock.lock();
        try {
            if (!enabled) {
                return false;
            }
            return manualPauseUntil == null || !clock.instant().isBefore(manualPauseUntil);
        } finally {
            stateLock.unlock();
        }
    }
}
