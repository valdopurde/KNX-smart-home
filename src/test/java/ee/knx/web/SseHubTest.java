package ee.knx.web;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SseHubTest {

    @Test
    void broadcastsFormattedEventsStrippingNewlinesAndEvictsBrokenClients() {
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

            hub.broadcast("state", "{\"ok\":true}\n");

            String delivered = healthyOut.toString(StandardCharsets.UTF_8);
            assertEquals("event: state\ndata: {\"ok\":true}\n\n", delivered);
            assertTrue(healthy.isOpen());
            assertFalse(broken.isOpen());
            assertTrue(closedBroken.get());

            hub.unregister(healthy);
            assertFalse(healthy.isOpen());
        }
    }
}
