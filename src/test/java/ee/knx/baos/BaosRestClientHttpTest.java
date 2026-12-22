package ee.knx.baos;

import ee.knx.http.InMemoryHttpClient;
import ee.knx.http.InMemoryHttpClient.StubResponse;
import ee.knx.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BaosRestClientHttpTest {

    private static final String BASE_URL = "http://baos.test";

    @Test
    void authenticatesRetries401AndReadsDeviceAndDatapoints(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        AtomicInteger loginCalls = new AtomicInteger();
        AtomicInteger valuesCalls = new AtomicInteger();
        AtomicReference<String> lastPutBody = new AtomicReference<>();
        AtomicInteger logoutCalls = new AtomicInteger();

        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String path = req.uri().getPath();
            String method = req.method();
            String auth = req.header("Authorization");

            if ("/rest/login".equals(path) && "POST".equals(method)) {
                int n = loginCalls.incrementAndGet();
                return StubResponse.json(200, "\"tok-" + n + "\"");
            }
            if ("/rest/logout".equals(path) && "POST".equals(method)) {
                logoutCalls.incrementAndGet();
                return StubResponse.json(200, "");
            }
            // Simulate stale session on first datapoints/values call using tok-1
            if ("/rest/datapoints/values".equals(path) && "GET".equals(method)) {
                if (valuesCalls.getAndIncrement() == 0) {
                    return StubResponse.json(401, "{\"error\":\"expired\"}");
                }
                assertEquals("Token token=tok-2", auth);
                return StubResponse.json(200,
                        "{\"datapoints_values\":[{\"id\":4,\"value\":24.2},{\"id\":19,\"value\":true}]}");
            }
            if ("/rest/datapoints/values".equals(path) && "PUT".equals(method)) {
                lastPutBody.set(req.body());
                return StubResponse.json(200, "{}");
            }
            if ("/rest/datapoints/descriptions".equals(path)) {
                return StubResponse.json(200,
                        "{\"datapoints_descriptions\":[{\"id\":5,\"datapoint_type\":\"9.001\","
                                + "\"communication_flags\":{\"is_transmit\":true}}]}");
            }
            if ("/rest/datapoints/addresses".equals(path)) {
                return StubResponse.json(200,
                        "{\"datapoints_addresses\":[{\"id\":5,\"addresses\":[\"5/1/7\"]}]}");
            }
            if ("/rest/device".equals(path)) {
                return StubResponse.json(200,
                        "{\"device\":{\"name\":\"BAOS 777\",\"build_version\":\"1.2.3\"}}");
            }
            if ("/rest/device/datetime".equals(path)) {
                return StubResponse.json(200,
                        "{\"system_time\":\"2026-11-25 15:00:00\",\"mode\":\"NTP\",\"timezone\":\"Europe/Tallinn\"}");
            }
            if ("/rest/serveritems/values".equals(path)) {
                return StubResponse.json(200,
                        "{\"serveritems_values\":[{\"name\":\"BusConnectionState\",\"value\":true},"
                                + "{\"name\":\"ConfiguredDatapoints\",\"value\":20},{\"name\":\"MaxDatapoints\",\"value\":250}]}");
            }
            return StubResponse.json(404, "{}");
        });

        try (BaosRestClient client = new BaosRestClient(BASE_URL, secret, http)) {
            Map<Integer, Object> vals = client.readAllValues();
            assertEquals(24.2, Json.asDouble(vals.get(4)), 0.01);
            assertEquals(Boolean.TRUE, vals.get(19));
            assertEquals(2, loginCalls.get(), "Expected automatic re-login after 401");
            assertTrue(client.isConnected());

            Map<Integer, BaosRestClient.BaosDatapoint> dps = client.discoverDatapoints();
            assertTrue(dps.get(5).writableHint());
            assertEquals(List.of("5/1/7"), dps.get(5).addresses());

            BaosRestClient.DeviceInfo info = client.getDeviceInfo();
            assertEquals("BAOS 777", info.name());
            assertEquals(Boolean.TRUE, info.busConnected());
            assertEquals(20, info.configuredDatapoints());

            client.writeDatapoint(5, 23.5);
            Map<String, Object> written = Json.parseObject(lastPutBody.get());
            assertEquals(3, Json.asInt(written.get("command")));
        }
        assertEquals(1, logoutCalls.get());
    }

    @Test
    void performsTimerCrudAndStripsEmptyEndDateOverHttp(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        List<String> putPayloads = new ArrayList<>();
        AtomicInteger deletedId = new AtomicInteger(-1);

        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String path = req.uri().getPath();
            String method = req.method();

            if ("/rest/login".equals(path)) {
                return StubResponse.json(200, "tok-timer");
            }
            if ("/rest/logout".equals(path)) {
                return StubResponse.json(200, "");
            }
            if ("/rest/timers".equals(path) && "GET".equals(method)) {
                return StubResponse.json(200, """
                        {"timers":[
                          {"id":5,"enabled":true,"configuration":{"description":"B",
                            "trigger":{"type":"cron","parameters":{"hour":8,"minute":0,"second":0,"day_of_week":"mon"}},
                            "job":{"parameters":{"id":5,"value":22}}}},
                          {"id":2,"enabled":false,"configuration":{"description":"A",
                            "trigger":{"type":"cron","parameters":{"hour":7,"minute":0,"second":35,"day_of_week":"mon"}},
                            "job":{"parameters":{"id":5,"value":24}}}}
                        ]}""");
            }
            if ("/rest/timers".equals(path) && "POST".equals(method)) {
                return StubResponse.json(200, "{\"timers\":[{\"id\":9}]}");
            }
            if ("/rest/timers/9".equals(path) && "GET".equals(method)) {
                return StubResponse.json(200, """
                        {"id":9,"enabled":false,"configuration":{
                          "description":"Created",
                          "trigger":{"type":"cron","parameters":{
                            "hour":7,"minute":0,"second":35,"day_of_week":"mon",
                            "start_date":"2026-11-25 07:00:00","end_date":""}},
                          "job":{"type":"set_datapoint_value","parameters":{"id":5,"value":24.0}}
                        }}""");
            }
            if ("/rest/timers".equals(path) && "PUT".equals(method)) {
                putPayloads.add(req.body());
                return StubResponse.json(200, "{}");
            }
            if ("/rest/timers/9".equals(path) && "DELETE".equals(method)) {
                deletedId.set(9);
                return StubResponse.json(200, "");
            }
            return StubResponse.json(500, "{\"error\":\"unexpected\"}");
        });

        try (BaosRestClient client = new BaosRestClient(BASE_URL, secret, http)) {
            List<BaosRestClient.BaosTimer> timers = client.getTimers();
            assertEquals(List.of(2, 5), timers.stream().map(BaosRestClient.BaosTimer::id).toList());

            Integer createdId = client.createWeeklyTimer("Morning", 5, 24.0, List.of("mon"), 7, 0, 35);
            assertEquals(9, createdId);

            client.setTimerEnabled(9, true);
            client.updateWeeklyTimer(9, "Morning Renamed", 5, 23.0, List.of("mon", "tue"), 7, 15, 35);
            client.deleteTimer(9);

            assertEquals(2, putPayloads.size());
            Map<String, Object> togglePut = Json.parseObject(putPayloads.get(0));
            Map<String, Object> tp = Json.asObject(Json.asObject(
                    Json.asObject(Json.asObject(Json.asList(togglePut.get("timers")).get(0))
                            .get("configuration")).get("trigger")).get("parameters"));
            assertFalse(tp.containsKey("end_date"));
            assertEquals(9, deletedId.get());
        }
    }

    @Test
    void doesNotReauthenticateOn403AndRejectsOversizedOrPostCloseRequests(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        AtomicInteger loginCalls = new AtomicInteger();
        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String path = req.uri().getPath();
            if ("/rest/login".equals(path)) {
                loginCalls.incrementAndGet();
                return StubResponse.json(200, "\"tok-403\"");
            }
            if ("/rest/logout".equals(path)) {
                return StubResponse.json(200, "");
            }
            if ("/rest/forbidden".equals(path)) {
                return StubResponse.json(403, "{\"error\":\"forbidden\"}");
            }
            if ("/rest/huge".equals(path)) {
                return StubResponse.json(200, "x".repeat(300 * 1024));
            }
            return StubResponse.json(404, "{}");
        });

        BaosRestClient client = new BaosRestClient(BASE_URL, secret, http);
        try (client) {
            IOException forbidden = assertThrows(IOException.class, () -> client.getJson("/rest/forbidden"));
            assertTrue(forbidden.getMessage().contains("HTTP 403"));
            assertEquals(1, loginCalls.get(), "HTTP 403 must not drop token and re-login");

            IOException huge = assertThrows(IOException.class, () -> client.getJson("/rest/huge"));
            assertTrue(huge.getMessage().contains("exceeded"), huge.getMessage());
        }
        assertThrows(IOException.class, () -> client.getJson("/rest/device"));
    }

    @Test
    void handlesJsonNull2xxResponseWithoutNullPointerException(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        InMemoryHttpClient http = new InMemoryHttpClient(req -> {
            String path = req.uri().getPath();
            if ("/rest/login".equals(path)) {
                return StubResponse.json(200, "\"tok-null\"");
            }
            if ("/rest/logout".equals(path)) {
                return StubResponse.json(200, "");
            }
            if ("/rest/datapoints/values".equals(path) && "PUT".equals(req.method())) {
                return StubResponse.json(200, "null");
            }
            if ("/rest/nullable".equals(path)) {
                return StubResponse.json(200, "null");
            }
            return StubResponse.json(404, "{}");
        });

        try (BaosRestClient client = new BaosRestClient(BASE_URL, secret, http)) {
            assertEquals(Map.of(), client.getJson("/rest/nullable"));
            assertTrue(client.isConnected());
            assertDoesNotThrow(() -> client.writeDatapoint(5, 22.0));
        }
    }
}
