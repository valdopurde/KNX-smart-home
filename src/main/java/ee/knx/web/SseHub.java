package ee.knx.web;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Lightweight non-blocking Server-Sent Events (SSE) broadcaster.
 * Each connected client drains a bounded outbound queue plus a single coalescing slot
 * for full {@code state} snapshots on its own virtual writer thread so slow or stalled
 * clients never block KNX/BAOS/logger broadcasters or exhaust heap on Raspberry Pi 3 B.
 */
public final class SseHub implements AutoCloseable {

    static final int DEFAULT_CLIENT_QUEUE_CAPACITY = 64;
    public static final int DEFAULT_MAX_CLIENTS = 24;
    private static final byte[] CLOSE_SENTINEL = new byte[0];
    private static final byte[] STATE_SIGNAL = new byte[0];
    private static final byte[] TEMP_LOG_SIGNAL = new byte[0];

    @FunctionalInterface
    public interface ClientCountListener {
        void onChange(boolean joined, int activeClients);
    }

    public static final class Client {
        private final String clientId;
        private final OutputStream out;
        private final ArrayBlockingQueue<byte[]> queue;
        private final AtomicReference<byte[]> pendingState = new AtomicReference<>();
        private final AtomicReference<byte[]> pendingTempLog = new AtomicReference<>();
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final AtomicBoolean streamClosed = new AtomicBoolean(false);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private final CountDownLatch writerDoneLatch = new CountDownLatch(1);
        private volatile Thread writerThread;

        private Client(String clientId, OutputStream out, int queueCapacity) {
            this.clientId = clientId;
            this.out = out;
            this.queue = new ArrayBlockingQueue<>(queueCapacity + 1);
        }

        public String clientId() {
            return clientId;
        }

        boolean enqueue(byte[] bytes) {
            if (!open.get()) {
                return false;
            }
            if (!queue.offer(bytes)) {
                closeQuietly();
                return false;
            }
            return true;
        }

        boolean enqueueState(byte[] bytes) {
            return enqueueCoalesced(pendingState, STATE_SIGNAL, bytes);
        }

        boolean enqueueTempLog(byte[] bytes) {
            return enqueueCoalesced(pendingTempLog, TEMP_LOG_SIGNAL, bytes);
        }

        private boolean enqueueCoalesced(AtomicReference<byte[]> slot, byte[] signal, byte[] bytes) {
            if (!open.get()) {
                return false;
            }
            byte[] prev = slot.getAndSet(bytes);
            if (prev == null) {
                if (!queue.offer(signal)) {
                    slot.set(null);
                    closeQuietly();
                    return false;
                }
            }
            return true;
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
            pendingState.set(null);
            pendingTempLog.set(null);
            queue.clear();
            queue.offer(CLOSE_SENTINEL);
            Thread t = this.writerThread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
            closedLatch.countDown();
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

    private final int clientQueueCapacity;
    private final int maxClients;
    private final Object registerLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<Client> clients = new CopyOnWriteArraySet<>();
    private volatile ClientCountListener onClientsChanged;
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public SseHub() {
        this(DEFAULT_CLIENT_QUEUE_CAPACITY, DEFAULT_MAX_CLIENTS);
    }

    SseHub(int clientQueueCapacity) {
        this(clientQueueCapacity, DEFAULT_MAX_CLIENTS);
    }

    SseHub(int clientQueueCapacity, int maxClients) {
        this.clientQueueCapacity = Math.max(1, clientQueueCapacity);
        this.maxClients = Math.max(1, maxClients);
        byte[] ping = "event: ping\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8);
        heartbeat.scheduleAtFixedRate(() -> {
            for (Client c : clients) {
                if (!c.enqueue(ping)) {
                    unregister(c);
                }
            }
        }, 20, 20, TimeUnit.SECONDS);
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
        ClientCountListener cb = this.onClientsChanged;
        if (cb != null) {
            cb.onChange(joined, clients.size());
        }
    }

    public boolean canAcceptClient() {
        return !closed.get() && clients.size() < maxClients;
    }

    public Client register(OutputStream out) {
        Client c = tryRegister(out, null, null);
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
    public Client tryRegister(OutputStream out, String initialEvent, String initialJsonData) {
        return tryRegister(null, out, initialEvent, initialJsonData);
    }

    public Client tryRegister(String clientId, OutputStream out, String initialEvent, String initialJsonData) {
        Client client;
        Thread writer;
        synchronized (registerLock) {
            if (closed.get() || clients.size() >= maxClients) {
                return null;
            }
            client = new Client(clientId, out, clientQueueCapacity);
            if (initialEvent != null && initialJsonData != null) {
                // Enqueue initial snapshot into the FIFO queue so subsequent coalesced broadcasts
                // cannot overwrite the full initial state (which includes logs and roomTempLog).
                byte[] initialPayload = formatEvent(initialEvent, initialJsonData);
                client.enqueue(initialPayload);
            }
            writer = Thread.ofVirtual()
                    .name("sse-writer")
                    .unstarted(() -> runWriterLoop(client));
            client.writerThread = writer;
            clients.add(client);
        }
        writer.start();
        notifyClientsChanged(true);
        return client;
    }

    private void runWriterLoop(Client client) {
        try {
            while (client.isOpen()) {
                byte[] payload = client.queue.take();
                if (payload == CLOSE_SENTINEL || !client.isOpen()) {
                    break;
                }
                if (payload == STATE_SIGNAL) {
                    payload = client.pendingState.getAndSet(null);
                    if (payload == null) {
                        continue;
                    }
                } else if (payload == TEMP_LOG_SIGNAL) {
                    payload = client.pendingTempLog.getAndSet(null);
                    if (payload == null) {
                        continue;
                    }
                }
                client.out.write(payload);
                client.out.flush();
            }
        } catch (IOException | InterruptedException ex) {
            // Client disconnected, write failed, or hub closed
        } finally {
            unregister(client);
            client.closeStreamOnWriterThread();
            client.writerDoneLatch.countDown();
        }
    }

    public void unregister(Client client) {
        boolean removed = clients.remove(client);
        client.closeQuietly();
        if (removed) {
            notifyClientsChanged(false);
        }
    }

    public boolean unregisterById(String clientId) {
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

    public void sendEvent(Client client, String eventName, String jsonData) {
        if (client == null || !client.isOpen()) {
            return;
        }
        byte[] payload = formatEvent(eventName, jsonData);
        if (!enqueueForEvent(client, eventName, payload)) {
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

    private static boolean enqueueForEvent(Client client, String eventName, byte[] payload) {
        if ("state".equals(eventName)) {
            return client.enqueueState(payload);
        }
        if ("roomTempLog".equals(eventName)) {
            return client.enqueueTempLog(payload);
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
        heartbeat.shutdownNow();
        for (Client c : clients) {
            c.closeQuietly();
        }
        clients.clear();
    }
}
