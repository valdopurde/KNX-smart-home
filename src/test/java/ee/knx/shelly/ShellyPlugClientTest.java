package ee.knx.shelly;

import ee.knx.http.InMemoryHttpClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ShellyPlugClientTest {

    @Test
    void readsSwitchGetStatusApowerOverHttp() throws Exception {
        AtomicReference<String> bodyRef = new AtomicReference<>(
                "{\"id\":0,\"source\":\"init\",\"output\":true,\"apower\":134.7,\"voltage\":231.5}");
        AtomicReference<Integer> statusRef = new AtomicReference<>(200);
        AtomicReference<String> requestedUri = new AtomicReference<>();

        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String pathAndQuery = req.uri().getRawPath()
                    + (req.uri().getRawQuery() != null ? "?" + req.uri().getRawQuery() : "");
            requestedUri.set(pathAndQuery);
            return InMemoryHttpClient.StubResponse.json(statusRef.get(), bodyRef.get());
        });

        String baseUrl = "http://shelly.test";
        try (ShellyPlugClient client = new ShellyPlugClient(baseUrl + "/", http)) {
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
        }
    }
}
