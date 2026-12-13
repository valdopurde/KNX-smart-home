package ee.knx.util;

/**
 * Contract for periodic/telemetry persistence stores managed by the central 10-minute
 * {@code PeriodicDiskFlusher}. Implementations accumulate updates in memory and only
 * write to disk when {@link #flushIfDirty()} is invoked on bucket rollover or shutdown.
 */
public interface FlushableStore extends AutoCloseable {

    boolean isDirty();

    void flushIfDirty();

    @Override
    default void close() {
        flushIfDirty();
    }
}
