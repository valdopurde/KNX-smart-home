package ee.knx.json;

import org.jspecify.annotations.Nullable;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.RandomAccess;

/**
 * JSON array backed by a {@link List} with nullable elements and typed accessors.
 * Implements {@link List} so it works directly with {@link Json#stringify(Object)} and standard
 * collection APIs without repeating {@code List<@Nullable Object>} across callers.
 */
public final class JsonList extends AbstractList<@Nullable Object> implements RandomAccess {

    public static final JsonList EMPTY = new JsonList(Collections.emptyList());

    private final List<@Nullable Object> delegate;

    public JsonList() {
        this.delegate = new ArrayList<>();
    }

    public JsonList(int initialCapacity) {
        this.delegate = new ArrayList<>(initialCapacity);
    }

    private JsonList(List<@Nullable Object> delegate) {
        this.delegate = delegate;
    }

    @SuppressWarnings("unchecked")
    static JsonList wrap(List<?> raw) {
        if (raw instanceof JsonList jl) {
            return jl;
        }
        return new JsonList((List<@Nullable Object>) raw);
    }

    public @Nullable String getString(int index) {
        return Json.asString(delegate.get(index));
    }

    public @Nullable JsonMap getObject(int index) {
        return Json.asObject(delegate.get(index));
    }

    @Override
    public @Nullable Object get(int index) {
        return delegate.get(index);
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public @Nullable Object set(int index, @Nullable Object element) {
        return delegate.set(index, element);
    }

    @Override
    public void add(int index, @Nullable Object element) {
        delegate.add(index, element);
    }

    @Override
    public @Nullable Object remove(int index) {
        return delegate.remove(index);
    }
}
