package ee.knx.json;

import org.jspecify.annotations.Nullable;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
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

    @SuppressWarnings("unchecked")
    public static Map<String, @Nullable Object> parseObject(String text) {
        Object parsed = parse(text);
        if (parsed instanceof Map<?, ?> map) {
            return (Map<String, @Nullable Object>) map;
        }
        throw new IllegalArgumentException("Expected JSON object");
    }

    @SuppressWarnings("unchecked")
    public static List<@Nullable Object> parseArray(String text) {
        Object parsed = parse(text);
        if (parsed instanceof List<?> list) {
            return (List<@Nullable Object>) list;
        }
        throw new IllegalArgumentException("Expected JSON array");
    }

    /**
     * Parses a JSON object directly into a {@link JsonObject}-annotated Java record.
     */
    public static <T extends Record> T parse(String text, Class<T> type) {
        return fromMap(parseObject(text), type);
    }

    /**
     * Converts a parsed JSON object map into a {@link JsonObject}-annotated Java record.
     */
    public static <T extends Record> T fromMap(Map<String, ? extends @Nullable Object> map, Class<T> type) {
        if (map == null) {
            throw new IllegalArgumentException("JSON map is null");
        }
        if (type == null) {
            throw new IllegalArgumentException("Target type is null");
        }
        return type.cast(codecFor(type).fromMap(map));
    }

    /**
     * Converts a {@link JsonObject}-annotated Java record into a mutable {@link LinkedHashMap}
     * honoring {@link JsonProperty}, {@link JsonIgnore}, and {@link JsonObject#omitNulls()}.
     */
    public static Map<String, @Nullable Object> toMap(Object record) {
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

    @SuppressWarnings("unchecked")
    public static @Nullable Map<String, @Nullable Object> asObject(@Nullable Object v) {
        if (v instanceof Map<?, ?> m) {
            return (Map<String, @Nullable Object>) m;
        }
        if (v != null && isJsonRecord(v)) {
            return toMap(v);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public static @Nullable List<@Nullable Object> asList(@Nullable Object v) {
        return (v instanceof List<?> l) ? (List<@Nullable Object>) l : null;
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
            List<@Nullable Object> converted = new ArrayList<>(col.size());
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
            Map<String, @Nullable Object> converted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                converted.put(String.valueOf(entry.getKey()), toMapValue(entry.getValue()));
            }
            return converted;
        }
        return val;
    }

    private static final class RecordCodec {
        private record PropertyWriter(String name, MethodHandle getter) {}
        private record ComponentReader(String name, Class<?> rawType, Type genericType, boolean ignored) {}

        private final boolean omitNulls;
        private final List<PropertyWriter> writers;
        private final List<ComponentReader> readers;
        private final Constructor<?> canonicalCtor;

        private RecordCodec(
                boolean omitNulls,
                List<PropertyWriter> writers,
                List<ComponentReader> readers,
                Constructor<?> canonicalCtor
        ) {
            this.omitNulls = omitNulls;
            this.writers = writers;
            this.readers = readers;
            this.canonicalCtor = canonicalCtor;
        }

        static RecordCodec build(Class<?> type) {
            JsonObject meta = type.getAnnotation(JsonObject.class);
            if (!type.isRecord() || meta == null) {
                throw new IllegalArgumentException(
                        "Type must be a Java record annotated with @JsonObject: " + type.getName());
            }
            RecordComponent[] components = type.getRecordComponents();
            Class<?>[] paramTypes = new Class<?>[components.length];
            List<PropertyWriter> writers = new ArrayList<>(components.length);
            List<ComponentReader> readers = new ArrayList<>(components.length);
            Set<String> componentMethodNames = new HashSet<>(components.length);
            Set<String> seenJsonKeys = new HashSet<>(components.length);
            MethodHandles.Lookup lookup = MethodHandles.lookup();

            for (int i = 0; i < components.length; i++) {
                RecordComponent rc = components[i];
                Method accessor = rc.getAccessor();
                paramTypes[i] = rc.getType();
                componentMethodNames.add(accessor.getName());

                boolean ignored = rc.isAnnotationPresent(JsonIgnore.class)
                        || accessor.isAnnotationPresent(JsonIgnore.class);
                JsonProperty prop = rc.getAnnotation(JsonProperty.class);
                if (prop == null) {
                    prop = accessor.getAnnotation(JsonProperty.class);
                }
                String jsonKey = resolvePropertyName(prop, rc.getName(), type);
                readers.add(new ComponentReader(jsonKey, rc.getType(), rc.getGenericType(), ignored));

                if (!ignored) {
                    if (!seenJsonKeys.add(jsonKey)) {
                        throw new IllegalStateException(
                                "Duplicate JSON property '" + jsonKey + "' on " + type.getName());
                    }
                    writers.add(new PropertyWriter(jsonKey, unreflectGetter(lookup, accessor)));
                }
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

            Constructor<?> ctor;
            try {
                ctor = type.getDeclaredConstructor(paramTypes);
                ctor.setAccessible(true);
            } catch (NoSuchMethodException ex) {
                throw new IllegalStateException("Canonical constructor not found for " + type.getName(), ex);
            }
            return new RecordCodec(meta.omitNulls(), List.copyOf(writers), List.copyOf(readers), ctor);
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

        Map<String, @Nullable Object> toMap(Object instance) {
            Map<String, @Nullable Object> map = new LinkedHashMap<>(writers.size());
            for (PropertyWriter w : writers) {
                Object val = invokeGetter(w, instance);
                if (omitNulls && val == null) {
                    continue;
                }
                map.put(w.name(), toMapValue(val));
            }
            return map;
        }

        Object fromMap(Map<String, ? extends @Nullable Object> map) {
            @Nullable Object[] args = new @Nullable Object[readers.size()];
            for (int i = 0; i < readers.size(); i++) {
                ComponentReader r = readers.get(i);
                if (r.ignored()) {
                    args[i] = defaultValueFor(r.rawType());
                } else {
                    args[i] = convertValue(map.get(r.name()), r.rawType(), r.genericType(), r.name());
                }
            }
            try {
                return canonicalCtor.newInstance(args);
            } catch (InvocationTargetException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IllegalArgumentException iae) {
                    throw iae;
                }
                if (cause instanceof NullPointerException npe) {
                    throw new IllegalArgumentException(
                            "Invalid or missing field while constructing "
                                    + canonicalCtor.getDeclaringClass().getSimpleName()
                                    + (npe.getMessage() != null ? ": " + npe.getMessage() : ""),
                            npe);
                }
                if (cause instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalArgumentException("Failed constructing " + canonicalCtor.getDeclaringClass().getName()
                        + ": " + (cause != null ? cause.getMessage() : ex.getMessage()), cause);
            } catch (ReflectiveOperationException ex) {
                throw new IllegalStateException("Failed constructing " + canonicalCtor.getDeclaringClass().getName(), ex);
            }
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

        private static @Nullable Object defaultValueFor(Class<?> rawType) {
            if (!rawType.isPrimitive()) return null;
            if (rawType == boolean.class) return Boolean.FALSE;
            if (rawType == int.class) return 0;
            if (rawType == long.class) return 0L;
            if (rawType == double.class) return 0.0;
            if (rawType == float.class) return 0.0f;
            if (rawType == short.class) return (short) 0;
            if (rawType == byte.class) return (byte) 0;
            if (rawType == char.class) return '\0';
            return null;
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static @Nullable Object convertValue(@Nullable Object raw, Class<?> rawType, Type genericType, String fieldName) {
            if (raw == null) {
                if (rawType.isPrimitive()) {
                    throw new IllegalArgumentException("Missing required field '" + fieldName + "'");
                }
                return null;
            }
            if (rawType == Object.class) {
                return raw;
            }
            if (rawType == String.class) {
                return asString(raw);
            }
            if (rawType == int.class || rawType == Integer.class) {
                return asInt(raw);
            }
            if (rawType == long.class || rawType == Long.class) {
                return asLong(raw);
            }
            if (rawType == double.class || rawType == Double.class) {
                return asDouble(raw);
            }
            if (rawType == float.class || rawType == Float.class) {
                Double boxed = asDouble(raw);
                if (boxed == null) {
                    throw new IllegalArgumentException("Missing numeric value for field '" + fieldName + "'");
                }
                double d = boxed;
                float f = (float) d;
                if (!Float.isFinite(f)) {
                    throw new IllegalArgumentException(
                            "Numeric value out of float range for field '" + fieldName + "': " + raw);
                }
                return f;
            }
            if (rawType == boolean.class || rawType == Boolean.class) {
                return asBoolean(raw);
            }
            if (rawType.isEnum()) {
                String name = String.valueOf(raw);
                try {
                    return Enum.valueOf((Class<? extends Enum>) rawType, name);
                } catch (IllegalArgumentException ex) {
                    throw new IllegalArgumentException("Invalid enum value '" + name + "' for field '" + fieldName + "'", ex);
                }
            }
            if (rawType.isRecord() && rawType.isAnnotationPresent(JsonObject.class)) {
                Map<String, @Nullable Object> nested = asObject(raw);
                if (nested == null) {
                    throw new IllegalArgumentException("Expected JSON object for field '" + fieldName + "'");
                }
                return RECORD_CODECS.get(rawType).fromMap(nested);
            }
            if (rawType == List.class || rawType == Collection.class) {
                List<@Nullable Object> rawList = asList(raw);
                if (rawList == null) {
                    throw new IllegalArgumentException("Expected JSON array for field '" + fieldName + "'");
                }
                Type elemType = Object.class;
                if (genericType instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 1) {
                    elemType = pt.getActualTypeArguments()[0];
                }
                Class<?> elemClass = rawClassOf(elemType);
                List<@Nullable Object> converted = new ArrayList<>(rawList.size());
                for (Object item : rawList) {
                    converted.add(convertValue(item, elemClass, elemType, fieldName));
                }
                return Collections.unmodifiableList(converted);
            }
            if (rawType == Map.class) {
                Map<String, @Nullable Object> rawMap = asObject(raw);
                if (rawMap == null) {
                    throw new IllegalArgumentException("Expected JSON object for field '" + fieldName + "'");
                }
                Type keyType = String.class;
                Type valType = Object.class;
                if (genericType instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 2) {
                    keyType = pt.getActualTypeArguments()[0];
                    valType = pt.getActualTypeArguments()[1];
                }
                Class<?> keyClass = rawClassOf(keyType);
                Class<?> valClass = rawClassOf(valType);
                Map<@Nullable Object, @Nullable Object> converted = new LinkedHashMap<>(rawMap.size());
                for (Map.Entry<String, @Nullable Object> entry : rawMap.entrySet()) {
                    Object key = (keyClass == String.class || keyClass == Object.class)
                            ? entry.getKey()
                            : convertValue(entry.getKey(), keyClass, keyType, fieldName);
                    converted.put(key, convertValue(entry.getValue(), valClass, valType, fieldName));
                }
                return Collections.unmodifiableMap(converted);
            }
            if (rawType.isInstance(raw)) {
                return raw;
            }
            throw new IllegalArgumentException(
                    "Unsupported field type " + rawType.getName() + " for field '" + fieldName + "'");
        }

        private static Class<?> rawClassOf(Type type) {
            if (type instanceof Class<?> c) {
                return c;
            }
            if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) {
                return c;
            }
            return Object.class;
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

        private Map<String, @Nullable Object> parseObject() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++; // '{'
                Map<String, @Nullable Object> map = new LinkedHashMap<>();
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

        private List<@Nullable Object> parseArray() {
            if (++depth > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nesting depth exceeds " + MAX_DEPTH);
            }
            try {
                pos++; // '['
                List<@Nullable Object> list = new ArrayList<>();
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
