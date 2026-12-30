package ee.knx.knx;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe live value cache entry for a single KNX group address.
 * Stores either {@link Snapshot#EMPTY} or a complete non-null {@link Snapshot.Reading}
 * inside an immutable reference to prevent torn multi-field reads or half-populated states.
 */
public final class GaValueState {

    public sealed interface Snapshot permits Snapshot.Empty, Snapshot.Reading {
        Snapshot EMPTY = Empty.INSTANCE;

        enum Empty implements Snapshot {
            INSTANCE
        }

        record Reading(
                Object value,
                Instant updatedAt,
                String lastSource,
                String channel
        ) implements Snapshot {}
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

    public void update(Object value, String lastSource, String channel) {
        state.set(new Snapshot.Reading(value, Instant.now(), lastSource, channel));
    }

    public boolean compareAndUpdate(
            Snapshot expected,
            Object value,
            Instant updatedAt,
            String lastSource,
            String channel
    ) {
        return state.compareAndSet(expected, new Snapshot.Reading(value, updatedAt, lastSource, channel));
    }

    public void restore(
            Object value,
            Instant updatedAt,
            String lastSource,
            String channel
    ) {
        state.set(new Snapshot.Reading(value, updatedAt, lastSource, channel));
    }

    public @Nullable Object value() {
        return state.get() instanceof Snapshot.Reading r ? r.value() : null;
    }

    public @Nullable Instant updatedAt() {
        return state.get() instanceof Snapshot.Reading r ? r.updatedAt() : null;
    }

    public @Nullable String lastSource() {
        return state.get() instanceof Snapshot.Reading r ? r.lastSource() : null;
    }

    public @Nullable String channel() {
        return state.get() instanceof Snapshot.Reading r ? r.channel() : null;
    }
}
