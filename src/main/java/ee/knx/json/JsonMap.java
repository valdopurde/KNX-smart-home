package ee.knx.json;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Insertion-ordered JSON object backed by a {@link Map} with nullable values and typed accessors.
 * Implements {@link Map} so it works directly with {@link Json#stringify(Object)} and standard
 * collection APIs without repeating {@code Map<String, @Nullable Object>} across callers.
 */
public final class JsonMap implements Map<String, @Nullable Object> {

    public static final JsonMap EMPTY = new JsonMap(Collections.emptyMap());

    private final Map<String, @Nullable Object> delegate;

    public JsonMap() {
        this.delegate = new LinkedHashMap<>();
    }

    public JsonMap(int initialCapacity) {
        this.delegate = new LinkedHashMap<>(initialCapacity);
    }

    private JsonMap(Map<String, @Nullable Object> delegate) {
        this.delegate = delegate;
    }

    public static JsonMap empty() {
        return EMPTY;
    }

    public static JsonMap of(String key, @Nullable Object value) {
        JsonMap m = new JsonMap(2);
        m.put(key, value);
        return m;
    }

    public static JsonMap copyOf(Map<String, ? extends @Nullable Object> source) {
        return new JsonMap(new LinkedHashMap<>(source));
    }

    public static JsonMap unmodifiableCopy(Map<String, ? extends @Nullable Object> source) {
        if (source.isEmpty()) {
            return EMPTY;
        }
        return new JsonMap(Collections.unmodifiableMap(new LinkedHashMap<>(source)));
    }

    public JsonMap unmodifiableView() {
        return delegate.isEmpty() ? EMPTY : new JsonMap(Collections.unmodifiableMap(delegate));
    }

    @SuppressWarnings("unchecked")
    static JsonMap wrap(Map<?, ?> raw) {
        if (raw instanceof JsonMap jm) {
            return jm;
        }
        return new JsonMap((Map<String, @Nullable Object>) raw);
    }

    public @Nullable String getString(String key) {
        return Json.asString(delegate.get(key));
    }

    public @Nullable Integer getInt(String key) {
        return Json.asInt(delegate.get(key));
    }

    public @Nullable Long getLong(String key) {
        return Json.asLong(delegate.get(key));
    }

    public @Nullable Double getDouble(String key) {
        return Json.asDouble(delegate.get(key));
    }

    public @Nullable Boolean getBoolean(String key) {
        return Json.asBoolean(delegate.get(key));
    }

    public @Nullable JsonMap getObject(String key) {
        return Json.asObject(delegate.get(key));
    }

    public @Nullable JsonList getList(String key) {
        return Json.asList(delegate.get(key));
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
        return delegate.containsKey(key);
    }

    @Override
    public boolean containsValue(@Nullable Object value) {
        return delegate.containsValue(value);
    }

    @Override
    public @Nullable Object get(Object key) {
        return delegate.get(key);
    }

    @Override
    public @Nullable Object put(String key, @Nullable Object value) {
        return delegate.put(key, value);
    }

    @Override
    public @Nullable Object remove(Object key) {
        return delegate.remove(key);
    }

    @Override
    public void putAll(Map<? extends String, ? extends @Nullable Object> m) {
        delegate.putAll(m);
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    @Override
    public Set<String> keySet() {
        return delegate.keySet();
    }

    @Override
    public Collection<@Nullable Object> values() {
        return delegate.values();
    }

    @Override
    public Set<Entry<String, @Nullable Object>> entrySet() {
        return delegate.entrySet();
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return delegate.equals(o);
    }

    @Override
    public int hashCode() {
        return delegate.hashCode();
    }

    @Override
    public String toString() {
        return delegate.toString();
    }
}
