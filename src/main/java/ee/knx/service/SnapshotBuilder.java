package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.logging.AppLog;
import ee.knx.logging.Co2EventLog;
import ee.knx.logging.TelegramLog;
import ee.knx.logging.ValloxEventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.co2.Co2SensorService;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.knx.BaosPoller;
import ee.knx.service.knx.KnxSnapshotBuilder;
import ee.knx.service.timer.CoolingTimerService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.timer.TimerSnapshotBuilder;
import ee.knx.service.timer.ValloxTempTimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.util.SystemMetricsReader;
import ee.knx.vallox.ValloxProtocol;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Assembles the /api/state and SSE JSON snapshots by composing domain-specific snapshot builders.
 */
public final class SnapshotBuilder {

    public record Sources(
            AppConfig config,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            BaosPoller baosPoller,
            Supplier<@Nullable KnxTunnelClient> tunnelSupplier,
            ValloxService valloxService,
            Co2SensorService co2SensorService,
            Co2AutoControlService co2AutoControlService,
            BooleanSupplier fireplaceAutoEnabledSupplier,
            VacationModeService vacationModeService,
            HeatingFinetuneService heatingFinetuneService,
            TimerService timerService,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService,
            RoomTemperatureLogService roomTempLogService,
            HeatingStatsStore heatingStatsStore,
            TelegramLog telegramLog,
            Co2EventLog co2EventLog,
            AppLog appLog,
            IntSupplier activeClientCountSupplier,
            Supplier<@Nullable String> uiHashSupplier,
            Supplier<@Nullable String> serverEndpointSupplier,
            Supplier<SystemMetricsReader.@Nullable SystemMetrics> systemMetricsSupplier
    ) {}

    public record SectionPayloads(
            String roomsJson,
            String apartmentJson,
            String connKnxJson,
            String connValloxJson,
            String connCo2Json,
            String serverJson,
            String timersJson
    ) {}

    private final Sources s;
    private final String bootId = UUID.randomUUID().toString();

    SnapshotBuilder(Sources sources) {
        this.s = sources;
    }

    public Map<String, Object> build(boolean includeLogsAndGroupAddresses) {
        return build(includeLogsAndGroupAddresses, includeLogsAndGroupAddresses, null);
    }

    public Map<String, Object> build(boolean includeLogsAndGroupAddresses, boolean includeRoomTempLog) {
        return build(includeLogsAndGroupAddresses, includeRoomTempLog, null);
    }

    public Map<String, Object> build(
            boolean includeLogsAndGroupAddresses,
            boolean includeRoomTempLog,
            @Nullable Integer activeClientCountOverride
    ) {
        return build(includeLogsAndGroupAddresses, includeRoomTempLog, activeClientCountOverride, null, 0L);
    }

    public Map<String, Object> build(
            boolean includeLogsAndGroupAddresses,
            boolean includeRoomTempLog,
            @Nullable Integer activeClientCountOverride,
            @Nullable String clientBootId,
            long sinceTempLogRev
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", s.config().demoMode() ? "demo" : "live");
        root.put("timestamp", Instant.now().toString());
        root.put("connections", buildConnections());
        int activeClients = activeClientCountOverride != null
                ? activeClientCountOverride
                : s.activeClientCountSupplier().getAsInt();
        root.put("server", buildServer(activeClients));
        root.put("apartment", buildApartment());
        root.put("rooms", KnxSnapshotBuilder.buildRooms(s.states(), s.discoveredRoomNames()));
        if (includeLogsAndGroupAddresses) {
            root.put("groupAddresses", KnxSnapshotBuilder.buildGroupAddresses(s.states()));
        }
        root.put("timers", TimerSnapshotBuilder.buildTimers(s.timerService(), s.discoveredRoomNames()));
        root.put("coolingTimers", TimerSnapshotBuilder.buildCoolingTimers(s.coolingTimerService()));
        root.put("valloxTempTimers", TimerSnapshotBuilder.buildValloxTempTimers(s.valloxTempTimerService()));
        if (includeRoomTempLog) {
            putRoomTempLogSection(root, clientBootId, sinceTempLogRev);
        }
        root.put("timerTargets", TimerSnapshotBuilder.buildTimerTargets(
                s.discoveredWriteDp(), s.discoveredRoomNames()));
        if (includeLogsAndGroupAddresses) {
            root.put("telegrams", s.telegramLog().recent());
            root.put("valloxEvents", s.valloxService().eventLog().recent());
            root.put("co2Events", s.co2EventLog().recent());
            root.put("appLogs", s.appLog().recent());
        }
        return root;
    }

    public SectionPayloads buildSectionPayloads() {
        Map<String, Object> connections = buildConnections();
        Map<String, Object> connKnx = new LinkedHashMap<>(2);
        connKnx.put("baosRest", connections.get("baosRest"));
        connKnx.put("knxTunnel", connections.get("knxTunnel"));

        Map<String, Object> connVallox = new LinkedHashMap<>(2);
        connVallox.put("vallox", connections.get("vallox"));
        connVallox.put("shelly", connections.get("shelly"));

        Map<String, Object> connCo2 = new LinkedHashMap<>(1);
        connCo2.put("co2", connections.get("co2"));

        Map<String, Object> timersBundle = new LinkedHashMap<>(4);
        timersBundle.put("timers", TimerSnapshotBuilder.buildTimers(s.timerService(), s.discoveredRoomNames()));
        timersBundle.put("coolingTimers", TimerSnapshotBuilder.buildCoolingTimers(s.coolingTimerService()));
        timersBundle.put("valloxTempTimers", TimerSnapshotBuilder.buildValloxTempTimers(s.valloxTempTimerService()));
        timersBundle.put("timerTargets", TimerSnapshotBuilder.buildTimerTargets(
                s.discoveredWriteDp(), s.discoveredRoomNames()));

        return new SectionPayloads(
                Json.stringify(KnxSnapshotBuilder.buildRooms(s.states(), s.discoveredRoomNames()), 1024),
                Json.stringify(buildApartment(), 1024),
                Json.stringify(connKnx, 512),
                Json.stringify(connVallox, 2048),
                Json.stringify(connCo2, 256),
                Json.stringify(buildServer(s.activeClientCountSupplier().getAsInt()), 256),
                Json.stringify(timersBundle, 4096)
        );
    }

    public static SectionPayloads extractSectionPayloads(Map<String, Object> snapshot) {
        Map<?, ?> connections = snapshot.get("connections") instanceof Map<?, ?> m ? m : Map.of();
        Map<String, Object> connKnx = new LinkedHashMap<>(2);
        connKnx.put("baosRest", connections.get("baosRest"));
        connKnx.put("knxTunnel", connections.get("knxTunnel"));

        Map<String, Object> connVallox = new LinkedHashMap<>(2);
        connVallox.put("vallox", connections.get("vallox"));
        connVallox.put("shelly", connections.get("shelly"));

        Map<String, Object> connCo2 = new LinkedHashMap<>(1);
        connCo2.put("co2", connections.get("co2"));

        Map<String, Object> timersBundle = new LinkedHashMap<>(4);
        timersBundle.put("timers", snapshot.get("timers"));
        timersBundle.put("coolingTimers", snapshot.get("coolingTimers"));
        timersBundle.put("valloxTempTimers", snapshot.get("valloxTempTimers"));
        timersBundle.put("timerTargets", snapshot.get("timerTargets"));

        return new SectionPayloads(
                Json.stringify(snapshot.get("rooms"), 1024),
                Json.stringify(snapshot.get("apartment"), 1024),
                Json.stringify(connKnx, 512),
                Json.stringify(connVallox, 2048),
                Json.stringify(connCo2, 256),
                Json.stringify(snapshot.get("server"), 256),
                Json.stringify(timersBundle, 4096)
        );
    }

    private void putRoomTempLogSection(
            Map<String, Object> root, @Nullable String clientBootId, long sinceTempLogRev) {
        boolean canUseCursor = sinceTempLogRev > 0L && bootId.equals(clientBootId);
        if (!canUseCursor) {
            RoomTemperatureLogService.Delta full = s.roomTempLogService().fullSnapshot();
            root.put("roomTempLog", full.samples());
            root.put("roomTempLogRev", full.revision());
            return;
        }
        RoomTemperatureLogService.Delta delta = s.roomTempLogService().deltaSince(sinceTempLogRev);
        if (delta == null) {
            root.put("roomTempLogRev", sinceTempLogRev);
        } else if (delta.fullSnapshot()) {
            root.put("roomTempLog", delta.samples());
            root.put("roomTempLogRev", delta.revision());
        } else {
            root.put("roomTempLogRev", delta.revision());
            if (!delta.samples().isEmpty()) {
                root.put("roomTempLogDelta", delta.samples());
            }
        }
    }

    public Map<String, Object> buildLogs(long sinceTgSeq, long sinceVxSeq, long sinceCo2Seq, long sinceAppSeq) {
        long tgSeq = s.telegramLog().latestSeq();
        long vxSeq = s.valloxService().eventLog().latestSeq();
        long co2Seq = s.co2EventLog().latestSeq();
        long appSeq = s.appLog().latestSeq();

        List<TelegramLog.TelegramRecord> tg = s.telegramLog().recentSince(sinceTgSeq);
        List<ValloxEventLog.ValloxEventRecord> vx = s.valloxService().eventLog().recentSince(sinceVxSeq);
        List<Co2EventLog.Co2EventRecord> co2 = s.co2EventLog().recentSince(sinceCo2Seq);
        List<AppLog.AppLogRecord> app = s.appLog().recentSince(sinceAppSeq);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bootId", bootId);
        out.put("tgSeq", tgSeq);
        out.put("vxSeq", vxSeq);
        out.put("co2Seq", co2Seq);
        out.put("appSeq", appSeq);
        if (sinceTgSeq <= 0L || !tg.isEmpty()) {
            out.put("telegrams", tg);
        }
        if (sinceVxSeq <= 0L || !vx.isEmpty()) {
            out.put("valloxEvents", vx);
        }
        if (sinceCo2Seq <= 0L || !co2.isEmpty()) {
            out.put("co2Events", co2);
        }
        if (sinceAppSeq <= 0L || !app.isEmpty()) {
            out.put("appLogs", app);
        }
        return out;
    }

    private Map<String, Object> buildConnections() {
        String currentMonth = YearMonth.now(ZoneId.systemDefault()).toString();
        Map<String, Integer> heatingByMonth = s.heatingStatsStore().heatingMinutesByMonth();
        Map<String, Integer> valloxHeatingByMonth = s.heatingStatsStore().valloxHeatingWattMinutesByMonth();

        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("baosRest", KnxSnapshotBuilder.buildBaosConnection(s.config(), s.baosPoller()));
        connections.put("knxTunnel", KnxSnapshotBuilder.buildTunnelConnection(
                s.config(), s.tunnelSupplier().get(), currentMonth, heatingByMonth));
        connections.put("vallox", ValloxService.toConnectionSnapshot(
                s.valloxService(),
                s.config().demoMode(),
                s.config().valloxHost(),
                s.config().valloxPort(),
                currentMonth,
                valloxHeatingByMonth));
        connections.put("shelly", ValloxService.toShellySnapshot(
                s.valloxService(), s.config().shellyPlugUrl()));
        connections.put("co2", Co2SensorService.toConnectionSnapshot(
                s.co2SensorService(), s.config().co2I2cBus()));
        return connections;
    }

    private JsonMap buildServer(int activeClients) {
        JsonMap server = new JsonMap();
        server.put("bootId", bootId);
        String endpoint = s.serverEndpointSupplier().get();
        server.put("endpoint", endpoint != null && !endpoint.isBlank() ? endpoint : null);
        server.put("clients", Math.max(0, activeClients));
        String hash = s.uiHashSupplier().get();
        if (hash != null && !hash.isBlank()) {
            server.put("uiHash", hash);
        }
        SystemMetricsReader.SystemMetrics metrics = s.systemMetricsSupplier().get();
        server.put("cpuTempC", metrics != null ? metrics.cpuTempC() : null);
        server.put("uptimeSeconds", metrics != null ? metrics.uptimeSeconds() : null);
        server.put("freeMemoryMb", metrics != null ? metrics.freeMemoryMb() : null);
        server.put("totalMemoryMb", metrics != null ? metrics.totalMemoryMb() : null);
        server.put("timeZone", ZoneId.systemDefault().getId());
        return server;
    }

    private JsonMap buildApartment() {
        List<GroupAddressRegistry.RoomDescriptor> roomList = GroupAddressRegistry.rooms();
        int homeCount = 0;
        int knownRooms = 0;
        for (GroupAddressRegistry.RoomDescriptor rd : roomList) {
            Boolean home = GaValueState.boolVal(s.states(), rd.homeGa());
            if (home != null) {
                knownRooms++;
                if (home) homeCount++;
            }
        }
        int totalRooms = roomList.size();

        JsonMap m = new JsonMap();
        m.put("title", s.baosPoller().apartmentTitle());
        m.put("comfortMode", GaValueState.boolVal(s.states(), GroupAddressRegistry.GA_COMFORT_MODE));
        m.put("ventilationHome", resolveVentilationHome());
        m.put("statusFlag", GaValueState.boolVal(s.states(), GroupAddressRegistry.GA_APARTMENT_STATUS));
        m.put("roomsHomeCount", homeCount);
        m.put("roomsKnownCount", knownRooms);
        m.put("allRoomsHome", knownRooms == totalRooms && homeCount == totalRooms);
        m.put("allRoomsAway", knownRooms == totalRooms && homeCount == 0);
        m.put("anyHeating", ValloxService.anyRoomHeating(s.states()));
        boolean valloxConnected = s.valloxService().client().isConnected();
        m.put("valloxConnected", valloxConnected);
        Boolean ventHeating = null;
        ValloxProtocol.ValloxData vd = valloxConnected ? s.valloxService().latestData() : null;
        if (vd != null) {
            ventHeating = vd.isHeaterOn();
        }
        m.put("cooling", s.valloxService().evaluateCooling());
        m.put("boost", s.valloxService().evaluateBoost());
        m.put("fireplace", s.valloxService().evaluateFireplace());
        m.put("co2Auto", s.co2AutoControlService().evaluate());
        boolean fireplaceAutoEnabled = s.fireplaceAutoEnabledSupplier().getAsBoolean();
        m.put("fireplaceAuto", Map.of("enabled", fireplaceAutoEnabled));
        m.put("vacationMode", s.vacationModeService().status());
        m.put("heatingFinetune", s.heatingFinetuneService().status());
        m.put("ventilationHeating", ventHeating);
        return m;
    }

    private @Nullable Boolean resolveVentilationHome() {
        GaValueState st = s.states().get(GroupAddressRegistry.GA_VENTILATION);
        Boolean knxVentHome = (st != null && st.value() instanceof Boolean b) ? b : null;
        if (s.valloxService().client().isConnected()) {
            ValloxProtocol.ValloxData vd = s.valloxService().latestData();
            if (vd != null && vd.updatedAt() != null
                    && (st == null || st.updatedAt() == null || vd.updatedAt().isAfter(st.updatedAt()))) {
                return vd.state() == ValloxProtocol.STATE_HOME;
            }
        }
        return knxVentHome;
    }
}
