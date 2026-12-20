package ee.knx.knx;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe live value cache entry for a single KNX group address.
 * Stores all fields in an immutable snapshot to prevent torn multi-field reads.
 */
public final class GaValueState {

    public record Snapshot(
            @Nullable Object value,
            @Nullable Instant updatedAt,
            @Nullable String lastSource,
            @Nullable String channel
    ) {
        public static final Snapshot EMPTY = new Snapshot(null, null, null, null);
    }

    private final AtomicReference<Snapshot> state = new AtomicReference<>(Snapshot.EMPTY);

    public static @Nullable Boolean boolVal(@Nullable Map<String, GaValueState> states, @Nullable String ga) {
        if (states == null || ga == null) return null;
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Boolean b) ? b : null;
    }

    public static @Nullable Double doubleVal(@Nullable Map<String, GaValueState> states, @Nullable String ga) {
        if (states == null || ga == null) return null;
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Number n) ? n.doubleValue() : null;
    }

    public Snapshot snapshot() {
        return state.get();
    }

    public void update(@Nullable Object value, @Nullable String lastSource, @Nullable String channel) {
        state.set(new Snapshot(value, Instant.now(), lastSource, channel));
    }

    public boolean compareAndUpdate(
            Snapshot expected,
            @Nullable Object value,
            @Nullable Instant updatedAt,
            @Nullable String lastSource,
            @Nullable String channel
    ) {
        return state.compareAndSet(expected, new Snapshot(value, updatedAt, lastSource, channel));
    }

    public void restore(
            @Nullable Object value,
            @Nullable Instant updatedAt,
            @Nullable String lastSource,
            @Nullable String channel
    ) {
        state.set(new Snapshot(value, updatedAt, lastSource, channel));
    }

    public @Nullable Object value() {
        return state.get().value();
    }

    public @Nullable Instant updatedAt() {
        return state.get().updatedAt();
    }

    public @Nullable String lastSource() {
        return state.get().lastSource();
    }

    public @Nullable String channel() {
        return state.get().channel();
    }
}
