package ee.knx.json;

import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Lightweight, zero-dependency RFC 8259 JSON parser and serializer with cached
 * support for {@link JsonObject}-annotated Java records.
 */
public final class Json {

    private static final int MAX_DEPTH = 64;

    private static final ClassValue<RecordCodec> RECORD_CODECS = new ClassValue<>() {
        @Override
        protected RecordCodec computeValue(Class<?> type) {
            return RecordCodec.build(type);
        }
    };

    private Json() {}

    public static @Nullable Object parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("JSON input is null");
        }
        Parser parser = new Parser(text);
        Object value = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.isEnd()) {
            throw new IllegalArgumentException("Unexpected trailing character at index " + parser.pos);
        }
        return value;
    }

    public static JsonMap parseObject(String text) {
        Object parsed = parse(text);
        if (parsed instanceof Map<?, ?> map) {
            return JsonMap.wrap(map);
        }
        throw new IllegalArgumentException("Expected JSON object");
    }

    public static JsonList parseArray(String text) {
        Object parsed = parse(text);
        if (parsed instanceof List<?> list) {
            return JsonList.wrap(list);
        }
        throw new IllegalArgumentException("Expected JSON array");
    }

    /**
     * Converts a {@link JsonObject}-annotated Java record into a mutable {@link JsonMap}
     * honoring {@link JsonProperty}, {@link JsonIgnore}, and {@link JsonObject#omitNulls()}.
     */
    public static JsonMap toMap(Object record) {
        if (record == null) {
            throw new IllegalArgumentException("Record is null");
        }
        return codecFor(record.getClass()).toMap(record);
    }

    public static String stringify(@Nullable Object value) {
        return stringify(value, 256);
    }

    public static String stringify(@Nullable Object value, int initialCapacity) {
        StringBuilder sb = new StringBuilder(Math.max(16, initialCapacity));
        writeValue(sb, value);
        return sb.toString();
    }

    public static @Nullable String asString(@Nullable Object v) {
        return v == null ? null : String.valueOf(v);
    }

    public static @Nullable Integer asInt(@Nullable Object v) {
        if (v == null) return null;
        if (v instanceof Integer i) return i;
        if (v instanceof Short || v instanceof Byte) return ((Number) v).intValue();
        if (v instanceof Long l) {
            if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Integer out of range: " + l);
            }
            return l.intValue();
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || Math.rint(d) != d || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Not an exact 32-bit integer: " + v);
            }
            return (int) d;
        }
        try {
            return Integer.parseInt(v.toString().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Not an integer: " + v, ex);
        }
    }

    public static @Nullable Long asLong(@Nullable Object v) {
        if (v == null) return null;
        if (v instanceof Long l) return l;
        if (v instanceof Integer || v instanceof Short || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        if (v instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || Math.rint(d) != d || d < (double) Long.MIN_VALUE || d >= 9223372036854775808.0) {
                throw new IllegalArgumentException("Not an exact 64-bit integer: " + v);
            }
            return (long) d;
        }
        try {
            return Long.parseLong(v.toString().trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Not a long integer: " + v, ex);
        }
    }

    public static @Nullable Double asDouble(@Nullable Object v) {
        if (v == null) return null;
        double d;
        if (v instanceof Number n) {
            d = n.doubleValue();
        } else {
            d = Double.parseDouble(v.toString().trim());
        }
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("Not a finite number: " + v);
        }
        return d;
    }

    public static @Nullable Boolean asBoolean(@Nullable Object v) {
        if (v == null) return null;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.doubleValue() != 0.0;
        String s = v.toString().trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "on".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s) || "off".equals(s)) return false;
        throw new IllegalArgumentException("Not a boolean: " + v);
    }

    public static @Nullable JsonMap asObject(@Nullable Object v) {
        if (v instanceof Map<?, ?> m) {
            return JsonMap.wrap(m);
        }
        if (v != null && isJsonRecord(v)) {
            return toMap(v);
        }
        return null;
    }

    public static @Nullable JsonList asList(@Nullable Object v) {
        return (v instanceof List<?> l) ? JsonList.wrap(l) : null;
    }

    private static boolean isJsonRecord(@Nullable Object v) {
        return v instanceof Record && v.getClass().isAnnotationPresent(JsonObject.class);
    }

    private static RecordCodec codecFor(Class<?> type) {
        if (!type.isRecord() || !type.isAnnotationPresent(JsonObject.class)) {
            throw new IllegalArgumentException(
                    "Type must be a Java record annotated with @JsonObject: " + type.getName());
        }
        return RECORD_CODECS.get(type);
    }

    private static void writeValue(StringBuilder sb, @Nullable Object value) {
        if (value == null) {
            sb.append("null");
        } else if (value instanceof Boolean b) {
            sb.append(b ? "true" : "false");
        } else if (value instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) {
                sb.append("null");
            } else if (n instanceof Float f && (f.isNaN() || f.isInfinite())) {
                sb.append("null");
            } else {
                sb.append(n);
            }
        } else if (value instanceof CharSequence cs) {
            writeString(sb, cs.toString());
        } else if (value instanceof Map<?, ?> map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                writeString(sb, String.valueOf(entry.getKey()));
                sb.append(':');
                writeValue(sb, entry.getValue());
            }
            sb.append('}');
        } else if (isJsonRecord(value)) {
            RECORD_CODECS.get(value.getClass()).writeJson(sb, value);
        } else if (value instanceof Collection<?> col) {
            sb.append('[');
            boolean first = true;
            for (Object item : col) {
                if (!first) sb.append(',');
                first = false;
                writeValue(sb, item);
            }
            sb.append(']');
        } else if (value.getClass().isArray()) {
            int len = Array.getLength(value);
            sb.append('[');
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                writeValue(sb, Array.get(value, i));
            }
            sb.append(']');
        } else {
            writeString(sb, value.toString());
        }
    }

    private static @Nullable Object toMapValue(@Nullable Object val) {
        if (val == null) {
            return null;
        }
        if (isJsonRecord(val)) {
            return RECORD_CODECS.get(val.getClass()).toMap(val);
        }
        if (val instanceof Collection<?> col) {
            boolean needsCopy = false;
            for (Object item : col) {
                if (isJsonRecord(item) || item instanceof Collection<?> || item instanceof Map<?, ?>) {
                    needsCopy = true;
                    break;
                }
            }
            if (!needsCopy) {
                return col;
            }
            JsonList converted = new JsonList(col.size());
            for (Object item : col) {
                converted.add(toMapValue(item));
            }
            return converted;
        }
        if (val instanceof Map<?, ?> map) {
            boolean needsCopy = false;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                Object item = entry.getValue();
                if (!(entry.getKey() instanceof String)
                        || isJsonRecord(item) || item instanceof Collection<?> || item instanceof Map<?, ?>) {
                    needsCopy = true;
                    break;
                }
            }
            if (!needsCopy) {
                return map;
            }
            JsonMap converted = new JsonMap();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                converted.put(String.valueOf(entry.getKey()), toMapValue(entry.getValue()));
            }
            return converted;
        }
        return val;
    }

    private static final class RecordCodec {
        private record PropertyWriter(String name, MethodHandle getter) {}

        private final boolean omitNulls;
        private final List<PropertyWriter> writers;

        private RecordCodec(boolean omitNulls, List<PropertyWriter> writers) {
            this.omitNulls = omitNulls;
            this.writers = writers;
        }

        static RecordCodec build(Class<?> type) {
            JsonObject meta = type.getAnnotation(JsonObject.class);
            if (!type.isRecord() || meta == null) {
                throw new IllegalArgumentException(
                        "Type must be a Java record annotated with @JsonObject: " + type.getName());
            }
            RecordComponent[] components = type.getRecordComponents();
            List<PropertyWriter> writers = new ArrayList<>(components.length);
            Set<String> componentMethodNames = new HashSet<>(components.length);
            Set<String> seenJsonKeys = new HashSet<>(components.length);
            MethodHandles.Lookup lookup = MethodHandles.lookup();

            for (RecordComponent rc : components) {
                Method accessor = rc.getAccessor();
                componentMethodNames.add(accessor.getName());

                boolean ignored = rc.isAnnotationPresent(JsonIgnore.class)
                        || accessor.isAnnotationPresent(JsonIgnore.class);
                if (ignored) {
                    continue;
                }
                JsonProperty prop = rc.getAnnotation(JsonProperty.class);
                if (prop == null) {
                    prop = accessor.getAnnotation(JsonProperty.class);
                }
                String jsonKey = resolvePropertyName(prop, rc.getName(), type);
                if (!seenJsonKeys.add(jsonKey)) {
                    throw new IllegalStateException(
                            "Duplicate JSON property '" + jsonKey + "' on " + type.getName());
                }
                writers.add(new PropertyWriter(jsonKey, unreflectGetter(lookup, accessor)));
            }

            List<PropertyWriter> computed = new ArrayList<>();
            for (Method m : type.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers()) || m.isSynthetic() || m.isBridge()) {
                    continue;
                }
                if (m.isAnnotationPresent(JsonIgnore.class)) {
                    continue;
                }
                if (m.getParameterCount() == 0 && componentMethodNames.contains(m.getName())) {
                    continue;
                }
                JsonProperty prop = m.getAnnotation(JsonProperty.class);
                if (prop == null) {
                    continue;
                }
                if (m.getParameterCount() != 0 || m.getReturnType() == void.class) {
                    throw new IllegalStateException("@JsonProperty method must be zero-arg and non-void: "
                            + type.getName() + "#" + m.getName());
                }
                String jsonKey = resolvePropertyName(prop, m.getName(), type);
                if (!seenJsonKeys.add(jsonKey)) {
                    throw new IllegalStateException(
                            "Duplicate JSON property '" + jsonKey + "' on " + type.getName());
                }
                computed.add(new PropertyWriter(jsonKey, unreflectGetter(lookup, m)));
            }
            computed.sort(Comparator.comparing(PropertyWriter::name));
            writers.addAll(computed);

            return new RecordCodec(meta.omitNulls(), List.copyOf(writers));
        }

        private static String resolvePropertyName(@Nullable JsonProperty prop, String fallback, Class<?> type) {
            if (prop == null) {
                return fallback;
            }
            String val = prop.value();
            if (val == null || val.isBlank()) {
                throw new IllegalStateException("@JsonProperty value must not be blank on " + type.getName());
            }
            return val;
        }

        private static MethodHandle unreflectGetter(MethodHandles.Lookup lookup, Method m) {
            try {
                m.setAccessible(true);
                return lookup.unreflect(m).asType(MethodType.methodType(Object.class, Object.class));
            } catch (IllegalAccessException ex) {
                throw new IllegalStateException("Cannot access getter " + m.getDeclaringClass().getName()
                        + "#" + m.getName(), ex);
            }
        }

        void writeJson(StringBuilder sb, Object instance) {
            sb.append('{');
            boolean first = true;
            for (PropertyWriter w : writers) {
                Object val = invokeGetter(w, instance);
                if (omitNulls && val == null) {
                    continue;
                }
                if (!first) sb.append(',');
                first = false;
                writeString(sb, w.name());
                sb.append(':');
                writeValue(sb, val);
            }
            sb.append('}');
        }

        JsonMap toMap(Object instance) {
            JsonMap map = new JsonMap(writers.size());
            for (PropertyWriter w : writers) {
                Object val = invokeGetter(w, instance);
                if (omitNulls && val == null) {
                    continue;
                }
                map.put(w.name(), toMapValue(val));
            }
            return map;
        }

        private static @Nullable Object invokeGetter(PropertyWriter w, Object instance) {
            try {
                return w.getter().invokeExact(instance);
            } catch (RuntimeException | Error ex) {
                throw ex;
            } catch (Throwable ex) {
                throw new IllegalStateException("Failed reading property '" + w.name() + "'", ex);
            }
        }
    }

    private static void writeString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class Parser {
        private final String s;
        private final int len;
        private int pos;
        private int depth;

        Parser(String s) {
            this.s = s;
            this.len = s.length();
        }

        boolean isEnd() {
            return pos >= len;
        }

        void skipWhitespace() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        @Nullable Object parseValue() {
            skipWhitespace();
            if (pos >= len) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't' -> parseLiteral("true", Boolean.TRUE);
                case 'f' -> parseLiteral("false", Boolean.FALSE);
                case 'n' -> parseLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at index " + pos);
                }
            };
        }

        private JsonMap parseObject() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++; // '{'
                JsonMap map = new JsonMap();
                skipWhitespace();
                if (pos < len && s.charAt(pos) == '}') {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWhitespace();
                    if (pos >= len || s.charAt(pos) != '"') {
                        throw new IllegalArgumentException("Expected string key at index " + pos);
                    }
                    String key = parseString();
                    skipWhitespace();
                    expect(':');
                    Object val = parseValue();
                    map.put(key, val);
                    skipWhitespace();
                    if (pos >= len) {
                        throw new IllegalArgumentException("Unterminated object");
                    }
                    char next = s.charAt(pos++);
                    if (next == '}') {
                        return map;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("Expected ',' or '}' at index " + (pos - 1));
                    }
                }
            } finally {
                depth--;
            }
        }

        private JsonList parseArray() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++; // '['
                JsonList list = new JsonList();
                skipWhitespace();
                if (pos < len && s.charAt(pos) == ']') {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWhitespace();
                    if (pos >= len) {
                        throw new IllegalArgumentException("Unterminated array");
                    }
                    char next = s.charAt(pos++);
                    if (next == ']') {
                        return list;
                    }
                    if (next != ',') {
                        throw new IllegalArgumentException("Expected ',' or ']' at index " + (pos - 1));
                    }
                }
            } finally {
                depth--;
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw new IllegalArgumentException("Unescaped control character in string at index " + (pos - 1));
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new IllegalArgumentException("Unterminated escape sequence");
                    }
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > len) {
                                throw new IllegalArgumentException("Incomplete unicode escape");
                            }
                            int codePoint = 0;
                            for (int i = 0; i < 4; i++) {
                                int digit = Character.digit(s.charAt(pos + i), 16);
                                if (digit < 0) {
                                    throw new IllegalArgumentException("Invalid unicode escape at index " + pos);
                                }
                                codePoint = (codePoint << 4) | digit;
                            }
                            sb.append((char) codePoint);
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string");
        }

        private Number parseNumber() {
            int start = pos;
            boolean isFloat = false;
            if (s.charAt(pos) == '-') pos++;
            if (pos >= len) throw new IllegalArgumentException("Invalid number at " + start);
            if (s.charAt(pos) == '0') {
                pos++;
            } else if (s.charAt(pos) >= '1' && s.charAt(pos) <= '9') {
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            } else {
                throw new IllegalArgumentException("Invalid number at " + start);
            }
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                int fracStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == fracStart) throw new IllegalArgumentException("Invalid fraction at " + start);
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int expStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == expStart) throw new IllegalArgumentException("Invalid exponent at " + start);
            }
            String numStr = s.substring(start, pos);
            if (isFloat) {
                double d = Double.parseDouble(numStr);
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException("Number out of range at " + start + ": " + numStr);
                }
                return d;
            }
            try {
                long l = Long.parseLong(numStr);
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                    return (int) l;
                }
                return l;
            } catch (NumberFormatException ex) {
                double d = Double.parseDouble(numStr);
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException("Number out of range at " + start + ": " + numStr);
                }
                return d;
            }
        }

        private @Nullable Object parseLiteral(String expected, @Nullable Object value) {
            if (!s.startsWith(expected, pos)) {
                throw new IllegalArgumentException("Expected '" + expected + "' at index " + pos);
            }
            pos += expected.length();
            return value;
        }

        private void expect(char c) {
            if (pos >= len || s.charAt(pos) != c) {
                throw new IllegalArgumentException("Expected '" + c + "' at index " + pos);
            }
            pos++;
        }
    }
}
