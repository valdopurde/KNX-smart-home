package ee.knx.service;

import ee.knx.util.AtomicJsonFile;
import ee.knx.util.FlushableStore;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Central 10-minute disk writer for all registered {@link FlushableStore} instances.
 * Owns the single {@link ReentrantLock} serializing all periodic and shutdown disk writes,
 * running asynchronous 10-minute flushes on its own dedicated uninterruptible worker so slow
 * network side effects or shutdown interrupts never tear active {@code FileChannel} writes.
 */
public final class PeriodicDiskFlusher implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(PeriodicDiskFlusher.class.getName());

    public static final long FLUSH_INTERVAL_SECONDS = 600L; // 10 minutes

    private record Entry(String name, FlushableStore store) {}

    private final @Nullable ExecutorService flushExecutor;
    private final ReentrantLock ioLock = new ReentrantLock();
    private final List<Entry> stores = new CopyOnWriteArrayList<>();
    private final AtomicBoolean flushPending = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile long lastFlushBucket = Long.MIN_VALUE;

    /**
     * Creates a synchronous-only flusher (useful in unit tests without a background executor).
     */
    public PeriodicDiskFlusher() {
        this(false);
    }

    PeriodicDiskFlusher(boolean asyncEnabled) {
        if (asyncEnabled) {
            ThreadPoolExecutor exec = new ThreadPoolExecutor(
                    1, 1, 60L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2),
                    r -> {
                        Thread t = new Thread(r, "knx-disk-flusher");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.DiscardPolicy()
            );
            exec.allowCoreThreadTimeOut(true);
            this.flushExecutor = exec;
        } else {
            this.flushExecutor = null;
        }
    }

    public static long alignToFlushBucket(long epochSeconds) {
        return Math.floorDiv(epochSeconds, FLUSH_INTERVAL_SECONDS) * FLUSH_INTERVAL_SECONDS;
    }

    public void register(String name, FlushableStore store) {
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
            if (asyncFlush && flushExecutor != null && !closed.get()) {
                if (flushPending.compareAndSet(false, true)) {
                    try {
                        flushExecutor.execute(() -> {
                            flushPending.set(false);
                            flushAllDirty(lastFlushBucket, true);
                        });
                    } catch (RuntimeException ex) {
                        flushPending.set(false);
                        if (!closed.get()) {
                            LOG.log(Level.WARNING, "Could not schedule async disk flush: " + ex.getMessage());
                        }
                    }
                }
            } else {
                flushAllDirty(bucket, true);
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
        flushAllDirty(Long.MIN_VALUE, false);
    }

    private void flushAllDirty(long boundaryEpochSec, boolean periodicBoundary) {
        ioLock.lock();
        try {
            for (Entry entry : stores) {
                flushStoreLocked(entry.name(), entry.store(), boundaryEpochSec, periodicBoundary);
            }
        } finally {
            ioLock.unlock();
        }
    }

    public void flushStore(String name, FlushableStore store) {
        ioLock.lock();
        try {
            flushStoreLocked(name, store, Long.MIN_VALUE, false);
        } finally {
            ioLock.unlock();
        }
    }

    @Override
    public void close() {
        closed.set(true);
        if (flushExecutor != null) {
            // Orderly shutdown without interrupting active FileChannel writes/fsyncs
            flushExecutor.shutdown();
        }
        // Acquires ioLock so shutdown waits for any in-flight 10-minute flush to finish,
        // then flushes any remaining dirty state synchronously (including active buckets).
        flushAllDirty();
        if (flushExecutor != null) {
            try {
                flushExecutor.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void flushStoreLocked(
            String name,
            FlushableStore store,
            long boundaryEpochSec,
            boolean periodicBoundary
    ) {
        try {
            if (!store.isDirty()) {
                return;
            }
            FlushableStore.PreparedWrite prepared = store.prepareWrite(boundaryEpochSec, periodicBoundary);
            if (prepared == null) {
                return;
            }
            for (FlushableStore.FileOperation op : prepared.writes()) {
                if (op.mode() == FlushableStore.WriteMode.APPEND) {
                    try {
                        AtomicJsonFile.append(op.file(), op.content());
                    } catch (IOException ex) {
                        store.markAppendFailed(op.file());
                        throw ex;
                    }
                    store.markAppendSucceeded(op.file(), prepared.token());
                } else {
                    AtomicJsonFile.write(op.file(), op.content());
                }
            }
            for (Path expired : prepared.filesToDelete()) {
                try {
                    if (Files.deleteIfExists(expired)) {
                        LOG.info("Deleted expired " + name + " file " + expired.getFileName());
                    }
                } catch (IOException deleteEx) {
                    LOG.log(Level.WARNING, "Could not delete expired " + name + " file " + expired
                            + ": " + deleteEx.getMessage());
                }
            }
            store.markFlushed(prepared.token());
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Could not persist store " + name + ": " + ex.getMessage());
        } catch (Throwable ex) {
            LOG.log(Level.WARNING, "Error flushing store " + name + ": " + ex.getMessage(), ex);
        }
    }
}
