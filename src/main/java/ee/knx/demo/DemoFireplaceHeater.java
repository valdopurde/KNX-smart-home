package ee.knx.demo;

import ee.knx.vallox.DemoValloxClient;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Simulates the delayed Vallox post-heater turn-on after entering Fireplace mode in {@code --demo} mode.
 */
public final class DemoFireplaceHeater {

    public static final long DEFAULT_DELAY_SECONDS = 10L;

    private final Object lock = new Object();
    private @Nullable ScheduledFuture<?> pendingFuture;
    private long generation = 0L;
    private volatile long delayMs = TimeUnit.SECONDS.toMillis(DEFAULT_DELAY_SECONDS);

    public void setDelayMs(long delayMs) {
        this.delayMs = Math.max(0L, delayMs);
    }

    public void attach(DemoValloxClient demoVallox, ScheduledExecutorService scheduler, @Nullable Runnable onActivated) {
        demoVallox.setOnFireplaceActiveChanged(active -> onActiveChanged(demoVallox, active, scheduler, onActivated));
    }

    public void detach(@Nullable DemoValloxClient demoVallox) {
        if (demoVallox != null) {
            demoVallox.setOnFireplaceActiveChanged(null);
        }
        cancel();
    }

    public void cancel() {
        synchronized (lock) {
            generation++;
            if (pendingFuture != null) {
                pendingFuture.cancel(false);
                pendingFuture = null;
            }
        }
    }

    private void onActiveChanged(
            DemoValloxClient demoVallox,
            boolean active,
            ScheduledExecutorService scheduler,
            @Nullable Runnable onActivated
    ) {
        synchronized (lock) {
            generation++;
            if (pendingFuture != null) {
                pendingFuture.cancel(false);
                pendingFuture = null;
            }
            if (!active || scheduler.isShutdown()) {
                return;
            }
            long expectedGen = generation;
            long currentDelayMs = this.delayMs;
            pendingFuture = scheduler.schedule(() -> {
                boolean activated;
                synchronized (lock) {
                    if (generation != expectedGen) {
                        return;
                    }
                    pendingFuture = null;
                    activated = demoVallox.activateFireplaceDemoHeater();
                }
                if (activated && onActivated != null) {
                    onActivated.run();
                }
            }, currentDelayMs, TimeUnit.MILLISECONDS);
        }
    }
}
