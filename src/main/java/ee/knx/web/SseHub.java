package ee.knx.web;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Lightweight Server-Sent Events (SSE) broadcast hub.
 */
public final class SseHub implements AutoCloseable {

    public static final class Client {
        private final OutputStream out;
        private volatile boolean open = true;

        Client(OutputStream out) {
            this.out = out;
        }

        public synchronized boolean sendRaw(byte[] bytes) {
            if (!open) return false;
            try {
                out.write(bytes);
                out.flush();
                return true;
            } catch (IOException ex) {
                open = false;
                return false;
            }
        }

        public boolean isOpen() {
            return open;
        }

        public synchronized void closeQuietly() {
            open = false;
            try {
                out.close();
            } catch (IOException ignored) {
            }
        }
    }

    private final Set<Client> clients = new CopyOnWriteArraySet<>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "sse-heartbeat");
        t.setDaemon(true);
        return t;
    });

    public SseHub() {
        byte[] ping = ": keepalive\n\n".getBytes(StandardCharsets.UTF_8);
        heartbeat.scheduleAtFixedRate(() -> {
            for (Client c : clients) {
                if (!c.sendRaw(ping)) {
                    clients.remove(c);
                    c.closeQuietly();
                }
            }
        }, 20, 20, TimeUnit.SECONDS);
    }

    public Client register(OutputStream out) {
        Client client = new Client(out);
        clients.add(client);
        return client;
    }

    public void unregister(Client client) {
        clients.remove(client);
        client.closeQuietly();
    }

    public void sendEvent(Client client, String eventName, String jsonData) {
        byte[] payload = formatEvent(eventName, jsonData);
        if (!client.sendRaw(payload)) {
            unregister(client);
        }
    }

    public void broadcast(String eventName, String jsonData) {
        if (clients.isEmpty()) return;
        byte[] payload = formatEvent(eventName, jsonData);
        for (Client c : clients) {
            if (!c.sendRaw(payload)) {
                clients.remove(c);
                c.closeQuietly();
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
