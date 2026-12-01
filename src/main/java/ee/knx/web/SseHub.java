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

/**
 * Lightweight, non-blocking Server-Sent Events (SSE) broadcast hub.
 * Each client owns a bounded outbound queue drained by a dedicated virtual writer thread so
 * slow or stalled TCP connections never block KNX frame listeners, schedulers, or loggers.
 */
public final class SseHub implements AutoCloseable {

    public static final int DEFAULT_CLIENT_QUEUE_CAPACITY = 64;
    private static final byte[] CLOSE_SENTINEL = new byte[0];

    public static final class Client {
        private final OutputStream out;
        private final ArrayBlockingQueue<byte[]> queue;
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private volatile Thread writerThread;

        Client(OutputStream out, int queueCapacity) {
            this.out = out;
            this.queue = new ArrayBlockingQueue<>(Math.max(1, queueCapacity));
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

        public boolean isOpen() {
            return open.get();
        }

        public void awaitClose() throws InterruptedException {
            closedLatch.await();
        }

        public void closeQuietly() {
            if (!open.compareAndSet(true, false)) {
                return;
            }
            queue.clear();
            queue.offer(CLOSE_SENTINEL);
            try {
                out.close();
            } catch (IOException ignored) {
            }
            Thread t = this.writerThread;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
            closedLatch.countDown();
        }
    }

    private final int clientQueueCapacity;
    private final Set<Client> clients = new CopyOnWriteArraySet<>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public SseHub() {
        this(DEFAULT_CLIENT_QUEUE_CAPACITY);
    }

    SseHub(int clientQueueCapacity) {
        this.clientQueueCapacity = Math.max(1, clientQueueCapacity);
        byte[] ping = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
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

    public Client register(OutputStream out) {
        Client client = new Client(out, clientQueueCapacity);
        clients.add(client);
        client.writerThread = Thread.ofVirtual()
                .name("sse-writer")
                .start(() -> runWriterLoop(client));
        return client;
    }

    private void runWriterLoop(Client client) {
        try {
            while (client.isOpen()) {
                byte[] payload = client.queue.take();
                if (payload == CLOSE_SENTINEL || !client.isOpen()) {
                    break;
                }
                client.out.write(payload);
                client.out.flush();
            }
        } catch (IOException | InterruptedException ex) {
            // Client disconnected, write failed, or hub closed
        } finally {
            unregister(client);
        }
    }

    public void unregister(Client client) {
        clients.remove(client);
        client.closeQuietly();
    }

    public void sendEvent(Client client, String eventName, String jsonData) {
        byte[] payload = formatEvent(eventName, jsonData);
        if (!client.enqueue(payload)) {
            unregister(client);
        }
    }

    public void broadcast(String eventName, String jsonData) {
        if (clients.isEmpty()) return;
        byte[] payload = formatEvent(eventName, jsonData);
        for (Client c : clients) {
            if (!c.enqueue(payload)) {
                unregister(c);
            }
        }
    }

    private static byte[] formatEvent(String eventName, String jsonData) {
        StringBuilder sb = new StringBuilder(jsonData.length() + 32);
        sb.append("event: ").append(eventName).append('\n');
        sb.append("data: ").append(jsonData.replace("\n", "")).append("\n\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        heartbeat.shutdownNow();
        for (Client c : clients) {
            c.closeQuietly();
        }
        clients.clear();
    }
}
