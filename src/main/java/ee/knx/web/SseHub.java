package ee.knx.web;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * Lightweight non-blocking Server-Sent Events (SSE) broadcaster.
 * Each connected client drains a bounded outbound queue plus a single coalescing slot
 * for full {@code state} snapshots on its own virtual writer thread so slow or stalled
 * clients never block KNX/BAOS/logger broadcasters or exhaust heap on Raspberry Pi 3 B.
 */
public final class SseHub implements AutoCloseable {

    static final int DEFAULT_CLIENT_QUEUE_CAPACITY = 8;
    public static final int DEFAULT_MAX_CLIENTS = 24;
    public static final long HEARTBEAT_INTERVAL_SECONDS = 60L;
    static final long HEARTBEAT_QUIET_WINDOW_NS = TimeUnit.SECONDS.toNanos(45L);
    static final long DEFAULT_MAX_WRITE_STALL_MS = 60_000L;
    private static final byte[] PING_PAYLOAD = "event: ping\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CLOSE_SENTINEL = new byte[0];
    private static final byte[] COALESCED_SIGNAL = new byte[0];

    /**
     * Independent per-section coalescing slots so slow clients drop superseded updates within
     * each section without losing updates from other sections or overflowing their FIFO queue.
     */
    public enum CoalescedSlot {
        STATE,
        ROOMS,
        APARTMENT,
        CONN_KNX,
        CONN_VALLOX,
        CONN_CO2,
        SERVER,
        TIMERS,
        TEMP_LOG;

        static final int COUNT = values().length;
    }

    @FunctionalInterface
    public interface ClientCountListener {
        void onChange(boolean joined, int activeClients);
    }

    public record InitialEvent(String event, String jsonData) {}

    /**
     * Section-level state patch payload carrying only the sections that changed since the previous
     * broadcast. Multiple batches queued for a slow client merge per section so the client receives
     * a single combined {@code statePatch} frame without losing any changed section.
     */
    public record StatePatchBatch(
            String timestamp,
            @Nullable String roomsJson,
            @Nullable String apartmentJson,
            @Nullable String connKnxJson,
            @Nullable String connValloxJson,
            @Nullable String connCo2Json,
            @Nullable String serverJson,
            @Nullable String timersBundleJson
    ) {
        public boolean isEmpty() {
            return roomsJson == null && apartmentJson == null
                    && connKnxJson == null && connValloxJson == null && connCo2Json == null
                    && serverJson == null && timersBundleJson == null;
        }

        StatePatchBatch mergeWith(StatePatchBatch newer) {
            return new StatePatchBatch(
                    newer.timestamp,
                    newer.roomsJson != null ? newer.roomsJson : this.roomsJson,
                    newer.apartmentJson != null ? newer.apartmentJson : this.apartmentJson,
                    newer.connKnxJson != null ? newer.connKnxJson : this.connKnxJson,
                    newer.connValloxJson != null ? newer.connValloxJson : this.connValloxJson,
                    newer.connCo2Json != null ? newer.connCo2Json : this.connCo2Json,
                    newer.serverJson != null ? newer.serverJson : this.serverJson,
                    newer.timersBundleJson != null ? newer.timersBundleJson : this.timersBundleJson
            );
        }

        String toJson() {
            StringBuilder sb = new StringBuilder(256);
            sb.append("{\"timestamp\":\"").append(timestamp).append('"');
            if (roomsJson != null) {
                sb.append(",\"rooms\":").append(roomsJson);
            }
            if (apartmentJson != null) {
                sb.append(",\"apartment\":").append(apartmentJson);
            }
            boolean hasConn = connKnxJson != null || connValloxJson != null || connCo2Json != null;
            if (hasConn) {
                sb.append(",\"connections\":{");
                boolean firstConn = true;
                firstConn = appendObjectEntries(sb, connKnxJson, firstConn);
                firstConn = appendObjectEntries(sb, connValloxJson, firstConn);
                appendObjectEntries(sb, connCo2Json, firstConn);
                sb.append('}');
            }
            if (serverJson != null) {
                sb.append(",\"server\":").append(serverJson);
            }
            if (timersBundleJson != null) {
                appendObjectEntries(sb, timersBundleJson, false);
            }
            sb.append('}');
            return sb.toString();
        }

        private static boolean appendObjectEntries(StringBuilder sb, @Nullable String objJson, boolean isFirst) {
            if (objJson == null || objJson.length() <= 2
                    || objJson.charAt(0) != '{' || objJson.charAt(objJson.length() - 1) != '}') {
                return isFirst;
            }
            if (!isFirst) {
                sb.append(',');
            }
            sb.append(objJson, 1, objJson.length() - 1);
            return false;
        }
    }

    public static final class Client {
        private final @Nullable String clientId;
        private final OutputStream out;
        private final ArrayBlockingQueue<byte[]> queue;
        private final AtomicReferenceArray<byte @Nullable []> coalescedSlots =
                new AtomicReferenceArray<>(CoalescedSlot.COUNT);
        private final Object patchLock = new Object();
        private @Nullable StatePatchBatch pendingPatch;
        private byte @Nullable [] pendingPatchPayload;
        private final AtomicBoolean coalescedScheduled = new AtomicBoolean(false);
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final AtomicBoolean streamClosed = new AtomicBoolean(false);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private final CountDownLatch writerDoneLatch = new CountDownLatch(1);
        private final Thread writerThread;
        private volatile long writeStartedNs = 0L;
        private volatile long lastActivityNs;

        private Client(
                @Nullable String clientId,
                OutputStream out,
                int queueCapacity,
                Consumer<Client> writerLoop
        ) {
            this.clientId = clientId;
            this.out = out;
            this.queue = new ArrayBlockingQueue<>(queueCapacity + 1);
            this.lastActivityNs = System.nanoTime();
            this.writerThread = Thread.ofVirtual()
                    .name("sse-writer")
                    .unstarted(() -> writerLoop.accept(this));
        }

        public @Nullable String clientId() {
            return clientId;
        }

        boolean enqueue(byte[] bytes) {
            return enqueue(bytes, System.nanoTime());
        }

        boolean enqueue(byte[] bytes, long nowNs) {
            if (!open.get()) {
                return false;
            }
            if (!queue.offer(bytes)) {
                closeQuietly();
                return false;
            }
            this.lastActivityNs = nowNs;
            return true;
        }

        boolean enqueueCoalesced(CoalescedSlot slot, byte[] bytes) {
            if (!open.get()) {
                return false;
            }
            coalescedSlots.set(slot.ordinal(), bytes);
            if (coalescedScheduled.compareAndSet(false, true)) {
                if (!queue.offer(COALESCED_SIGNAL)) {
                    coalescedSlots.set(slot.ordinal(), null);
                    coalescedScheduled.set(false);
                    closeQuietly();
                    return false;
                }
            }
            this.lastActivityNs = System.nanoTime();
            return true;
        }

        boolean enqueueStatePatch(StatePatchBatch batch, byte[] preformattedPayload) {
            if (!open.get()) {
                return false;
            }
            if (batch.isEmpty()) {
                return true;
            }
            synchronized (patchLock) {
                if (!open.get()) {
                    return false;
                }
                if (pendingPatch == null) {
                    pendingPatch = batch;
                    pendingPatchPayload = preformattedPayload;
                } else {
                    pendingPatch = pendingPatch.mergeWith(batch);
                    pendingPatchPayload = null;
                }
            }
            if (coalescedScheduled.compareAndSet(false, true)) {
                if (!queue.offer(COALESCED_SIGNAL)) {
                    clearPendingPatch();
                    coalescedScheduled.set(false);
                    closeQuietly();
                    return false;
                }
            }
            this.lastActivityNs = System.nanoTime();
            return true;
        }

        private byte @Nullable [] drainPendingPatchPayload() {
            StatePatchBatch batch;
            byte[] preformatted;
            synchronized (patchLock) {
                batch = pendingPatch;
                preformatted = pendingPatchPayload;
                pendingPatch = null;
                pendingPatchPayload = null;
            }
            if (batch == null) {
                return null;
            }
            return preformatted != null ? preformatted : formatEvent("statePatch", batch.toJson());
        }

        private void clearPendingPatch() {
            synchronized (patchLock) {
                pendingPatch = null;
                pendingPatchPayload = null;
            }
        }

        boolean needsPing(long nowNs, long quietWindowNs) {
            return nowNs - this.lastActivityNs >= quietWindowNs;
        }

        public boolean isOpen() {
            return open.get();
        }

        public void awaitClose() throws InterruptedException {
            closedLatch.await();
            writerDoneLatch.await(2, TimeUnit.SECONDS);
        }

        /**
         * Signals this client to close without blocking on {@link OutputStream#close()}.
         * The dedicated writer thread owns closing {@code out} in its {@code finally} block.
         */
        public void closeQuietly() {
            if (!open.compareAndSet(true, false)) {
                return;
            }
            for (int i = 0; i < CoalescedSlot.COUNT; i++) {
                coalescedSlots.set(i, null);
            }
            clearPendingPatch();
            coalescedScheduled.set(false);
            queue.clear();
            queue.offer(CLOSE_SENTINEL);
            if (writerThread != Thread.currentThread()) {
                writerThread.interrupt();
            }
            closedLatch.countDown();
        }

        boolean isWriteStalled(long nowNs, long maxWriteStallNs) {
            long started = this.writeStartedNs;
            return started != 0L && nowNs - started >= maxWriteStallNs;
        }

        private void markWriteStarted() {
            long now = System.nanoTime();
            this.writeStartedNs = now == 0L ? 1L : now;
        }

        private void clearWriteStarted() {
            this.writeStartedNs = 0L;
        }

        private void closeStreamOnWriterThread() {
            if (!streamClosed.compareAndSet(false, true)) {
                return;
            }
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * Reserved capacity slot acquired before committing HTTP 200 SSE response headers,
     * eliminating capacity TOCTOU races between capacity check and registration.
     */
    public final class Reservation implements AutoCloseable {
        private boolean consumed = false;

        private Reservation() {}

        public @Nullable Client activate(
                @Nullable String clientId,
                OutputStream out,
                @Nullable InitialEvent initialEvent
        ) {
            Client client;
            Thread writer;
            synchronized (registerLock) {
                if (consumed) {
                    throw new IllegalStateException("SSE reservation already consumed");
                }
                consumed = true;
                reservedSlots--;
                if (closed.get()) {
                    return null;
                }
                client = createClientLocked(clientId, out, initialEvent);
                writer = client.writerThread;
            }
            writer.start();
            notifyClientsChanged(true);
            return client;
        }

        @Override
        public void close() {
            synchronized (registerLock) {
                if (!consumed) {
                    consumed = true;
                    reservedSlots--;
                }
            }
        }
    }

    private final int clientQueueCapacity;
    private final int maxClients;
    private final long maxWriteStallNs;
    private final Object registerLock = new Object();
    private int reservedSlots = 0;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Client> clients = new CopyOnWriteArraySet<>();
    private volatile ClientCountListener onClientsChanged = (joined, activeClients) -> {};

    public SseHub() {
        this(DEFAULT_CLIENT_QUEUE_CAPACITY, DEFAULT_MAX_CLIENTS, DEFAULT_MAX_WRITE_STALL_MS);
    }

    SseHub(int clientQueueCapacity) {
        this(clientQueueCapacity, DEFAULT_MAX_CLIENTS, DEFAULT_MAX_WRITE_STALL_MS);
    }

    SseHub(int clientQueueCapacity, int maxClients) {
        this(clientQueueCapacity, maxClients, DEFAULT_MAX_WRITE_STALL_MS);
    }

    SseHub(int clientQueueCapacity, int maxClients, long maxWriteStallMs) {
        this.clientQueueCapacity = Math.max(1, clientQueueCapacity);
        this.maxClients = Math.max(1, maxClients);
        this.maxWriteStallNs = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, maxWriteStallMs));
    }

    /**
     * Evicts any client whose socket write has stalled past {@code maxWriteStallNs}, and sends
     * a keep-alive {@code ping} only to clients that have not received any SSE event within
     * {@link #HEARTBEAT_QUIET_WINDOW_NS}. Driven by the unified 60-second broadcast scheduler.
     */
    public void runHeartbeatTick(long nowNs) {
        if (closed.get()) {
            return;
        }
        for (Client c : clients) {
            if (c.isWriteStalled(nowNs, maxWriteStallNs)) {
                unregister(c);
            } else if (c.needsPing(nowNs, HEARTBEAT_QUIET_WINDOW_NS) && !c.enqueue(PING_PAYLOAD, nowNs)) {
                unregister(c);
            }
        }
    }

    public boolean hasClients() {
        return !clients.isEmpty();
    }

    public int clientCount() {
        return clients.size();
    }

    public void setOnClientsChanged(ClientCountListener onClientsChanged) {
        this.onClientsChanged = onClientsChanged;
    }

    private void notifyClientsChanged(boolean joined) {
        if (closed.get()) {
            return;
        }
        onClientsChanged.onChange(joined, clients.size());
    }

    public boolean canAcceptClient() {
        synchronized (registerLock) {
            return !closed.get() && clients.size() + reservedSlots < maxClients;
        }
    }

    public @Nullable Reservation tryReserve() {
        synchronized (registerLock) {
            if (closed.get() || clients.size() + reservedSlots >= maxClients) {
                return null;
            }
            reservedSlots++;
            return new Reservation();
        }
    }

    public Client register(OutputStream out) {
        Client c = tryRegister(out, null);
        if (c == null) {
            throw new IllegalStateException(closed.get() ? "SseHub is closed" : "SSE client limit reached");
        }
        return c;
    }

    /**
     * Atomically queues an optional initial event before making the client visible to broadcasters,
     * assigns {@code writerThread} before starting it, and enforces {@code maxClients} and shutdown state.
     * Returns {@code null} if the hub is closed or at capacity.
     */
    public @Nullable Client tryRegister(OutputStream out, @Nullable InitialEvent initialEvent) {
        return tryRegister(null, out, initialEvent);
    }

    public @Nullable Client tryRegister(
            @Nullable String clientId,
            OutputStream out,
            @Nullable InitialEvent initialEvent
    ) {
        Client client;
        Thread writer;
        synchronized (registerLock) {
            if (closed.get() || clients.size() + reservedSlots >= maxClients) {
                return null;
            }
            client = createClientLocked(clientId, out, initialEvent);
            writer = client.writerThread;
        }
        writer.start();
        notifyClientsChanged(true);
        return client;
    }

    private Client createClientLocked(
            @Nullable String clientId,
            OutputStream out,
            @Nullable InitialEvent initialEvent
    ) {
        Client client = new Client(clientId, out, clientQueueCapacity, this::runWriterLoop);
        if (initialEvent != null) {
            // Enqueue initial snapshot into the FIFO queue so subsequent coalesced broadcasts
            // cannot overwrite the full initial state (which includes logs and roomTempLog).
            byte[] initialPayload = formatEvent(initialEvent.event(), initialEvent.jsonData());
            client.enqueue(initialPayload);
        }
        clients.add(client);
        return client;
    }

    private void runWriterLoop(Client client) {
        try {
            while (client.isOpen()) {
                byte[] payload = client.queue.take();
                if (payload == CLOSE_SENTINEL || !client.isOpen()) {
                    break;
                }
                if (payload == COALESCED_SIGNAL) {
                    client.coalescedScheduled.set(false);
                    byte[] stateItem = client.coalescedSlots.getAndSet(CoalescedSlot.STATE.ordinal(), null);
                    if (stateItem != null && client.isOpen()) {
                        writePayload(client, stateItem);
                    }
                    byte[] patchItem = client.drainPendingPatchPayload();
                    if (patchItem != null && client.isOpen()) {
                        writePayload(client, patchItem);
                    }
                    for (int i = 0; i < CoalescedSlot.COUNT && client.isOpen(); i++) {
                        if (i == CoalescedSlot.STATE.ordinal()) {
                            continue;
                        }
                        byte[] item = client.coalescedSlots.getAndSet(i, null);
                        if (item != null) {
                            writePayload(client, item);
                        }
                    }
                    continue;
                }
                writePayload(client, payload);
            }
        } catch (IOException | InterruptedException ex) {
            // Client disconnected, write failed, or hub closed
        } finally {
            try {
                unregister(client);
            } finally {
                client.closeStreamOnWriterThread();
                client.writerDoneLatch.countDown();
            }
        }
    }

    private static void writePayload(Client client, byte[] payload) throws IOException {
        client.markWriteStarted();
        try {
            client.out.write(payload);
            client.out.flush();
        } finally {
            client.clearWriteStarted();
        }
    }

    public void unregister(Client client) {
        boolean removed = clients.remove(client);
        client.closeQuietly();
        if (removed) {
            notifyClientsChanged(false);
        }
    }

    public boolean unregisterById(@Nullable String clientId) {
        if (clientId == null || clientId.isEmpty()) {
            return false;
        }
        boolean anyRemoved = false;
        for (Client c : clients) {
            if (clientId.equals(c.clientId())) {
                unregister(c);
                anyRemoved = true;
            }
        }
        return anyRemoved;
    }

    public void sendEvent(@Nullable Client client, String eventName, String jsonData) {
        if (client == null || !client.isOpen()) {
            return;
        }
        byte[] payload = formatEvent(eventName, jsonData);
        if (!enqueueForEvent(client, eventName, payload)) {
            unregister(client);
        }
    }

    public void sendCoalesced(@Nullable Client client, CoalescedSlot slot, String eventName, String jsonData) {
        if (client == null || !client.isOpen()) {
            return;
        }
        byte[] payload = formatEvent(eventName, jsonData);
        if (!client.enqueueCoalesced(slot, payload)) {
            unregister(client);
        }
    }

    public void sendStatePatch(@Nullable Client client, StatePatchBatch batch) {
        if (client == null || !client.isOpen() || batch.isEmpty()) {
            return;
        }
        byte[] payload = formatEvent("statePatch", batch.toJson());
        if (!client.enqueueStatePatch(batch, payload)) {
            unregister(client);
        }
    }

    public void broadcast(String eventName, String jsonData) {
        if (clients.isEmpty() || closed.get()) {
            return;
        }
        byte[] payload = formatEvent(eventName, jsonData);
        for (Client c : clients) {
            if (!enqueueForEvent(c, eventName, payload)) {
                unregister(c);
            }
        }
    }

    public void broadcastCoalesced(CoalescedSlot slot, String eventName, String jsonData) {
        if (clients.isEmpty() || closed.get()) {
            return;
        }
        byte[] payload = formatEvent(eventName, jsonData);
        for (Client c : clients) {
            if (!c.enqueueCoalesced(slot, payload)) {
                unregister(c);
            }
        }
    }

    public void broadcastStatePatch(StatePatchBatch batch) {
        if (clients.isEmpty() || closed.get() || batch.isEmpty()) {
            return;
        }
        byte[] payload = formatEvent("statePatch", batch.toJson());
        for (Client c : clients) {
            if (!c.enqueueStatePatch(batch, payload)) {
                unregister(c);
            }
        }
    }

    private static boolean enqueueForEvent(Client client, String eventName, byte[] payload) {
        if ("state".equals(eventName)) {
            return client.enqueueCoalesced(CoalescedSlot.STATE, payload);
        }
        if ("roomTempLog".equals(eventName)) {
            return client.enqueueCoalesced(CoalescedSlot.TEMP_LOG, payload);
        }
        return client.enqueue(payload);
    }

    private static byte[] formatEvent(String eventName, String jsonData) {
        String safe = jsonData;
        if (safe.indexOf('\n') >= 0 || safe.indexOf('\r') >= 0) {
            safe = safe.replace("\r", "").replace("\n", "");
        }
        StringBuilder sb = new StringBuilder(eventName.length() + safe.length() + 18);
        sb.append("event: ").append(eventName).append("\ndata: ").append(safe).append("\n\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        synchronized (registerLock) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
        }
        for (Client c : clients) {
            c.closeQuietly();
        }
        clients.clear();
    }
}
