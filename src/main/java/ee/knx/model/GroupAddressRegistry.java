package ee.knx.model;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Authoritative registry of all KNX group addresses documented in Readme.md.
 */
public final class GroupAddressRegistry {

    public static final String GA_APARTMENT_STATUS = "5/0/1";
    public static final String GA_COMFORT_MODE = "5/0/2";
    public static final String GA_VENTILATION = "5/0/3";

    public static final String GA_VANNITUBA_HOME = "5/1/5";
    public static final String GA_VANNITUBA_SETPOINT = "5/1/7";
    public static final String GA_VANNITUBA_AIR_TEMP = "5/1/9";
    public static final String GA_VANNITUBA_FLOOR_TEMP = "5/1/6";
    public static final String GA_VANNITUBA_HEATING = "5/1/8";
    public static final String GA_VANNITUBA_SETPOINT_MIRROR = "5/1/0";
    public static final String GA_VANNITUBA_STATUS = "5/1/1";

    public static final String GA_ELUTUBA_HOME = "5/2/3";
    public static final String GA_ELUTUBA_SETPOINT = "5/2/2";
    public static final String GA_ELUTUBA_AIR_TEMP = "5/2/1";
    public static final String GA_ELUTUBA_HEATING = "5/2/0";

    public static final String GA_MAGAMISTUBA_HOME = "5/3/3";
    public static final String GA_MAGAMISTUBA_SETPOINT = "5/3/2";
    public static final String GA_MAGAMISTUBA_AIR_TEMP = "5/3/1";
    public static final String GA_MAGAMISTUBA_HEATING = "5/3/0";

    private static final Map<String, GroupAddressSpec> BY_GA;
    private static final Map<Integer, GroupAddressSpec> BY_BAOS_DP;

    static {
        List<GroupAddressSpec> specs = List.of(
                // Apartment-wide (5/0/x)
                new GroupAddressSpec(GA_APARTMENT_STATUS, "apartment.status", RoomId.APARTMENT, DptType.DPT_1,
                        List.of(), null, false, "Apartment Status Flag", "Bus-only status flag (1.1.1 / 1.1.2)"),
                new GroupAddressSpec(GA_COMFORT_MODE, "apartment.comfort", RoomId.APARTMENT, DptType.DPT_1,
                        List.of(1, 2), 1, true, "Mugavusrežiim (Comfort)", "Global Comfort ON/OFF (BAOS DP 1/2)"),
                new GroupAddressSpec(GA_VENTILATION, "apartment.ventilation", RoomId.APARTMENT, DptType.DPT_1,
                        List.of(19, 20), 19, true, "Ventilatsioon (Away / Home)", "0 = Away, 1 = Home (BAOS DP 19/20)"),

                // Vannituba / Bathroom (5/1/x, controller 1.1.11 + floor controller 1.1.1)
                new GroupAddressSpec(GA_VANNITUBA_HOME, "vannituba.home", RoomId.VANNITUBA, DptType.DPT_1,
                        List.of(), null, true, "Vannituba Away / Home", "0 = Away, 1 = Home (bus-only)"),
                new GroupAddressSpec(GA_VANNITUBA_AIR_TEMP, "vannituba.airTemp", RoomId.VANNITUBA, DptType.DPT_9_001,
                        List.of(4), null, false, "Vannituba Air Temp", "Wall controller air sensor (BAOS DP 4)"),
                new GroupAddressSpec(GA_VANNITUBA_FLOOR_TEMP, "vannituba.floorTemp", RoomId.VANNITUBA, DptType.DPT_9_001,
                        List.of(), null, false, "Vannituba Floor Temp", "Secondary floor sensor from 1.1.1 (~10s broadcast)"),
                new GroupAddressSpec(GA_VANNITUBA_SETPOINT, "vannituba.setpoint", RoomId.VANNITUBA, DptType.DPT_9_001,
                        List.of(5), 5, true, "Vannituba Setpoint", "Target temperature (BAOS DP 5)"),
                new GroupAddressSpec(GA_VANNITUBA_HEATING, "vannituba.heating", RoomId.VANNITUBA, DptType.DPT_1,
                        List.of(), null, false, "Vannituba Heating Valve", "1 = Heating ON, 0 = Idle (bus-only, 1.1.1)"),
                new GroupAddressSpec(GA_VANNITUBA_SETPOINT_MIRROR, "vannituba.setpointMirror", RoomId.VANNITUBA, DptType.DPT_9_001,
                        List.of(), null, false, "Vannituba Setpoint Mirror", "Mirrors 5/1/7 from 1.1.1"),
                new GroupAddressSpec(GA_VANNITUBA_STATUS, "vannituba.status", RoomId.VANNITUBA, DptType.DPT_1,
                        List.of(), null, false, "Vannituba Controller Status", "Bus-only status object on 1.1.11"),

                // Elutuba / Living room (5/2/x, controller 1.1.12)
                new GroupAddressSpec(GA_ELUTUBA_HOME, "elutuba.home", RoomId.ELUTUBA, DptType.DPT_1,
                        List.of(), null, true, "Elutuba Away / Home", "0 = Away, 1 = Home (bus-only)"),
                new GroupAddressSpec(GA_ELUTUBA_AIR_TEMP, "elutuba.airTemp", RoomId.ELUTUBA, DptType.DPT_9_001,
                        List.of(7), null, false, "Elutuba Air Temp", "Wall controller air sensor (BAOS DP 7)"),
                new GroupAddressSpec(GA_ELUTUBA_SETPOINT, "elutuba.setpoint", RoomId.ELUTUBA, DptType.DPT_9_001,
                        List.of(8), 8, true, "Elutuba Setpoint", "Target temperature (BAOS DP 8)"),
                new GroupAddressSpec(GA_ELUTUBA_HEATING, "elutuba.heating", RoomId.ELUTUBA, DptType.DPT_1,
                        List.of(), null, false, "Elutuba Heating Valve", "1 = Heating ON, 0 = Idle (bus-only, 1.1.12)"),

                // Magamistuba / Bedroom (5/3/x, controller 1.1.13)
                new GroupAddressSpec(GA_MAGAMISTUBA_HOME, "magamistuba.home", RoomId.MAGAMISTUBA, DptType.DPT_1,
                        List.of(), null, true, "Magamistuba Away / Home", "0 = Away, 1 = Home (bus-only)"),
                new GroupAddressSpec(GA_MAGAMISTUBA_AIR_TEMP, "magamistuba.airTemp", RoomId.MAGAMISTUBA, DptType.DPT_9_001,
                        List.of(10), null, false, "Magamistuba Air Temp", "Wall controller air sensor (BAOS DP 10)"),
                new GroupAddressSpec(GA_MAGAMISTUBA_SETPOINT, "magamistuba.setpoint", RoomId.MAGAMISTUBA, DptType.DPT_9_001,
                        List.of(11), 11, true, "Magamistuba Setpoint", "Target temperature (BAOS DP 11)"),
                new GroupAddressSpec(GA_MAGAMISTUBA_HEATING, "magamistuba.heating", RoomId.MAGAMISTUBA, DptType.DPT_1,
                        List.of(), null, false, "Magamistuba Heating Valve", "1 = Heating ON, 0 = Idle (bus-only, 1.1.13)")
        );

        Map<String, GroupAddressSpec> byGa = new LinkedHashMap<>();
        Map<Integer, GroupAddressSpec> byDp = new LinkedHashMap<>();
        for (GroupAddressSpec s : specs) {
            byGa.put(s.ga(), s);
            for (Integer dp : s.baosDps()) {
                byDp.put(dp, s);
            }
        }
        BY_GA = Collections.unmodifiableMap(byGa);
        BY_BAOS_DP = Collections.unmodifiableMap(byDp);
    }

    private GroupAddressRegistry() {}

    public static Collection<GroupAddressSpec> all() {
        return BY_GA.values();
    }

    public static GroupAddressSpec byGa(String ga) {
        return BY_GA.get(ga);
    }

    public static GroupAddressSpec byBaosDp(int dpId) {
        return BY_BAOS_DP.get(dpId);
    }

    public static String roomSetpointGa(RoomId room) {
        return switch (room) {
            case VANNITUBA -> GA_VANNITUBA_SETPOINT;
            case ELUTUBA -> GA_ELUTUBA_SETPOINT;
            case MAGAMISTUBA -> GA_MAGAMISTUBA_SETPOINT;
            default -> throw new IllegalArgumentException("Room has no setpoint: " + room);
        };
    }

    public static String roomHomeGa(RoomId room) {
        return switch (room) {
            case VANNITUBA -> GA_VANNITUBA_HOME;
            case ELUTUBA -> GA_ELUTUBA_HOME;
            case MAGAMISTUBA -> GA_MAGAMISTUBA_HOME;
            default -> throw new IllegalArgumentException("Room has no Away/Home GA: " + room);
        };
    }
}
