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

    @Test
    void handlesEdgeCasePrimitivesAndRejectsMalformedInput() {
        assertEquals(Map.of(), Json.parseObject("{}"));
        assertEquals(List.of(), Json.parseArray("[]"));
        assertEquals(-12.5, Json.asDouble(Json.parse("-1.25e1")), 0.001);
        assertEquals("null", Json.stringify(Double.NaN));

        assertEquals(Boolean.TRUE, Json.asBoolean("on"));
        assertEquals(Boolean.FALSE, Json.asBoolean("off"));
        assertThrows(IllegalArgumentException.class, () -> Json.asBoolean("maybe"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse(null));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":1} trailing"));
        assertThrows(IllegalArgumentException.class, () -> Json.parseObject("[1,2,3]"));
        assertThrows(IllegalArgumentException.class, () -> Json.parseArray("{\"a\":1}"));

        // Hardening checks: depth limit, control chars, strict unicode hex, NaN/Infinity, primitive arrays
        String tooDeep = "[".repeat(70) + "]".repeat(70);
        assertThrows(IllegalArgumentException.class, () -> Json.parse(tooDeep));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"raw\nnewline\""));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"\\" + "u+041\""));
        assertThrows(IllegalArgumentException.class, () -> Json.asDouble("NaN"));
        assertThrows(IllegalArgumentException.class, () -> Json.asDouble(Double.POSITIVE_INFINITY));
        assertEquals(12, Json.asInt(12.0));
        assertEquals(42, Json.asInt(42L));
        assertThrows(IllegalArgumentException.class, () -> Json.asInt(12.9));
        assertThrows(IllegalArgumentException.class, () -> Json.asInt(4294967308L));
        assertThrows(IllegalArgumentException.class, () -> Json.asInt(Double.POSITIVE_INFINITY));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("1e309"));
        assertEquals(Boolean.TRUE, Json.asBoolean(0.5));
        assertEquals("[1,2,3]", Json.stringify(new int[] {1, 2, 3}));
    }
}
