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

    private enum Mode { HOME, AWAY }

    @JsonObject
    private record SimpleDto(
            String name,
            int count,
            boolean active,
            Double optionalTemp,
            List<String> tags,
            @JsonIgnore String internalSecret
    ) {
        @JsonProperty("summary")
        String summary() {
            return name + ":" + count;
        }
    }

    @JsonObject(omitNulls = true)
    private record SparseDto(
            @JsonProperty("ts") long epochSec,
            Double value,
            Mode mode,
            SimpleDto nested
    ) {}

    @JsonObject
    private record ValidatedDto(int port) {
        ValidatedDto {
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Invalid port: " + port);
            }
        }
    }

    @JsonObject
    private record DuplicateKeyDto(
            String name,
            @JsonProperty("name") String alias
    ) {}

    @JsonObject
    private record BadMethodDto(String name) {
        @JsonProperty("bad")
        String bad(int arg) {
            return name + arg;
        }
    }

    private record PlainRecord(String x) {}

    @JsonObject
    private record NonNullListDto(List<String> daysOfWeek) {
        NonNullListDto {
            daysOfWeek = daysOfWeek != null ? List.copyOf(daysOfWeek) : List.of();
        }
    }

    @JsonObject
    private record FloatAndIntMapDto(float level, Map<Integer, String> labels) {}

    @Test
    void serializesAndDeserializesJsonObjectRecords() {
        SimpleDto dto = new SimpleDto("living", 3, true, null, List.of("mon", "tue"), "secret");
        String json = Json.stringify(dto);
        assertEquals(
                "{\"name\":\"living\",\"count\":3,\"active\":true,\"optionalTemp\":null,"
                        + "\"tags\":[\"mon\",\"tue\"],\"summary\":\"living:3\"}",
                json
        );

        SimpleDto parsed = Json.parse(json, SimpleDto.class);
        assertEquals("living", parsed.name());
        assertEquals(3, parsed.count());
        assertTrue(parsed.active());
        assertNull(parsed.optionalTemp());
        assertEquals(List.of("mon", "tue"), parsed.tags());
        assertNull(parsed.internalSecret(), "@JsonIgnore component must not be populated from JSON");

        // toMap & asObject honor @JsonProperty, @JsonIgnore, and omitNulls
        Map<String, Object> asMap = Json.toMap(dto);
        assertFalse(asMap.containsKey("internalSecret"));
        assertEquals("living:3", asMap.get("summary"));
        assertEquals(asMap, Json.asObject(dto));

        // omitNulls = true + @JsonProperty rename + nested @JsonObject + Enum
        SparseDto sparse = new SparseDto(1700000000L, null, Mode.HOME, dto);
        String sparseJson = Json.stringify(sparse);
        assertFalse(sparseJson.contains("\"value\""), "omitNulls must skip null fields");
        assertTrue(sparseJson.startsWith("{\"ts\":1700000000,\"mode\":\"HOME\",\"nested\":{"));

        SparseDto roundTrip = Json.parse(sparseJson, SparseDto.class);
        assertEquals(1700000000L, roundTrip.epochSec());
        assertNull(roundTrip.value());
        assertEquals(Mode.HOME, roundTrip.mode());
        assertNotNull(roundTrip.nested());
        assertEquals("living", roundTrip.nested().name());
        assertEquals(List.of("mon", "tue"), roundTrip.nested().tags());

        // toMap converts nested @JsonObject records too
        Map<String, Object> sparseMap = Json.toMap(sparse);
        assertFalse(sparseMap.containsKey("value"));
        assertEquals(1700000000L, sparseMap.get("ts"));
        assertEquals("living", Json.asObject(sparseMap.get("nested")).get("name"));
    }

    @Test
    void validatesRecordDeserializationAndAnnotations() {
        // Missing required primitive field fails fast
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"name\":\"x\"}", SimpleDto.class));

        // Compact constructor validation exception propagates directly
        IllegalArgumentException ctorErr = assertThrows(
                IllegalArgumentException.class,
                () -> Json.parse("{\"port\":70000}", ValidatedDto.class)
        );
        assertTrue(ctorErr.getMessage().contains("Invalid port"));
        assertEquals(8080, Json.parse("{\"port\":8080}", ValidatedDto.class).port());

        // Non-@JsonObject record is rejected by toMap/parse, and falls back to toString in stringify
        PlainRecord plain = new PlainRecord("hi");
        assertThrows(IllegalArgumentException.class, () -> Json.toMap(plain));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"x\":\"hi\"}", PlainRecord.class));
        assertNull(Json.asObject(plain));

        // Misconfigured annotations fail fast
        assertThrows(IllegalStateException.class, () -> Json.stringify(new DuplicateKeyDto("a", "b")));
        assertThrows(IllegalStateException.class, () -> Json.stringify(new BadMethodDto("a")));

        // Null list element triggering List.copyOf NPE in compact ctor wraps as IllegalArgumentException
        assertThrows(IllegalArgumentException.class,
                () -> Json.parse("{\"daysOfWeek\":[null]}", NonNullListDto.class));

        // Float narrowing rejects finite doubles that overflow to Infinity
        assertThrows(IllegalArgumentException.class,
                () -> Json.parse("{\"level\":1e40,\"labels\":{}}", FloatAndIntMapDto.class));
        assertThrows(IllegalArgumentException.class,
                () -> Json.parse("{\"level\":-1e40,\"labels\":{}}", FloatAndIntMapDto.class));

        // Typed Map<Integer, String> converts keys accurately and rejects invalid keys
        FloatAndIntMapDto typedMap = Json.parse(
                "{\"level\":12.5,\"labels\":{\"1\":\"one\",\"2\":\"two\"}}", FloatAndIntMapDto.class);
        assertEquals(12.5f, typedMap.level(), 0.001f);
        assertEquals("one", typedMap.labels().get(1));
        assertEquals("two", typedMap.labels().get(2));
        Map<String, Object> serializedMap = Json.toMap(typedMap);
        assertEquals("one", Json.asObject(serializedMap.get("labels")).get("1"));
        assertThrows(IllegalArgumentException.class,
                () -> Json.parse("{\"level\":1.0,\"labels\":{\"notAnInt\":\"x\"}}", FloatAndIntMapDto.class));
    }

    @Test
    void supportsAsLongEdgeCases() {
        assertNull(Json.asLong(null));
        assertEquals(1700000000000L, Json.asLong(1700000000000L));
        assertEquals(42L, Json.asLong(42));
        assertEquals(99L, Json.asLong("99"));
        assertThrows(IllegalArgumentException.class, () -> Json.asLong(12.5));
        assertThrows(IllegalArgumentException.class, () -> Json.asLong("nope"));
    }

    @Test
    void jsonMapAndJsonListProvideTypedAccessorsAndStandardCollectionSemantics() {
        JsonMap obj = Json.parseObject("""
                {
                  "name": "Elutuba",
                  "id": 8,
                  "ts": 1700000000000,
                  "temp": 21.5,
                  "active": true,
                  "missing": null,
                  "nested": {"k": "v"},
                  "items": ["a", {"x": 1}, null]
                }
                """);

        assertEquals("Elutuba", obj.getString("name"));
        assertEquals(8, obj.getInt("id"));
        assertEquals(1700000000000L, obj.getLong("ts"));
        assertEquals(21.5, obj.getDouble("temp"), 0.001);
        assertEquals(Boolean.TRUE, obj.getBoolean("active"));
        assertNull(obj.getString("missing"));
        assertNull(obj.getObject("missing"));

        JsonMap nested = obj.getObject("nested");
        assertNotNull(nested);
        assertEquals("v", nested.getString("k"));
        assertEquals(Map.of("k", "v"), nested);

        JsonList items = obj.getList("items");
        assertNotNull(items);
        assertEquals(3, items.size());
        assertEquals("a", items.getString(0));
        assertEquals(1, items.getObject(1).getInt("x"));
        assertNull(items.get(2));

        // EMPTY, of, copyOf, unmodifiableView
        assertTrue(JsonMap.EMPTY.isEmpty());
        assertFalse(JsonMap.EMPTY.containsValue(null));
        assertFalse(JsonMap.EMPTY.containsKey("missing"));
        assertThrows(UnsupportedOperationException.class, () -> JsonMap.EMPTY.put("k", "v"));
        assertTrue(JsonList.EMPTY.isEmpty());
        assertFalse(JsonList.EMPTY.contains(null));
        assertEquals(-1, JsonList.EMPTY.indexOf(null));
        assertThrows(UnsupportedOperationException.class, () -> JsonList.EMPTY.add("x"));
        assertEquals(Map.of("value", 42), JsonMap.of("value", 42));
        JsonMap copy = JsonMap.copyOf(nested);
        copy.put("extra", null);
        assertTrue(copy.containsKey("extra"));
        assertFalse(nested.containsKey("extra"));

        JsonMap ro = copy.unmodifiableView();
        assertThrows(UnsupportedOperationException.class, () -> ro.put("y", 1));
    }
}
