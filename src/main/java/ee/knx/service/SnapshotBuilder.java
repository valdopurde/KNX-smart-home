package ee.knx.service;

import ee.knx.config.AppConfig;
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
            @Nullable ValloxService valloxService,
            @Nullable Co2SensorService co2SensorService,
            @Nullable Co2AutoControlService co2AutoControlService,
            @Nullable BooleanSupplier fireplaceAutoEnabledSupplier,
            @Nullable VacationModeService vacationModeService,
            @Nullable HeatingFinetuneService heatingFinetuneService,
            TimerService timerService,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService,
            @Nullable RoomTemperatureLogService roomTempLogService,
            @Nullable HeatingStatsStore heatingStatsStore,
            TelegramLog telegramLog,
            @Nullable Co2EventLog co2EventLog,
            @Nullable AppLog appLog,
            @Nullable IntSupplier activeClientCountSupplier,
            @Nullable Supplier<@Nullable String> uiHashSupplier,
            @Nullable Supplier<@Nullable String> serverEndpointSupplier,
            @Nullable Supplier<SystemMetricsReader.@Nullable SystemMetrics> systemMetricsSupplier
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
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", s.config().demoMode() ? "demo" : "live");
        root.put("timestamp", Instant.now().toString());
        root.put("connections", buildConnections());
        int activeClients = activeClientCountOverride != null
                ? activeClientCountOverride
                : (s.activeClientCountSupplier() != null ? s.activeClientCountSupplier().getAsInt() : 0);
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
            root.put("roomTempLog", s.roomTempLogService() != null ? s.roomTempLogService().recentSamples() : List.of());
        }
        root.put("timerTargets", TimerSnapshotBuilder.buildTimerTargets(
                s.discoveredWriteDp(), s.discoveredRoomNames()));
        if (includeLogsAndGroupAddresses) {
            root.put("telegrams", s.telegramLog().recent());
            root.put("valloxEvents", s.valloxService() != null ? s.valloxService().eventLog().recent() : List.of());
            root.put("co2Events", s.co2EventLog() != null ? s.co2EventLog().recent() : List.of());
            root.put("appLogs", s.appLog() != null ? s.appLog().recent() : List.of());
        }
        return root;
    }

    public Map<String, Object> buildLogs(long sinceTgSeq, long sinceVxSeq, long sinceCo2Seq, long sinceAppSeq) {
        long tgSeq = s.telegramLog().latestSeq();
        long vxSeq = s.valloxService() != null ? s.valloxService().eventLog().latestSeq() : 0L;
        long co2Seq = s.co2EventLog() != null ? s.co2EventLog().latestSeq() : 0L;
        long appSeq = s.appLog() != null ? s.appLog().latestSeq() : 0L;

        List<TelegramLog.TelegramRecord> tg = s.telegramLog().recentSince(sinceTgSeq);
        List<ValloxEventLog.ValloxEventRecord> vx = s.valloxService() != null
                ? s.valloxService().eventLog().recentSince(sinceVxSeq)
                : List.of();
        List<Co2EventLog.Co2EventRecord> co2 = s.co2EventLog() != null
                ? s.co2EventLog().recentSince(sinceCo2Seq)
                : List.of();
        List<AppLog.AppLogRecord> app = s.appLog() != null
                ? s.appLog().recentSince(sinceAppSeq)
                : List.of();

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
        Map<String, Integer> heatingByMonth = s.heatingStatsStore() != null
                ? s.heatingStatsStore().heatingMinutesByMonth()
                : Map.of();
        Map<String, Integer> valloxHeatingByMonth = s.heatingStatsStore() != null
                ? s.heatingStatsStore().valloxHeatingWattMinutesByMonth()
                : Map.of();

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

    private Map<String, @Nullable Object> buildServer(int activeClients) {
        Map<String, @Nullable Object> server = new LinkedHashMap<>();
        String endpoint = s.serverEndpointSupplier() != null ? s.serverEndpointSupplier().get() : null;
        server.put("endpoint", endpoint != null && !endpoint.isBlank() ? endpoint : null);
        server.put("clients", Math.max(0, activeClients));
        String hash = s.uiHashSupplier() != null ? s.uiHashSupplier().get() : null;
        if (hash != null && !hash.isBlank()) {
            server.put("uiHash", hash);
        }
        SystemMetricsReader.SystemMetrics metrics = s.systemMetricsSupplier() != null
                ? s.systemMetricsSupplier().get()
                : null;
        server.put("cpuTempC", metrics != null ? metrics.cpuTempC() : null);
        server.put("uptimeSeconds", metrics != null ? metrics.uptimeSeconds() : null);
        server.put("freeMemoryMb", metrics != null ? metrics.freeMemoryMb() : null);
        server.put("totalMemoryMb", metrics != null ? metrics.totalMemoryMb() : null);
        server.put("timeZone", ZoneId.systemDefault().getId());
        return server;
    }

    private Map<String, @Nullable Object> buildApartment() {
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

        Map<String, @Nullable Object> m = new LinkedHashMap<>();
        m.put("title", s.baosPoller().apartmentTitle());
        m.put("comfortMode", GaValueState.boolVal(s.states(), GroupAddressRegistry.GA_COMFORT_MODE));
        m.put("ventilationHome", resolveVentilationHome());
        m.put("statusFlag", GaValueState.boolVal(s.states(), GroupAddressRegistry.GA_APARTMENT_STATUS));
        m.put("roomsHomeCount", homeCount);
        m.put("roomsKnownCount", knownRooms);
        m.put("allRoomsHome", knownRooms == totalRooms && homeCount == totalRooms);
        m.put("allRoomsAway", knownRooms == totalRooms && homeCount == 0);
        m.put("anyHeating", ValloxService.anyRoomHeating(s.states()));
        boolean valloxConnected = s.valloxService() != null && s.valloxService().client().isConnected();
        m.put("valloxConnected", valloxConnected);
        Boolean ventHeating = null;
        if (s.valloxService() != null) {
            ValloxProtocol.ValloxData vd = valloxConnected ? s.valloxService().latestData() : null;
            if (vd != null) {
                ventHeating = vd.isHeaterOn();
            }
            m.put("cooling", s.valloxService().evaluateCooling());
            m.put("boost", s.valloxService().evaluateBoost());
            m.put("fireplace", s.valloxService().evaluateFireplace());
        }
        if (s.co2AutoControlService() != null) {
            m.put("co2Auto", s.co2AutoControlService().evaluate());
        }
        boolean fireplaceAutoEnabled = s.fireplaceAutoEnabledSupplier() == null
                || s.fireplaceAutoEnabledSupplier().getAsBoolean();
        m.put("fireplaceAuto", Map.of("enabled", fireplaceAutoEnabled));
        if (s.vacationModeService() != null) {
            m.put("vacationMode", s.vacationModeService().status());
        }
        if (s.heatingFinetuneService() != null) {
            m.put("heatingFinetune", s.heatingFinetuneService().status());
        }
        m.put("ventilationHeating", ventHeating);
        return m;
    }

    private @Nullable Boolean resolveVentilationHome() {
        GaValueState st = s.states().get(GroupAddressRegistry.GA_VENTILATION);
        Boolean knxVentHome = (st != null && st.value() instanceof Boolean b) ? b : null;
        if (s.valloxService() != null && s.valloxService().client().isConnected()) {
            ValloxProtocol.ValloxData vd = s.valloxService().latestData();
            if (vd != null && vd.updatedAt() != null
                    && (st == null || st.updatedAt() == null || vd.updatedAt().isAfter(st.updatedAt()))) {
                return vd.state() == ValloxProtocol.STATE_HOME;
            }
        }
        return knxVentHome;
    }
}
