package ee.knx.json;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {

    @Test
    void parsesAndSerializesNestedBaosPayload() {
        String raw = """
                {
                  "datapoints_values": [
                    {"id": 4, "value": 23.1},
                    {"id": 19, "value": true},
                    {"id": 20, "value": false}
                  ],
                  "note": "Mugavusre\\u017eiim \\"OK\\"",
                  "empty": null
                }
                """;
        Map<String, Object> obj = Json.parseObject(raw);
        List<Object> list = Json.asList(obj.get("datapoints_values"));
        assertNotNull(list);
        assertEquals(3, list.size());

        Map<String, Object> dp4 = Json.asObject(list.get(0));
        assertEquals(4, Json.asInt(dp4.get("id")));
        assertEquals(23.1, Json.asDouble(dp4.get("value")), 0.001);
        assertEquals("Mugavusrežiim \"OK\"", Json.asString(obj.get("note")));
        assertNull(obj.get("empty"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("temp", 21.5);
        out.put("text", "a\"b\\c\n");
        String serialized = Json.stringify(out);
        Map<String, Object> roundTrip = Json.parseObject(serialized);
        assertEquals(Boolean.TRUE, roundTrip.get("ok"));
        assertEquals(21.5, Json.asDouble(roundTrip.get("temp")), 0.001);
        assertEquals("a\"b\\c\n", roundTrip.get("text"));
    }
}
