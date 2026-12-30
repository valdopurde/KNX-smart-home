package ee.knx.service.knx;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.json.JsonMap;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.ConnectionState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Builds the BAOS REST, KNXnet/IP tunnel, rooms, and group-address sections of /api/state snapshots.
 */
public final class KnxSnapshotBuilder {

    private KnxSnapshotBuilder() {}

    public static JsonMap buildBaosConnection(
            AppConfig config,
            @Nullable BaosPoller baosPoller,
            BaosRestClient.@Nullable DeviceInfo demoDeviceInfo
    ) {
        BaosRestClient.DeviceInfo info;
        JsonMap baos = new JsonMap();
        if (config.demoMode()) {
            baos.put("connected", true);
            baos.put("host", config.baosBaseUrl() + " (simulated)");
            baos.put("error", null);
            info = demoDeviceInfo;
        } else if (baosPoller != null) {
            ConnectionState conn = baosPoller.client().connectionState();
            baos.put("connected", conn.connected());
            baos.put("host", config.baosBaseUrl());
            baos.put("error", conn.lastError());
            info = baosPoller.deviceInfo();
        } else {
            baos.put("connected", false);
            baos.put("host", config.baosBaseUrl());
            baos.put("error", null);
            info = null;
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
        return baos;
    }

    public static JsonMap buildTunnelConnection(
            AppConfig config,
            @Nullable KnxTunnelClient knxTunnel,
            String currentMonth,
            @Nullable Map<String, Integer> heatingByMonth
    ) {
        JsonMap tunnel = new JsonMap();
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
        Map<String, Integer> heating = heatingByMonth != null ? heatingByMonth : Map.of();
        tunnel.put("heatingMinutesMonth", currentMonth);
        tunnel.put("heatingMinutesCurrentMonth", heating.getOrDefault(currentMonth, 0));
        tunnel.put("heatingMinutesByMonth", heating);
        return tunnel;
    }

    public static List<JsonMap> buildRooms(
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        List<JsonMap> rooms = new ArrayList<>(GroupAddressRegistry.rooms().size());
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            rooms.add(buildRoom(rd, states, discoveredRoomNames));
        }
        return rooms;
    }

    public static List<JsonMap> buildGroupAddresses(Map<String, GaValueState> states) {
        List<JsonMap> list = new ArrayList<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            GaValueState st = states.get(spec.ga());
            GaValueState.Snapshot snap = st != null ? st.snapshot() : GaValueState.Snapshot.EMPTY;
            JsonMap m = new JsonMap();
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

    private static JsonMap buildRoom(
            GroupAddressRegistry.RoomDescriptor rd,
            Map<String, GaValueState> states,
            Map<String, String> discoveredRoomNames
    ) {
        RoomId room = rd.room();
        JsonMap m = new JsonMap();
        m.put("id", room.id());
        m.put("name", discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
        m.put("englishName", room.englishName());
        m.put("controllerPa", room.controllerPa());
        m.put("hasFloorSensor", rd.hasFloorSensor());
        m.put("airTemp", GaValueState.doubleVal(states, rd.airTempGa()));
        m.put("setpoint", GaValueState.doubleVal(states, rd.setpointGa()));
        m.put("home", GaValueState.boolVal(states, rd.homeGa()));
        m.put("heating", GaValueState.boolVal(states, rd.heatingGa()));

        JsonMap gas = new JsonMap();
        gas.put("airTemp", rd.airTempGa());
        gas.put("setpoint", rd.setpointGa());
        gas.put("home", rd.homeGa());
        gas.put("heating", rd.heatingGa());

        String floorTempGa = rd.floorTempGa();
        if (floorTempGa != null) {
            m.put("floorTemp", GaValueState.doubleVal(states, floorTempGa));
            m.put("floorUpdatedAt", updatedIso(states, floorTempGa));
            gas.put("floorTemp", floorTempGa);
            if (rd.setpointMirrorGa() != null) {
                m.put("setpointMirror", GaValueState.doubleVal(states, rd.setpointMirrorGa()));
                gas.put("setpointMirror", rd.setpointMirrorGa());
            }
            if (rd.statusGa() != null) {
                m.put("controllerStatus", GaValueState.boolVal(states, rd.statusGa()));
                gas.put("status", rd.statusGa());
            }
        }
        m.put("gas", gas);
        m.put("updatedAt", latestUpdatedIso(states, rd.airTempGa(), rd.setpointGa(), rd.homeGa(), rd.heatingGa()));
        return m;
    }

    private static @Nullable String updatedIso(Map<String, GaValueState> states, String ga) {
        GaValueState st = states.get(ga);
        Instant t = st != null ? st.updatedAt() : null;
        return t != null ? t.toString() : null;
    }

    private static @Nullable String latestUpdatedIso(Map<String, GaValueState> states, String... gas) {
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
