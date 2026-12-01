package ee.knx.service;

import java.time.Instant;
import java.util.Map;

/**
 * Thread-safe live value cache entry for a single KNX group address.
 * Stores all fields in an immutable snapshot to prevent torn multi-field reads.
 */
public final class GaValueState {

    public record Snapshot(Object value, Instant updatedAt, String lastSource, String channel) {
        public static final Snapshot EMPTY = new Snapshot(null, null, null, null);
    }

    private volatile Snapshot state = Snapshot.EMPTY;

    public static Boolean boolVal(Map<String, GaValueState> states, String ga) {
        if (states == null || ga == null) return null;
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Boolean b) ? b : null;
    }

    public static Double doubleVal(Map<String, GaValueState> states, String ga) {
        if (states == null || ga == null) return null;
        GaValueState st = states.get(ga);
        return (st != null && st.value() instanceof Number n) ? n.doubleValue() : null;
    }

    public Snapshot snapshot() {
        return state;
    }

    public void update(Object value, String lastSource, String channel) {
        this.state = new Snapshot(value, Instant.now(), lastSource, channel);
    }

    public void restore(Object value, Instant updatedAt, String lastSource, String channel) {
        this.state = new Snapshot(value, updatedAt, lastSource, channel);
    }

    public Object value() {
        return state.value();
    }

    public Instant updatedAt() {
        return state.updatedAt();
    }

    public String lastSource() {
        return state.lastSource();
    }

    public String channel() {
        return state.channel();
    }
}
