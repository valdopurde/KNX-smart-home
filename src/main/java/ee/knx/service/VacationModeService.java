package ee.knx.service;

import ee.knx.json.JsonObject;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.service.co2.Co2AutoControlService;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Stateful one-shot Vacation Mode scheduler:
 * <ul>
 *   <li>When enabled and {@code startAt} passes, snapshots rooms currently in Home mode and the
 *       current Auto CO₂ setting, switches only originally-Home rooms to Away (staggered for KNX
 *       bus reliability), and ensures Auto CO₂ mode control is enabled.</li>
 *   <li>When {@code endAt} passes or Vacation Mode is manually turned OFF while active, restores
 *       originally-Home rooms back to Home, restores Auto CO₂ if Vacation Mode turned it ON, and
 *       disables Vacation Mode.</li>
 * </ul>
 */
public final class VacationModeService {

    private static final Logger LOG = Logger.getLogger(VacationModeService.class.getName());

    public static final long DEFAULT_ROOM_WRITE_STAGGER_MS = 500L;
    public static final long RETRY_BACKOFF_SECONDS = 60L;

    public enum Phase {
        OFF("off"),
        SCHEDULED("scheduled"),
        ACTIVE("active");

        private final String jsonValue;

        Phase(String jsonValue) {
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

    private static final DateTimeFormatter MINUTE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");

    @FunctionalInterface
    public interface RoomModeWriter {
        void setRoomMode(RoomId room, boolean home) throws IOException;
    }

    @JsonObject
    public record VacationStatus(
            boolean enabled,
            String startAt,
            String endAt,
            boolean startTriggered,
            Phase phase
    ) {}

    private final SettingsStore settingsStore;
    private final Map<String, GaValueState> states;
    private final RoomModeWriter roomModeWriter;
    private final Co2AutoControlService co2AutoControlService;
    private final Runnable onStateChanged;
    private final Clock clock;
    private final ZoneId zoneId;
    private final long roomWriteStaggerMs;

    private final ReentrantLock transitionLock = new ReentrantLock();
    private final Object stateMonitor = new Object();

    private volatile boolean enabled = false;
    private LocalDateTime startAt = null;
    private LocalDateTime endAt = null;
    private boolean startTriggered = false;
    private List<String> savedHomeRooms = List.of();
    private Boolean savedCo2AutoEnabled = null;
    private Instant nextRetryAfter = null;

    public VacationModeService(
            SettingsStore settingsStore,
            Map<String, GaValueState> states,
            RoomModeWriter roomModeWriter,
            Co2AutoControlService co2AutoControlService,
            Runnable onStateChanged,
            Clock clock,
            ZoneId zoneId,
            long roomWriteStaggerMs
    ) {
        this.settingsStore = Objects.requireNonNull(settingsStore, "settingsStore must not be null");
        this.states = Objects.requireNonNull(states, "states must not be null");
        this.roomModeWriter = Objects.requireNonNull(roomModeWriter, "roomModeWriter must not be null");
        this.co2AutoControlService = Objects.requireNonNull(
                co2AutoControlService, "co2AutoControlService must not be null");
        this.onStateChanged = onStateChanged != null ? onStateChanged : () -> {};
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.zoneId = Objects.requireNonNull(zoneId, "zoneId must not be null");
        this.roomWriteStaggerMs = Math.max(0L, roomWriteStaggerMs);
    }

    public void loadFromStore() {
        SettingsStore.VacationModeData data = settingsStore.loadVacationMode();
        LocalDateTime parsedStart = parseOptionalLenient(data.startAt());
        LocalDateTime parsedEnd = parseOptionalLenient(data.endAt());
        boolean restoredEnabled = data.enabled() && parsedStart != null && parsedEnd != null;
        boolean restoredTriggered = restoredEnabled && data.startTriggered();
        List<String> restoredRooms = restoredEnabled ? sanitizeSavedRooms(data.savedHomeRooms()) : List.of();
        Boolean restoredCo2 = restoredEnabled ? data.savedCo2AutoEnabled() : null;

        transitionLock.lock();
        try {
            synchronized (stateMonitor) {
                this.enabled = restoredEnabled;
                this.startAt = parsedStart;
                this.endAt = parsedEnd;
                this.startTriggered = restoredTriggered;
                this.savedHomeRooms = restoredRooms;
                this.savedCo2AutoEnabled = restoredCo2;
                this.nextRetryAfter = null;
            }
        } finally {
            transitionLock.unlock();
        }
        if (restoredEnabled) {
            LOG.info("Restored Vacation Mode state: " + (restoredTriggered ? Phase.ACTIVE : Phase.SCHEDULED)
                    + " (" + formatMinute(parsedStart) + " -> " + formatMinute(parsedEnd) + ")");
        }
    }

    public VacationStatus status() {
        synchronized (stateMonitor) {
            Phase phase = !enabled ? Phase.OFF : (startTriggered ? Phase.ACTIVE : Phase.SCHEDULED);
            return new VacationStatus(
                    enabled,
                    formatMinute(startAt),
                    formatMinute(endAt),
                    startTriggered,
                    phase
            );
        }
    }

    public VacationStatus update(boolean nextEnabled, String rawStartAt, String rawEndAt) throws IOException {
        boolean changed;
        transitionLock.lock();
        try {
            if (!nextEnabled) {
                changed = disableLocked();
            } else {
                changed = enableOrUpdateLocked(rawStartAt, rawEndAt);
            }
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return status();
    }

    public boolean checkAndRun() {
        if (!enabled) {
            return false;
        }
        if (!transitionLock.tryLock()) {
            return false;
        }
        boolean changed = false;
        try {
            if (!enabled || startAt == null || endAt == null) {
                return false;
            }
            Instant nowInstant = clock.instant();
            if (nextRetryAfter != null && nowInstant.isBefore(nextRetryAfter)) {
                return false;
            }
            LocalDateTime now = LocalDateTime.ofInstant(nowInstant, zoneId);
            if (!startTriggered) {
                if (!now.isBefore(endAt)) {
                    changed = expireUnstartedLocked();
                } else if (!now.isBefore(startAt)) {
                    changed = triggerStartLocked(nowInstant);
                }
            } else if (!now.isBefore(endAt)) {
                changed = triggerEndLocked(nowInstant);
            }
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return changed;
    }

    private boolean disableLocked() throws IOException {
        if (!enabled) {
            return false;
        }
        boolean needsRestore = startTriggered || savedCo2AutoEnabled != null;
        if (needsRestore) {
            restorePreVacationStateLocked("manual disable");
        } else {
            LOG.info("Vacation Mode disabled before start");
        }
        persistAndApplyLocked(false, startAt, endAt, false, List.of(), null);
        nextRetryAfter = null;
        return true;
    }

    private boolean enableOrUpdateLocked(String rawStartAt, String rawEndAt) {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), zoneId);
        if (enabled && startTriggered) {
            LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
            if (rawStartAt != null && !rawStartAt.isBlank()) {
                LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
                if (!Objects.equals(parsedStart, startAt)) {
                    throw new IllegalArgumentException(
                            "Cannot change start date/time while Vacation Mode is active");
                }
            }
            if (!parsedEnd.isAfter(now)) {
                throw new IllegalArgumentException("End date/time must be in the future");
            }
            if (startAt != null && !parsedEnd.isAfter(startAt)) {
                throw new IllegalArgumentException("End date/time must be after start date/time");
            }
            if (Objects.equals(endAt, parsedEnd)) {
                return false;
            }
            persistAndApplyLocked(true, startAt, parsedEnd, true, savedHomeRooms, savedCo2AutoEnabled);
            nextRetryAfter = null;
            LOG.info("Updated active Vacation Mode end date/time to " + formatMinute(parsedEnd));
            return true;
        }

        LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
        LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
        if (!parsedStart.isAfter(now)) {
            throw new IllegalArgumentException("Start date/time must be in the future");
        }
        if (!parsedEnd.isAfter(parsedStart)) {
            throw new IllegalArgumentException("End date/time must be after start date/time");
        }
        if (enabled && !startTriggered && Objects.equals(startAt, parsedStart) && Objects.equals(endAt, parsedEnd)) {
            return false;
        }
        persistAndApplyLocked(true, parsedStart, parsedEnd, false, List.of(), null);
        nextRetryAfter = null;
        LOG.info("Scheduled Vacation Mode: " + formatMinute(parsedStart) + " -> " + formatMinute(parsedEnd));
        return true;
    }

    private boolean expireUnstartedLocked() {
        if (savedCo2AutoEnabled != null) {
            try {
                restorePreVacationStateLocked("window expired after partial start");
            } catch (IOException ex) {
                nextRetryAfter = clock.instant().plusSeconds(RETRY_BACKOFF_SECONDS);
                LOG.log(Level.WARNING,
                        "Vacation Mode cleanup failed after partial start; will retry: " + ex.getMessage());
                return false;
            }
        } else {
            LOG.info("Vacation Mode window (" + formatMinute(startAt) + " -> " + formatMinute(endAt)
                    + ") already passed before starting; disabling without changing rooms");
        }
        persistAndApplyLocked(false, startAt, endAt, false, List.of(), null);
        nextRetryAfter = null;
        return true;
    }

    private boolean triggerStartLocked(Instant nowInstant) {
        if (savedCo2AutoEnabled == null) {
            List<String> homeRooms = captureCurrentHomeRooms();
            boolean prevCo2 = co2AutoControlService.isEnabled();
            persistAndApplyLocked(true, startAt, endAt, false, homeRooms, prevCo2);
        }

        try {
            writeRoomsStaggered(savedHomeRooms, false);
        } catch (IOException ex) {
            nextRetryAfter = nowInstant.plusSeconds(RETRY_BACKOFF_SECONDS);
            LOG.log(Level.WARNING, "Vacation Mode start room switch failed; will retry in "
                    + RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
            return false;
        }

        boolean enabledCo2 = false;
        if (!co2AutoControlService.isEnabled()) {
            co2AutoControlService.setEnabled(true);
            enabledCo2 = true;
        }

        persistAndApplyLocked(true, startAt, endAt, true, savedHomeRooms, savedCo2AutoEnabled);
        nextRetryAfter = null;
        LOG.info("Vacation Mode started (rooms set Away: "
                + (savedHomeRooms.isEmpty() ? "none" : String.join(", ", savedHomeRooms))
                + (enabledCo2 ? "; enabled Auto CO2" : "; Auto CO2 already enabled")
                + "; ends " + formatMinute(endAt) + ")");
        return true;
    }

    private boolean triggerEndLocked(Instant nowInstant) {
        try {
            restorePreVacationStateLocked("end date reached");
        } catch (IOException ex) {
            nextRetryAfter = nowInstant.plusSeconds(RETRY_BACKOFF_SECONDS);
            LOG.log(Level.WARNING, "Vacation Mode end room restore failed; will retry in "
                    + RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
            return false;
        }

        persistAndApplyLocked(false, startAt, endAt, false, List.of(), null);
        nextRetryAfter = null;
        return true;
    }

    private void restorePreVacationStateLocked(String reason) throws IOException {
        writeRoomsStaggered(savedHomeRooms, true);
        boolean restoredCo2Off = false;
        if (Boolean.FALSE.equals(savedCo2AutoEnabled) && co2AutoControlService.isEnabled()) {
            co2AutoControlService.setEnabled(false);
            restoredCo2Off = true;
        }
        LOG.info("Vacation Mode ended (" + reason + "; restored Home rooms: "
                + (savedHomeRooms.isEmpty() ? "none" : String.join(", ", savedHomeRooms))
                + (restoredCo2Off ? "; restored Auto CO2 OFF" : "") + ")");
    }

    private List<String> captureCurrentHomeRooms() {
        List<String> homeRooms = new ArrayList<>();
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            if (Boolean.TRUE.equals(GaValueState.boolVal(states, rd.homeGa()))) {
                homeRooms.add(rd.room().id());
            }
        }
        return List.copyOf(homeRooms);
    }

    private void writeRoomsStaggered(List<String> roomIds, boolean targetHome) throws IOException {
        List<RoomId> pending = new ArrayList<>();
        for (String id : roomIds) {
            RoomId room = RoomId.fromId(id);
            if (room == null || room == RoomId.APARTMENT) {
                continue;
            }
            Boolean current = GaValueState.boolVal(states, GroupAddressRegistry.roomHomeGa(room));
            if (Boolean.valueOf(targetHome).equals(current)) {
                continue;
            }
            pending.add(room);
        }
        for (int i = 0; i < pending.size(); i++) {
            roomModeWriter.setRoomMode(pending.get(i), targetHome);
            if (i + 1 < pending.size() && roomWriteStaggerMs > 0L) {
                try {
                    Thread.sleep(roomWriteStaggerMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted during Vacation Mode room writes", ie);
                }
            }
        }
    }

    private void persistAndApplyLocked(
            boolean nextEnabled,
            LocalDateTime nextStart,
            LocalDateTime nextEnd,
            boolean nextTriggered,
            List<String> nextSavedRooms,
            Boolean nextSavedCo2
    ) {
        List<String> roomsCopy = nextSavedRooms != null ? List.copyOf(nextSavedRooms) : List.of();
        settingsStore.saveVacationMode(new SettingsStore.VacationModeData(
                nextEnabled,
                formatMinute(nextStart),
                formatMinute(nextEnd),
                nextTriggered,
                roomsCopy,
                nextSavedCo2
        ));
        synchronized (stateMonitor) {
            this.enabled = nextEnabled;
            this.startAt = nextStart;
            this.endAt = nextEnd;
            this.startTriggered = nextTriggered;
            this.savedHomeRooms = roomsCopy;
            this.savedCo2AutoEnabled = nextSavedCo2;
        }
    }

    private static List<String> sanitizeSavedRooms(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (String id : raw) {
            RoomId room = RoomId.fromId(id);
            if (room != null && room != RoomId.APARTMENT && !out.contains(room.id())) {
                out.add(room.id());
            }
        }
        return List.copyOf(out);
    }

    private static LocalDateTime parseRequiredMinute(String raw, String fieldLabel) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(fieldLabel + " is required");
        }
        LocalDateTime parsed = parseMinute(raw.trim());
        if (parsed == null) {
            throw new IllegalArgumentException(
                    fieldLabel + " must use YYYY-MM-DDTHH:MM format");
        }
        return parsed;
    }

    private static LocalDateTime parseOptionalLenient(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseMinute(raw.trim());
    }

    private static LocalDateTime parseMinute(String text) {
        try {
            LocalDateTime dt = LocalDateTime.parse(text);
            if (dt.getSecond() != 0 || dt.getNano() != 0) {
                return null;
            }
            return dt.withSecond(0).withNano(0);
        } catch (DateTimeParseException ex) {
            return null;
        }
    }

    private static String formatMinute(LocalDateTime dt) {
        return dt != null ? MINUTE_FORMAT.format(dt) : null;
    }
}
