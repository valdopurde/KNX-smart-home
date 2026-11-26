package ee.knx.shelly;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ShellyPlugClientTest {

    @Test
    void readsSwitchGetStatusApowerOverHttp() throws Exception {
        AtomicReference<String> bodyRef = new AtomicReference<>(
                "{\"id\":0,\"source\":\"init\",\"output\":true,\"apower\":134.7,\"voltage\":231.5}");
        AtomicReference<Integer> statusRef = new AtomicReference<>(200);
        AtomicReference<String> requestedUri = new AtomicReference<>();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rpc/Switch.GetStatus", ex -> {
            requestedUri.set(ex.getRequestURI().toString());
            byte[] bytes = bodyRef.get().getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(statusRef.get(), bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ShellyPlugClient client = new ShellyPlugClient(baseUrl + "/");
            assertEquals(baseUrl, client.baseUrl());

            SmartPlugClient.PlugStatus st = client.readStatus();
            assertEquals("/rpc/Switch.GetStatus?id=0", requestedUri.get());
            assertTrue(st.output());
            assertEquals(134.7, st.activePowerWatts(), 0.01);

            bodyRef.set("{\"id\":0,\"output\":false,\"apower\":0.0}");
            SmartPlugClient.PlugStatus off = client.readStatus();
            assertFalse(off.output());
            assertEquals(0.0, off.activePowerWatts(), 0.01);

            statusRef.set(500);
            assertThrows(IOException.class, client::readStatus);
        } finally {
            server.stop(0);
        }
    }
}
