package ee.knx.web;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SseHubTest {

    private static void awaitCondition(java.util.function.BooleanSupplier cond, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(5);
        }
        assertTrue(cond.getAsBoolean(), "Condition not met within " + timeoutMs + "ms");
    }

    @Test
    void broadcastsFormattedEventsStrippingNewlinesAndEvictsBrokenClients() throws Exception {
        try (SseHub hub = new SseHub()) {
            ByteArrayOutputStream healthyOut = new ByteArrayOutputStream();
            SseHub.Client healthy = hub.register(healthyOut);

            AtomicBoolean closedBroken = new AtomicBoolean(false);
            SseHub.Client broken = hub.register(new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    throw new IOException("pipe broken");
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    throw new IOException("pipe broken");
                }

                @Override
                public void close() {
                    closedBroken.set(true);
                }
            });

            assertTrue(hub.hasClients());
            hub.broadcast("state", "{\"ok\":true}\n");

            awaitCondition(() -> !broken.isOpen() && closedBroken.get() && healthyOut.size() > 0, 2000);

            String delivered = healthyOut.toString(StandardCharsets.UTF_8);
            assertEquals("event: state\ndata: {\"ok\":true}\n\n", delivered);
            assertTrue(healthy.isOpen());
            assertFalse(broken.isOpen());
            assertTrue(closedBroken.get());

            hub.unregister(healthy);
            assertFalse(healthy.isOpen());
            assertFalse(hub.hasClients());
        }
    }

    @Test
    void slowBlockingClientDoesNotBlockBroadcastOrHealthyClients() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        try (SseHub hub = new SseHub(2)) {
            ByteArrayOutputStream healthyOut = new ByteArrayOutputStream();
            SseHub.Client healthy = hub.register(healthyOut);

            SseHub.Client slow = hub.register(new OutputStream() {
                @Override
                public void write(int b) {}

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    slowWriteEntered.countDown();
                    try {
                        releaseSlowWrite.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        throw new IOException("interrupted", ie);
                    }
                }
            });

            // Trigger first write so slow client blocks inside OutputStream.write
            hub.broadcast("tick", "{\"n\":0}");
            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));
            awaitCondition(() -> healthyOut.toString(StandardCharsets.UTF_8).contains("{\"n\":0}"), 2000);

            // Send 4 more events (exceeding slow client's queue capacity of 2);
            // each broadcast must return immediately and healthy client receives all of them
            for (int i = 1; i <= 4; i++) {
                final int idx = i;
                long startNs = System.nanoTime();
                hub.broadcast("tick", "{\"n\":" + idx + "}");
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
                assertTrue(elapsedMs < 500, "broadcast blocked for " + elapsedMs + "ms on slow client");
                awaitCondition(() -> healthyOut.toString(StandardCharsets.UTF_8).contains("{\"n\":" + idx + "}"), 2000);
            }
            assertFalse(slow.isOpen(), "Slow client exceeding queue capacity must be evicted");

            String delivered = healthyOut.toString(StandardCharsets.UTF_8);
            for (int i = 0; i <= 4; i++) {
                assertTrue(delivered.contains("data: {\"n\":" + i + "}\n\n"), "Missing event " + i);
            }
            assertTrue(healthy.isOpen());
        } finally {
            releaseSlowWrite.countDown();
        }
    }
}
