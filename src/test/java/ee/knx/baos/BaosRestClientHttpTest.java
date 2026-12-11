package ee.knx.baos;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ee.knx.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BaosRestClientHttpTest {

    @Test
    void authenticatesRetries401AndReadsDeviceAndDatapoints(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        AtomicInteger loginCalls = new AtomicInteger();
        AtomicInteger valuesCalls = new AtomicInteger();
        AtomicReference<String> lastPutBody = new AtomicReference<>();
        AtomicInteger logoutCalls = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String reqBody = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String auth = ex.getRequestHeaders().getFirst("Authorization");

            if ("/rest/login".equals(path) && "POST".equals(method)) {
                int n = loginCalls.incrementAndGet();
                reply(ex, 200, "\"tok-" + n + "\"");
                return;
            }
            if ("/rest/logout".equals(path) && "POST".equals(method)) {
                logoutCalls.incrementAndGet();
                reply(ex, 200, "");
                return;
            }
            // Simulate stale session on first datapoints/values call using tok-1
            if ("/rest/datapoints/values".equals(path) && "GET".equals(method)) {
                if (valuesCalls.getAndIncrement() == 0) {
                    reply(ex, 401, "{\"error\":\"expired\"}");
                    return;
                }
                assertEquals("Token token=tok-2", auth);
                reply(ex, 200, "{\"datapoints_values\":[{\"id\":4,\"value\":24.2},{\"id\":19,\"value\":true}]}");
                return;
            }
            if ("/rest/datapoints/values".equals(path) && "PUT".equals(method)) {
                lastPutBody.set(reqBody);
                reply(ex, 200, "{}");
                return;
            }
            if ("/rest/datapoints/descriptions".equals(path)) {
                reply(ex, 200, "{\"datapoints_descriptions\":[{\"id\":5,\"datapoint_type\":\"9.001\",\"communication_flags\":{\"is_transmit\":true}}]}");
                return;
            }
            if ("/rest/datapoints/addresses".equals(path)) {
                reply(ex, 200, "{\"datapoints_addresses\":[{\"id\":5,\"addresses\":[\"5/1/7\"]}]}");
                return;
            }
            if ("/rest/device".equals(path)) {
                reply(ex, 200, "{\"device\":{\"name\":\"BAOS 777\",\"build_version\":\"1.2.3\"}}");
                return;
            }
            if ("/rest/device/datetime".equals(path)) {
                reply(ex, 200, "{\"system_time\":\"2026-11-25 15:00:00\",\"mode\":\"NTP\",\"timezone\":\"Europe/Tallinn\"}");
                return;
            }
            if ("/rest/serveritems/values".equals(path)) {
                reply(ex, 200, "{\"serveritems_values\":[{\"name\":\"BusConnectionState\",\"value\":true},{\"name\":\"ConfiguredDatapoints\",\"value\":20},{\"name\":\"MaxDatapoints\",\"value\":250}]}");
                return;
            }
            reply(ex, 404, "{}");
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        try (BaosRestClient client = new BaosRestClient(base, secret)) {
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
        } finally {
            server.stop(0);
        }
        assertEquals(1, logoutCalls.get());
    }

    @Test
    void performsTimerCrudAndStripsEmptyEndDateOverHttp(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        List<String> putPayloads = new ArrayList<>();
        AtomicInteger deletedId = new AtomicInteger(-1);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            if ("/rest/login".equals(path)) {
                reply(ex, 200, "tok-timer");
                return;
            }
            if ("/rest/logout".equals(path)) {
                reply(ex, 200, "");
                return;
            }
            if ("/rest/timers".equals(path) && "GET".equals(method)) {
                reply(ex, 200, """
                        {"timers":[
                          {"id":5,"enabled":true,"configuration":{"description":"B","trigger":{"type":"cron","parameters":{"hour":8,"minute":0,"second":0,"day_of_week":"mon"}},"job":{"parameters":{"id":5,"value":22}}}},
                          {"id":2,"enabled":false,"configuration":{"description":"A","trigger":{"type":"cron","parameters":{"hour":7,"minute":0,"second":35,"day_of_week":"mon"}},"job":{"parameters":{"id":5,"value":24}}}}
                        ]}""");
                return;
            }
            if ("/rest/timers".equals(path) && "POST".equals(method)) {
                reply(ex, 200, "{\"timers\":[{\"id\":9}]}");
                return;
            }
            if ("/rest/timers/9".equals(path) && "GET".equals(method)) {
                reply(ex, 200, """
                        {"id":9,"enabled":false,"configuration":{
                          "description":"Created",
                          "trigger":{"type":"cron","parameters":{"hour":7,"minute":0,"second":35,"day_of_week":"mon","start_date":"2026-11-25 07:00:00","end_date":""}},
                          "job":{"type":"set_datapoint_value","parameters":{"id":5,"value":24.0}}
                        }}""");
                return;
            }
            if ("/rest/timers".equals(path) && "PUT".equals(method)) {
                putPayloads.add(body);
                reply(ex, 200, "{}");
                return;
            }
            if ("/rest/timers/9".equals(path) && "DELETE".equals(method)) {
                deletedId.set(9);
                reply(ex, 200, "");
                return;
            }
            reply(ex, 500, "{\"error\":\"unexpected\"}");
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        try (BaosRestClient client = new BaosRestClient(base, secret)) {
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
        } finally {
            server.stop(0);
        }
    }

    @Test
    void doesNotReauthenticateOn403AndRejectsOversizedOrPostCloseRequests(@TempDir Path dir) throws Exception {
        Path secret = dir.resolve("secret.json");
        Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

        AtomicInteger loginCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/rest/", ex -> {
            String path = ex.getRequestURI().getPath();
            if ("/rest/login".equals(path)) {
                loginCalls.incrementAndGet();
                reply(ex, 200, "\"tok-403\"");
                return;
            }
            if ("/rest/logout".equals(path)) {
                reply(ex, 200, "");
                return;
            }
            if ("/rest/forbidden".equals(path)) {
                reply(ex, 403, "{\"error\":\"forbidden\"}");
                return;
            }
            if ("/rest/huge".equals(path)) {
                reply(ex, 200, "x".repeat(300 * 1024));
                return;
            }
            reply(ex, 404, "{}");
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        try {
            BaosRestClient client = new BaosRestClient(base, secret);
            try (client) {
                IOException forbidden = assertThrows(IOException.class, () -> client.getJson("/rest/forbidden"));
                assertTrue(forbidden.getMessage().contains("HTTP 403"));
                assertEquals(1, loginCalls.get(), "HTTP 403 must not drop token and re-login");

                IOException huge = assertThrows(IOException.class, () -> client.getJson("/rest/huge"));
                assertTrue(huge.getMessage().contains("exceeded"), huge.getMessage());
            }
            assertThrows(IOException.class, () -> client.getJson("/rest/device"));
        } finally {
            server.stop(0);
        }
    }

    private static void reply(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (var os = ex.getResponseBody()) {
            os.write(bytes);
        } finally {
            ex.close();
        }
    }
}
