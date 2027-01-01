package ee.knx.web;

import ee.knx.json.Json;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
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

        SseHub hub = new SseHub(2, 2);
        try (hub) {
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
            }, new SseHub.InitialEvent("state", "{\"v\":0}"));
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
            SseHub.Client second = hub.tryRegister(
                    new ByteArrayOutputStream(), new SseHub.InitialEvent("state", "{\"v\":10}"));
            assertNotNull(second);
            assertNull(hub.tryRegister(
                    new ByteArrayOutputStream(), new SseHub.InitialEvent("state", "{\"v\":10}")));

            // Unregistering must not invoke OutputStream.close() on the caller thread
            Thread caller = Thread.currentThread();
            hub.unregister(slow);
            awaitCondition(() -> closeCallerThread.get() != null, 2000);
            assertNotSame(caller, closeCallerThread.get(), "OutputStream.close() must run on sse-writer thread");
        } finally {
            releaseSlowWrite.countDown();
        }
        assertNull(hub.tryRegister(
                        new ByteArrayOutputStream(), new SseHub.InitialEvent("state", "{\"v\":11}")),
                "Closed SseHub must reject new registrations");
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
            }, new SseHub.InitialEvent("state", "{\"initial\":true}"));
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
    void notifiesOnClientJoinAndLeaveAndUnregistersById() {
        java.util.List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (SseHub hub = new SseHub()) {
            hub.setOnClientsChanged((joined, count) -> events.add((joined ? "+" : "-") + count));
            SseHub.Client c1 = hub.tryRegister("tab-a", new ByteArrayOutputStream(), null);
            SseHub.Client c2 = hub.tryRegister("tab-b", new ByteArrayOutputStream(), null);
            assertTrue(hub.unregisterById("tab-a"));
            assertFalse(hub.unregisterById("tab-a")); // idempotent
            assertFalse(hub.unregisterById("unknown"));
            hub.unregister(c2);

            assertEquals(java.util.List.of("+1", "+2", "-1", "-0"), events);
            assertFalse(c1.isOpen());
            assertFalse(c2.isOpen());
        }
    }

    @Test
    void evictsHalfOpenStalledWriterOnHeartbeatTickWithoutWaitingForQueueOverflow() throws Exception {
        CountDownLatch stalledEntered = new CountDownLatch(1);
        CountDownLatch releaseStalled = new CountDownLatch(1);
        ByteArrayOutputStream healthyOut = new ByteArrayOutputStream();

        try (SseHub hub = new SseHub(8, 2, 50L)) {
            SseHub.Client healthy = hub.register(healthyOut);
            SseHub.Client stalled = hub.register(new OutputStream() {
                @Override
                public void write(int b) {}

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    stalledEntered.countDown();
                    try {
                        releaseStalled.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        throw new IOException("interrupted", ie);
                    }
                }
            });

            hub.broadcast("state", "{\"v\":1}");
            assertTrue(stalledEntered.await(2, TimeUnit.SECONDS));
            awaitCondition(() -> healthyOut.toString(StandardCharsets.UTF_8).contains("{\"v\":1}"), 2000);

            // Immediate heartbeat tick (before 50ms stall threshold) keeps stalled client open
            hub.runHeartbeatTick(System.nanoTime());
            assertTrue(stalled.isOpen());
            assertEquals(2, hub.clientCount());

            // Heartbeat tick past the 50ms stall threshold immediately evicts stalled client and frees its slot
            hub.runHeartbeatTick(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100));
            assertFalse(stalled.isOpen(), "Stalled writer must be evicted without waiting for queue overflow");
            assertEquals(1, hub.clientCount(), "Evicting stalled client must immediately free its slot");
            assertTrue(healthy.isOpen(), "Healthy sibling client must stay connected");
        } finally {
            releaseStalled.countDown();
        }
    }

    @Test
    void reservationEliminatesCapacityToctouRaceAndReleasesOnFailure() {
        try (SseHub hub = new SseHub(4, 1, 60_000L)) {
            SseHub.Reservation r1 = hub.tryReserve();
            assertNotNull(r1);
            assertFalse(hub.canAcceptClient(), "Reserved slot must count against maxClients");
            assertNull(hub.tryReserve(), "Second concurrent reservation must be rejected");
            assertNull(hub.tryRegister(
                            new ByteArrayOutputStream(), new SseHub.InitialEvent("state", "{}")),
                    "Direct tryRegister must also respect reserved slots");

            // Closing an unactivated reservation (e.g., error before headers) releases the slot
            r1.close();
            assertTrue(hub.canAcceptClient());

            // Activating a reservation consumes it atomically; subsequent close() in try-with-resources is a no-op
            SseHub.Client client;
            try (SseHub.Reservation r2 = hub.tryReserve()) {
                assertNotNull(r2);
                client = r2.activate("tab-1", new ByteArrayOutputStream(),
                        new SseHub.InitialEvent("state", "{\"ok\":true}"));
                assertNotNull(client);
            }
            assertEquals(1, hub.clientCount());
            assertFalse(hub.canAcceptClient());
            assertNull(hub.tryReserve());

            hub.unregister(client);
            assertTrue(hub.canAcceptClient());
        }
    }

    @Test
    void skipsHeartbeatPingWhenClientWasRecentlyActiveAndPingsOnceQuiet() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (SseHub hub = new SseHub()) {
            SseHub.Client client = hub.register(out);

            long t0 = System.nanoTime();
            hub.broadcast("state", "{\"v\":1}");
            awaitCondition(() -> out.toString(StandardCharsets.UTF_8).contains("{\"v\":1}"), 2000);
            int sizeAfterState = out.size();

            // Tick shortly after a state broadcast must NOT emit a redundant ping
            hub.runHeartbeatTick(t0 + TimeUnit.SECONDS.toNanos(10));
            Thread.sleep(40);
            assertEquals(sizeAfterState, out.size(), "Recently active client must not receive a redundant ping");

            // Once quiet for >= HEARTBEAT_QUIET_WINDOW_NS (45s), tick emits a single ping
            long pingTick1 = t0 + SseHub.HEARTBEAT_QUIET_WINDOW_NS + TimeUnit.SECONDS.toNanos(1);
            hub.runHeartbeatTick(pingTick1);
            awaitCondition(() -> out.toString(StandardCharsets.UTF_8).contains("event: ping\ndata: {}\n\n"), 2000);
            int sizeAfterPing1 = out.size();

            // Another tick 15s after that ping must NOT send a duplicate ping
            hub.runHeartbeatTick(pingTick1 + TimeUnit.SECONDS.toNanos(15));
            Thread.sleep(40);
            assertEquals(sizeAfterPing1, out.size(), "Client that just received a ping must not be pinged again");

            // Next 60s tick after pingTick1 emits a second ping
            hub.runHeartbeatTick(pingTick1 + TimeUnit.SECONDS.toNanos(SseHub.HEARTBEAT_INTERVAL_SECONDS));
            awaitCondition(() -> out.size() > sizeAfterPing1, 2000);
            String all = out.toString(StandardCharsets.UTF_8);
            int firstIdx = all.indexOf("event: ping\n");
            int secondIdx = all.indexOf("event: ping\n", firstIdx + 1);
            assertTrue(secondIdx > firstIdx, "Second quiet 60s cycle must emit a second ping");

            hub.unregister(client);
        }
    }

    @Test
    void coalescesPerSectionStatePatchSlotsIndependentlyWithoutQueueOverflow() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();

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
            }, new SseHub.InitialEvent("state", "{\"initial\":true}"));
            assertNotNull(slow);
            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));

            // Flood multiple distinct section slots while writer is blocked on initial snapshot
            for (int i = 1; i <= 20; i++) {
                hub.broadcastCoalesced(SseHub.CoalescedSlot.ROOMS, "statePatch", "{\"rooms\":[" + i + "]}");
            }
            hub.broadcastCoalesced(SseHub.CoalescedSlot.TIMERS, "statePatch", "{\"timers\":[1]}");
            hub.broadcastCoalesced(SseHub.CoalescedSlot.TIMERS, "statePatch", "{\"timers\":[2]}");
            hub.broadcastCoalesced(SseHub.CoalescedSlot.SERVER, "statePatch", "{\"server\":{\"c\":1}}");
            hub.broadcastCoalesced(SseHub.CoalescedSlot.SERVER, "statePatch", "{\"server\":{\"c\":3}}");
            hub.broadcastCoalesced(SseHub.CoalescedSlot.CONN_CO2, "statePatch", "{\"connections\":{\"co2\":500}}");
            hub.broadcastCoalesced(SseHub.CoalescedSlot.CONN_CO2, "statePatch", "{\"connections\":{\"co2\":750}}");

            assertTrue(slow.isOpen(), "Coalesced multi-section updates must never overflow client queue");

            releaseSlowWrite.countDown();
            awaitCondition(() -> {
                String s = delivered.toString(StandardCharsets.UTF_8);
                return s.contains("\"rooms\":[20]") && s.contains("\"timers\":[2]")
                        && s.contains("\"c\":3") && s.contains("\"co2\":750");
            }, 2000);

            String outStr = delivered.toString(StandardCharsets.UTF_8);
            assertTrue(outStr.startsWith("event: state\ndata: {\"initial\":true}\n\n"));
            assertTrue(outStr.contains("event: statePatch\ndata: {\"rooms\":[20]}\n\n"));
            assertTrue(outStr.contains("event: statePatch\ndata: {\"timers\":[2]}\n\n"));
            assertTrue(outStr.contains("event: statePatch\ndata: {\"server\":{\"c\":3}}\n\n"));
            assertTrue(outStr.contains("event: statePatch\ndata: {\"connections\":{\"co2\":750}}\n\n"));
            assertFalse(outStr.contains("\"rooms\":[10]"), "Superseded rooms patch must be coalesced");
            assertFalse(outStr.contains("\"timers\":[1]"), "Superseded timers patch must be coalesced");
            assertFalse(outStr.contains("\"c\":1"), "Superseded server patch must be coalesced");
            assertFalse(outStr.contains("\"co2\":500"), "Superseded co2 patch must be coalesced");
        } finally {
            releaseSlowWrite.countDown();
        }
    }

    @Test
    void combinesMultiSectionStatePatchBatchIntoSingleEventAndMergesForSlowClients() throws Exception {
        CountDownLatch slowWriteEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowWrite = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        ByteArrayOutputStream healthyOut = new ByteArrayOutputStream();

        try (SseHub hub = new SseHub(2, 4)) {
            SseHub.Client healthy = hub.register(healthyOut);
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
            }, new SseHub.InitialEvent("state", "{\"initial\":true}"));
            assertNotNull(slow);
            assertTrue(slowWriteEntered.await(2, TimeUnit.SECONDS));

            // First batch: rooms + vallox + co2
            hub.broadcastStatePatch(new SseHub.StatePatchBatch(
                    "2026-12-26T12:00:00Z",
                    "[{\"id\":\"elutuba\",\"airTemp\":21.1}]",
                    null,
                    null,
                    "{\"vallox\":{\"connected\":true},\"shelly\":{\"connected\":true}}",
                    "{\"co2\":{\"co2Ppm\":520}}",
                    null,
                    null
            ));
            awaitCondition(() -> healthyOut.toString(StandardCharsets.UTF_8).contains("\"co2Ppm\":520"), 2000);

            String healthyFirst = healthyOut.toString(StandardCharsets.UTF_8);
            int firstEventCount = healthyFirst.split("event: statePatch\\n", -1).length - 1;
            assertEquals(1, firstEventCount, "Multi-section batch must emit exactly one statePatch event");
            String firstJson = healthyFirst.substring(healthyFirst.indexOf("data: ") + 6).trim();
            Map<String, Object> parsedFirst = Json.parseObject(firstJson);
            assertTrue(parsedFirst.containsKey("rooms"));
            Map<String, Object> connFirst = Json.asObject(parsedFirst.get("connections"));
            assertTrue(connFirst.containsKey("vallox"));
            assertTrue(connFirst.containsKey("shelly"));
            assertTrue(connFirst.containsKey("co2"));
            assertFalse(parsedFirst.containsKey("server"));

            // Second batch while slow client is still blocked: supersedes rooms & co2, adds server & timers
            hub.broadcastStatePatch(new SseHub.StatePatchBatch(
                    "2026-12-26T12:01:00Z",
                    "[{\"id\":\"elutuba\",\"airTemp\":22.5}]",
                    null,
                    null,
                    null,
                    "{\"co2\":{\"co2Ppm\":690}}",
                    "{\"clients\":2}",
                    "{\"timers\":[{\"id\":1}],\"valloxTempTimers\":[],\"timerTargets\":[]}"
            ));
            assertTrue(slow.isOpen());

            releaseSlowWrite.countDown();
            awaitCondition(() -> delivered.toString(StandardCharsets.UTF_8).contains("\"clients\":2"), 2000);

            String slowStr = delivered.toString(StandardCharsets.UTF_8);
            int slowPatchCount = slowStr.split("event: statePatch\\n", -1).length - 1;
            assertEquals(1, slowPatchCount, "Merged batches for slow client must emit a single statePatch event");
            String slowPatchJson = slowStr.substring(slowStr.indexOf("event: statePatch\ndata: ") + 24).trim();
            Map<String, Object> parsedSlow = Json.parseObject(slowPatchJson);
            assertEquals("2026-12-26T12:01:00Z", parsedSlow.get("timestamp"));
            assertTrue(slowPatchJson.contains("\"airTemp\":22.5"), "Newer rooms section must win");
            assertFalse(slowPatchJson.contains("\"airTemp\":21.1"), "Superseded rooms section must be replaced");
            Map<String, Object> connSlow = Json.asObject(parsedSlow.get("connections"));
            assertTrue(connSlow.containsKey("vallox"), "Unchanged vallox section from earlier batch must be preserved");
            assertEquals(690, Json.asInt(Json.asObject(connSlow.get("co2")).get("co2Ppm")));
            assertEquals(2, Json.asInt(Json.asObject(parsedSlow.get("server")).get("clients")));
            assertTrue(parsedSlow.containsKey("timers"));

            hub.unregister(healthy);
        } finally {
            releaseSlowWrite.countDown();
        }
    }
}
