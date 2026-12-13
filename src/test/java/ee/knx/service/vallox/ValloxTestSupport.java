package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

final class ValloxTestSupport {

    private ValloxTestSupport() {}

    static Map<String, GaValueState> newStates() {
        Map<String, GaValueState> states = new ConcurrentHashMap<>();
        for (var spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        return states;
    }

    static void setAllRoomsEligibleForCooling(Map<String, GaValueState> states) {
        // No room heating
        states.get(GroupAddressRegistry.GA_VANNITUBA_HEATING).update(false, "1.1.1", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(false, "1.1.12", "KNX_BUS");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING).update(false, "1.1.13", "KNX_BUS");

        // All room temps >= setpoint + 1.0 °C (Bathroom checks min(air, floor))
        states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).update(22.0, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP).update(23.4, "1.1.11", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(23.0, "1.1.1", "KNX_BUS");

        states.get(GroupAddressRegistry.GA_ELUTUBA_SETPOINT).update(21.0, "1.1.12", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP).update(22.1, "1.1.12", "BAOS_REST");

        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT).update(20.0, "1.1.13", "BAOS_REST");
        states.get(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP).update(21.0, "1.1.13", "BAOS_REST");

        states.get(GroupAddressRegistry.GA_VENTILATION).update(true, "1.1.2", "BAOS_REST");
    }
}
