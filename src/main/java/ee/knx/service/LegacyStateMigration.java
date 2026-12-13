package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.model.CoolingTimer;
import ee.knx.model.ValloxTempTimer;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.timer.LocalTimerStore;
import ee.knx.util.AtomicJsonFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Temporary one-way fallback migrating data from the legacy monolithic {@code knx-state.json}
 * into the split per-domain JSON files ({@code knx-bus-state.json}, {@code cooling-timers.json},
 * {@code vallox-temp-timers.json}, {@code knx-settings.json}, {@code knx-heating-stats.json}).
 *
 * <p>Safe to delete this class and its single call in {@link ApartmentController#loadPersistedState()}
 * once all deployments have migrated.
 */
public final class LegacyStateMigration {

    private static final Logger LOG = Logger.getLogger(LegacyStateMigration.class.getName());

    private LegacyStateMigration() {}

    public static void migrateIfNeeded(AppConfig config) {
        if (config == null || config.demoMode()) {
            return;
        }
        migrateIfNeeded(
                config.stateFile(),
                config.busStateFile(),
                config.coolingTimersFile(),
                config.valloxTempTimersFile(),
                config.settingsFile(),
                config.heatingStatsFile()
        );
    }

    public static void migrateIfNeeded(
            Path legacyFile,
            Path busStateFile,
            Path coolingTimersFile,
            Path valloxTempTimersFile,
            Path settingsFile,
            Path heatingStatsFile
    ) {
        if (legacyFile == null || !Files.exists(legacyFile)) {
            return;
        }
        boolean needBus = busStateFile != null && !Files.exists(busStateFile);
        boolean needCooling = coolingTimersFile != null && !Files.exists(coolingTimersFile);
        boolean needValloxTemp = valloxTempTimersFile != null && !Files.exists(valloxTempTimersFile);
        boolean needSettings = settingsFile != null && !Files.exists(settingsFile);
        boolean needHeating = heatingStatsFile != null && !Files.exists(heatingStatsFile);
        if (!needBus && !needCooling && !needValloxTemp && !needSettings && !needHeating) {
            return;
        }

        Map<String, Object> root;
        try {
            String content = Files.readString(legacyFile, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) {
                return;
            }
            root = Json.parseObject(content);
        } catch (IOException | RuntimeException ex) {
            LOG.log(Level.WARNING, "Could not read legacy state file " + legacyFile
                    + " for migration: " + ex.getMessage());
            return;
        }

        String migratedAt = Instant.now().toString();
        List<String> migrated = new ArrayList<>();

        if (needBus) {
            Map<String, Object> bus = Json.asObject(root.get("busOnlyStates"));
            if (bus != null && !bus.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("savedAt", migratedAt);
                out.put("busOnlyStates", bus);
                if (writeQuietly(busStateFile, out, "bus-only KNX states")) {
                    migrated.add("busOnlyStates");
                }
            }
        }

        if (needCooling) {
            List<CoolingTimer> cooling = LocalTimerStore.parseCoolingList(root.get("coolingTimers"));
            if (!cooling.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("savedAt", migratedAt);
                out.put("timers", cooling);
                if (writeQuietly(coolingTimersFile, out, "Cooling timers")) {
                    migrated.add("coolingTimers");
                }
            }
        }

        if (needValloxTemp) {
            List<ValloxTempTimer> tempTimers = LocalTimerStore.parseValloxTempList(root.get("valloxTempTimers"));
            if (!tempTimers.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("savedAt", migratedAt);
                out.put("timers", tempTimers);
                if (writeQuietly(valloxTempTimersFile, out, "Vallox target temp timers")) {
                    migrated.add("valloxTempTimers");
                }
            }
        }

        if (needSettings) {
            boolean co2Auto = Boolean.TRUE.equals(Json.asBoolean(root.get("co2AutoEnabled")));
            Boolean fpAuto = Json.asBoolean(root.get("fireplaceAutoEnabled"));
            boolean fireplaceDisabled = Boolean.FALSE.equals(fpAuto);
            if (co2Auto || fireplaceDisabled) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("savedAt", migratedAt);
                if (co2Auto) {
                    out.put("co2AutoEnabled", true);
                }
                if (fireplaceDisabled) {
                    out.put("fireplaceAutoEnabled", false);
                }
                if (writeQuietly(settingsFile, out, "automation settings")) {
                    migrated.add("settings");
                }
            }
        }

        if (needHeating) {
            Map<String, Integer> knxHeating = HeatingStatsStore.parseMonthlyIntMap(root.get("heatingMinutesByMonth"));
            Map<String, Integer> valloxHeating = HeatingStatsStore.parseMonthlyIntMap(
                    root.get("valloxHeatingWattMinutesByMonth"));
            if (!knxHeating.isEmpty() || !valloxHeating.isEmpty()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("savedAt", migratedAt);
                if (!knxHeating.isEmpty()) {
                    out.put("heatingMinutesByMonth", knxHeating);
                }
                if (!valloxHeating.isEmpty()) {
                    out.put("valloxHeatingWattMinutesByMonth", valloxHeating);
                }
                if (writeQuietly(heatingStatsFile, out, "monthly heating stats")) {
                    migrated.add("heatingStats");
                }
            }
        }

        if (!migrated.isEmpty()) {
            LOG.info("Migrated " + String.join(", ", migrated) + " from legacy " + legacyFile);
        }
    }

    private static boolean writeQuietly(Path target, Map<String, Object> payload, String label) {
        try {
            AtomicJsonFile.write(target, Json.stringify(payload));
            return true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed migrating " + label + " to " + target + ": " + ex.getMessage());
            return false;
        }
    }
}
