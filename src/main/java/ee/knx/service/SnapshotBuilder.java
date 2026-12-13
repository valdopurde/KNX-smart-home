package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.co2.Co2SensorClient;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.knx.KnxValueCodec;
import ee.knx.logging.AppLog;
import ee.knx.logging.Co2EventLog;
import ee.knx.logging.TelegramLog;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.model.WeeklyTimer;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.co2.Co2SensorService;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.knx.BaosPoller;
import ee.knx.service.knx.KnxWriteRouter;
import ee.knx.service.timer.CoolingTimerService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.timer.ValloxTempTimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.util.SystemMetricsReader;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * Builds the /api/state and SSE JSON snapshots from live KNX states, BAOS info, timers, and logs.
 */
public final class SnapshotBuilder {

    private static final Comparator<Map<String, Object>> TIMER_TIME_COMPARATOR = Comparator
            .comparingInt(SnapshotBuilder::timerTimeSortSeconds)
            .thenComparing(m -> {
                String desc = Json.asString(m.get("description"));
                return desc != null ? desc : "";
            }, String.CASE_INSENSITIVE_ORDER)
            .thenComparingInt(m -> {
                Integer id = Json.asInt(m.get("id"));
                return id != null ? id : 0;
            });

    private static final Comparator<Map<String, Object>> BAOS_TIMER_COMPARATOR = Comparator
            .comparing(SnapshotBuilder::timerRoomTargetSortKey, String.CASE_INSENSITIVE_ORDER)
            .thenComparing(TIMER_TIME_COMPARATOR);

    private final AppConfig config;
    private final Map<String, GaValueState> states;
    private final Map<String, Integer> discoveredWriteDp;
    private final Map<String, String> discoveredRoomNames;
    private final BaosPoller baosPoller;
    private final Supplier<KnxTunnelClient> tunnelSupplier;
    private final ValloxService valloxService;
    private final Co2SensorService co2SensorService;
    private final Co2AutoControlService co2AutoControlService;
    private final BooleanSupplier fireplaceAutoEnabledSupplier;
    private final TimerService timerService;
    private final CoolingTimerService coolingTimerService;
    private final ValloxTempTimerService valloxTempTimerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final StateStore stateStore;
    private final TelegramLog telegramLog;
    private final Co2EventLog co2EventLog;
    private final AppLog appLog;
    private final IntSupplier activeClientCountSupplier;
    private final Supplier<String> uiHashSupplier;
    private final Supplier<SystemMetricsReader.SystemMetrics> systemMetricsSupplier;

    SnapshotBuilder(
            AppConfig config,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            BaosPoller baosPoller,
            Supplier<KnxTunnelClient> tunnelSupplier,
            ValloxService valloxService,
            Co2SensorService co2SensorService,
            Co2AutoControlService co2AutoControlService,
            BooleanSupplier fireplaceAutoEnabledSupplier,
            TimerService timerService,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService,
            RoomTemperatureLogService roomTempLogService,
            StateStore stateStore,
            TelegramLog telegramLog,
            Co2EventLog co2EventLog,
            AppLog appLog,
            IntSupplier activeClientCountSupplier,
            Supplier<String> uiHashSupplier,
            Supplier<SystemMetricsReader.SystemMetrics> systemMetricsSupplier
    ) {
        this.config = config;
        this.states = states;
        this.discoveredWriteDp = discoveredWriteDp;
        this.discoveredRoomNames = discoveredRoomNames;
        this.baosPoller = baosPoller;
        this.tunnelSupplier = tunnelSupplier;
        this.valloxService = valloxService;
        this.co2SensorService = co2SensorService;
        this.co2AutoControlService = co2AutoControlService;
        this.fireplaceAutoEnabledSupplier = fireplaceAutoEnabledSupplier;
        this.timerService = timerService;
        this.coolingTimerService = coolingTimerService;
        this.valloxTempTimerService = valloxTempTimerService;
        this.roomTempLogService = roomTempLogService;
        this.stateStore = stateStore;
        this.telegramLog = telegramLog;
        this.co2EventLog = co2EventLog;
        this.appLog = appLog;
        this.activeClientCountSupplier = activeClientCountSupplier;
        this.uiHashSupplier = uiHashSupplier;
        this.systemMetricsSupplier = systemMetricsSupplier;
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
            Integer activeClientCountOverride
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", config.demoMode() ? "demo" : "live");
        root.put("timestamp", Instant.now().toString());
        root.put("connections", buildConnections());
        int activeClients = activeClientCountOverride != null
                ? activeClientCountOverride
                : (activeClientCountSupplier != null ? activeClientCountSupplier.getAsInt() : 0);
        root.put("server", buildServer(activeClients));
        root.put("apartment", buildApartment());
        List<Map<String, Object>> rooms = new ArrayList<>(GroupAddressRegistry.rooms().size());
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            rooms.add(buildRoom(rd));
        }
        root.put("rooms", rooms);
        if (includeLogsAndGroupAddresses) {
            root.put("groupAddresses", buildGroupAddresses());
        }
        root.put("timers", buildTimers());
        root.put("coolingTimers", buildCoolingTimers());
        root.put("valloxTempTimers", buildValloxTempTimers());
        if (includeRoomTempLog) {
            root.put("roomTempLog", roomTempLogService != null ? roomTempLogService.recentSamples() : List.of());
        }
        root.put("timerTargets", buildTimerTargets());
        if (includeLogsAndGroupAddresses) {
            root.put("telegrams", telegramLog.recent());
            root.put("valloxEvents", valloxService != null ? valloxService.eventLog().recent() : List.of());
            root.put("co2Events", co2EventLog != null ? co2EventLog.recent() : List.of());
            root.put("appLogs", appLog != null ? appLog.recent() : List.of());
        }
        return root;
    }

    private Map<String, Object> buildConnections() {
        BaosRestClient baosClient = baosPoller.client();
        BaosRestClient.DeviceInfo info = baosPoller.deviceInfo();
        KnxTunnelClient knxTunnel = tunnelSupplier.get();

        Map<String, Object> baos = new LinkedHashMap<>();
        if (config.demoMode()) {
            baos.put("connected", true);
            baos.put("host", config.baosBaseUrl() + " (simulated)");
            baos.put("error", null);
        } else {
            baos.put("connected", baosClient != null && baosClient.isConnected());
            baos.put("host", config.baosBaseUrl());
            baos.put("error", baosClient != null ? baosClient.lastError() : null);
        }
        if (info != null) {
            baos.put("deviceName", info.name());
            baos.put("buildVersion", info.buildVersion());
            baos.put("systemTime", info.systemTime());
            baos.put("timeMode", info.timeMode());
            baos.put("timezone", info.timezone());
            baos.put("busConnected", info.busConnected());
            baos.put("configuredDatapoints", info.configuredDatapoints());
            baos.put("maxDatapoints", info.maxDatapoints());
        }

        Map<String, Object> tunnel = new LinkedHashMap<>();
        if (config.demoMode()) {
            tunnel.put("connected", true);
            tunnel.put("host", config.knxHost());
            tunnel.put("port", config.knxPort());
            tunnel.put("channelId", 1);
            tunnel.put("tunnelAddress", "1.1.250");
            tunnel.put("error", null);
        } else if (knxTunnel != null) {
            KnxTunnelClient.TunnelStatus st = knxTunnel.status();
            tunnel.put("connected", st.connected());
            tunnel.put("host", st.host());
            tunnel.put("port", st.port());
            tunnel.put("channelId", st.channelId());
            tunnel.put("tunnelAddress", st.tunnelAddress());
            tunnel.put("error", st.lastError());
        } else {
            tunnel.put("connected", false);
            tunnel.put("host", config.knxHost());
            tunnel.put("port", config.knxPort());
        }
        Map<String, Integer> heatingByMonth = stateStore != null ? stateStore.heatingMinutesByMonth() : Map.of();
        String currentMonth = YearMonth.now(ZoneId.systemDefault()).toString();
        tunnel.put("heatingMinutesMonth", currentMonth);
        tunnel.put("heatingMinutesCurrentMonth", heatingByMonth.getOrDefault(currentMonth, 0));
        tunnel.put("heatingMinutesByMonth", heatingByMonth);

        Map<String, Object> vallox = new LinkedHashMap<>();
        if (valloxService != null) {
            ValloxClient vc = valloxService.client();
            ValloxProtocol.ValloxData vd = valloxService.latestData();
            vallox.put("connected", vc.isConnected());
            vallox.put("host", config.demoMode() ? vc.host() + " (simulated)" : vc.host());
            vallox.put("port", vc.port());
            vallox.put("error", vc.lastError());
            if (valloxService.smartPlugClient() != null) {
                vallox.put("smartPlugUrl", valloxService.smartPlugClient().baseUrl());
            }
            vallox.put("smartPlugWatts", valloxService.lastPlugWatts());
            vallox.put("smartPlugError", valloxService.lastPlugError());
            if (vd != null) {
                vallox.put("state", vd.state());
                vallox.put("profile", ValloxService.formatProfileLabel(vd));
                vallox.put("extraTimerMinutes", vd.extraTimerMinutes());
                vallox.put("extraIndefinite", vd.isExtraIndefinite());
                vallox.put("boostTimerMinutes", vd.boostTimerMinutes());
                vallox.put("boostIndefinite", vd.isBoostIndefinite());
                vallox.put("boostActive", vd.isBoostActive());
                vallox.put("fireplaceTimerMinutes", vd.fireplaceTimerMinutes());
                vallox.put("fireplaceIndefinite", vd.isFireplaceIndefinite());
                vallox.put("fireplaceActive", vd.isFireplaceActive());
                vallox.put("fireplaceExtractFanPct", vd.fireplaceExtractFanPct());
                vallox.put("fireplaceSupplyFanPct", vd.fireplaceSupplyFanPct());
                vallox.put("fireplaceTimeMinutes", vd.fireplaceTimeMinutes());
                vallox.put("cellState", vd.cellState());
                vallox.put("cellStateLabel", vd.cellStateLabel());
                vallox.put("ioHeater", vd.ioHeater());
                vallox.put("heaterOn", vd.isHeaterOn());
                vallox.put("estimatedHeaterWatts", vd.estimatedHeaterWatts());
                vallox.put("fanSpeedPct", vd.fanSpeedPct());
                vallox.put("extractAirTempC", vd.extractAirTempC());
                vallox.put("exhaustAirTempC", vd.exhaustAirTempC());
                vallox.put("outdoorAirTempC", vd.outdoorAirTempC());
                vallox.put("supplyCellAirTempC", vd.supplyCellAirTempC());
                vallox.put("supplyAirTempC", vd.supplyAirTempC());
                vallox.put("rhPct", vd.rhPct());
                vallox.put("targetTempC", vd.activeTargetTempC());
                vallox.put("homeSpeedPct", vd.homeSpeedPct());
                vallox.put("awaySpeedPct", vd.awaySpeedPct());
                vallox.put("boostSpeedPct", vd.boostSpeedPct());
                vallox.put("homeTargetTempC", vd.homeTargetTempC());
                vallox.put("awayTargetTempC", vd.awayTargetTempC());
                vallox.put("boostTargetTempC", vd.boostTargetTempC());
                vallox.put("extraTargetTempC", vd.extraTargetTempC());
                vallox.put("extraExtractFanPct", vd.extraExtractFanPct());
                vallox.put("extraSupplyFanPct", vd.extraSupplyFanPct());
                vallox.put("remainingFilterDays", vd.remainingFilterDays());
                vallox.put("filterChangeIntervalDays", vd.filterChangeIntervalDays());
                vallox.put("filterReminderEnabled", vd.isFilterReminderEnabled());
                vallox.put("filterChangedDate",
                        vd.filterChangedDate() != null ? vd.filterChangedDate().toString() : null);
                vallox.put("filterNextChangeDate",
                        vd.filterNextChangeDate() != null ? vd.filterNextChangeDate().toString() : null);
                vallox.put("filterChangeDue", vd.isFilterChangeDue());
                vallox.put("limpMode", vd.limpMode());
                vallox.put("totalFaultCount", vd.totalFaultCount());
                vallox.put("activeFaultCount", vd.activeFaultCount());
                vallox.put("hasActiveFault", vd.hasActiveFault());
                vallox.put("faults", buildValloxFaults(vd.faults()));
                vallox.put("updatedAt", vd.updatedAt() != null ? vd.updatedAt().toString() : null);
            }
        } else {
            vallox.put("connected", false);
            vallox.put("host", config.valloxHost());
            vallox.put("port", config.valloxPort());
        }
        Map<String, Integer> valloxHeatingByMonth = stateStore != null
                ? stateStore.valloxHeatingWattMinutesByMonth()
                : Map.of();
        vallox.put("heatingWattMinutesMonth", currentMonth);
        vallox.put("heatingWattMinutesCurrentMonth", valloxHeatingByMonth.getOrDefault(currentMonth, 0));
        vallox.put("heatingWattMinutesByMonth", valloxHeatingByMonth);

        Map<String, Object> shelly = new LinkedHashMap<>();
        if (valloxService != null && valloxService.smartPlugClient() != null) {
            ValloxService.FireplaceStatus fp = valloxService.evaluateFireplace();
            shelly.put("connected", valloxService.isPlugConnected());
            shelly.put("url", valloxService.smartPlugClient().baseUrl());
            shelly.put("polling", valloxService.isPlugPollingActive());
            shelly.put("watts", valloxService.lastPlugWatts());
            shelly.put("thresholdWatts", ValloxService.SMART_PLUG_POWER_THRESHOLD_W);
            shelly.put("lastPollAt", fp.lastPlugPollAt());
            shelly.put("error", valloxService.lastPlugError());
        } else {
            shelly.put("connected", false);
            shelly.put("url", config.shellyPlugUrl());
            shelly.put("polling", false);
            shelly.put("watts", null);
            shelly.put("thresholdWatts", ValloxService.SMART_PLUG_POWER_THRESHOLD_W);
            shelly.put("lastPollAt", null);
            shelly.put("error", null);
        }

        Map<String, Object> co2 = new LinkedHashMap<>();
        if (co2SensorService != null) {
            Co2SensorClient.Co2Reading reading = co2SensorService.latestReading();
            Instant lastReadingAt = co2SensorService.lastReadingAt();
            co2.put("connected", co2SensorService.isConnected());
            co2.put("source", co2SensorService.client().sourceDescription());
            co2.put("co2Ppm", reading != null ? Math.round(reading.co2Ppm() * 10.0) / 10.0 : null);
            co2.put("tempC", reading != null && reading.tempC() != null
                    ? Math.round(reading.tempC() * 100.0) / 100.0 : null);
            co2.put("rhPct", reading != null && reading.rhPct() != null
                    ? Math.round(reading.rhPct() * 10.0) / 10.0 : null);
            co2.put("lastReadAt", lastReadingAt != null ? lastReadingAt.toString() : null);
            co2.put("error", co2SensorService.lastError());
        } else {
            co2.put("connected", false);
            co2.put("source", "SCD30 /dev/i2c-" + config.co2I2cBus());
            co2.put("co2Ppm", null);
            co2.put("tempC", null);
            co2.put("rhPct", null);
            co2.put("lastReadAt", null);
            co2.put("error", null);
        }

        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("baosRest", baos);
        connections.put("knxTunnel", tunnel);
        connections.put("vallox", vallox);
        connections.put("shelly", shelly);
        connections.put("co2", co2);
        return connections;
    }

    private static List<Map<String, Object>> buildValloxFaults(List<ValloxProtocol.ValloxFault> faults) {
        if (faults == null || faults.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> list = new ArrayList<>(faults.size());
        for (ValloxProtocol.ValloxFault f : faults) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("slot", f.slot());
            m.put("code", f.code());
            m.put("message", f.message());
            m.put("severity", f.severity());
            m.put("severityLabel", f.severityLabel());
            m.put("severe", f.isSevere());
            m.put("status", f.status());
            m.put("statusLabel", f.statusLabel());
            m.put("active", f.isActive());
            m.put("solved", f.isSolved());
            m.put("count", f.count());
            m.put("firstDate", f.firstDate() != null ? f.firstDate().toString() : null);
            m.put("lastDate", f.lastDate() != null ? f.lastDate().toString() : null);
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> buildServer(int activeClients) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("clients", Math.max(0, activeClients));
        String hash = uiHashSupplier != null ? uiHashSupplier.get() : null;
        if (hash != null && !hash.isBlank()) {
            server.put("uiHash", hash);
        }
        SystemMetricsReader.SystemMetrics metrics = systemMetricsSupplier != null ? systemMetricsSupplier.get() : null;
        server.put("cpuTempC", metrics != null ? metrics.cpuTempC() : null);
        server.put("uptimeSeconds", metrics != null ? metrics.uptimeSeconds() : null);
        server.put("freeMemoryMb", metrics != null ? metrics.freeMemoryMb() : null);
        server.put("totalMemoryMb", metrics != null ? metrics.totalMemoryMb() : null);
        return server;
    }

    private Map<String, Object> buildApartment() {
        List<GroupAddressRegistry.RoomDescriptor> roomList = GroupAddressRegistry.rooms();
        int homeCount = 0;
        int knownRooms = 0;
        for (GroupAddressRegistry.RoomDescriptor rd : roomList) {
            Boolean home = boolVal(rd.homeGa());
            if (home != null) {
                knownRooms++;
                if (home) homeCount++;
            }
        }
        int totalRooms = roomList.size();

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", baosPoller.apartmentTitle());
        m.put("comfortMode", boolVal(GroupAddressRegistry.GA_COMFORT_MODE));
        m.put("ventilationHome", resolveVentilationHome());
        m.put("statusFlag", boolVal(GroupAddressRegistry.GA_APARTMENT_STATUS));
        m.put("roomsHomeCount", homeCount);
        m.put("roomsKnownCount", knownRooms);
        m.put("allRoomsHome", knownRooms == totalRooms && homeCount == totalRooms);
        m.put("allRoomsAway", knownRooms == totalRooms && homeCount == 0);
        m.put("anyHeating", ValloxService.anyRoomHeating(states));
        boolean valloxConnected = valloxService != null && valloxService.client().isConnected();
        m.put("valloxConnected", valloxConnected);
        Boolean ventHeating = null;
        if (valloxService != null) {
            ValloxProtocol.ValloxData vd = valloxConnected ? valloxService.latestData() : null;
            if (vd != null) {
                ventHeating = vd.isHeaterOn();
            }
            m.put("cooling", valloxService.evaluateCooling());
            m.put("boost", valloxService.evaluateBoost());
            m.put("fireplace", valloxService.evaluateFireplace());
        }
        if (co2AutoControlService != null) {
            m.put("co2Auto", co2AutoControlService.evaluate());
        }
        boolean fireplaceAutoEnabled = fireplaceAutoEnabledSupplier == null
                || fireplaceAutoEnabledSupplier.getAsBoolean();
        m.put("fireplaceAuto", Map.of("enabled", fireplaceAutoEnabled));
        m.put("ventilationHeating", ventHeating);
        return m;
    }

    private Map<String, Object> buildRoom(GroupAddressRegistry.RoomDescriptor rd) {
        RoomId room = rd.room();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", room.id());
        m.put("name", discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
        m.put("englishName", room.englishName());
        m.put("controllerPa", room.controllerPa());
        m.put("hasFloorSensor", rd.hasFloorSensor());
        m.put("airTemp", doubleVal(rd.airTempGa()));
        m.put("setpoint", doubleVal(rd.setpointGa()));
        m.put("home", boolVal(rd.homeGa()));
        m.put("heating", boolVal(rd.heatingGa()));

        Map<String, Object> gas = new LinkedHashMap<>();
        gas.put("airTemp", rd.airTempGa());
        gas.put("setpoint", rd.setpointGa());
        gas.put("home", rd.homeGa());
        gas.put("heating", rd.heatingGa());

        if (rd.hasFloorSensor()) {
            m.put("floorTemp", doubleVal(rd.floorTempGa()));
            m.put("floorUpdatedAt", updatedIso(rd.floorTempGa()));
            gas.put("floorTemp", rd.floorTempGa());
            if (rd.setpointMirrorGa() != null) {
                m.put("setpointMirror", doubleVal(rd.setpointMirrorGa()));
                gas.put("setpointMirror", rd.setpointMirrorGa());
            }
            if (rd.statusGa() != null) {
                m.put("controllerStatus", boolVal(rd.statusGa()));
                gas.put("status", rd.statusGa());
            }
        }
        m.put("gas", gas);
        m.put("updatedAt", latestUpdatedIso(rd.airTempGa(), rd.setpointGa(), rd.homeGa(), rd.heatingGa()));
        return m;
    }

    private List<Map<String, Object>> buildGroupAddresses() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            GaValueState st = states.get(spec.ga());
            GaValueState.Snapshot snap = st != null ? st.snapshot() : GaValueState.Snapshot.EMPTY;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ga", spec.ga());
            m.put("key", spec.key());
            m.put("room", spec.room().id());
            m.put("roomName", spec.room().displayName());
            m.put("dpt", spec.dpt().code());
            m.put("unit", spec.dpt().unit());
            m.put("baosDps", spec.baosDps());
            m.put("writable", spec.writable());
            m.put("busReadSafe", KnxWriteRouter.isSafeForManualBusRead(spec));
            m.put("label", spec.label());
            m.put("notes", spec.notes());
            m.put("value", snap.value());
            m.put("formattedValue", KnxValueCodec.formatValue(spec.dpt(), snap.value()));
            m.put("lastSource", snap.lastSource());
            m.put("channel", snap.channel());
            m.put("updatedAt", snap.updatedAt() != null ? snap.updatedAt().toString() : null);
            list.add(m);
        }
        return list;
    }

    private List<Map<String, Object>> buildTimers() {
        List<BaosRestClient.BaosTimer> timers = timerService.timers();
        List<Map<String, Object>> list = new ArrayList<>(timers.size());
        for (BaosRestClient.BaosTimer t : timers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("description", t.description());
            m.put("enabled", t.enabled());
            m.put("triggerType", t.triggerType());
            m.put("schedule", t.schedule());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", t.second());
            m.put("timeFormatted", (t.hour() != null && t.minute() != null)
                    ? String.format(Locale.ROOT, "%02d:%02d", t.hour(), t.minute())
                    : "—");
            m.put("targetDpId", t.targetDpId());
            m.put("targetValue", t.targetValue());
            GroupAddressSpec spec = t.targetDpId() != null ? GroupAddressRegistry.byBaosDp(t.targetDpId()) : null;
            m.put("targetLabel", spec != null ? spec.label() : (t.targetDpId() != null ? "DP " + t.targetDpId() : "-"));
            m.put("targetGa", spec != null ? spec.ga() : null);
            m.put("roomId", spec != null ? spec.room().id() : null);
            m.put("roomName", spec != null ? discoveredRoomNames.getOrDefault(spec.room().id(), spec.room().displayName()) : null);
            m.put("dpt", spec != null ? spec.dpt().code() : null);
            m.put("formattedValue", formatTimerValue(spec, t.targetValue()));
            list.add(m);
        }
        list.sort(BAOS_TIMER_COMPARATOR);
        return list;
    }

    private List<Map<String, Object>> buildCoolingTimers() {
        if (coolingTimerService == null) {
            return List.of();
        }
        return buildLocalTimers(coolingTimerService.timers(), "cooling", "Cooling", (t, m) -> {
            m.put("durationMinutes", t.durationMinutes());
            m.put("targetValue", t.durationMinutes());
            m.put("formattedValue", t.durationMinutes() + " min");
            CoolingTimerService.TriggerResult last = coolingTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.started());
                m.put("lastTriggerMessage", last.message());
            }
        });
    }

    private List<Map<String, Object>> buildValloxTempTimers() {
        if (valloxTempTimerService == null) {
            return List.of();
        }
        return buildLocalTimers(valloxTempTimerService.timers(), "valloxTemp", "Vallox Target Temp", (t, m) -> {
            m.put("targetTempC", t.targetTempC());
            m.put("targetValue", t.targetTempC());
            m.put("formattedValue", String.format(Locale.ROOT, "%.1f °C", t.targetTempC()));
            m.put("dpt", "vallox-temp");
            ValloxTempTimerService.TriggerResult last = valloxTempTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.applied());
                m.put("lastTriggerMessage", last.message());
            }
        });
    }

    private static <T extends WeeklyTimer<T>> List<Map<String, Object>> buildLocalTimers(
            List<T> source, String kind, String targetLabel, BiConsumer<T, Map<String, Object>> populateExtras
    ) {
        List<Map<String, Object>> list = new ArrayList<>(source.size());
        for (T t : source) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("kind", kind);
            m.put("description", t.name());
            m.put("enabled", t.enabled());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", 0);
            m.put("timeFormatted", t.timeFormatted());
            m.put("roomId", RoomId.APARTMENT.id());
            m.put("roomName", RoomId.APARTMENT.displayName());
            m.put("targetLabel", targetLabel);
            m.put("targetGa", null);
            populateExtras.accept(t, m);
            list.add(m);
        }
        list.sort(TIMER_TIME_COMPARATOR);
        return list;
    }

    private List<Map<String, Object>> buildTimerTargets() {
        List<Map<String, Object>> rooms = new ArrayList<>();
        for (RoomId room : List.of(RoomId.VANNITUBA, RoomId.ELUTUBA, RoomId.MAGAMISTUBA, RoomId.APARTMENT)) {
            List<Map<String, Object>> datapoints = new ArrayList<>();
            for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                if (spec.room() != room || !spec.writable() || !spec.isBaosExposed()) {
                    continue;
                }
                int dpId = discoveredWriteDp.getOrDefault(spec.ga(),
                        spec.defaultWriteDp() != null ? spec.defaultWriteDp() : spec.baosDps().get(0));
                Map<String, Object> dp = new LinkedHashMap<>();
                dp.put("dpId", dpId);
                dp.put("ga", spec.ga());
                String label;
                if (spec.dpt() == DptType.DPT_9_001) {
                    label = "Temperature Setpoint";
                } else if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) {
                    label = "All Rooms (Away / Home)";
                } else if (GroupAddressRegistry.GA_VENTILATION.equals(spec.ga())) {
                    label = "Ventilatsioon (Away / Home)";
                } else {
                    label = spec.label();
                }
                dp.put("label", label);
                dp.put("dpt", spec.dpt().code());
                dp.put("unit", spec.dpt().unit());
                if (spec.dpt() == DptType.DPT_1) {
                    dp.put("trueLabel", "Home");
                    dp.put("falseLabel", "Away");
                }
                datapoints.add(dp);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("roomId", room.id());
            entry.put("name", room == RoomId.APARTMENT
                    ? room.displayName()
                    : discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
            entry.put("englishName", room.englishName());
            entry.put("datapoints", datapoints);
            rooms.add(entry);
        }
        return rooms;
    }

    private static String timerRoomTargetSortKey(Map<String, Object> m) {
        String room = Json.asString(m.get("roomName"));
        String target = Json.asString(m.get("targetLabel"));
        if (room != null && !room.isBlank()) {
            return room + " · " + (target != null ? target : "");
        }
        return target != null ? target : "";
    }

    private static int timerTimeSortSeconds(Map<String, Object> m) {
        Integer h = Json.asInt(m.get("hour"));
        Integer min = Json.asInt(m.get("minute"));
        Integer sec = Json.asInt(m.get("second"));
        if (h == null || min == null) {
            return Integer.MAX_VALUE;
        }
        return h * 3600 + min * 60 + (sec != null ? sec : 0);
    }

    private static String formatTimerValue(GroupAddressSpec spec, Object value) {
        if (value == null) return "—";
        if (spec != null && spec.dpt() == DptType.DPT_9_001 && value instanceof Number n) {
            return String.format(Locale.ROOT, "%.1f °C", n.doubleValue());
        }
        if (spec != null && spec.dpt() == DptType.DPT_1) {
            try {
                boolean b = Boolean.TRUE.equals(Json.asBoolean(value));
                return b ? "Home" : "Away";
            } catch (IllegalArgumentException ignored) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }

    private Boolean resolveVentilationHome() {
        GaValueState st = states.get(GroupAddressRegistry.GA_VENTILATION);
        Boolean knxVentHome = (st != null && st.value() instanceof Boolean b) ? b : null;
        if (valloxService != null && valloxService.client().isConnected()) {
            ValloxProtocol.ValloxData vd = valloxService.latestData();
            if (vd != null && vd.updatedAt() != null
                    && (st == null || st.updatedAt() == null || vd.updatedAt().isAfter(st.updatedAt()))) {
                return vd.state() == ValloxProtocol.STATE_HOME;
            }
        }
        return knxVentHome;
    }

    private Boolean boolVal(String ga) {
        return GaValueState.boolVal(states, ga);
    }

    private Double doubleVal(String ga) {
        return GaValueState.doubleVal(states, ga);
    }

    private String updatedIso(String ga) {
        GaValueState st = states.get(ga);
        Instant t = st != null ? st.updatedAt() : null;
        return t != null ? t.toString() : null;
    }

    private String latestUpdatedIso(String... gas) {
        Instant latest = null;
        for (String ga : gas) {
            GaValueState st = states.get(ga);
            Instant t = st != null ? st.updatedAt() : null;
            if (t != null && (latest == null || t.isAfter(latest))) {
                latest = t;
            }
        }
        return latest != null ? latest.toString() : null;
    }
}
