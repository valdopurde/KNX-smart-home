package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.model.CoolingTimer;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.model.ValloxTempTimer;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the /api/state JSON snapshot from live KNX states, BAOS info, timers, and telegrams.
 */
public final class SnapshotBuilder {

    private SnapshotBuilder() {}

    public static Map<String, Object> build(
            AppConfig config,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            String apartmentTitle,
            BaosRestClient baosClient,
            BaosRestClient.DeviceInfo deviceInfo,
            KnxTunnelClient knxTunnel,
            CoolingService coolingService,
            List<BaosRestClient.BaosTimer> timers,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService,
            RoomTemperatureLogService roomTempLogService,
            TelegramLog telegramLog,
            AppLog appLog
    ) {
        return build(
                config, states, discoveredWriteDp, discoveredRoomNames, apartmentTitle,
                baosClient, deviceInfo, knxTunnel, coolingService, timers,
                coolingTimerService, valloxTempTimerService, roomTempLogService,
                telegramLog, appLog, true);
    }

    public static Map<String, Object> build(
            AppConfig config,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            String apartmentTitle,
            BaosRestClient baosClient,
            BaosRestClient.DeviceInfo deviceInfo,
            KnxTunnelClient knxTunnel,
            CoolingService coolingService,
            List<BaosRestClient.BaosTimer> timers,
            CoolingTimerService coolingTimerService,
            ValloxTempTimerService valloxTempTimerService,
            RoomTemperatureLogService roomTempLogService,
            TelegramLog telegramLog,
            AppLog appLog,
            boolean includeLogsAndGroupAddresses
    ) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", config.demoMode() ? "demo" : "live");
        root.put("timestamp", Instant.now().toString());
        root.put("connections", buildConnections(config, baosClient, deviceInfo, knxTunnel, coolingService));
        root.put("apartment", buildApartment(states, apartmentTitle, coolingService));
        root.put("rooms", List.of(
                buildRoom(RoomId.VANNITUBA, true, states, discoveredRoomNames),
                buildRoom(RoomId.ELUTUBA, false, states, discoveredRoomNames),
                buildRoom(RoomId.MAGAMISTUBA, false, states, discoveredRoomNames)
        ));
        if (includeLogsAndGroupAddresses) {
            root.put("groupAddresses", buildGroupAddresses(states));
        }
        root.put("timers", buildTimers(timers, discoveredRoomNames));
        root.put("coolingTimers", buildCoolingTimers(coolingTimerService));
        root.put("valloxTempTimers", buildValloxTempTimers(valloxTempTimerService));
        root.put("roomTempLog", roomTempLogService != null ? roomTempLogService.recentMaps() : List.of());
        root.put("timerTargets", buildTimerTargets(discoveredWriteDp, discoveredRoomNames));
        if (includeLogsAndGroupAddresses) {
            root.put("telegrams", telegramLog.recentMaps());
            root.put("valloxEvents", coolingService != null ? coolingService.eventLog().recentMaps() : List.of());
            root.put("appLogs", appLog != null ? appLog.recentMaps() : List.of());
        }
        return root;
    }

    private static Map<String, Object> buildConnections(
            AppConfig config,
            BaosRestClient baosClient,
            BaosRestClient.DeviceInfo info,
            KnxTunnelClient knxTunnel,
            CoolingService coolingService
    ) {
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

        Map<String, Object> vallox = new LinkedHashMap<>();
        if (coolingService != null) {
            ValloxClient vc = coolingService.client();
            ValloxProtocol.ValloxData vd = coolingService.latestData();
            vallox.put("connected", vc.isConnected());
            vallox.put("host", config.demoMode() ? vc.host() + " (simulated)" : vc.host());
            vallox.put("port", vc.port());
            vallox.put("error", vc.lastError());
            if (vd != null) {
                vallox.put("state", vd.state());
                vallox.put("profile", CoolingEvaluator.formatProfileLabel(vd));
                vallox.put("extraTimerMinutes", vd.extraTimerMinutes());
                vallox.put("extraIndefinite", vd.isExtraIndefinite());
                vallox.put("fireplaceTimerMinutes", vd.fireplaceTimerMinutes());
                vallox.put("fireplaceIndefinite", vd.isFireplaceIndefinite());
                vallox.put("fireplaceActive", vd.isFireplaceActive());
                vallox.put("fireplaceExtractFanPct", vd.fireplaceExtractFanPct());
                vallox.put("fireplaceSupplyFanPct", vd.fireplaceSupplyFanPct());
                vallox.put("fireplaceTimeMinutes", vd.fireplaceTimeMinutes());
                if (coolingService.smartPlugClient() != null) {
                    vallox.put("smartPlugUrl", coolingService.smartPlugClient().baseUrl());
                }
                vallox.put("smartPlugWatts", coolingService.lastPlugWatts());
                vallox.put("smartPlugError", coolingService.lastPlugError());
                vallox.put("cellState", vd.cellState());
                vallox.put("cellStateLabel", vd.cellStateLabel());
                vallox.put("ioHeater", vd.ioHeater());
                vallox.put("heaterOn", vd.isHeaterOn());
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
                vallox.put("homeTargetTempC", vd.homeTargetTempC());
                vallox.put("awayTargetTempC", vd.awayTargetTempC());
                vallox.put("extraTargetTempC", vd.extraTargetTempC());
                vallox.put("extraExtractFanPct", vd.extraExtractFanPct());
                vallox.put("extraSupplyFanPct", vd.extraSupplyFanPct());
                vallox.put("updatedAt", vd.updatedAt() != null ? vd.updatedAt().toString() : null);
            }
        } else {
            vallox.put("connected", false);
            vallox.put("host", config.valloxHost());
            vallox.put("port", config.valloxPort());
        }

        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("baosRest", baos);
        connections.put("knxTunnel", tunnel);
        connections.put("vallox", vallox);
        return connections;
    }

    private static Map<String, Object> buildApartment(
            Map<String, GaValueState> states,
            String apartmentTitle,
            CoolingService coolingService
    ) {
        Boolean vHome = boolVal(states, GroupAddressRegistry.GA_VANNITUBA_HOME);
        Boolean eHome = boolVal(states, GroupAddressRegistry.GA_ELUTUBA_HOME);
        Boolean mHome = boolVal(states, GroupAddressRegistry.GA_MAGAMISTUBA_HOME);
        Boolean ventHome = boolVal(states, GroupAddressRegistry.GA_VENTILATION);
        Boolean comfort = boolVal(states, GroupAddressRegistry.GA_COMFORT_MODE);
        Boolean statusFlag = boolVal(states, GroupAddressRegistry.GA_APARTMENT_STATUS);

        int homeCount = 0;
        int knownRooms = 0;
        for (Boolean b : new Boolean[] {vHome, eHome, mHome}) {
            if (b != null) {
                knownRooms++;
                if (b) homeCount++;
            }
        }
        boolean anyHeating = CoolingEvaluator.anyRoomHeating(states);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", apartmentTitle);
        m.put("comfortMode", comfort);
        m.put("ventilationHome", ventHome);
        m.put("statusFlag", statusFlag);
        m.put("roomsHomeCount", homeCount);
        m.put("roomsKnownCount", knownRooms);
        m.put("allRoomsHome", knownRooms == 3 && homeCount == 3);
        m.put("allRoomsAway", knownRooms == 3 && homeCount == 0);
        m.put("anyHeating", anyHeating);
        Boolean ventHeating = null;
        if (coolingService != null) {
            ValloxProtocol.ValloxData vd = coolingService.latestData();
            if (vd != null) {
                ventHeating = vd.isHeaterOn();
            }
            m.put("cooling", coolingService.evaluate().toMap());
            m.put("fireplace", coolingService.evaluateFireplace().toMap());
        }
        m.put("ventilationHeating", ventHeating);
        return m;
    }

    private static Map<String, Object> buildRoom(
            RoomId room,
            boolean hasFloorSensor,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        String airGa;
        String setpointGa;
        String homeGa;
        String heatingGa;
        switch (room) {
            case VANNITUBA -> {
                airGa = GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_VANNITUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_VANNITUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_VANNITUBA_HEATING;
            }
            case ELUTUBA -> {
                airGa = GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_ELUTUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_ELUTUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_ELUTUBA_HEATING;
            }
            case MAGAMISTUBA -> {
                airGa = GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_MAGAMISTUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_MAGAMISTUBA_HEATING;
            }
            default -> throw new IllegalArgumentException("Not a room: " + room);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", room.id());
        m.put("name", discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
        m.put("englishName", room.englishName());
        m.put("controllerPa", room.controllerPa());
        m.put("hasFloorSensor", hasFloorSensor);
        m.put("airTemp", doubleVal(states, airGa));
        m.put("setpoint", doubleVal(states, setpointGa));
        m.put("home", boolVal(states, homeGa));
        m.put("heating", boolVal(states, heatingGa));

        Map<String, Object> gas = new LinkedHashMap<>();
        gas.put("airTemp", airGa);
        gas.put("setpoint", setpointGa);
        gas.put("home", homeGa);
        gas.put("heating", heatingGa);

        if (hasFloorSensor) {
            m.put("floorTemp", doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP));
            m.put("floorUpdatedAt", updatedIso(states, GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP));
            m.put("setpointMirror", doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR));
            m.put("controllerStatus", boolVal(states, GroupAddressRegistry.GA_VANNITUBA_STATUS));
            gas.put("floorTemp", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
            gas.put("setpointMirror", GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR);
            gas.put("status", GroupAddressRegistry.GA_VANNITUBA_STATUS);
        }
        m.put("gas", gas);
        m.put("updatedAt", latestUpdatedIso(states, airGa, setpointGa, homeGa, heatingGa));
        return m;
    }

    private static List<Map<String, Object>> buildGroupAddresses(Map<String, GaValueState> states) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            GaValueState st = states.get(spec.ga());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ga", spec.ga());
            m.put("key", spec.key());
            m.put("room", spec.room().id());
            m.put("roomName", spec.room().displayName());
            m.put("dpt", spec.dpt().code());
            m.put("unit", spec.dpt().unit());
            m.put("baosDps", spec.baosDps());
            m.put("writable", spec.writable());
            m.put("busReadSafe", ApartmentController.isSafeForManualBusRead(spec));
            m.put("label", spec.label());
            m.put("notes", spec.notes());
            GaValueState.Snapshot snap = st != null ? st.snapshot() : GaValueState.Snapshot.EMPTY;
            m.put("value", snap.value());
            m.put("formattedValue", KnxValueCodec.formatValue(spec.dpt(), snap.value()));
            m.put("lastSource", snap.lastSource());
            m.put("channel", snap.channel());
            m.put("updatedAt", snap.updatedAt() != null ? snap.updatedAt().toString() : null);
            list.add(m);
        }
        return list;
    }

    private static List<Map<String, Object>> buildTimers(
            List<BaosRestClient.BaosTimer> timers,
            Map<String, String> discoveredRoomNames
    ) {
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
                    ? String.format("%02d:%02d", t.hour(), t.minute())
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
        list.sort(Comparator
                .comparing(SnapshotBuilder::timerRoomTargetSortKey, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(SnapshotBuilder::timerTimeSortSeconds)
                .thenComparing(m -> {
                    String desc = Json.asString(m.get("description"));
                    return desc != null ? desc : "";
                }, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(m -> {
                    Integer id = Json.asInt(m.get("id"));
                    return id != null ? id : 0;
                }));
        return list;
    }

    private static List<Map<String, Object>> buildCoolingTimers(CoolingTimerService coolingTimerService) {
        if (coolingTimerService == null) {
            return List.of();
        }
        List<CoolingTimer> source = coolingTimerService.timers();
        List<Map<String, Object>> list = new ArrayList<>(source.size());
        for (CoolingTimer t : source) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("kind", "cooling");
            m.put("description", t.name());
            m.put("enabled", t.enabled());
            m.put("durationMinutes", t.durationMinutes());
            m.put("targetValue", t.durationMinutes());
            m.put("formattedValue", t.durationMinutes() + " min");
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", 0);
            m.put("timeFormatted", t.timeFormatted());
            m.put("roomId", RoomId.APARTMENT.id());
            m.put("roomName", RoomId.APARTMENT.displayName());
            m.put("targetLabel", "Cooling");
            m.put("targetGa", null);
            CoolingTimerService.TriggerResult last = coolingTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.started());
                m.put("lastTriggerMessage", last.message());
            }
            list.add(m);
        }
        list.sort(Comparator
                .comparingInt(SnapshotBuilder::timerTimeSortSeconds)
                .thenComparing(m -> {
                    String desc = Json.asString(m.get("description"));
                    return desc != null ? desc : "";
                }, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(m -> {
                    Integer id = Json.asInt(m.get("id"));
                    return id != null ? id : 0;
                }));
        return list;
    }

    private static List<Map<String, Object>> buildValloxTempTimers(ValloxTempTimerService valloxTempTimerService) {
        if (valloxTempTimerService == null) {
            return List.of();
        }
        List<ValloxTempTimer> source = valloxTempTimerService.timers();
        List<Map<String, Object>> list = new ArrayList<>(source.size());
        for (ValloxTempTimer t : source) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("kind", "valloxTemp");
            m.put("description", t.name());
            m.put("enabled", t.enabled());
            m.put("targetTempC", t.targetTempC());
            m.put("targetValue", t.targetTempC());
            m.put("formattedValue", String.format(java.util.Locale.ROOT, "%.1f °C", t.targetTempC()));
            m.put("dpt", "vallox-temp");
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", 0);
            m.put("timeFormatted", t.timeFormatted());
            m.put("roomId", RoomId.APARTMENT.id());
            m.put("roomName", RoomId.APARTMENT.displayName());
            m.put("targetLabel", "Vallox Target Temp");
            m.put("targetGa", null);
            ValloxTempTimerService.TriggerResult last = valloxTempTimerService.lastTriggerResult(t.id());
            if (last != null) {
                m.put("lastTriggeredAt", last.triggeredAt().toString());
                m.put("lastTriggerStarted", last.applied());
                m.put("lastTriggerMessage", last.message());
            }
            list.add(m);
        }
        list.sort(Comparator
                .comparingInt(SnapshotBuilder::timerTimeSortSeconds)
                .thenComparing(m -> {
                    String desc = Json.asString(m.get("description"));
                    return desc != null ? desc : "";
                }, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(m -> {
                    Integer id = Json.asInt(m.get("id"));
                    return id != null ? id : 0;
                }));
        return list;
    }

    private static List<Map<String, Object>> buildTimerTargets(
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames
    ) {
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
            return String.format(java.util.Locale.ROOT, "%.1f °C", n.doubleValue());
        }
        if (spec != null && spec.dpt() == DptType.DPT_1) {
            boolean b = Boolean.TRUE.equals(Json.asBoolean(value));
            return b ? "Home" : "Away";
        }
        return String.valueOf(value);
    }

    private static Boolean boolVal(Map<String, GaValueState> states, String ga) {
        Object v = states.get(ga).value();
        return (v instanceof Boolean b) ? b : null;
    }

    private static Double doubleVal(Map<String, GaValueState> states, String ga) {
        Object v = states.get(ga).value();
        return (v instanceof Number n) ? n.doubleValue() : null;
    }

    private static String updatedIso(Map<String, GaValueState> states, String ga) {
        Instant t = states.get(ga).updatedAt();
        return t != null ? t.toString() : null;
    }

    private static String latestUpdatedIso(Map<String, GaValueState> states, String... gas) {
        Instant latest = null;
        for (String ga : gas) {
            Instant t = states.get(ga).updatedAt();
            if (t != null && (latest == null || t.isAfter(latest))) {
                latest = t;
            }
        }
        return latest != null ? latest.toString() : null;
    }
}
