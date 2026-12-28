package ee.knx.service;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bounded single-threaded executor for asynchronous side effects (safety checks, Vallox/bus
 * sync, and SSE notifications). Disk flushes run on {@link PeriodicDiskFlusher}'s own dedicated
 * uninterruptible worker. Supports coalesced single-flight tasks via {@link AtomicBoolean} flags
 * and evicts expendable unflagged tasks before dropping flagged tasks when saturated.
 */
final class SideEffectExecutor implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(SideEffectExecutor.class.getName());

    private final ExecutorService executor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "knx-side-effects");
                t.setDaemon(true);
                return t;
            },
            SideEffectExecutor::handleRejectedSideEffect
    );

    boolean submit(String name, Runnable task) {
        return submit(name, task, null);
    }

    boolean submitCoalesced(String name, Runnable task, AtomicBoolean pendingFlag) {
        if (!pendingFlag.compareAndSet(false, true)) {
            return false;
        }
        return submit(name, task, pendingFlag);
    }

    private boolean submit(String name, Runnable task, @Nullable AtomicBoolean pendingFlag) {
        SideEffectTask wrapped = new SideEffectTask(name, task, pendingFlag);
        if (executor.isShutdown()) {
            wrapped.onDropped();
            return false;
        }
        try {
            executor.execute(wrapped);
            return true;
        } catch (RuntimeException ex) {
            wrapped.onDropped();
            if (!executor.isShutdown()) {
                LOG.log(Level.WARNING, "Rejected async side effect (" + name + "): " + ex.getMessage());
            }
            return false;
        }
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    static final class SideEffectTask implements Runnable {
        private final String name;
        private final Runnable delegate;
        private final @Nullable AtomicBoolean pendingFlag;

        SideEffectTask(String name, Runnable delegate, @Nullable AtomicBoolean pendingFlag) {
            this.name = name;
            this.delegate = delegate;
            this.pendingFlag = pendingFlag;
        }

        boolean hasPendingFlag() {
            return pendingFlag != null;
        }

        @Override
        public void run() {
            if (pendingFlag != null) {
                pendingFlag.set(false);
            }
            try {
                delegate.run();
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Async side effect (" + name + ") failed: " + ex.getMessage());
            }
        }

        void onDropped() {
            if (pendingFlag != null) {
                pendingFlag.set(false);
            }
        }
    }

    static void handleRejectedSideEffect(Runnable rejectedTask, ThreadPoolExecutor executor) {
        if (executor.isShutdown()) {
            dropSideEffect(rejectedTask);
            return;
        }
        BlockingQueue<Runnable> queue = executor.getQueue();
        Runnable evicted = evictExpendableSideEffect(queue);
        if (evicted != null) {
            dropSideEffect(evicted);
            if (queue.offer(rejectedTask)) {
                return;
            }
        }
        dropSideEffect(rejectedTask);
        LOG.log(Level.WARNING, "Dropped async side effect because queue is full");
    }

    private static @Nullable Runnable evictExpendableSideEffect(BlockingQueue<Runnable> queue) {
        for (Runnable r : queue) {
            if (r instanceof SideEffectTask st && !st.hasPendingFlag() && queue.remove(r)) {
                return r;
            }
        }
        return queue.poll();
    }

    private static void dropSideEffect(Runnable task) {
        if (task instanceof SideEffectTask st) {
            st.onDropped();
        }
    }
}
