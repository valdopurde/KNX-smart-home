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

    @Test
    void coalescesStateSnapshotsEnforcesMaxClientsAndClosesStreamOnWriterThread() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        java.util.concurrent.atomic.AtomicReference<Thread> closeCallerThread = new java.util.concurrent.atomic.AtomicReference<>();

        try (SseHub hub = new SseHub(2, 2)) {
            SseHub.Client slow = hub.tryRegister(new OutputStream() {
                private int writes = 0;

                @Override
                public void write(int b) {
                    delivered.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    delivered.write(b, off, len);
                    if (++writes == 1) {
                        slowWriteEntered.countDown();
                        try {
                            releaseSlowWrite.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            throw new IOException("interrupted", ie);
                        }
                    }
                }

                @Override
                public void close() {
                    closeCallerThread.set(Thread.currentThread());
                }
            }, "state", "{\"v\":0}");
            assertNotNull(slow);
            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));

            // Broadcast 10 state snapshots while writer is blocked:
            // coalescing slot must retain only the latest state without evicting slow client
            for (int v = 1; v <= 10; v++) {
                hub.broadcast("state", "{\"v\":" + v + "}");
            }
            assertTrue(slow.isOpen(), "Coalesced state snapshots must not overflow client queue");

            releaseSlowWrite.countDown();
            awaitCondition(() -> delivered.toString(StandardCharsets.UTF_8).contains("{\"v\":10}"), 2000);
            String outStr = delivered.toString(StandardCharsets.UTF_8);
            assertTrue(outStr.contains("{\"v\":0}"), "Initial state must be delivered first");
            assertTrue(outStr.contains("{\"v\":10}"), "Latest coalesced state must be delivered");
            assertFalse(outStr.contains("{\"v\":5}"), "Intermediate stale state should be coalesced away");

            // Max client limit (2): second client succeeds, third returns null
            SseHub.Client second = hub.tryRegister(new ByteArrayOutputStream(), "state", "{\"v\":10}");
            assertNotNull(second);
            assertNull(hub.tryRegister(new ByteArrayOutputStream(), "state", "{\"v\":10}"));

            // Unregistering must not invoke OutputStream.close() on the caller thread
            Thread caller = Thread.currentThread();
            hub.unregister(slow);
            awaitCondition(() -> closeCallerThread.get() != null, 2000);
            assertNotSame(caller, closeCallerThread.get(), "OutputStream.close() must run on sse-writer thread");

            hub.close();
            assertNull(hub.tryRegister(new ByteArrayOutputStream(), "state", "{\"v\":11}"),
                    "Closed SseHub must reject new registrations");
        } finally {
            releaseSlowWrite.countDown();
        }
    }

    @Test
    void preservesInitialSnapshotAndCoalescesRoomTempLogIndependentlyOfState() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();

        try (SseHub hub = new SseHub(4, 4)) {
            SseHub.Client client = hub.tryRegister(new OutputStream() {
                private int writes = 0;

                @Override
                public void write(int b) {
                    delivered.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    delivered.write(b, off, len);
                    if (++writes == 1) {
                        slowWriteEntered.countDown();
                        try {
                            releaseSlowWrite.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            throw new IOException("interrupted", ie);
                        }
                    }
                }
            }, "state", "{\"initial\":true}");
            assertNotNull(client);
            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));

            hub.broadcast("roomTempLog", "{\"rev\":1}");
            hub.broadcast("state", "{\"partial\":1}");
            hub.broadcast("roomTempLog", "{\"rev\":2}");
            hub.broadcast("state", "{\"partial\":2}");

            releaseSlowWrite.countDown();
            awaitCondition(() -> {
                String s = delivered.toString(StandardCharsets.UTF_8);
                return s.contains("{\"partial\":2}") && s.contains("{\"rev\":2}");
            }, 2000);

            String outStr = delivered.toString(StandardCharsets.UTF_8);
            assertTrue(outStr.startsWith("event: state\ndata: {\"initial\":true}\n\n"));
            assertTrue(outStr.contains("event: state\ndata: {\"partial\":2}\n\n"));
            assertTrue(outStr.contains("event: roomTempLog\ndata: {\"rev\":2}\n\n"));
            assertFalse(outStr.contains("{\"rev\":1}"));
            assertFalse(outStr.contains("{\"partial\":1}"));
        } finally {
            releaseSlowWrite.countDown();
        }
    }

    @Test
    void notifiesOnClientJoinAndLeave() {
        java.util.concurrent.atomic.AtomicInteger callbacks = new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<Integer> observedCounts = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (SseHub hub = new SseHub()) {
            hub.setOnClientsChanged(() -> {
                callbacks.incrementAndGet();
                observedCounts.add(hub.clientCount());
            });
            SseHub.Client c1 = hub.register(new ByteArrayOutputStream());
            SseHub.Client c2 = hub.register(new ByteArrayOutputStream());
            hub.unregister(c1);
            hub.unregister(c1); // idempotent: should not double-notify
            hub.unregister(c2);

            assertEquals(4, callbacks.get());
            assertEquals(java.util.List.of(1, 2, 1, 0), observedCounts);
        }
    }
}
