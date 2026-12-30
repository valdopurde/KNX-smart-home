package ee.knx.service;

import ee.knx.json.JsonObject;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.RoomId;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.finetune.HeatingFinetuneService;
import org.jspecify.annotations.Nullable;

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
 *   <li>When enabled and {@code startAt} passes, snapshots the current Auto CO₂ and Heating
 *       Finetune settings, switches all rooms to Away (staggered for KNX bus reliability), ensures
 *       Auto CO₂ mode control is enabled, and turns Heating Finetune OFF.</li>
 *   <li>When {@code endAt} passes or Vacation Mode is manually turned OFF while active, sets
 *       Vannituba and Elutuba to Home, restores Auto CO₂ if Vacation Mode turned it ON, restores
 *       Heating Finetune if Vacation Mode turned it OFF, and disables Vacation Mode.</li>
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
    private static final List<RoomId> ALL_ROOMS = GroupAddressRegistry.rooms().stream()
            .map(GroupAddressRegistry.RoomDescriptor::room)
            .toList();
    private static final List<RoomId> END_HOME_ROOMS = List.of(RoomId.VANNITUBA, RoomId.ELUTUBA);

    @FunctionalInterface
    public interface RoomModeWriter {
        void setRoomMode(RoomId room, boolean home) throws IOException;
    }

    @JsonObject
    public record VacationStatus(
            boolean enabled,
            @Nullable String startAt,
            @Nullable String endAt,
            boolean startTriggered,
            Phase phase
    ) {}

    private final SettingsStore settingsStore;
    private final Map<String, GaValueState> states;
    private final RoomModeWriter roomModeWriter;
    private final Co2AutoControlService co2AutoControlService;
    private final HeatingFinetuneService heatingFinetuneService;
    private final Runnable onStateChanged;
    private final Clock clock;
    private final ZoneId zoneId;
    private final long roomWriteStaggerMs;

    private record DateWindow(LocalDateTime startAt, LocalDateTime endAt) {}

    private sealed interface ModeState permits ModeState.Off, ModeState.Scheduled, ModeState.Starting, ModeState.Active {
        record Off(@Nullable DateWindow lastWindow) implements ModeState {
            static final Off EMPTY = new Off(null);
        }

        record Scheduled(DateWindow window) implements ModeState {}

        record Starting(
                DateWindow window,
                SettingsStore.SavedAutomationState saved
        ) implements ModeState {}

        record Active(
                DateWindow window,
                SettingsStore.SavedAutomationState saved
        ) implements ModeState {}
    }

    private final ReentrantLock transitionLock = new ReentrantLock();

    private volatile ModeState state = ModeState.Off.EMPTY;
    private @Nullable Instant nextRetryAfter = null;

    public VacationModeService(
            SettingsStore settingsStore,
            Map<String, GaValueState> states,
            RoomModeWriter roomModeWriter,
            Co2AutoControlService co2AutoControlService,
            HeatingFinetuneService heatingFinetuneService,
            Runnable onStateChanged,
            Clock clock,
            ZoneId zoneId,
            long roomWriteStaggerMs
    ) {
        this.settingsStore = settingsStore;
        this.states = states;
        this.roomModeWriter = roomModeWriter;
        this.co2AutoControlService = co2AutoControlService;
        this.heatingFinetuneService = heatingFinetuneService;
        this.onStateChanged = onStateChanged;
        this.clock = clock;
        this.zoneId = zoneId;
        this.roomWriteStaggerMs = Math.max(0L, roomWriteStaggerMs);
    }

    public void loadFromStore() {
        SettingsStore.VacationModeData data = settingsStore.loadVacationMode();
        LocalDateTime parsedStart = parseOptionalLenient(data.startAt());
        LocalDateTime parsedEnd = parseOptionalLenient(data.endAt());
        DateWindow window = (parsedStart != null && parsedEnd != null)
                ? new DateWindow(parsedStart, parsedEnd)
                : null;
        ModeState restored;
        if (data.enabled() && window != null) {
            SettingsStore.SavedAutomationState saved = data.savedAutomation();
            if (data.startTriggered()) {
                restored = new ModeState.Active(window,
                        saved != null ? saved : new SettingsStore.SavedAutomationState(false, false));
            } else if (saved != null) {
                restored = new ModeState.Starting(window, saved);
            } else {
                restored = new ModeState.Scheduled(window);
            }
        } else {
            restored = new ModeState.Off(window);
        }

        transitionLock.lock();
        try {
            this.state = restored;
            this.nextRetryAfter = null;
        } finally {
            transitionLock.unlock();
        }
        switch (restored) {
            case ModeState.Scheduled s -> LOG.info("Restored Vacation Mode state: " + Phase.SCHEDULED
                    + " (" + formatMinute(s.window().startAt()) + " -> " + formatMinute(s.window().endAt()) + ")");
            case ModeState.Starting s -> LOG.info("Restored Vacation Mode state: " + Phase.SCHEDULED
                    + " (resuming partial start: " + formatMinute(s.window().startAt())
                    + " -> " + formatMinute(s.window().endAt()) + ")");
            case ModeState.Active a -> LOG.info("Restored Vacation Mode state: " + Phase.ACTIVE
                    + " (" + formatMinute(a.window().startAt()) + " -> " + formatMinute(a.window().endAt()) + ")");
            case ModeState.Off ignored -> {}
        }
    }

    public VacationStatus status() {
        return switch (this.state) {
            case ModeState.Off off -> {
                DateWindow w = off.lastWindow();
                yield new VacationStatus(false,
                        w != null ? formatMinute(w.startAt()) : null,
                        w != null ? formatMinute(w.endAt()) : null,
                        false, Phase.OFF);
            }
            case ModeState.Scheduled s -> new VacationStatus(
                    true, formatMinute(s.window().startAt()), formatMinute(s.window().endAt()), false, Phase.SCHEDULED);
            case ModeState.Starting s -> new VacationStatus(
                    true, formatMinute(s.window().startAt()), formatMinute(s.window().endAt()), false, Phase.SCHEDULED);
            case ModeState.Active a -> new VacationStatus(
                    true, formatMinute(a.window().startAt()), formatMinute(a.window().endAt()), true, Phase.ACTIVE);
        };
    }

    public VacationStatus disable() throws IOException {
        boolean changed;
        transitionLock.lock();
        try {
            changed = disableLocked();
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return status();
    }

    public VacationStatus schedule(String rawStartAt, String rawEndAt) throws IOException {
        boolean changed;
        transitionLock.lock();
        try {
            changed = scheduleLocked(rawStartAt, rawEndAt);
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return status();
    }

    public VacationStatus extendActiveEnd(String rawEndAt) {
        boolean changed;
        transitionLock.lock();
        try {
            if (!(this.state instanceof ModeState.Active active)) {
                throw new IllegalArgumentException("Start date/time is required");
            }
            LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), zoneId);
            changed = updateActiveEndLocked(active, rawEndAt, now);
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return status();
    }

    public boolean checkAndRun() {
        if (this.state instanceof ModeState.Off) {
            return false;
        }
        if (!transitionLock.tryLock()) {
            return false;
        }
        boolean changed;
        try {
            ModeState current = this.state;
            if (current instanceof ModeState.Off) {
                return false;
            }
            Instant nowInstant = clock.instant();
            if (nextRetryAfter != null && nowInstant.isBefore(nextRetryAfter)) {
                return false;
            }
            LocalDateTime now = LocalDateTime.ofInstant(nowInstant, zoneId);
            changed = switch (current) {
                case ModeState.Off ignored -> false;
                case ModeState.Scheduled s -> {
                    if (!now.isBefore(s.window().endAt())) {
                        yield expireUnstartedLocked(s);
                    }
                    if (!now.isBefore(s.window().startAt())) {
                        yield triggerStartLocked(s, nowInstant);
                    }
                    yield false;
                }
                case ModeState.Starting s -> {
                    if (!now.isBefore(s.window().endAt())) {
                        yield expirePartiallyStartedLocked(s);
                    }
                    yield completeStartLocked(s, nowInstant);
                }
                case ModeState.Active a -> !now.isBefore(a.window().endAt()) && triggerEndLocked(a, nowInstant);
            };
        } finally {
            transitionLock.unlock();
        }
        if (changed) {
            onStateChanged.run();
        }
        return changed;
    }

    private boolean disableLocked() throws IOException {
        return switch (this.state) {
            case ModeState.Off ignored -> false;
            case ModeState.Scheduled s -> {
                LOG.info("Vacation Mode disabled before start");
                persistAndApplyLocked(new ModeState.Off(s.window()));
                nextRetryAfter = null;
                yield true;
            }
            case ModeState.Starting s -> {
                endVacationLocked(s.saved(), "manual disable after partial start");
                persistAndApplyLocked(new ModeState.Off(s.window()));
                nextRetryAfter = null;
                yield true;
            }
            case ModeState.Active a -> {
                endVacationLocked(a.saved(), "manual disable");
                persistAndApplyLocked(new ModeState.Off(a.window()));
                nextRetryAfter = null;
                yield true;
            }
        };
    }

    private boolean scheduleLocked(String rawStartAt, String rawEndAt) throws IOException {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), zoneId);
        return switch (this.state) {
            case ModeState.Active active -> {
                LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
                if (!Objects.equals(parsedStart, active.window().startAt())) {
                    throw new IllegalArgumentException(
                            "Cannot change start date/time while Vacation Mode is active");
                }
                yield updateActiveEndLocked(active, rawEndAt, now);
            }
            case ModeState.Starting starting -> {
                LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
                LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
                validateFutureWindow(parsedStart, parsedEnd, now);
                endVacationLocked(starting.saved(), "rescheduled after partial start");
                persistAndApplyLocked(new ModeState.Scheduled(new DateWindow(parsedStart, parsedEnd)));
                nextRetryAfter = null;
                LOG.info("Rescheduled Vacation Mode after partial start: "
                        + formatMinute(parsedStart) + " -> " + formatMinute(parsedEnd));
                yield true;
            }
            case ModeState.Scheduled scheduled -> {
                LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
                LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
                validateFutureWindow(parsedStart, parsedEnd, now);
                DateWindow nextWindow = new DateWindow(parsedStart, parsedEnd);
                if (scheduled.window().equals(nextWindow)) {
                    yield false;
                }
                persistAndApplyLocked(new ModeState.Scheduled(nextWindow));
                nextRetryAfter = null;
                LOG.info("Scheduled Vacation Mode: " + formatMinute(parsedStart) + " -> " + formatMinute(parsedEnd));
                yield true;
            }
            case ModeState.Off ignored -> {
                LocalDateTime parsedStart = parseRequiredMinute(rawStartAt, "Start date/time");
                LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
                validateFutureWindow(parsedStart, parsedEnd, now);
                persistAndApplyLocked(new ModeState.Scheduled(new DateWindow(parsedStart, parsedEnd)));
                nextRetryAfter = null;
                LOG.info("Scheduled Vacation Mode: " + formatMinute(parsedStart) + " -> " + formatMinute(parsedEnd));
                yield true;
            }
        };
    }

    private boolean updateActiveEndLocked(
            ModeState.Active active,
            String rawEndAt,
            LocalDateTime now
    ) {
        LocalDateTime parsedEnd = parseRequiredMinute(rawEndAt, "End date/time");
        if (!parsedEnd.isAfter(now)) {
            throw new IllegalArgumentException("End date/time must be in the future");
        }
        if (!parsedEnd.isAfter(active.window().startAt())) {
            throw new IllegalArgumentException("End date/time must be after start date/time");
        }
        if (Objects.equals(active.window().endAt(), parsedEnd)) {
            return false;
        }
        persistAndApplyLocked(new ModeState.Active(
                new DateWindow(active.window().startAt(), parsedEnd), active.saved()));
        nextRetryAfter = null;
        LOG.info("Updated active Vacation Mode end date/time to " + formatMinute(parsedEnd));
        return true;
    }

    private static void validateFutureWindow(LocalDateTime startAt, LocalDateTime endAt, LocalDateTime now) {
        if (!startAt.isAfter(now)) {
            throw new IllegalArgumentException("Start date/time must be in the future");
        }
        if (!endAt.isAfter(startAt)) {
            throw new IllegalArgumentException("End date/time must be after start date/time");
        }
    }

    private boolean expireUnstartedLocked(ModeState.Scheduled s) {
        LOG.info("Vacation Mode window (" + formatMinute(s.window().startAt()) + " -> " + formatMinute(s.window().endAt())
                + ") already passed before starting; disabling without changing rooms");
        persistAndApplyLocked(new ModeState.Off(s.window()));
        nextRetryAfter = null;
        return true;
    }

    private boolean expirePartiallyStartedLocked(ModeState.Starting s) {
        try {
            endVacationLocked(s.saved(), "window expired after partial start");
        } catch (IOException ex) {
            nextRetryAfter = clock.instant().plusSeconds(RETRY_BACKOFF_SECONDS);
            LOG.log(Level.WARNING,
                    "Vacation Mode cleanup failed after partial start; will retry: " + ex.getMessage());
            return false;
        }
        persistAndApplyLocked(new ModeState.Off(s.window()));
        nextRetryAfter = null;
        return true;
    }

    private boolean triggerStartLocked(ModeState.Scheduled scheduled, Instant nowInstant) {
        SettingsStore.SavedAutomationState saved = new SettingsStore.SavedAutomationState(
                co2AutoControlService.isEnabled(),
                heatingFinetuneService.isEnabled());
        ModeState.Starting starting = new ModeState.Starting(scheduled.window(), saved);
        persistAndApplyLocked(starting);
        return completeStartLocked(starting, nowInstant);
    }

    private boolean completeStartLocked(ModeState.Starting starting, Instant nowInstant) {
        boolean disabledFinetune = false;
        if (heatingFinetuneService.isEnabled()) {
            heatingFinetuneService.setEnabled(false);
            disabledFinetune = true;
        }

        List<RoomId> writtenAway;
        try {
            writtenAway = writeRoomsStaggered(ALL_ROOMS, false);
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

        persistAndApplyLocked(new ModeState.Active(starting.window(), starting.saved()));
        nextRetryAfter = null;
        LOG.info("Vacation Mode started (rooms set Away: "
                + formatRoomIds(writtenAway)
                + (enabledCo2 ? "; enabled Auto CO2" : "; Auto CO2 already enabled")
                + (disabledFinetune ? "; disabled Heating Finetune" : "; Heating Finetune already disabled")
                + "; ends " + formatMinute(starting.window().endAt()) + ")");
        return true;
    }

    private boolean triggerEndLocked(ModeState.Active active, Instant nowInstant) {
        try {
            endVacationLocked(active.saved(), "end date reached");
        } catch (IOException ex) {
            nextRetryAfter = nowInstant.plusSeconds(RETRY_BACKOFF_SECONDS);
            LOG.log(Level.WARNING, "Vacation Mode end room switch failed; will retry in "
                    + RETRY_BACKOFF_SECONDS + "s: " + ex.getMessage());
            return false;
        }

        persistAndApplyLocked(new ModeState.Off(active.window()));
        nextRetryAfter = null;
        return true;
    }

    private void endVacationLocked(SettingsStore.SavedAutomationState saved, String reason) throws IOException {
        List<RoomId> writtenHome = writeRoomsStaggered(END_HOME_ROOMS, true);
        boolean restoredCo2Off = false;
        if (!saved.co2AutoEnabled() && co2AutoControlService.isEnabled()) {
            co2AutoControlService.setEnabled(false);
            restoredCo2Off = true;
        }
        boolean restoredFinetuneOn = false;
        if (saved.heatingFinetuneEnabled() && !heatingFinetuneService.isEnabled()) {
            heatingFinetuneService.setEnabled(true);
            restoredFinetuneOn = true;
        }
        LOG.info("Vacation Mode ended (" + reason + "; Home rooms set: "
                + formatRoomIds(writtenHome)
                + (restoredCo2Off ? "; restored Auto CO2 OFF" : "")
                + (restoredFinetuneOn ? "; restored Heating Finetune ON" : "") + ")");
    }

    private List<RoomId> writeRoomsStaggered(List<RoomId> rooms, boolean targetHome) throws IOException {
        List<RoomId> pending = new ArrayList<>();
        for (RoomId room : rooms) {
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
        return List.copyOf(pending);
    }

    private void persistAndApplyLocked(ModeState next) {
        SettingsStore.VacationModeData data = switch (next) {
            case ModeState.Off off -> {
                DateWindow w = off.lastWindow();
                yield new SettingsStore.VacationModeData(false,
                        w != null ? formatMinute(w.startAt()) : null,
                        w != null ? formatMinute(w.endAt()) : null,
                        false, null);
            }
            case ModeState.Scheduled s -> new SettingsStore.VacationModeData(
                    true, formatMinute(s.window().startAt()), formatMinute(s.window().endAt()), false, null);
            case ModeState.Starting s -> new SettingsStore.VacationModeData(
                    true, formatMinute(s.window().startAt()), formatMinute(s.window().endAt()), false, s.saved());
            case ModeState.Active a -> new SettingsStore.VacationModeData(
                    true, formatMinute(a.window().startAt()), formatMinute(a.window().endAt()), true, a.saved());
        };
        settingsStore.saveVacationMode(data);
        this.state = next;
    }

    private static String formatRoomIds(List<RoomId> rooms) {
        if (rooms.isEmpty()) {
            return "none";
        }
        return String.join(", ", rooms.stream().map(RoomId::id).toList());
    }

    private static LocalDateTime parseRequiredMinute(@Nullable String raw, String fieldLabel) {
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

    private static @Nullable LocalDateTime parseOptionalLenient(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseMinute(raw.trim());
    }

    private static @Nullable LocalDateTime parseMinute(String text) {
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
        return MINUTE_FORMAT.format(dt);
    }
}
