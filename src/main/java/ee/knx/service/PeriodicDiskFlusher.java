package ee.knx.service;

import ee.knx.util.FlushableStore;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Central 10-minute disk flusher for all registered {@link FlushableStore} instances.
 * Flushes only stores that report {@link FlushableStore#isDirty()} on each 10-minute UTC
 * wall-clock boundary ({@code :00, :10, :20, :30, :40, :50}) and synchronously on {@link #close()}.
 */
public final class PeriodicDiskFlusher implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(PeriodicDiskFlusher.class.getName());

    public static final long FLUSH_INTERVAL_SECONDS = 600L; // 10 minutes

    private record Entry(String name, FlushableStore store) {}

    private final SideEffectExecutor sideEffects;
    private final List<Entry> stores = new CopyOnWriteArrayList<>();
    private final AtomicBoolean flushPending = new AtomicBoolean(false);
    private volatile long lastFlushBucket = Long.MIN_VALUE;

    PeriodicDiskFlusher(SideEffectExecutor sideEffects) {
        this.sideEffects = Objects.requireNonNull(sideEffects, "sideEffects must not be null");
    }

    public static long alignToFlushBucket(long epochSeconds) {
        return Math.floorDiv(epochSeconds, FLUSH_INTERVAL_SECONDS) * FLUSH_INTERVAL_SECONDS;
    }

    public void register(String name, FlushableStore store) {
        Objects.requireNonNull(name, "name must not be null");
        Objects.requireNonNull(store, "store must not be null");
        stores.add(new Entry(name, store));
    }

    /**
     * Checks whether {@code now} crossed into a new 10-minute flush bucket; if so, flushes
     * every registered store that is currently dirty.
     *
     * @return {@code true} if the 10-minute bucket rolled over on this tick
     */
    public boolean onTick(Instant now, boolean asyncFlush) {
        long bucket = alignToFlushBucket(now.getEpochSecond());
        long prevBucket = lastFlushBucket;
        if (prevBucket == Long.MIN_VALUE) {
            lastFlushBucket = bucket;
            return false;
        }
        if (bucket == prevBucket) {
            return false;
        }
        lastFlushBucket = bucket;
        if (hasAnyDirty()) {
            if (asyncFlush) {
                sideEffects.submitCoalesced("10-minute disk flush", this::flushAllDirty, flushPending);
            } else {
                flushAllDirty();
            }
        }
        return true;
    }

    public boolean hasAnyDirty() {
        for (Entry entry : stores) {
            if (entry.store().isDirty()) {
                return true;
            }
        }
        return false;
    }

    public void flushAllDirty() {
        for (Entry entry : stores) {
            try {
                if (entry.store().isDirty()) {
                    entry.store().flushIfDirty();
                }
            } catch (Throwable ex) {
                LOG.log(Level.WARNING, "Error flushing store " + entry.name() + ": " + ex.getMessage(), ex);
            }
        }
    }

    @Override
    public void close() {
        flushAllDirty();
    }
}
