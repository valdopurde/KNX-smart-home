package ee.knx.util;

import java.nio.file.Path;

/**
 * Contract for periodic/telemetry persistence stores written exclusively by {@code PeriodicDiskFlusher}.
 * Implementations accumulate updates in memory and produce a serialized snapshot on {@link #prepareWrite()};
 * {@code PeriodicDiskFlusher} owns the I/O lock and performs the atomic disk write.
 */
public interface FlushableStore {

    record PreparedWrite(Path file, String json, long token) {}

    boolean isDirty();

    /**
     * Produces the target path, JSON payload, and revision token to write to disk, or {@code null}
     * if nothing needs to be written (disabled, clean, or unchanged).
     * Always invoked while {@code PeriodicDiskFlusher} holds its I/O lock.
     */
    PreparedWrite prepareWrite();

    /**
     * Called immediately after {@code PeriodicDiskFlusher} atomically writes the prepared payload.
     * Clears the dirty flag only if no newer mutation occurred since {@code token}.
     */
    void markFlushed(long token);
}
