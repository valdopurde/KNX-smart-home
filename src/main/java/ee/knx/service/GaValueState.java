package ee.knx.service;

import java.time.Instant;

/**
 * Mutable live value cache entry for a single KNX group address.
 */
public final class GaValueState {
    volatile Object value;
    volatile Instant updatedAt;
    volatile String lastSource;
    volatile String channel;

    public void update(Object value, String lastSource, String channel) {
        this.value = value;
        this.updatedAt = Instant.now();
        this.lastSource = lastSource;
        this.channel = channel;
    }

    public void restore(Object value, Instant updatedAt, String lastSource, String channel) {
        this.value = value;
        this.updatedAt = updatedAt;
        this.lastSource = lastSource;
        this.channel = channel;
    }

    public Object value() {
        return value;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public String lastSource() {
        return lastSource;
    }

    public String channel() {
        return channel;
    }
}
