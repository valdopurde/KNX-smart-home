package ee.knx.util;

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;

/**
 * Contract for periodic/telemetry persistence stores written exclusively by {@code PeriodicDiskFlusher}.
 * Implementations accumulate updates in memory and produce serialized write operations on
 * {@link #prepareWrite()} or {@link #prepareWrite(long, boolean)}; {@code PeriodicDiskFlusher}
 * owns the I/O lock and performs all disk writes and expired-file deletions.
 */
public interface FlushableStore {

    enum WriteMode {
        ATOMIC_REPLACE,
        APPEND
    }

    record FileOperation(Path file, String content, WriteMode mode) {}

    record PreparedWrite(List<FileOperation> writes, List<Path> filesToDelete, long token) {
        public PreparedWrite(Path file, String json, long token) {
            this(List.of(new FileOperation(file, json, WriteMode.ATOMIC_REPLACE)), List.of(), token);
        }
    }

    boolean isDirty();

    /**
     * Produces the write operations and revision token to persist to disk, or {@code null}
     * if nothing needs to be written (disabled, clean, or unchanged).
     * Always invoked while {@code PeriodicDiskFlusher} holds its I/O lock.
     */
    @Nullable PreparedWrite prepareWrite();

    /**
     * Context-aware variant invoked by {@code PeriodicDiskFlusher}:
     * {@code periodicBoundary} is {@code true} during a 10-minute boundary rollover (where
     * {@code boundaryEpochSec} is the newly entered 10-minute bucket), and {@code false}
     * during explicit or shutdown flushes (which persist all dirty state including any active
     * in-progress bucket).
     */
    default @Nullable PreparedWrite prepareWrite(long boundaryEpochSec, boolean periodicBoundary) {
        return prepareWrite();
    }

    /**
     * Called immediately after {@code PeriodicDiskFlusher} finishes persisting the prepared payload.
     * Clears the dirty flag only if no newer mutation occurred since {@code token}.
     */
    void markFlushed(long token);

    /**
     * Optional hook invoked by {@code PeriodicDiskFlusher} right after a {@link WriteMode#APPEND}
     * operation succeeds and fsyncs, so multi-file stores do not re-append already persisted lines
     * if a subsequent operation in the same flush fails.
     */
    default void markAppendSucceeded(Path file, long token) {}

    /**
     * Optional hook invoked by {@code PeriodicDiskFlusher} when a {@link WriteMode#APPEND}
     * operation fails with an {@link java.io.IOException}, so append-only NDJSON stores can
     * prepend a leading newline on the next retry in case the failed write left a torn line.
     */
    default void markAppendFailed(Path file) {}
}
