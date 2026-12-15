package ee.knx.web;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WebServerIntegrationTest {

    private static final class DemoServer implements AutoCloseable {
        final SseHub sse;
        final ApartmentController controller;
        final WebServer server;
        final String base;
        final HttpClient http;

        DemoServer() throws Exception {
            AppConfig cfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                    "127.0.0.1", 0, 30, true
            );
            this.sse = new SseHub();
            this.controller = new ApartmentController(cfg, sse);
            this.server = new WebServer("127.0.0.1", 0, controller, sse);
            this.controller.start();
            this.server.start();
            this.base = "http://127.0.0.1:" + server.port();
            this.http = HttpClient.newHttpClient();
        }

        @Override
        public void close() {
            server.close();
            controller.close();
            sse.close();
        }
    }

    @Test
    void servesStaticUiAssetsEtagHeadAndRejectsDirectoriesAndTraversal() throws Exception {
        try (DemoServer env = new DemoServer()) {
            HttpClient http = env.http;
            String base = env.base;

            // Static HTML, CSS, and ES modules
            HttpResponse<String> htmlResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, htmlResp.statusCode());
            assertTrue(htmlResp.body().contains("KNX Apartment"));
            assertTrue(htmlResp.body().contains("/js/main.js"));
            String uiHash = env.server.uiHash();
            assertNotNull(uiHash);
            assertTrue(uiHash.matches("[0-9a-f]{16}"), "Expected 16-char hex uiHash, got: " + uiHash);
            assertTrue(htmlResp.body().contains("<meta name=\"ui-version\" content=\"" + uiHash + "\">"));
            assertTrue(htmlResp.body().contains("/js/main.js?v=" + uiHash));
            assertFalse(htmlResp.body().contains("__UI_HASH__"));

            for (String asset : List.of("/favicon.svg", "/css/base.css", "/css/dashboard.css", "/css/views.css",
                    "/js/main.js", "/js/api.js", "/js/ui.js", "/js/dashboard.js", "/js/settings.js",
                    "/js/schedule-data.js", "/js/schedule-chart.js", "/js/timer-kinds.js", "/js/timer-modal.js",
                    "/js/timers.js", "/js/gateway-info.js", "/js/bus-monitor.js")) {
                HttpResponse<String> assetResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + asset)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, assetResp.statusCode(), "Expected 200 for " + asset);
            }

            // Directory paths must return 404 (never directory listing or empty 200)
            for (String dirPath : List.of("/js", "/js/", "/css", "/css/")) {
                HttpResponse<String> dirResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + dirPath)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, dirResp.statusCode(), "Expected 404 for directory path " + dirPath);
            }

            // ETag conditional GET returns 304 Not Modified; HEAD returns 200 with Content-Length
            String indexEtag = htmlResp.headers().firstValue("ETag").orElse(null);
            assertNotNull(indexEtag, "Static assets must include ETag");
            HttpResponse<String> notModResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/"))
                            .header("If-None-Match", indexEtag)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(304, notModResp.statusCode());

            HttpResponse<String> headResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/js/main.js"))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, headResp.statusCode());
            assertTrue(Long.parseLong(headResp.headers().firstValue("Content-Length").orElse("0")) > 0);
            assertTrue(headResp.body().isEmpty());

            // Room mode toggle, passive GA protection, health check, HEAD, error codes
            HttpResponse<String> health = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/health")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode());

            HttpResponse<String> roomMode = postJson(http, base + "/api/rooms/elutuba/mode", "{\"home\":false}");
            assertEquals(200, roomMode.statusCode());
            assertEquals(404, postJson(http, base + "/api/rooms/kitchen/mode", "{\"home\":true}").statusCode());
            assertEquals(404, postJson(http, base + "/api/rooms/elutuba/bogus", "{}").statusCode());

            // Passive-only Bathroom GAs reject manual bus read with 400
            assertEquals(400, postJson(http, base + "/api/ga/read", "{\"ga\":\"5/1/5\"}").statusCode());
            assertEquals(400, postJson(http, base + "/api/ga/read", "{\"ga\":\"5/1/1\"}").statusCode());
            assertEquals(200, postJson(http, base + "/api/ga/read", "{}").statusCode());

            assertEquals(400, postJson(http, base + "/api/timers/notanumber/enabled", "{\"enabled\":true}").statusCode());
            assertEquals(404, getStatus(http, base + "/api/unknown"));
            assertEquals(404, getStatus(http, base + "/missing-asset.js"));
            assertEquals(405, postJson(http, base + "/index.html", "{}").statusCode());
            assertEquals(200, http.send(
                    HttpRequest.newBuilder(URI.create(base + "/index.html"))
                            .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode());

            // Path traversal over raw socket (HttpClient normalizes '..') returns 400
            try (Socket sock = new Socket("127.0.0.1", env.server.port())) {
                OutputStream os = sock.getOutputStream();
                os.write("GET /../secret.json HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.UTF_8));
                os.flush();
                String statusLine = new BufferedReader(
                        new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8)).readLine();
                assertNotNull(statusLine);
                assertTrue(statusLine.contains("400"), "Expected 400 Bad Request for path traversal, got: " + statusLine);
            }
        }
    }

    @Test
    void controlsRoomsVentilationModesCoolingBoostAndFireplaceInDemoMode() throws Exception {
        try (DemoServer env = new DemoServer()) {
            HttpClient http = env.http;
            String base = env.base;

            // Initial state includes all 3 rooms, bathroom dual sensors, and all 18 GAs
            Map<String, Object> state = getJson(http, base + "/api/state");
            assertEquals("demo", state.get("mode"));
            List<Object> rooms = Json.asList(state.get("rooms"));
            assertEquals(3, rooms.size());
            Map<String, Object> bath = Json.asObject(rooms.get(0));
            assertEquals("vannituba", bath.get("id"));
            assertEquals(Boolean.TRUE, bath.get("hasFloorSensor"));
            assertNotNull(bath.get("airTemp"));
            assertNotNull(bath.get("floorTemp"));
            assertEquals(18, Json.asList(state.get("groupAddresses")).size());
            List<Object> roomTempLog = Json.asList(state.get("roomTempLog"));
            assertEquals(1008, roomTempLog.size());
            Map<String, Object> firstSample = Json.asObject(roomTempLog.get(0));
            assertNotNull(firstSample.get("ts"));
            assertNotNull(firstSample.get("vannituba"));
            assertNotNull(firstSample.get("elutuba"));
            assertNotNull(firstSample.get("magamistuba"));

            // Update bathroom setpoint -> updates setpoint + mirror 5/1/0
            HttpResponse<String> spResp = postJson(http, base + "/api/rooms/vannituba/setpoint", "{\"value\":25.5}");
            assertEquals(200, spResp.statusCode());

            // Set all to Away including ventilation
            HttpResponse<String> awayResp = postJson(http, base + "/api/apartment/all-mode",
                    "{\"home\":false,\"includeVentilation\":true,\"includeComfort\":false}");
            assertEquals(200, awayResp.statusCode());

            // Toggle comfort mode off
            HttpResponse<String> comfortResp = postJson(http, base + "/api/apartment/comfort", "{\"on\":false}");
            assertEquals(200, comfortResp.statusCode());

            Map<String, Object> after = getJson(http, base + "/api/state");
            Map<String, Object> apt = Json.asObject(after.get("apartment"));
            assertEquals(Boolean.TRUE, apt.get("allRoomsAway"));
            assertEquals(Boolean.FALSE, apt.get("ventilationHome"));
            assertEquals(Boolean.FALSE, apt.get("comfortMode"));

            Map<String, Object> bathAfter = Json.asObject(Json.asList(after.get("rooms")).get(0));
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpoint")), 0.01);
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpointMirror")), 0.01);
            assertEquals(Boolean.FALSE, bathAfter.get("home"));

            // Cooling 25min: initially disabled while bathroom setpoint is 25.5 > air 23.1
            assertEquals(400, postJson(http, base + "/api/apartment/cooling", "{}").statusCode());

            // Lower all 3 room setpoints >= 1.0 °C below room temps so none heat and all qualify
            assertEquals(200, postJson(http, base + "/api/rooms/vannituba/setpoint", "{\"value\":21.5}").statusCode());
            assertEquals(200, postJson(http, base + "/api/rooms/elutuba/setpoint", "{\"value\":20.5}").statusCode());
            assertEquals(200, postJson(http, base + "/api/rooms/magamistuba/setpoint", "{\"value\":19.0}").statusCode());

            HttpResponse<String> startCool = postJson(http, base + "/api/apartment/cooling", "{}");
            assertEquals(200, startCool.statusCode());
            Map<String, Object> coolJson = Json.parseObject(startCool.body());
            assertEquals("RUNNING", coolJson.get("state"));
            assertEquals("Cooling 25min | +15", coolJson.get("buttonLabel"));
            assertEquals(Boolean.TRUE, coolJson.get("canExtend"));
            assertEquals(15, Json.asInt(coolJson.get("extendMinutes")));

            // Extending active Cooling adds +15 up to 59 min cap (25 -> 40 -> 55 -> 59), then rejects at 59
            Map<String, Object> ext40 = Json.parseObject(postJson(http, base + "/api/apartment/cooling/extend", "{}").body());
            assertEquals(40, Json.asInt(ext40.get("remainingMinutes")));
            assertEquals("Cooling 40min | +15", ext40.get("buttonLabel"));

            Map<String, Object> ext55 = Json.parseObject(postJson(http, base + "/api/apartment/cooling/extend", "{}").body());
            assertEquals(55, Json.asInt(ext55.get("remainingMinutes")));
            assertEquals(4, Json.asInt(ext55.get("extendMinutes")));
            assertEquals("Cooling 55min | +4", ext55.get("buttonLabel"));

            Map<String, Object> ext59 = Json.parseObject(postJson(http, base + "/api/apartment/cooling/extend", "{}").body());
            assertEquals(59, Json.asInt(ext59.get("remainingMinutes")));
            assertEquals(Boolean.FALSE, ext59.get("canExtend"));
            assertEquals(0, Json.asInt(ext59.get("extendMinutes")));
            assertEquals("Cooling 59min", ext59.get("buttonLabel"));

            assertEquals(400, postJson(http, base + "/api/apartment/cooling/extend", "{}").statusCode());

            // Switching Ventilatsioon to Home cancels Cooling extra_timer immediately
            assertEquals(200, postJson(http, base + "/api/apartment/ventilation", "{\"home\":true}").statusCode());
            Map<String, Object> afterCancelCool = Json.asObject(
                    Json.asObject(getJson(http, base + "/api/state").get("apartment")).get("cooling"));
            assertEquals("ENABLED", afterCancelCool.get("state"));

            // Restore bathroom setpoint to 25.5 & Away for subsequent assertions
            assertEquals(200, postJson(http, base + "/api/rooms/vannituba/setpoint", "{\"value\":25.5}").statusCode());
            assertEquals(200, postJson(http, base + "/api/apartment/ventilation", "{\"home\":false}").statusCode());

            // Boost mode: enabled even while bathroom setpoint is 25.5 (heating), defaults to 25min and extends up to 59min
            HttpResponse<String> startBoost = postJson(http, base + "/api/apartment/boost", "{}");
            assertEquals(200, startBoost.statusCode());
            Map<String, Object> boostJson = Json.parseObject(startBoost.body());
            assertEquals("RUNNING", boostJson.get("state"));
            assertEquals(25, Json.asInt(boostJson.get("remainingMinutes")));
            assertEquals("Boost 25min | +15", boostJson.get("buttonLabel"));
            assertEquals(Boolean.TRUE, boostJson.get("canExtend"));
            assertEquals(15, Json.asInt(boostJson.get("extendMinutes")));

            Map<String, Object> boostExt40 = Json.parseObject(postJson(http, base + "/api/apartment/boost/extend", "{}").body());
            assertEquals(40, Json.asInt(boostExt40.get("remainingMinutes")));
            assertEquals("Boost 40min | +15", boostExt40.get("buttonLabel"));

            Map<String, Object> boostState = getJson(http, base + "/api/state");
            Map<String, Object> boostVallox = Json.asObject(Json.asObject(boostState.get("connections")).get("vallox"));
            assertEquals(Boolean.TRUE, boostVallox.get("boostActive"));
            assertEquals("Boost (40m)", boostVallox.get("profile"));
            assertEquals(74, Json.asInt(boostVallox.get("boostSpeedPct")));
            assertEquals(15.0, Json.asDouble(boostVallox.get("boostTargetTempC")), 0.01);

            // Switching Ventilation to Away cancels Boost cleanly
            assertEquals(200, postJson(http, base + "/api/apartment/ventilation", "{\"home\":false}").statusCode());
            Map<String, Object> afterCancelBoost = Json.asObject(
                    Json.asObject(getJson(http, base + "/api/state").get("apartment")).get("boost"));
            assertEquals("ENABLED", afterCancelBoost.get("state"));

            // Fireplace mode: enabled even while bathroom setpoint is 25.5 (heating), exposes fireplace fans
            HttpResponse<String> startFp = postJson(http, base + "/api/apartment/fireplace", "{}");
            assertEquals(200, startFp.statusCode());
            Map<String, Object> fpResp = Json.parseObject(startFp.body());
            assertEquals("RUNNING", fpResp.get("state"));
            assertEquals("Fireplace 15min", fpResp.get("buttonLabel"));
            Map<String, Object> fpState = getJson(http, base + "/api/state");
            Map<String, Object> fpVallox = Json.asObject(Json.asObject(fpState.get("connections")).get("vallox"));
            assertEquals(Boolean.TRUE, fpVallox.get("fireplaceActive"));
            assertEquals("Fireplace (15m)", fpVallox.get("profile"));
            assertEquals(70, Json.asInt(fpVallox.get("fireplaceSupplyFanPct")));
            assertEquals(40, Json.asInt(fpVallox.get("fireplaceExtractFanPct")));
            // Switching Ventilation to Away cancels Fireplace cleanly
            assertEquals(200, postJson(http, base + "/api/apartment/ventilation", "{\"home\":false}").statusCode());
            Map<String, Object> afterCancelFp = Json.asObject(
                    Json.asObject(getJson(http, base + "/api/state").get("apartment")).get("fireplace"));
            assertEquals("ENABLED", afterCancelFp.get("state"));

            // Smart plug Fireplace API endpoints (GET & POST /api/fireplace/on, /api/fireplace/off, /api/fireplace)
            Map<String, Object> apiFpOn = getJson(http, base + "/api/fireplace/on");
            assertEquals(Boolean.TRUE, apiFpOn.get("ok"));
            assertEquals("RUNNING", apiFpOn.get("state"));
            assertEquals(59, Json.asInt(apiFpOn.get("remainingMinutes")));
            assertEquals(Boolean.TRUE, apiFpOn.get("fireplaceActive"));

            Map<String, Object> apiFpStatus = getJson(http, base + "/api/fireplace");
            assertEquals("RUNNING", apiFpStatus.get("state"));
            assertEquals(Boolean.TRUE, apiFpStatus.get("fireplaceActive"));

            Map<String, Object> apiFpOff = getJson(http, base + "/api/fireplace/off");
            assertEquals(Boolean.TRUE, apiFpOff.get("ok"));
            assertEquals("ENABLED", apiFpOff.get("state"));
            assertEquals(Boolean.FALSE, apiFpOff.get("fireplaceActive"));

            // Also supports POST /api/fireplace with {"enabled": true/false}
            assertEquals(200, postJson(http, base + "/api/fireplace", "{\"enabled\":true}").statusCode());
            assertEquals(59, Json.asInt(getJson(http, base + "/api/fireplace").get("remainingMinutes")));
            assertEquals(200, postJson(http, base + "/api/fireplace", "{\"enabled\":false}").statusCode());
            assertEquals("ENABLED", getJson(http, base + "/api/fireplace").get("state"));

            // Reject out-of-range setpoint (18.0..26.0) and read-only GA writes
            HttpResponse<String> badSp = postJson(http, base + "/api/rooms/elutuba/setpoint", "{\"value\":26.5}");
            assertEquals(400, badSp.statusCode());

            HttpResponse<String> badRo = postJson(http, base + "/api/ga/write", "{\"ga\":\"5/1/6\",\"value\":25.0}");
            assertEquals(400, badRo.statusCode());
        }
    }

    @Test
    void managesTimersCoolingTimersAndValloxSettingsAndTimers() throws Exception {
        try (DemoServer env = new DemoServer()) {
            HttpClient http = env.http;
            String base = env.base;

            // Timer CRUD via REST API
            HttpResponse<String> createTimer = postJson(http, base + "/api/timers",
                    "{\"name\":\"Bath Morning\",\"dpId\":5,\"value\":24.5,\"days\":[\"mon\",\"tue\"],\"hour\":6,\"minute\":45}");
            assertEquals(201, createTimer.statusCode());
            int createdTimerId = Json.asInt(Json.parseObject(createTimer.body()).get("id"));

            HttpResponse<String> toggleTimer = postJson(http, base + "/api/timers/" + createdTimerId + "/enabled",
                    "{\"enabled\":false}");
            assertEquals(200, toggleTimer.statusCode());

            HttpResponse<String> editTimer = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/timers/" + createdTimerId))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(
                                    "{\"name\":\"Bath Morning Edited\",\"dpId\":5,\"value\":23.0,\"days\":[\"mon\",\"wed\"],\"hour\":7,\"minute\":15}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, editTimer.statusCode());

            Map<String, Object> stateAfterEdit = getJson(http, base + "/api/state");
            Map<String, Object> editedTimer = Json.asList(stateAfterEdit.get("timers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == createdTimerId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Bath Morning Edited", editedTimer.get("description"));
            assertEquals(23.0, Json.asDouble(editedTimer.get("targetValue")), 0.01);
            assertEquals("07:15", editedTimer.get("timeFormatted"));
            assertEquals(Boolean.FALSE, editedTimer.get("enabled"));

            HttpResponse<String> delTimer = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/timers/" + createdTimerId)).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delTimer.statusCode());

            HttpResponse<String> badTimer = postJson(http, base + "/api/timers",
                    "{\"name\":\"\",\"dpId\":5,\"value\":24.5,\"days\":[\"mon\"],\"hour\":6,\"minute\":45}");
            assertEquals(400, badTimer.statusCode());

            // App-managed Cooling timer CRUD via /api/cooling-timers (1..59 min)
            HttpResponse<String> createCoolTimer = postJson(http, base + "/api/cooling-timers",
                    "{\"name\":\"Night Cool\",\"durationMinutes\":35,\"days\":[\"mon\",\"fri\"],\"hour\":22,\"minute\":10}");
            assertEquals(201, createCoolTimer.statusCode());
            int coolTimerId = Json.asInt(Json.parseObject(createCoolTimer.body()).get("id"));

            HttpResponse<String> toggleCoolTimer = postJson(http, base + "/api/cooling-timers/" + coolTimerId + "/enabled",
                    "{\"enabled\":false}");
            assertEquals(200, toggleCoolTimer.statusCode());

            HttpResponse<String> editCoolTimer = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/cooling-timers/" + coolTimerId))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(
                                    "{\"name\":\"Night Cool Edited\",\"durationMinutes\":59,\"days\":[\"sat\",\"sun\"],\"hour\":23,\"minute\":5}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, editCoolTimer.statusCode());

            Map<String, Object> coolStateAfterEdit = getJson(http, base + "/api/state");
            Map<String, Object> editedCool = Json.asList(coolStateAfterEdit.get("coolingTimers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == coolTimerId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Night Cool Edited", editedCool.get("description"));
            assertEquals(59, Json.asInt(editedCool.get("durationMinutes")));
            assertEquals("23:05", editedCool.get("timeFormatted"));
            assertEquals(Boolean.FALSE, editedCool.get("enabled"));

            assertEquals(200, http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/cooling-timers/" + coolTimerId)).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());

            // Duration out of 1..59 min range rejected with 400
            assertEquals(400, postJson(http, base + "/api/cooling-timers",
                    "{\"name\":\"Zero\",\"durationMinutes\":0,\"days\":[\"mon\"],\"hour\":12,\"minute\":0}").statusCode());
            assertEquals(400, postJson(http, base + "/api/cooling-timers",
                    "{\"name\":\"Sixty\",\"durationMinutes\":60,\"days\":[\"mon\"],\"hour\":12,\"minute\":0}").statusCode());

            // Vallox Home/Away Target Temperature setting & app-managed timers (5..18 °C)
            HttpResponse<String> setVxTemp = postJson(http, base + "/api/vallox/target-temp", "{\"value\":17.0}");
            assertEquals(200, setVxTemp.statusCode());
            Map<String, Object> vxTempJson = Json.parseObject(setVxTemp.body());
            assertEquals(17.0, Json.asDouble(vxTempJson.get("homeTargetTempC")), 0.01);
            assertEquals(17.0, Json.asDouble(vxTempJson.get("awayTargetTempC")), 0.01);
            assertEquals(400, postJson(http, base + "/api/vallox/target-temp", "{\"value\":4.0}").statusCode());
            assertEquals(400, postJson(http, base + "/api/vallox/target-temp", "{\"value\":19.0}").statusCode());

            // Vallox per-mode settings (Home, Away, Cooling, Fireplace)
            HttpResponse<String> editHomeMode = postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"home\",\"fanSpeedPct\":52,\"targetTempC\":17.0}");
            assertEquals(200, editHomeMode.statusCode());
            assertEquals(52, Json.asInt(Json.parseObject(editHomeMode.body()).get("homeSpeedPct")));
            assertEquals(17.0, Json.asDouble(Json.parseObject(editHomeMode.body()).get("homeTargetTempC")), 0.01);

            HttpResponse<String> editBoostMode = postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"boost\",\"fanSpeedPct\":78,\"targetTempC\":16.5}");
            assertEquals(200, editBoostMode.statusCode());
            Map<String, Object> boostModeJson = Json.parseObject(editBoostMode.body());
            assertEquals(78, Json.asInt(boostModeJson.get("boostSpeedPct")));
            assertEquals(16.5, Json.asDouble(boostModeJson.get("boostTargetTempC")), 0.01);

            HttpResponse<String> editCoolMode = postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"cooling\",\"fanSpeedPct\":60,\"targetTempC\":7.0}");
            assertEquals(200, editCoolMode.statusCode());
            Map<String, Object> coolModeJson = Json.parseObject(editCoolMode.body());
            assertEquals(60, Json.asInt(coolModeJson.get("extraExtractFanPct")));
            assertEquals(60, Json.asInt(coolModeJson.get("extraSupplyFanPct")));
            assertEquals(7.0, Json.asDouble(coolModeJson.get("extraTargetTempC")), 0.01);

            HttpResponse<String> editFpMode = postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"fireplace\",\"extractFanPct\":30,\"supplyFanPct\":75}");
            assertEquals(200, editFpMode.statusCode());
            assertEquals(30, Json.asInt(Json.parseObject(editFpMode.body()).get("fireplaceExtractFanPct")));
            assertEquals(75, Json.asInt(Json.parseObject(editFpMode.body()).get("fireplaceSupplyFanPct")));

            assertEquals(400, postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"unknown\",\"fanSpeedPct\":50}").statusCode());
            assertEquals(400, postJson(http, base + "/api/vallox/mode-settings",
                    "{\"mode\":\"home\",\"fanSpeedPct\":5}").statusCode());

            // Demo starts with 2 Vallox Target Temp timers -> creating a 3rd is rejected with 400
            assertEquals(400, postJson(http, base + "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Third\",\"targetTemp\":16.0,\"days\":[\"mon\"],\"hour\":14,\"minute\":0}").statusCode());

            // Deleting one demo timer frees a slot (max 2) so a new one can be created, edited, toggled, and deleted
            assertEquals(200, http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/vallox-temp-timers/2")).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());

            HttpResponse<String> createVxTimer = postJson(http, base + "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Evening\",\"targetTemp\":16.0,\"days\":[\"mon\",\"fri\"],\"hour\":21,\"minute\":45}");
            assertEquals(201, createVxTimer.statusCode());
            int vxTimerId = Json.asInt(Json.parseObject(createVxTimer.body()).get("id"));

            // Now back at 2 -> another create is rejected with 400, while editing existing succeeds
            assertEquals(400, postJson(http, base + "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Overflow\",\"targetTemp\":16.0,\"days\":[\"mon\"],\"hour\":15,\"minute\":0}").statusCode());

            assertEquals(200, postJson(http, base + "/api/vallox-temp-timers/" + vxTimerId + "/enabled",
                    "{\"enabled\":false}").statusCode());

            assertEquals(200, http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/vallox-temp-timers/" + vxTimerId))
                            .header("Content-Type", "application/json")
                            .PUT(HttpRequest.BodyPublishers.ofString(
                                    "{\"name\":\"Vallox Evening Edited\",\"targetTemp\":15.0,\"days\":[\"sat\",\"sun\"],\"hour\":22,\"minute\":30}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());

            Map<String, Object> vxStateAfterEdit = getJson(http, base + "/api/state");
            Map<String, Object> editedVx = Json.asList(vxStateAfterEdit.get("valloxTempTimers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == vxTimerId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Vallox Evening Edited", editedVx.get("description"));
            assertEquals(15.0, Json.asDouble(editedVx.get("targetTempC")), 0.01);
            assertEquals("22:30", editedVx.get("timeFormatted"));
            assertEquals(Boolean.FALSE, editedVx.get("enabled"));

            assertEquals(200, http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/vallox-temp-timers/" + vxTimerId)).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(400, postJson(http, base + "/api/vallox-temp-timers",
                    "{\"name\":\"Bad Temp\",\"targetTemp\":19.0,\"days\":[\"mon\"],\"hour\":12,\"minute\":0}").statusCode());
        }
    }

    @Test
    void streamsSlimStateIncrementalLogsAndSseLifecycle() throws Exception {
        try (DemoServer env = new DemoServer()) {
            HttpClient http = env.http;
            String base = env.base;
            String uiHash = env.server.uiHash();

            // Slim state & on-demand incremental /api/logs endpoint
            Map<String, Object> slimState = getJson(http, base + "/api/state?slim=1");
            assertNotNull(slimState.get("rooms"));
            assertNotNull(slimState.get("roomTempLog"));
            assertFalse(slimState.containsKey("telegrams"), "Slim state must omit telegrams");
            assertFalse(slimState.containsKey("valloxEvents"), "Slim state must omit valloxEvents");
            assertFalse(slimState.containsKey("appLogs"), "Slim state must omit appLogs");

            Map<String, Object> initialLogs = getJson(http, base + "/api/logs");
            assertTrue(initialLogs.containsKey("tgSeq"));
            assertTrue(initialLogs.containsKey("vxSeq"));
            assertTrue(initialLogs.containsKey("appSeq"));
            assertNotNull(Json.asList(initialLogs.get("telegrams")));
            long tgSeq = ((Number) initialLogs.get("tgSeq")).longValue();
            long vxSeq = ((Number) initialLogs.get("vxSeq")).longValue();
            long appSeq = ((Number) initialLogs.get("appSeq")).longValue();

            // Unchanged cursor returns compact payload without re-sending unchanged log arrays
            Map<String, Object> noNewLogs = getJson(http,
                    base + "/api/logs?tgSeq=" + tgSeq + "&vxSeq=" + vxSeq + "&appSeq=" + appSeq);
            assertFalse(noNewLogs.containsKey("telegrams"));

            // Triggering a write creates a new telegram -> incremental poll returns only the new delta
            assertEquals(200, postJson(http, base + "/api/rooms/elutuba/mode", "{\"home\":true}").statusCode());
            Map<String, Object> deltaLogs = getJson(http,
                    base + "/api/logs?tgSeq=" + tgSeq + "&vxSeq=" + vxSeq + "&appSeq=" + appSeq);
            List<Object> deltaTgs = Json.asList(deltaLogs.get("telegrams"));
            assertNotNull(deltaTgs);
            assertTrue(deltaTgs.size() >= 1);
            assertTrue(((Number) deltaLogs.get("tgSeq")).longValue() > tgSeq);

            // SSE stream delivers slim initial state event (no logs arrays) and /api/events/close releases client immediately
            HttpResponse<java.io.InputStream> sseResp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/events?cid=tab-test-1"))
                            .timeout(Duration.ofSeconds(3))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, sseResp.statusCode());
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8))) {
                String line1 = reader.readLine();
                String line2 = reader.readLine();
                assertEquals("event: state", line1);
                assertNotNull(line2);
                assertTrue(line2.startsWith("data: "));
                Map<String, Object> sseInitial = Json.parseObject(line2.substring("data: ".length()));
                assertFalse(sseInitial.containsKey("telegrams"), "Initial SSE state must omit telegrams");
                assertFalse(sseInitial.containsKey("appLogs"), "Initial SSE state must omit appLogs");
                assertNotNull(sseInitial.get("roomTempLog"), "Initial SSE state must include 7-day roomTempLog");
                Map<String, Object> sseServer = Json.asObject(sseInitial.get("server"));
                assertNotNull(sseServer, "Initial SSE state must include server info");
                assertEquals(1, Json.asInt(sseServer.get("clients")), "Joining SSE client must be counted as active");
                assertEquals(uiHash, sseServer.get("uiHash"), "Initial SSE state must include matching server.uiHash");
                assertTrue(Json.asDouble(sseServer.get("cpuTempC")) > 0.0, "Demo server info must include cpuTempC");
                assertTrue(Json.asInt(sseServer.get("uptimeSeconds")) > 0, "Demo server info must include uptimeSeconds");
                assertTrue(Json.asInt(sseServer.get("freeMemoryMb")) > 0, "Demo server info must include freeMemoryMb");
                assertTrue(Json.asInt(sseServer.get("totalMemoryMb")) > 0, "Demo server info must include totalMemoryMb");
                Map<String, Object> sseConns = Json.asObject(sseInitial.get("connections"));
                Map<String, Object> shelly = Json.asObject(sseConns.get("shelly"));
                assertNotNull(shelly, "Connections must include shelly smart plug info");
                assertEquals(Boolean.TRUE, shelly.get("connected"), "Demo Shelly ping on startup must mark connected");
                Map<String, Object> co2 = Json.asObject(sseConns.get("co2"));
                assertNotNull(co2, "Connections must include CO2 sensor info");
                assertEquals(Boolean.TRUE, co2.get("connected"), "Demo CO2 poll on startup must mark connected");
                assertNotNull(Json.asDouble(co2.get("co2Ppm")), "CO2 info must include latest co2Ppm reading");
                assertNotNull(Json.asDouble(co2.get("tempC")), "CO2 info must include latest tempC reading");
                assertNotNull(Json.asDouble(co2.get("rhPct")), "CO2 info must include latest rhPct reading");
                assertNotNull(Json.asString(co2.get("lastReadAt")), "CO2 info must include lastReadAt timestamp");

                // Explicit disconnect (used when browser tab leaves foreground) releases SSE client immediately
                HttpResponse<String> closeResp = postJson(http, base + "/api/events/close?cid=tab-test-1", "");
                assertEquals(200, closeResp.statusCode());
                assertEquals(Boolean.TRUE, Json.parseObject(closeResp.body()).get("closed"));
                assertEquals(0, env.sse.clientCount());
            }
        }
    }

    @Test
    void controlsAutomaticCo2AndFireplaceAutoModeToggles() throws Exception {
        try (DemoServer env = new DemoServer()) {
            HttpClient http = env.http;
            String base = env.base;

            // Automatic CO2 mode control toggle API
            HttpResponse<String> badAutoResp = postJson(http, base + "/api/apartment/co2-auto", "{}");
            assertEquals(400, badAutoResp.statusCode());

            HttpResponse<String> enableAutoResp = postJson(http, base + "/api/apartment/co2-auto", "{\"enabled\":true}");
            assertEquals(200, enableAutoResp.statusCode());
            Map<String, Object> enabledBody = Json.parseObject(enableAutoResp.body());
            assertEquals(Boolean.TRUE, enabledBody.get("ok"));
            assertEquals(Boolean.TRUE, enabledBody.get("enabled"));
            assertEquals(Boolean.FALSE, enabledBody.get("paused"));
            assertEquals("Auto", enabledBody.get("pillLabel"));

            Map<String, Object> stateWithAuto = getJson(http, base + "/api/state?slim=1");
            Map<String, Object> autoInState = Json.asObject(
                    Json.asObject(stateWithAuto.get("apartment")).get("co2Auto"));
            assertEquals(Boolean.TRUE, autoInState.get("enabled"));
            assertEquals("Auto", autoInState.get("pillLabel"));

            HttpResponse<String> disableAutoResp = postJson(http, base + "/api/apartment/co2-auto", "{\"enabled\":false}");
            assertEquals(200, disableAutoResp.statusCode());
            assertEquals(Boolean.FALSE, Json.parseObject(disableAutoResp.body()).get("enabled"));

            // Automatic Fireplace mode toggle API and gating of /api/fireplace/* commands
            assertEquals(400, postJson(http, base + "/api/apartment/fireplace-auto", "{}").statusCode());

            // Defaults to enabled in state snapshot
            Map<String, Object> stateDefaultFpAuto = getJson(http, base + "/api/state?slim=1");
            Map<String, Object> fpAutoDefault = Json.asObject(
                    Json.asObject(stateDefaultFpAuto.get("apartment")).get("fireplaceAuto"));
            assertEquals(Boolean.TRUE, fpAutoDefault.get("enabled"));

            // Disable Automatic Fireplace mode
            HttpResponse<String> disableFpAutoResp = postJson(
                    http, base + "/api/apartment/fireplace-auto", "{\"enabled\":false}");
            assertEquals(200, disableFpAutoResp.statusCode());
            assertEquals(Boolean.FALSE, Json.parseObject(disableFpAutoResp.body()).get("enabled"));
            assertEquals(Boolean.FALSE, getJson(http, base + "/api/fireplace").get("automaticEnabled"));

            // GET /api/fireplace/on and POST /api/fireplace {"enabled":true} are ignored when disabled
            Map<String, Object> ignoredOnGet = getJson(http, base + "/api/fireplace/on");
            assertEquals(Boolean.TRUE, ignoredOnGet.get("ok"));
            assertEquals(Boolean.FALSE, ignoredOnGet.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOnGet.get("ignored"));
            assertEquals(Boolean.FALSE, ignoredOnGet.get("fireplaceActive"));
            assertFalse(ignoredOnGet.containsKey("durationMinutes"));

            HttpResponse<String> ignoredOnPostResp = postJson(http, base + "/api/fireplace", "{\"enabled\":true}");
            assertEquals(200, ignoredOnPostResp.statusCode());
            Map<String, Object> ignoredOnPost = Json.parseObject(ignoredOnPostResp.body());
            assertEquals(Boolean.FALSE, ignoredOnPost.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOnPost.get("ignored"));
            assertEquals(Boolean.FALSE, ignoredOnPost.get("fireplaceActive"));

            // Manual UI Fireplace button still activates Fireplace while Automatic Fireplace mode is disabled
            assertEquals(200, postJson(http, base + "/api/apartment/fireplace", "{}").statusCode());
            assertEquals(Boolean.TRUE, getJson(http, base + "/api/fireplace").get("fireplaceActive"));

            // GET /api/fireplace/off and POST /api/fireplace {"enabled":false} are ignored while disabled
            Map<String, Object> ignoredOffGet = getJson(http, base + "/api/fireplace/off");
            assertEquals(Boolean.FALSE, ignoredOffGet.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOffGet.get("ignored"));
            assertEquals(Boolean.TRUE, ignoredOffGet.get("fireplaceActive"));

            HttpResponse<String> ignoredOffPostResp = postJson(http, base + "/api/fireplace", "{\"enabled\":false}");
            assertEquals(200, ignoredOffPostResp.statusCode());
            Map<String, Object> ignoredOffPost = Json.parseObject(ignoredOffPostResp.body());
            assertEquals(Boolean.FALSE, ignoredOffPost.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOffPost.get("ignored"));
            assertEquals(Boolean.TRUE, ignoredOffPost.get("fireplaceActive"));

            // Re-enable Automatic Fireplace mode -> API commands are accepted again
            HttpResponse<String> enableFpAutoResp = postJson(
                    http, base + "/api/apartment/fireplace-auto", "{\"enabled\":true}");
            assertEquals(200, enableFpAutoResp.statusCode());
            assertEquals(Boolean.TRUE, Json.parseObject(enableFpAutoResp.body()).get("enabled"));

            Map<String, Object> acceptedOff = getJson(http, base + "/api/fireplace/off");
            assertEquals(Boolean.TRUE, acceptedOff.get("accepted"));
            assertEquals(Boolean.FALSE, acceptedOff.get("ignored"));
            assertEquals(Boolean.FALSE, acceptedOff.get("fireplaceActive"));

            Map<String, Object> acceptedOn = getJson(http, base + "/api/fireplace/on");
            assertEquals(Boolean.TRUE, acceptedOn.get("accepted"));
            assertEquals(Boolean.FALSE, acceptedOn.get("ignored"));
            assertEquals(Boolean.TRUE, acceptedOn.get("fireplaceActive"));
            assertEquals(59, Json.asInt(acceptedOn.get("durationMinutes")));

            assertEquals(200, getStatus(http, base + "/api/fireplace/off"));
        }
    }

    @Test
    void fireplaceApiOnEnforcesOutdoorTemperatureAboveZeroGuardOverHttp() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        ee.knx.vallox.DemoValloxClient vallox = new ee.knx.vallox.DemoValloxClient("127.0.0.1", 80);
        vallox.setOutdoorAirTempC(-1.5);

        try (SseHub sse = new SseHub();
             ApartmentController controller = ApartmentController.builder(cfg, sse)
                     .valloxClient(vallox)
                     .build();
             WebServer server = new WebServer("127.0.0.1", 0, controller, sse)) {

            controller.start();
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            HttpClient http = HttpClient.newHttpClient();

            // Automatic Fireplace mode is ON, outdoor temp = -1.5 °C -> GET /api/fireplace/on ignored
            Map<String, Object> coldGetOn = getJson(http, base + "/api/fireplace/on");
            assertEquals(Boolean.TRUE, coldGetOn.get("ok"));
            assertEquals(Boolean.FALSE, coldGetOn.get("accepted"));
            assertEquals(Boolean.TRUE, coldGetOn.get("ignored"));
            assertEquals(Boolean.FALSE, coldGetOn.get("fireplaceActive"));
            assertFalse(coldGetOn.containsKey("durationMinutes"));
            assertTrue(String.valueOf(coldGetOn.get("reason")).contains("-1.5 °C"));

            // POST /api/fireplace {"enabled": true} at 0.0 °C -> ignored
            vallox.setOutdoorAirTempC(0.0);
            controller.valloxService().pollQuietly();
            HttpResponse<String> zeroPostOnResp = postJson(http, base + "/api/fireplace", "{\"enabled\":true}");
            assertEquals(200, zeroPostOnResp.statusCode());
            Map<String, Object> zeroPostOn = Json.parseObject(zeroPostOnResp.body());
            assertEquals(Boolean.FALSE, zeroPostOn.get("accepted"));
            assertEquals(Boolean.TRUE, zeroPostOn.get("ignored"));
            assertEquals(Boolean.FALSE, zeroPostOn.get("fireplaceActive"));
            assertTrue(String.valueOf(zeroPostOn.get("reason")).contains("0.0 °C"));

            // Above 0 °C (0.1 °C) -> accepted
            vallox.setOutdoorAirTempC(0.1);
            controller.valloxService().pollQuietly();
            Map<String, Object> warmGetOn = getJson(http, base + "/api/fireplace/on");
            assertEquals(Boolean.TRUE, warmGetOn.get("accepted"));
            assertEquals(Boolean.FALSE, warmGetOn.get("ignored"));
            assertEquals(Boolean.TRUE, warmGetOn.get("fireplaceActive"));
            assertEquals(59, Json.asInt(warmGetOn.get("durationMinutes")));
            assertFalse(warmGetOn.containsKey("reason"));

            // Temp drops to -3.0 °C while active -> GET /api/fireplace/off is STILL accepted
            vallox.setOutdoorAirTempC(-3.0);
            controller.valloxService().pollQuietly();
            Map<String, Object> coldGetOff = getJson(http, base + "/api/fireplace/off");
            assertEquals(Boolean.TRUE, coldGetOff.get("accepted"));
            assertEquals(Boolean.FALSE, coldGetOff.get("ignored"));
            assertEquals(Boolean.FALSE, coldGetOff.get("fireplaceActive"));
        }
    }

    private static int getStatus(HttpClient http, String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static Map<String, Object> getJson(HttpClient http, String url) throws Exception {
        HttpResponse<String> resp = http.send(
                HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, resp.statusCode());
        return Json.parseObject(resp.body());
    }

    private static HttpResponse<String> postJson(HttpClient http, String url, String json) throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
