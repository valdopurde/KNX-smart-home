package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.util.AtomicJsonFile;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Crash-safe JSON persistence for application automation toggles ({@code knx-settings.json}).
 */
public final class SettingsStore {

    private static final Logger LOG = Logger.getLogger(SettingsStore.class.getName());

    public record VacationModeData(
            boolean enabled,
            @Nullable String startAt,
            @Nullable String endAt,
            boolean startTriggered,
            List<String> savedHomeRooms,
            @Nullable Boolean savedCo2AutoEnabled
    ) {
        public static final VacationModeData OFF =
                new VacationModeData(false, null, null, false, List.of(), null);

        public VacationModeData {
            savedHomeRooms = savedHomeRooms != null ? List.copyOf(savedHomeRooms) : List.of();
        }

        boolean isEmptyDefault() {
            return !enabled
                    && startAt == null
                    && endAt == null
                    && !startTriggered
                    && savedHomeRooms.isEmpty()
                    && savedCo2AutoEnabled == null;
        }
    }

    public record HeatingFinetuneData(boolean enabled, double targetTempC) {
        public static final double DEFAULT_TARGET_TEMP_C = 20.8;
        public static final HeatingFinetuneData DEFAULT = new HeatingFinetuneData(false, DEFAULT_TARGET_TEMP_C);

        boolean isEmptyDefault() {
            return !enabled && Math.abs(targetTempC - DEFAULT_TARGET_TEMP_C) < 1e-6;
        }
    }

    private final @Nullable Path file;
    private final boolean enabled;
    private final ReentrantLock fileLock = new ReentrantLock();
    private boolean co2AutoEnabled = false;
    private boolean fireplaceAutoEnabled = true;
    private VacationModeData vacationMode = VacationModeData.OFF;
    private HeatingFinetuneData heatingFinetune = HeatingFinetuneData.DEFAULT;
    private boolean hydrated = false;

    public SettingsStore(@Nullable Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled && file != null;
    }

    public boolean loadCo2AutoEnabled() {
        if (!enabled) {
            return false;
        }
        fileLock.lock();
        try {
            return hydrateLocked() && co2AutoEnabled;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveCo2AutoEnabled(boolean nextEnabled) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist CO2 auto setting because existing settings file " + file + " could not be read"));
            }
            boolean prev = this.co2AutoEnabled;
            this.co2AutoEnabled = nextEnabled;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.co2AutoEnabled = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    public boolean loadFireplaceAutoEnabled() {
        if (!enabled) {
            return true;
        }
        fileLock.lock();
        try {
            return !hydrateLocked() || fireplaceAutoEnabled;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveFireplaceAutoEnabled(boolean nextEnabled) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist Automatic Fireplace mode setting because existing settings file "
                                + file + " could not be read"));
            }
            boolean prev = this.fireplaceAutoEnabled;
            this.fireplaceAutoEnabled = nextEnabled;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.fireplaceAutoEnabled = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    public VacationModeData loadVacationMode() {
        if (!enabled) {
            return VacationModeData.OFF;
        }
        fileLock.lock();
        try {
            return hydrateLocked() ? vacationMode : VacationModeData.OFF;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveVacationMode(VacationModeData next) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist Vacation mode setting because existing settings file "
                                + file + " could not be read"));
            }
            VacationModeData prev = this.vacationMode;
            this.vacationMode = next;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.vacationMode = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    public HeatingFinetuneData loadHeatingFinetune() {
        if (!enabled) {
            return HeatingFinetuneData.DEFAULT;
        }
        fileLock.lock();
        try {
            return hydrateLocked() ? heatingFinetune : HeatingFinetuneData.DEFAULT;
        } finally {
            fileLock.unlock();
        }
    }

    public void saveHeatingFinetune(HeatingFinetuneData next) {
        if (!enabled) {
            return;
        }
        fileLock.lock();
        try {
            if (!hydrateLocked()) {
                throw new UncheckedIOException(new IOException(
                        "Cannot persist Heating Finetune setting because existing settings file "
                                + file + " could not be read"));
            }
            HeatingFinetuneData prev = this.heatingFinetune;
            this.heatingFinetune = next;
            try {
                writeLocked();
            } catch (RuntimeException ex) {
                this.heatingFinetune = prev;
                throw ex;
            }
        } finally {
            fileLock.unlock();
        }
    }

    private boolean hydrateLocked() {
        if (hydrated) {
            return true;
        }
        AtomicJsonFile.ReadResult result = AtomicJsonFile.readObject(file, "settings");
        if (!result.isSafeToOverwrite()) {
            return false;
        }
        Map<String, @Nullable Object> root = result.root();
        if (result.status() == AtomicJsonFile.ReadStatus.OK && root != null) {
            this.co2AutoEnabled = Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled")));
            Boolean fp = Json.asBoolean(root.get("fireplaceAutoEnabled"));
            this.fireplaceAutoEnabled = fp != null ? fp : true;
            this.vacationMode = parseVacationMode(Json.asObject(root.get("vacationMode")));
            this.heatingFinetune = parseHeatingFinetune(Json.asObject(root.get("heatingFinetune")));
        }
        hydrated = true;
        return true;
    }

    private static HeatingFinetuneData parseHeatingFinetune(@Nullable Map<String, @Nullable Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return HeatingFinetuneData.DEFAULT;
        }
        boolean isEnabled = Boolean.TRUE.equals(Json.asBoolean(raw.get("enabled")));
        Double target = Json.asDouble(raw.get("targetTempC"));
        double resolvedTarget = (target != null && Double.isFinite(target))
                ? target
                : HeatingFinetuneData.DEFAULT_TARGET_TEMP_C;
        return new HeatingFinetuneData(isEnabled, resolvedTarget);
    }

    private static VacationModeData parseVacationMode(@Nullable Map<String, @Nullable Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return VacationModeData.OFF;
        }
        boolean isEnabled = Boolean.TRUE.equals(Json.asBoolean(raw.get("enabled")));
        String startAt = normalizeOptionalString(Json.asString(raw.get("startAt")));
        String endAt = normalizeOptionalString(Json.asString(raw.get("endAt")));
        boolean startTriggered = Boolean.TRUE.equals(Json.asBoolean(raw.get("startTriggered")));
        List<String> savedHomeRooms = parseStringList(Json.asList(raw.get("savedHomeRooms")));
        Boolean savedCo2 = Json.asBoolean(raw.get("savedCo2AutoEnabled"));
        return new VacationModeData(isEnabled, startAt, endAt, startTriggered, savedHomeRooms, savedCo2);
    }

    private static @Nullable String normalizeOptionalString(@Nullable String s) {
        if (s == null) {
            return null;
        }
        String trimmed = s.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static List<String> parseStringList(@Nullable List<@Nullable Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>(raw.size());
        for (Object item : raw) {
            String val = normalizeOptionalString(Json.asString(item));
            if (val != null) {
                out.add(val);
            }
        }
        return List.copyOf(out);
    }

    private void writeLocked() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("savedAt", Instant.now().toString());
        if (co2AutoEnabled) {
            root.put("co2AutoEnabled", true);
        }
        root.put("fireplaceAutoEnabled", fireplaceAutoEnabled);
        if (vacationMode != null && !vacationMode.isEmptyDefault()) {
            Map<String, Object> vm = new LinkedHashMap<>();
            vm.put("enabled", vacationMode.enabled());
            if (vacationMode.startAt() != null) {
                vm.put("startAt", vacationMode.startAt());
            }
            if (vacationMode.endAt() != null) {
                vm.put("endAt", vacationMode.endAt());
            }
            if (vacationMode.startTriggered()) {
                vm.put("startTriggered", true);
            }
            if (!vacationMode.savedHomeRooms().isEmpty()) {
                vm.put("savedHomeRooms", vacationMode.savedHomeRooms());
            }
            if (vacationMode.savedCo2AutoEnabled() != null) {
                vm.put("savedCo2AutoEnabled", vacationMode.savedCo2AutoEnabled());
            }
            root.put("vacationMode", vm);
        }
        if (heatingFinetune != null && !heatingFinetune.isEmptyDefault()) {
            Map<String, Object> hf = new LinkedHashMap<>();
            hf.put("enabled", heatingFinetune.enabled());
            hf.put("targetTempC", heatingFinetune.targetTempC());
            root.put("heatingFinetune", hf);
        }
        if (file == null) {
            return;
        }
        try {
            AtomicJsonFile.write(file, Json.stringify(root));
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist settings to " + file + ": " + ex.getMessage());
            throw new UncheckedIOException("Could not persist settings to " + file, ex);
        }
    }
}
