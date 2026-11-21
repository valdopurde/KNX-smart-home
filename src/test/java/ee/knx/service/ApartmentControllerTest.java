package ee.knx.service;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.model.RoomId;
import ee.knx.web.SseHub;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ApartmentControllerTest {

    @Test
    void controlsRoomsBathroomDualTempVentilationComfortAndAllMode() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        try (SseHub sse = new SseHub();
             ApartmentController ctrl = new ApartmentController(cfg, sse)) {

            ctrl.start();

            Map<String, Object> initial = ctrl.snapshot();
            assertEquals("demo", initial.get("mode"));
            assertEquals(18, Json.asList(initial.get("groupAddresses")).size());

            List<Object> rooms = Json.asList(initial.get("rooms"));
            assertEquals(3, rooms.size());
            Map<String, Object> bath = Json.asObject(rooms.get(0));
            assertEquals("vannituba", bath.get("id"));
            assertEquals(Boolean.TRUE, bath.get("hasFloorSensor"));
            assertEquals(23.1, Json.asDouble(bath.get("airTemp")), 0.01);
            assertEquals(25.3, Json.asDouble(bath.get("floorTemp")), 0.01);

            // Set bathroom setpoint -> updates setpoint & mirror 5/1/0
            ctrl.setRoomSetpoint(RoomId.VANNITUBA, 26.5);
            // Set all rooms + ventilation to Away
            List<String> written = ctrl.setAllMode(false, true, false);
            assertEquals(List.of("5/1/5", "5/2/3", "5/3/3", "5/0/3"), written);
            // Toggle comfort OFF
            ctrl.setComfortMode(false);

            Map<String, Object> after = ctrl.snapshot();
            Map<String, Object> apt = Json.asObject(after.get("apartment"));
            assertEquals(Boolean.TRUE, apt.get("allRoomsAway"));
            assertEquals(Boolean.FALSE, apt.get("ventilationHome"));
            assertEquals(Boolean.FALSE, apt.get("comfortMode"));

            Map<String, Object> bathAfter = Json.asObject(Json.asList(after.get("rooms")).get(0));
            assertEquals(26.5, Json.asDouble(bathAfter.get("setpoint")), 0.01);
            assertEquals(26.5, Json.asDouble(bathAfter.get("setpointMirror")), 0.01);
            assertEquals(Boolean.FALSE, bathAfter.get("home"));

            // Individual ventilation override to Home
            ctrl.setVentilation(true);
            Map<String, Object> afterVent = Json.asObject(ctrl.snapshot().get("apartment"));
            assertEquals(Boolean.TRUE, afterVent.get("ventilationHome"));

            // Validation guards
            assertThrows(IllegalArgumentException.class, () -> ctrl.setRoomSetpoint(RoomId.ELUTUBA, 99.0));
            assertThrows(IllegalArgumentException.class, () -> ctrl.writeGroupAddress("5/1/6", 25.0));
        }
    }

    @Test
    void skipsComfort502AndBaosExposedGasDuringBulkBusReads() {
        var comfort = ee.knx.model.GroupAddressRegistry.byGa("5/0/2");
        var vent = ee.knx.model.GroupAddressRegistry.byGa("5/0/3");
        var bathHome = ee.knx.model.GroupAddressRegistry.byGa("5/1/5");

        assertFalse(ApartmentController.shouldReadOnBus(comfort, true, false, null));
        assertFalse(ApartmentController.shouldReadOnBus(comfort, false, true, false));
        assertFalse(ApartmentController.shouldReadOnBus(vent, false, true, true));
        assertTrue(ApartmentController.shouldReadOnBus(vent, false, false, null));
        assertTrue(ApartmentController.shouldReadOnBus(bathHome, false, true, true));
    }
}
