package ee.knx.baos;

import ee.knx.json.Json;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaosRestClientTest {

    @Test
    void extractsApartmentAndRoomNamesFromStructuredViewsAndFunctions() {
        Map<String, Object> roomsResp = Json.parseObject("""
                {
                  "groups": [
                    {"id": 1, "name": "Korter 42"},
                    {"id": 2, "name": "Vannituba"},
                    {"id": 3, "name": "Elutuba"},
                    {"id": 4, "name": "Magamistuba"}
                  ]
                }
                """);
        Map<String, Object> functionsResp = Json.parseObject("""
                {
                  "functions": [
                    {"id": 1, "name": "Mugavusrežiim", "room": 1, "function_datapoints": [1, 2]},
                    {"id": 2, "name": "Küte Vannituba", "room": 2, "function_datapoints": [4, 5]},
                    {"id": 3, "name": "Küte Elutuba", "room": 3, "function_datapoints": [7, 8]},
                    {"id": 4, "name": "Küte Magamistuba", "room": 4, "function_datapoints": [10, 11]},
                    {"id": 5, "name": "Ventilatsioon", "room": 1, "function_datapoints": [19, 20]}
                  ]
                }
                """);

        BaosRestClient.StructuredView view = BaosRestClient.extractStructuredView(roomsResp, functionsResp);
        assertEquals("Korter 42", view.apartmentName());
        assertEquals("Vannituba", view.roomDisplayNames().get("vannituba"));
        assertEquals("Elutuba", view.roomDisplayNames().get("elutuba"));
        assertEquals("Magamistuba", view.roomDisplayNames().get("magamistuba"));
    }

    @Test
    void extractsApartmentNameFromRoomsOnlyWhenFunctionsUnavailable() {
        Map<String, Object> roomsResp = Json.parseObject("""
                {
                  "groups": [
                    {"id": 10, "name": "Tallinn Korter"},
                    {"id": 11, "name": "Vannituba", "parent": 10},
                    {"id": 12, "name": "Elutuba", "parent": 10}
                  ]
                }
                """);

        BaosRestClient.StructuredView view = BaosRestClient.extractStructuredView(roomsResp, null);
        assertEquals("Tallinn Korter", view.apartmentName());
    }

    @Test
    void doesNotOverwriteRoomNamesWhenAllFunctionsShareSingleApartmentGroup() {
        Map<String, Object> roomsResp = Json.parseObject("""
                {
                  "groups": [
                    {"id": 1, "name": "Korter"}
                  ]
                }
                """);
        Map<String, Object> functionsResp = Json.parseObject("""
                {
                  "functions": [
                    {"id": 1, "name": "Mugavusrežiim", "room": 1, "function_datapoints": [1, 2]},
                    {"id": 2, "name": "Küte Vannituba", "room": 1, "function_datapoints": [4, 5]},
                    {"id": 3, "name": "Küte Elutuba", "room": 1, "function_datapoints": [7, 8]},
                    {"id": 4, "name": "Küte Magamistuba", "room": 1, "function_datapoints": [10, 11]},
                    {"id": 5, "name": "Ventilatsioon", "room": 1, "function_datapoints": [19, 20]}
                  ]
                }
                """);

        BaosRestClient.StructuredView view = BaosRestClient.extractStructuredView(roomsResp, functionsResp);
        assertEquals("Korter", view.apartmentName());
        assertTrue(view.roomDisplayNames().isEmpty());
    }
}
