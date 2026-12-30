package ee.knx.web;

import com.sun.net.httpserver.Headers;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class WebServerIntegrationTest {

    private record TestResponse(int statusCode, Headers headers, String body, byte[] rawBody) {
        String header(String name) {
            return headers.getFirst(name);
        }
    }

    private static final class SseStream implements AutoCloseable {
        final int statusCode;
        final InputStream body;
        private final Thread worker;

        SseStream(int statusCode, InputStream body, Thread worker) {
            this.statusCode = statusCode;
            this.body = body;
            this.worker = worker;
        }

        @Override
        public void close() throws IOException {
            body.close();
            try {
                worker.join(3000);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class DemoServer implements AutoCloseable {
        final SseHub sse;
        final ApartmentController controller;
        final WebRouter server;

        DemoServer() throws Exception {
            AppConfig cfg = new AppConfig(
                    "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                    "127.0.0.1", 0, 30, true
            );
            this.sse = new SseHub();
            StaticAssetHandler staticAssets = new StaticAssetHandler();
            this.controller = ApartmentController.builder(cfg, sse)
                    .serverEndpointReader(() -> "192.168.0.72")
                    .uiHash(staticAssets.uiHash())
                    .build();
            this.server = new WebRouter(controller, sse, staticAssets);
            this.controller.start();
        }

        @Override
        public void close() {
            controller.close();
            sse.close();
        }
    }

    @Test
    void servesStaticUiAssetsEtagHeadAndRejectsDirectoriesAndTraversal() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Static HTML, CSS, and ES modules
            TestResponse htmlResp = get(server, "/");
            assertEquals(200, htmlResp.statusCode());
            assertTrue(htmlResp.body().contains("KNX Apartment"));
            assertTrue(htmlResp.body().contains("/js/main.js"));
            String uiHash = server.uiHash();
            assertNotNull(uiHash);
            assertTrue(uiHash.matches("[0-9a-f]{16}"), "Expected 16-char hex uiHash, got: " + uiHash);
            assertTrue(htmlResp.body().contains("<meta name=\"ui-version\" content=\"" + uiHash + "\">"));
            assertTrue(htmlResp.body().contains("/js/main.js?v=" + uiHash));
            assertFalse(htmlResp.body().contains("__UI_HASH__"));

            for (String asset : StaticAssetHandler.STATIC_ALLOWLIST) {
                TestResponse assetResp = get(server, asset);
                assertEquals(200, assetResp.statusCode(), "Expected 200 for " + asset);
            }

            // Every /css/*.css and /js/*.js reference in index.html must be versioned with ?v=<uiHash> and allowlisted
            Matcher assetAttrMatcher = Pattern.compile("(?:href|src)=\"(/(?:css|js)/[^\"]+)\"").matcher(htmlResp.body());
            int versionedRefs = 0;
            while (assetAttrMatcher.find()) {
                String ref = assetAttrMatcher.group(1);
                String expectedSuffix = "?v=" + uiHash;
                assertTrue(ref.endsWith(expectedSuffix),
                        "Expected versioned asset reference ending in " + expectedSuffix + ", got: " + ref);
                String rawPath = ref.substring(0, ref.length() - expectedSuffix.length());
                assertTrue(StaticAssetHandler.STATIC_ALLOWLIST.contains(rawPath),
                        "Asset referenced in index.html is missing from STATIC_ALLOWLIST: " + rawPath);
                versionedRefs++;
            }
            assertTrue(versionedRefs >= 2, "Expected at least CSS and JS references in index.html");

            // Directory paths must return 404 (never directory listing or empty 200)
            for (String dirPath : List.of("/js", "/js/", "/css", "/css/")) {
                TestResponse dirResp = get(server, dirPath);
                assertEquals(404, dirResp.statusCode(), "Expected 404 for directory path " + dirPath);
            }

            // ETag conditional GET returns 304 Not Modified; HEAD returns 200 with Content-Length
            String indexEtag = htmlResp.header("ETag");
            assertNotNull(indexEtag, "Static assets must include ETag");
            TestResponse notModResp = send(server, "GET", "/", Map.of("If-None-Match", indexEtag), null);
            assertEquals(304, notModResp.statusCode());

            TestResponse headResp = send(server, "HEAD", "/js/main.js", Map.of(), null);
            assertEquals(200, headResp.statusCode());
            assertTrue(Long.parseLong(headResp.header("Content-Length") != null
                    ? headResp.header("Content-Length") : "0") > 0);
            assertTrue(headResp.body().isEmpty());

            // Room mode toggle, passive GA protection, health check, HEAD, error codes
            TestResponse health = get(server, "/api/health");
            assertEquals(200, health.statusCode());

            TestResponse roomMode = postJson(server, "/api/rooms/elutuba/mode", "{\"home\":false}");
            assertEquals(200, roomMode.statusCode());
            assertEquals(404, postJson(server, "/api/rooms/kitchen/mode", "{\"home\":true}").statusCode());
            assertEquals(404, postJson(server, "/api/rooms/elutuba/bogus", "{}").statusCode());

            // Passive-only Bathroom GAs reject manual bus read with 400
            assertEquals(400, postJson(server, "/api/ga/read", "{\"ga\":\"5/1/5\"}").statusCode());
            assertEquals(400, postJson(server, "/api/ga/read", "{\"ga\":\"5/1/1\"}").statusCode());
            assertEquals(200, postJson(server, "/api/ga/read", "{}").statusCode());

            assertEquals(400, postJson(server, "/api/timers/notanumber/enabled", "{\"enabled\":true}").statusCode());
            assertEquals(404, getStatus(server, "/api/unknown"));
            assertEquals(404, getStatus(server, "/missing-asset.js"));
            assertEquals(405, postJson(server, "/index.html", "{}").statusCode());
            assertEquals(200, send(server, "HEAD", "/index.html", Map.of(), null).statusCode());

            // Path traversal with unnormalized '..' returns 400 Bad Request
            TestResponse traversal = get(server, "/../secret.json");
            assertEquals(400, traversal.statusCode(),
                    "Expected 400 Bad Request for path traversal, got: " + traversal.statusCode());
        }
    }

    @Test
    void staticAllowlistMatchesAllFilesInStaticResourcesDirectory() throws Exception {
        Path staticRoot = Path.of("target/classes/static");
        Set<String> onDisk = new TreeSet<>();
        try (Stream<Path> walk = Files.walk(staticRoot)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .forEach(p -> {
                        String rel = "/" + staticRoot.relativize(p).toString().replace('\\', '/');
                        onDisk.add(rel);
                    });
        }
        assertEquals(onDisk, new TreeSet<>(StaticAssetHandler.STATIC_ALLOWLIST),
                "StaticAssetHandler.STATIC_ALLOWLIST must stay in sync with packaged static assets");
    }

    @Test
    void injectUiHashVersionsAnyCssAndJsAssetsIncludingSubdirectories() {
        String raw = """
                <meta name="ui-version" content="__UI_HASH__">
                <link rel="icon" href="/favicon.svg">
                <link rel="stylesheet" href="/css/tokens.css">
                <link rel="stylesheet" href="/css/components/modal.css">
                <link rel="stylesheet" href="/css/already.css?v=old">
                <script type="module" src="/js/core/main.js"></script>
                """;
        String rendered = StaticAssetHandler.injectUiHashIntoIndexHtml(raw, "0123456789abcdef");

        assertTrue(rendered.contains("content=\"0123456789abcdef\""));
        assertTrue(rendered.contains("href=\"/favicon.svg\""));
        assertTrue(rendered.contains("href=\"/css/tokens.css?v=0123456789abcdef\""));
        assertTrue(rendered.contains("href=\"/css/components/modal.css?v=0123456789abcdef\""));
        assertTrue(rendered.contains("href=\"/css/already.css?v=old\""));
        assertTrue(rendered.contains("src=\"/js/core/main.js?v=0123456789abcdef\""));
    }

    @Test
    void versionsRelativeJsImportsAndSetsImmutableCacheControlForMatchingVersion() throws Exception {
        String jsSample = """
                import { a } from "./core/api.js";
                import {
                  b
                } from "../core/dom.js";
                import { c } from "./already.js?v=old";
                const note = "not from ./plain.txt";
                """;
        String renderedJs = StaticAssetHandler.injectUiHashIntoJsModule(jsSample, "0123456789abcdef");
        assertTrue(renderedJs.contains("from \"./core/api.js?v=0123456789abcdef\""));
        assertTrue(renderedJs.contains("from \"../core/dom.js?v=0123456789abcdef\""));
        assertTrue(renderedJs.contains("from \"./already.js?v=old\""));
        assertTrue(renderedJs.contains("not from ./plain.txt"));

        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;
            String uiHash = server.uiHash();

            // index.html always uses no-cache, even if ?v=<uiHash> is supplied
            assertEquals("no-cache", get(server, "/").header("Cache-Control"));
            assertEquals("no-cache", get(server, "/index.html?v=" + uiHash).header("Cache-Control"));

            // Versioned CSS and JS with matching ?v=<uiHash> are cached as 1-year immutable
            TestResponse versionedCss = get(server, "/css/tokens.css?v=" + uiHash);
            assertEquals(200, versionedCss.statusCode());
            assertEquals("public, max-age=31536000, immutable", versionedCss.header("Cache-Control"));

            TestResponse versionedJs = get(server, "/js/main.js?v=" + uiHash);
            assertEquals(200, versionedJs.statusCode());
            assertEquals("public, max-age=31536000, immutable", versionedJs.header("Cache-Control"));
            assertTrue(versionedJs.body().contains("from \"./core/api.js?v=" + uiHash + "\""),
                    "Relative ES module imports must be versioned with ?v=<uiHash>");

            // Every relative ES import across all served /js/*.js files must carry ?v=<uiHash>
            Pattern importSpec = Pattern.compile("from\\s+[\"'](\\.\\.?/[^\"']+)[\"']");
            for (String asset : StaticAssetHandler.STATIC_ALLOWLIST) {
                if (!asset.startsWith("/js/") || !asset.endsWith(".js")) {
                    continue;
                }
                TestResponse jsResp = get(server, asset + "?v=" + uiHash);
                assertEquals(200, jsResp.statusCode());
                assertEquals("public, max-age=31536000, immutable", jsResp.header("Cache-Control"));
                Matcher m = importSpec.matcher(jsResp.body());
                while (m.find()) {
                    assertTrue(m.group(1).endsWith(".js?v=" + uiHash),
                            "Unversioned ES import in " + asset + ": " + m.group(1));
                }
            }

            // Unversioned or stale-version CSS/JS falls back safely to no-cache
            assertEquals("no-cache", get(server, "/js/main.js").header("Cache-Control"));
            assertEquals("no-cache", get(server, "/js/main.js?v=0000000000000000").header("Cache-Control"));

            // Unversioned favicon caches for 24h; versioned favicon is immutable
            assertEquals("public, max-age=86400", get(server, "/favicon.svg").header("Cache-Control"));
            assertEquals("public, max-age=31536000, immutable",
                    get(server, "/favicon.svg?v=" + uiHash).header("Cache-Control"));

            // PWA manifest, service worker, and PNG icons serve expected types & cache policy
            TestResponse manifestResp = get(server, "/manifest.webmanifest");
            assertEquals(200, manifestResp.statusCode());
            assertEquals("application/manifest+json; charset=utf-8", manifestResp.header("Content-Type"));
            assertEquals("no-cache", manifestResp.header("Cache-Control"));
            assertTrue(manifestResp.body().contains("\"display\": \"standalone\""));

            TestResponse swResp = get(server, "/sw.js");
            assertEquals(200, swResp.statusCode());
            assertEquals("application/javascript; charset=utf-8", swResp.header("Content-Type"));
            assertEquals("no-cache", swResp.header("Cache-Control"));
            assertTrue(swResp.body().contains("Not in home network"));

            TestResponse iconResp = get(server, "/icon-192.png");
            assertEquals(200, iconResp.statusCode());
            assertEquals("image/png", iconResp.header("Content-Type"));
            assertEquals("public, max-age=86400", iconResp.header("Cache-Control"));
        }
    }

    @Test
    void servesPrecompressedGzipStaticAssetsWithVaryAndDistinctEtags() throws Exception {
        assertTrue(HttpIO.acceptsGzip(List.of("gzip, deflate, br")));
        assertTrue(HttpIO.acceptsGzip(List.of("br;q=1.0, gzip;q=0.8")));
        assertTrue(HttpIO.acceptsGzip(List.of("x-gzip")));
        assertTrue(HttpIO.acceptsGzip(List.of("*;q=0.5")));
        assertFalse(HttpIO.acceptsGzip(List.of("gzip;q=0")));
        assertFalse(HttpIO.acceptsGzip(List.of("gzip;q=0, *;q=0.5")));
        assertFalse(HttpIO.acceptsGzip(List.of("identity")));
        assertFalse(HttpIO.acceptsGzip(List.of()));
        assertFalse(HttpIO.acceptsGzip(null));

        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Uncompressed request still includes Vary: Accept-Encoding and raw ETag
            TestResponse rawResp = get(server, "/js/main.js");
            assertEquals(200, rawResp.statusCode());
            assertNull(rawResp.header("Content-Encoding"));
            assertEquals("Accept-Encoding", rawResp.header("Vary"));
            String rawEtag = rawResp.header("ETag");
            assertNotNull(rawEtag);
            assertFalse(rawEtag.endsWith("-gzip\""));

            // Gzip-capable request receives smaller pre-compressed body and distinct -gzip ETag
            TestResponse gzResp = send(server, "GET", "/js/main.js",
                    Map.of("Accept-Encoding", "gzip, deflate, br"), null);
            assertEquals(200, gzResp.statusCode());
            assertEquals("gzip", gzResp.header("Content-Encoding"));
            assertEquals("Accept-Encoding", gzResp.header("Vary"));
            String gzEtag = gzResp.header("ETag");
            assertNotNull(gzEtag);
            assertTrue(gzEtag.endsWith("-gzip\""), "Expected distinct gzip ETag, got: " + gzEtag);
            assertNotEquals(rawEtag, gzEtag);
            assertTrue(gzResp.rawBody().length < rawResp.rawBody().length,
                    "Expected gzipped asset (" + gzResp.rawBody().length
                            + "B) to be smaller than raw (" + rawResp.rawBody().length + "B)");

            byte[] decompressed;
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gzResp.rawBody()))) {
                decompressed = gis.readAllBytes();
            }
            assertArrayEquals(rawResp.rawBody(), decompressed, "Gzipped asset must decompress to exact raw bytes");

            // Conditional GET with matching gzip ETag returns 304 Not Modified
            TestResponse gz304 = send(server, "GET", "/js/main.js",
                    Map.of("Accept-Encoding", "gzip", "If-None-Match", gzEtag), null);
            assertEquals(304, gz304.statusCode());
            assertEquals(gzEtag, gz304.header("ETag"));
            assertEquals("Accept-Encoding", gz304.header("Vary"));
            assertEquals(0, gz304.rawBody().length);

            // Conditional GET with mismatched representation ETag returns 200 (never 304)
            TestResponse mismatched1 = send(server, "GET", "/js/main.js",
                    Map.of("Accept-Encoding", "gzip", "If-None-Match", rawEtag), null);
            assertEquals(200, mismatched1.statusCode());
            assertEquals("gzip", mismatched1.header("Content-Encoding"));

            TestResponse mismatched2 = send(server, "GET", "/js/main.js",
                    Map.of("If-None-Match", gzEtag), null);
            assertEquals(200, mismatched2.statusCode());
            assertNull(mismatched2.header("Content-Encoding"));
            assertEquals(rawEtag, mismatched2.header("ETag"));

            // HEAD with Accept-Encoding: gzip reports compressed Content-Length with empty body
            TestResponse gzHead = send(server, "HEAD", "/js/main.js",
                    Map.of("Accept-Encoding", "gzip"), null);
            assertEquals(200, gzHead.statusCode());
            assertEquals("gzip", gzHead.header("Content-Encoding"));
            assertEquals(String.valueOf(gzResp.rawBody().length), gzHead.header("Content-Length"));
            assertEquals(0, gzHead.rawBody().length);

            // Explicit gzip;q=0 falls back to uncompressed
            TestResponse qZero = send(server, "GET", "/js/main.js",
                    Map.of("Accept-Encoding", "gzip;q=0"), null);
            assertEquals(200, qZero.statusCode());
            assertNull(qZero.header("Content-Encoding"));
            assertArrayEquals(rawResp.rawBody(), qZero.rawBody());
        }
    }

    @Test
    void gzipsLargeJsonRestResponsesAboveThresholdAndLeavesSmallPayloadsRaw() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Large JSON payload (/api/state?slim=1) without Accept-Encoding stays raw with Vary
            TestResponse rawState = get(server, "/api/state?slim=1");
            assertEquals(200, rawState.statusCode());
            assertTrue(rawState.rawBody().length >= HttpIO.GZIP_MIN_BYTES);
            assertNull(rawState.header("Content-Encoding"));
            assertEquals("Accept-Encoding", rawState.header("Vary"));

            // Large JSON payload with Accept-Encoding: gzip is compressed and round-trips to valid JSON
            TestResponse gzState = send(server, "GET", "/api/state?slim=1",
                    Map.of("Accept-Encoding", "gzip, deflate"), null);
            assertEquals(200, gzState.statusCode());
            assertEquals("gzip", gzState.header("Content-Encoding"));
            assertEquals("Accept-Encoding", gzState.header("Vary"));
            assertTrue(gzState.rawBody().length < rawState.rawBody().length / 2,
                    "Expected gzipped /api/state?slim=1 (" + gzState.rawBody().length
                            + "B) to be well under half of raw (" + rawState.rawBody().length + "B)");

            String decompressedJson;
            try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(gzState.rawBody()))) {
                decompressedJson = new String(gis.readAllBytes(), StandardCharsets.UTF_8);
            }
            Map<String, Object> parsed = Json.parseObject(decompressedJson);
            assertEquals("demo", parsed.get("mode"));
            assertNotNull(parsed.get("roomTempLog"));

            // Explicit gzip;q=0 on large JSON stays raw
            TestResponse qZeroState = send(server, "GET", "/api/state?slim=1",
                    Map.of("Accept-Encoding", "gzip;q=0"), null);
            assertEquals(200, qZeroState.statusCode());
            assertNull(qZeroState.header("Content-Encoding"));
            assertEquals("demo", Json.parseObject(qZeroState.body()).get("mode"));

            // Small JSON payloads (< 1024B) such as /api/health stay uncompressed even when client accepts gzip
            TestResponse health = send(server, "GET", "/api/health",
                    Map.of("Accept-Encoding", "gzip, deflate"), null);
            assertEquals(200, health.statusCode());
            assertTrue(health.rawBody().length < HttpIO.GZIP_MIN_BYTES);
            assertNull(health.header("Content-Encoding"));
            assertNull(health.header("Vary"));
            assertEquals("ok", Json.parseObject(health.body()).get("status"));
        }
    }

    @Test
    void sseReconnectUsesBootIdAndTempRevCursorToAvoidResendingFullRoomTempLog() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // 1. Cold SSE connect receives full 7-day roomTempLog + bootId + roomTempLogRev
            String coldLine;
            try (SseStream coldSse = openSse(server, "/api/events?cid=cursor-1")) {
                assertEquals(200, coldSse.statusCode);
                coldLine = readInitialStateDataLine(coldSse);
                env.sse.unregisterById("cursor-1");
            }
            Map<String, Object> coldState = Json.parseObject(coldLine);
            String bootId = String.valueOf(Json.asObject(coldState.get("server")).get("bootId"));
            assertNotNull(bootId);
            assertFalse(bootId.isBlank());
            long rev1 = ((Number) coldState.get("roomTempLogRev")).longValue();
            assertTrue(rev1 > 0L, "Expected positive roomTempLogRev after demo init");
            List<Object> fullLog = Json.asList(coldState.get("roomTempLog"));
            assertTrue(fullLog.size() > 100, "Cold connect must include full 7-day roomTempLog");
            assertFalse(coldState.containsKey("roomTempLogDelta"));

            // 2. Reconnect with same bootId + tempRev when unchanged omits roomTempLog and roomTempLogDelta
            String unchangedLine;
            try (SseStream sameSse = openSse(
                    server, "/api/events?cid=cursor-2&bootId=" + bootId + "&tempRev=" + rev1)) {
                assertEquals(200, sameSse.statusCode);
                unchangedLine = readInitialStateDataLine(sameSse);
                env.sse.unregisterById("cursor-2");
            }
            Map<String, Object> unchangedState = Json.parseObject(unchangedLine);
            assertFalse(unchangedState.containsKey("roomTempLog"), "Unchanged cursor reconnect must omit full log");
            assertFalse(unchangedState.containsKey("roomTempLogDelta"), "Unchanged cursor reconnect must omit delta");
            assertEquals(rev1, ((Number) unchangedState.get("roomTempLogRev")).longValue());
            assertTrue(unchangedLine.length() < coldLine.length() / 4,
                    "Expected unchanged cursor SSE payload (" + unchangedLine.length()
                            + " chars) to be much smaller than cold load (" + coldLine.length() + " chars)");

            // 3. Also supported on /api/state?slim=1 fallback
            Map<String, Object> slimUnchanged = getJson(
                    server, "/api/state?slim=1&bootId=" + bootId + "&tempRev=" + rev1);
            assertFalse(slimUnchanged.containsKey("roomTempLog"));
            assertFalse(slimUnchanged.containsKey("roomTempLogDelta"));
            assertEquals(rev1, ((Number) slimUnchanged.get("roomTempLogRev")).longValue());

            // 4. Advance temp log via a room temp KNX frame; reconnect with old rev1 receives compact delta only
            env.controller.onKnxFrame(new ee.knx.knx.CemiFrame(
                    ee.knx.knx.CemiFrame.L_DATA_IND, false,
                    ee.knx.knx.PhysicalAddress.fromBytes((byte) 0x11, (byte) 0x0C),
                    ee.knx.knx.GroupAddress.parse("5/2/1"),
                    ee.knx.knx.CemiFrame.APCI_GROUP_WRITE, 0,
                    ee.knx.knx.DptCodec.encodeDpt9(23.4)));

            String deltaLine;
            try (SseStream deltaSse = openSse(
                    server, "/api/events?cid=cursor-3&bootId=" + bootId + "&tempRev=" + rev1)) {
                assertEquals(200, deltaSse.statusCode);
                deltaLine = readInitialStateDataLine(deltaSse);
                env.sse.unregisterById("cursor-3");
            }
            Map<String, Object> deltaState = Json.parseObject(deltaLine);
            assertFalse(deltaState.containsKey("roomTempLog"), "Delta reconnect must not resend full 7-day log");
            List<Object> deltaSamples = Json.asList(deltaState.get("roomTempLogDelta"));
            assertEquals(1, deltaSamples.size(), "Expected single changed 10-minute bucket in roomTempLogDelta");
            long rev2 = ((Number) deltaState.get("roomTempLogRev")).longValue();
            assertTrue(rev2 > rev1, "Expected roomTempLogRev to advance after temp reading");

            // 5. Mismatched bootId (server restart) or out-of-range tempRev falls back cleanly to full roomTempLog
            String restartLine;
            try (SseStream restartSse = openSse(
                    server, "/api/events?cid=cursor-4&bootId=previous-boot-id&tempRev=" + rev2)) {
                assertEquals(200, restartSse.statusCode);
                restartLine = readInitialStateDataLine(restartSse);
                env.sse.unregisterById("cursor-4");
            }
            Map<String, Object> restartState = Json.parseObject(restartLine);
            assertEquals(fullLog.size(), Json.asList(restartState.get("roomTempLog")).size());
            assertFalse(restartState.containsKey("roomTempLogDelta"));

            String outOfRangeLine;
            try (SseStream outOfRangeSse = openSse(
                    server, "/api/events?cid=cursor-5&bootId=" + bootId + "&tempRev=" + (rev2 + 500))) {
                assertEquals(200, outOfRangeSse.statusCode);
                outOfRangeLine = readInitialStateDataLine(outOfRangeSse);
                env.sse.unregisterById("cursor-5");
            }
            Map<String, Object> outOfRangeState = Json.parseObject(outOfRangeLine);
            assertEquals(fullLog.size(), Json.asList(outOfRangeState.get("roomTempLog")).size());
            assertFalse(outOfRangeState.containsKey("roomTempLogDelta"));
        }
    }

    @Test
    void sseStreamsCompactSectionPatchesInsteadOfFullStateAfterInitialSnapshot() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            try (SseStream sse1 = openSse(server, "/api/events?cid=patch-1")) {
                assertEquals(200, sse1.statusCode);
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(sse1.body, StandardCharsets.UTF_8));
                // Drain initial full state event (event + data + blank separator line)
                assertEquals("event: state", reader.readLine());
                String initialData = reader.readLine();
                assertNotNull(initialData);
                assertTrue(initialData.startsWith("data: "));
                assertEquals("", reader.readLine());

                // 1. Opening a second client should push ONLY a tiny server statePatch (clients=2) to sse1
                try (SseStream sse2 = openSse(server, "/api/events?cid=patch-2")) {
                    assertEquals(200, sse2.statusCode);
                    String evName = reader.readLine();
                    String evData = reader.readLine();
                    assertEquals("event: statePatch", evName);
                    assertNotNull(evData);
                    assertTrue(evData.startsWith("data: "));
                    assertEquals("", reader.readLine());
                    Map<String, Object> serverPatch = Json.parseObject(evData.substring("data: ".length()));
                    assertEquals(2, Json.asInt(Json.asObject(serverPatch.get("server")).get("clients")));
                    assertFalse(serverPatch.containsKey("rooms"), "Client join patch must omit unchanged rooms");
                    assertFalse(serverPatch.containsKey("timers"), "Client join patch must omit unchanged timers");
                    assertFalse(serverPatch.containsKey("connections"),
                            "Client join patch must omit unchanged connections");

                    env.sse.unregisterById("patch-2");
                }
                // Drain disconnect server patch (clients=1)
                assertEquals("event: statePatch", reader.readLine());
                String leaveData = reader.readLine();
                assertNotNull(leaveData);
                assertEquals(1, Json.asInt(Json.asObject(
                        Json.parseObject(leaveData.substring("data: ".length())).get("server")).get("clients")));
                assertEquals("", reader.readLine());

                // 2. Updating a room setpoint pushes ONLY rooms (+ apartment if heating changed), never timers/server
                assertEquals(200, postJson(server, "/api/rooms/elutuba/setpoint", "{\"value\":21.0}").statusCode());
                String spEvName = reader.readLine();
                String spEvData = reader.readLine();
                assertEquals("event: statePatch", spEvName);
                assertNotNull(spEvData);
                assertTrue(spEvData.startsWith("data: "));
                assertEquals("", reader.readLine());
                Map<String, Object> roomsPatch = Json.parseObject(spEvData.substring("data: ".length()));
                assertTrue(roomsPatch.containsKey("rooms"), "Setpoint edit must emit rooms patch");
                assertFalse(roomsPatch.containsKey("timers"), "Setpoint edit must omit unchanged timers");
                assertFalse(roomsPatch.containsKey("server"), "Setpoint edit must omit unchanged server");
                assertFalse(roomsPatch.containsKey("connections"), "Setpoint edit must omit unchanged connections");

                env.sse.unregisterById("patch-1");
            }
        }
    }

    private static String readInitialStateDataLine(SseStream sseResp) throws IOException {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(sseResp.body, StandardCharsets.UTF_8));
        String line1 = reader.readLine();
        String line2 = reader.readLine();
        assertEquals("event: state", line1);
        assertNotNull(line2);
        assertTrue(line2.startsWith("data: "));
        return line2.substring("data: ".length());
    }

    @Test
    void controlsRoomsVentilationModesCoolingBoostAndFireplaceInDemoMode() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Initial state includes all 3 rooms, bathroom dual sensors, and all 18 GAs
            Map<String, Object> state = getJson(server, "/api/state");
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
            TestResponse spResp = postJson(server, "/api/rooms/vannituba/setpoint", "{\"value\":25.5}");
            assertEquals(200, spResp.statusCode());

            // Set all to Away including ventilation
            TestResponse awayResp = postJson(server, "/api/apartment/all-mode",
                    "{\"home\":false,\"includeVentilation\":true,\"includeComfort\":false}");
            assertEquals(200, awayResp.statusCode());

            // Toggle comfort mode off
            TestResponse comfortResp = postJson(server, "/api/apartment/comfort", "{\"on\":false}");
            assertEquals(200, comfortResp.statusCode());

            Map<String, Object> after = getJson(server, "/api/state");
            Map<String, Object> apt = Json.asObject(after.get("apartment"));
            assertEquals(Boolean.TRUE, apt.get("allRoomsAway"));
            assertEquals(Boolean.FALSE, apt.get("ventilationHome"));
            assertEquals(Boolean.FALSE, apt.get("comfortMode"));

            Map<String, Object> bathAfter = Json.asObject(Json.asList(after.get("rooms")).get(0));
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpoint")), 0.01);
            assertEquals(25.5, Json.asDouble(bathAfter.get("setpointMirror")), 0.01);
            assertEquals(Boolean.FALSE, bathAfter.get("home"));

            // Cooling 25min: initially disabled while bathroom setpoint is 25.5 > air 23.1
            assertEquals(400, postJson(server, "/api/apartment/cooling", "{}").statusCode());

            // Lower all 3 room setpoints >= 1.0 °C below room temps so none heat and all qualify
            assertEquals(200, postJson(server, "/api/rooms/vannituba/setpoint", "{\"value\":21.5}").statusCode());
            assertEquals(200, postJson(server, "/api/rooms/elutuba/setpoint", "{\"value\":20.5}").statusCode());
            assertEquals(200, postJson(server, "/api/rooms/magamistuba/setpoint", "{\"value\":19.0}").statusCode());

            TestResponse startCool = postJson(server, "/api/apartment/cooling", "{}");
            assertEquals(200, startCool.statusCode());
            Map<String, Object> coolJson = Json.parseObject(startCool.body());
            assertEquals("RUNNING", coolJson.get("state"));
            assertEquals("Cooling 25min | +15", coolJson.get("buttonLabel"));
            assertEquals(Boolean.TRUE, coolJson.get("canExtend"));
            assertEquals(15, Json.asInt(coolJson.get("extendMinutes")));

            // Extending active Cooling adds +15 up to 59 min cap (25 -> 40 -> 55 -> 59), then rejects at 59
            Map<String, Object> ext40 = Json.parseObject(postJson(server, "/api/apartment/cooling/extend", "{}").body());
            assertEquals(40, Json.asInt(ext40.get("remainingMinutes")));
            assertEquals("Cooling 40min | +15", ext40.get("buttonLabel"));

            Map<String, Object> ext55 = Json.parseObject(postJson(server, "/api/apartment/cooling/extend", "{}").body());
            assertEquals(55, Json.asInt(ext55.get("remainingMinutes")));
            assertEquals(4, Json.asInt(ext55.get("extendMinutes")));
            assertEquals("Cooling 55min | +4", ext55.get("buttonLabel"));

            Map<String, Object> ext59 = Json.parseObject(postJson(server, "/api/apartment/cooling/extend", "{}").body());
            assertEquals(59, Json.asInt(ext59.get("remainingMinutes")));
            assertEquals(Boolean.FALSE, ext59.get("canExtend"));
            assertEquals(0, Json.asInt(ext59.get("extendMinutes")));
            assertEquals("Cooling 59min", ext59.get("buttonLabel"));

            assertEquals(400, postJson(server, "/api/apartment/cooling/extend", "{}").statusCode());

            // Switching Ventilatsioon to Home cancels Cooling extra_timer immediately
            assertEquals(200, postJson(server, "/api/apartment/ventilation", "{\"home\":true}").statusCode());
            Map<String, Object> afterCancelCool = Json.asObject(
                    Json.asObject(getJson(server, "/api/state").get("apartment")).get("cooling"));
            assertEquals("ENABLED", afterCancelCool.get("state"));

            // Restore bathroom setpoint to 25.5 & Away for subsequent assertions
            assertEquals(200, postJson(server, "/api/rooms/vannituba/setpoint", "{\"value\":25.5}").statusCode());
            assertEquals(200, postJson(server, "/api/apartment/ventilation", "{\"home\":false}").statusCode());

            // Boost mode: enabled even while bathroom setpoint is 25.5 (heating), defaults to 25min and extends up to 59min
            TestResponse startBoost = postJson(server, "/api/apartment/boost", "{}");
            assertEquals(200, startBoost.statusCode());
            Map<String, Object> boostJson = Json.parseObject(startBoost.body());
            assertEquals("RUNNING", boostJson.get("state"));
            assertEquals(25, Json.asInt(boostJson.get("remainingMinutes")));
            assertEquals("Boost 25min | +15", boostJson.get("buttonLabel"));
            assertEquals(Boolean.TRUE, boostJson.get("canExtend"));
            assertEquals(15, Json.asInt(boostJson.get("extendMinutes")));

            Map<String, Object> boostExt40 = Json.parseObject(postJson(server, "/api/apartment/boost/extend", "{}").body());
            assertEquals(40, Json.asInt(boostExt40.get("remainingMinutes")));
            assertEquals("Boost 40min | +15", boostExt40.get("buttonLabel"));

            Map<String, Object> boostState = getJson(server, "/api/state");
            Map<String, Object> boostVallox = Json.asObject(Json.asObject(boostState.get("connections")).get("vallox"));
            assertEquals(Boolean.TRUE, boostVallox.get("boostActive"));
            assertEquals("Boost (40m)", boostVallox.get("profile"));
            assertEquals(74, Json.asInt(boostVallox.get("boostSpeedPct")));
            assertEquals(15.0, Json.asDouble(boostVallox.get("boostTargetTempC")), 0.01);

            // Switching Ventilation to Away cancels Boost cleanly
            assertEquals(200, postJson(server, "/api/apartment/ventilation", "{\"home\":false}").statusCode());
            Map<String, Object> afterCancelBoost = Json.asObject(
                    Json.asObject(getJson(server, "/api/state").get("apartment")).get("boost"));
            assertEquals("ENABLED", afterCancelBoost.get("state"));

            // Fireplace mode: enabled even while bathroom setpoint is 25.5 (heating), exposes fireplace fans
            TestResponse startFp = postJson(server, "/api/apartment/fireplace", "{}");
            assertEquals(200, startFp.statusCode());
            Map<String, Object> fpResp = Json.parseObject(startFp.body());
            assertEquals("RUNNING", fpResp.get("state"));
            assertEquals("Fireplace 15min", fpResp.get("buttonLabel"));
            Map<String, Object> fpState = getJson(server, "/api/state");
            Map<String, Object> fpVallox = Json.asObject(Json.asObject(fpState.get("connections")).get("vallox"));
            assertEquals(Boolean.TRUE, fpVallox.get("fireplaceActive"));
            assertEquals("Fireplace (15m)", fpVallox.get("profile"));
            assertEquals(70, Json.asInt(fpVallox.get("fireplaceSupplyFanPct")));
            assertEquals(40, Json.asInt(fpVallox.get("fireplaceExtractFanPct")));
            // Switching Ventilation to Away cancels Fireplace cleanly
            assertEquals(200, postJson(server, "/api/apartment/ventilation", "{\"home\":false}").statusCode());
            Map<String, Object> afterCancelFp = Json.asObject(
                    Json.asObject(getJson(server, "/api/state").get("apartment")).get("fireplace"));
            assertEquals("ENABLED", afterCancelFp.get("state"));

            // Smart plug Fireplace API endpoints (GET & POST /api/fireplace/on, /api/fireplace/off, /api/fireplace)
            Map<String, Object> apiFpOn = getJson(server, "/api/fireplace/on");
            assertEquals(Boolean.TRUE, apiFpOn.get("ok"));
            assertEquals("RUNNING", apiFpOn.get("state"));
            assertEquals(59, Json.asInt(apiFpOn.get("remainingMinutes")));
            assertEquals(Boolean.TRUE, apiFpOn.get("fireplaceActive"));

            Map<String, Object> apiFpStatus = getJson(server, "/api/fireplace");
            assertEquals("RUNNING", apiFpStatus.get("state"));
            assertEquals(Boolean.TRUE, apiFpStatus.get("fireplaceActive"));

            Map<String, Object> apiFpOff = getJson(server, "/api/fireplace/off");
            assertEquals(Boolean.TRUE, apiFpOff.get("ok"));
            assertEquals("ENABLED", apiFpOff.get("state"));
            assertEquals(Boolean.FALSE, apiFpOff.get("fireplaceActive"));

            // Also supports POST /api/fireplace with {"enabled": true/false}
            assertEquals(200, postJson(server, "/api/fireplace", "{\"enabled\":true}").statusCode());
            assertEquals(59, Json.asInt(getJson(server, "/api/fireplace").get("remainingMinutes")));
            assertEquals(200, postJson(server, "/api/fireplace", "{\"enabled\":false}").statusCode());
            assertEquals("ENABLED", getJson(server, "/api/fireplace").get("state"));

            // Reject out-of-range setpoint (18.0..26.0) and read-only GA writes
            TestResponse badSp = postJson(server, "/api/rooms/elutuba/setpoint", "{\"value\":26.5}");
            assertEquals(400, badSp.statusCode());

            TestResponse badRo = postJson(server, "/api/ga/write", "{\"ga\":\"5/1/6\",\"value\":25.0}");
            assertEquals(400, badRo.statusCode());
        }
    }

    @Test
    void managesTimersAndValloxSettingsAndTimers() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Timer CRUD via REST API
            TestResponse createTimer = postJson(server, "/api/timers",
                    "{\"name\":\"Bath Morning\",\"dpId\":5,\"value\":24.5,\"days\":[\"mon\",\"tue\"],\"hour\":6,\"minute\":45}");
            assertEquals(201, createTimer.statusCode());
            int createdTimerId = Json.asInt(Json.parseObject(createTimer.body()).get("id"));

            TestResponse toggleTimer = postJson(server, "/api/timers/" + createdTimerId + "/enabled",
                    "{\"enabled\":false}");
            assertEquals(200, toggleTimer.statusCode());

            TestResponse editTimer = putJson(server, "/api/timers/" + createdTimerId,
                    "{\"name\":\"Bath Morning Edited\",\"dpId\":5,\"value\":23.0,\"days\":[\"mon\",\"wed\"],\"hour\":7,\"minute\":15}");
            assertEquals(200, editTimer.statusCode());

            Map<String, Object> stateAfterEdit = getJson(server, "/api/state");
            Map<String, Object> editedTimer = Json.asList(stateAfterEdit.get("timers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == createdTimerId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Bath Morning Edited", editedTimer.get("description"));
            assertEquals(23.0, Json.asDouble(editedTimer.get("targetValue")), 0.01);
            assertEquals("07:15", editedTimer.get("timeFormatted"));
            assertEquals(Boolean.FALSE, editedTimer.get("enabled"));

            TestResponse delTimer = delete(server, "/api/timers/" + createdTimerId);
            assertEquals(200, delTimer.statusCode());

            TestResponse badTimer = postJson(server, "/api/timers",
                    "{\"name\":\"\",\"dpId\":5,\"value\":24.5,\"days\":[\"mon\"],\"hour\":6,\"minute\":45}");
            assertEquals(400, badTimer.statusCode());

            // Vallox Home/Away Target Temperature setting & app-managed timers (5..18 °C)
            TestResponse setVxTemp = postJson(server, "/api/vallox/target-temp", "{\"value\":17.0}");
            assertEquals(200, setVxTemp.statusCode());
            Map<String, Object> vxTempJson = Json.parseObject(setVxTemp.body());
            assertEquals(17.0, Json.asDouble(vxTempJson.get("homeTargetTempC")), 0.01);
            assertEquals(17.0, Json.asDouble(vxTempJson.get("awayTargetTempC")), 0.01);
            assertEquals(400, postJson(server, "/api/vallox/target-temp", "{\"value\":4.0}").statusCode());
            assertEquals(400, postJson(server, "/api/vallox/target-temp", "{\"value\":19.0}").statusCode());

            // Vallox per-mode settings (Home, Away, Cooling, Fireplace)
            TestResponse editHomeMode = postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"home\",\"fanSpeedPct\":52,\"targetTempC\":17.0}");
            assertEquals(200, editHomeMode.statusCode());
            assertEquals(52, Json.asInt(Json.parseObject(editHomeMode.body()).get("homeSpeedPct")));
            assertEquals(17.0, Json.asDouble(Json.parseObject(editHomeMode.body()).get("homeTargetTempC")), 0.01);

            TestResponse editBoostMode = postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"boost\",\"fanSpeedPct\":78,\"targetTempC\":16.5}");
            assertEquals(200, editBoostMode.statusCode());
            Map<String, Object> boostModeJson = Json.parseObject(editBoostMode.body());
            assertEquals(78, Json.asInt(boostModeJson.get("boostSpeedPct")));
            assertEquals(16.5, Json.asDouble(boostModeJson.get("boostTargetTempC")), 0.01);

            TestResponse editCoolMode = postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"cooling\",\"fanSpeedPct\":60,\"targetTempC\":7.0}");
            assertEquals(200, editCoolMode.statusCode());
            Map<String, Object> coolModeJson = Json.parseObject(editCoolMode.body());
            assertEquals(60, Json.asInt(coolModeJson.get("extraExtractFanPct")));
            assertEquals(60, Json.asInt(coolModeJson.get("extraSupplyFanPct")));
            assertEquals(7.0, Json.asDouble(coolModeJson.get("extraTargetTempC")), 0.01);

            TestResponse editFpMode = postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"fireplace\",\"extractFanPct\":30,\"supplyFanPct\":75}");
            assertEquals(200, editFpMode.statusCode());
            assertEquals(30, Json.asInt(Json.parseObject(editFpMode.body()).get("fireplaceExtractFanPct")));
            assertEquals(75, Json.asInt(Json.parseObject(editFpMode.body()).get("fireplaceSupplyFanPct")));

            assertEquals(400, postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"unknown\",\"fanSpeedPct\":50}").statusCode());
            assertEquals(400, postJson(server, "/api/vallox/mode-settings",
                    "{\"mode\":\"home\",\"fanSpeedPct\":5}").statusCode());

            // Demo starts with 2 Vallox Target Temp timers -> creating a 3rd is rejected with 400
            assertEquals(400, postJson(server, "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Third\",\"targetTemp\":16.0,\"days\":[\"mon\"],\"hour\":14,\"minute\":0}").statusCode());

            // Deleting one demo timer frees a slot (max 2) so a new one can be created, edited, toggled, and deleted
            assertEquals(200, delete(server, "/api/vallox-temp-timers/2").statusCode());

            TestResponse createVxTimer = postJson(server, "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Evening\",\"targetTemp\":16.0,\"days\":[\"mon\",\"fri\"],\"hour\":21,\"minute\":45}");
            assertEquals(201, createVxTimer.statusCode());
            int vxTimerId = Json.asInt(Json.parseObject(createVxTimer.body()).get("id"));

            // Now back at 2 -> another create is rejected with 400, while editing existing succeeds
            assertEquals(400, postJson(server, "/api/vallox-temp-timers",
                    "{\"name\":\"Vallox Overflow\",\"targetTemp\":16.0,\"days\":[\"mon\"],\"hour\":15,\"minute\":0}").statusCode());

            assertEquals(200, postJson(server, "/api/vallox-temp-timers/" + vxTimerId + "/enabled",
                    "{\"enabled\":false}").statusCode());

            assertEquals(200, putJson(server, "/api/vallox-temp-timers/" + vxTimerId,
                    "{\"name\":\"Vallox Evening Edited\",\"targetTemp\":15.0,"
                            + "\"days\":[\"sat\",\"sun\"],\"hour\":22,\"minute\":30}").statusCode());

            Map<String, Object> vxStateAfterEdit = getJson(server, "/api/state");
            Map<String, Object> editedVx = Json.asList(vxStateAfterEdit.get("valloxTempTimers")).stream()
                    .map(Json::asObject)
                    .filter(m -> Json.asInt(m.get("id")) == vxTimerId)
                    .findFirst()
                    .orElseThrow();
            assertEquals("Vallox Evening Edited", editedVx.get("description"));
            assertEquals(15.0, Json.asDouble(editedVx.get("targetTempC")), 0.01);
            assertEquals("22:30", editedVx.get("timeFormatted"));
            assertEquals(Boolean.FALSE, editedVx.get("enabled"));

            assertEquals(200, delete(server, "/api/vallox-temp-timers/" + vxTimerId).statusCode());
            assertEquals(400, postJson(server, "/api/vallox-temp-timers",
                    "{\"name\":\"Bad Temp\",\"targetTemp\":19.0,\"days\":[\"mon\"],\"hour\":12,\"minute\":0}").statusCode());
        }
    }

    @Test
    void streamsSlimStateIncrementalLogsAndSseLifecycle() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;
            String uiHash = server.uiHash();

            // Slim state & on-demand incremental /api/logs endpoint
            Map<String, Object> slimState = getJson(server, "/api/state?slim=1");
            assertNotNull(slimState.get("rooms"));
            assertNotNull(slimState.get("roomTempLog"));
            assertFalse(slimState.containsKey("telegrams"), "Slim state must omit telegrams");
            assertFalse(slimState.containsKey("valloxEvents"), "Slim state must omit valloxEvents");
            assertFalse(slimState.containsKey("appLogs"), "Slim state must omit appLogs");

            Map<String, Object> initialLogs = getJson(server, "/api/logs");
            String bootId = Json.asString(initialLogs.get("bootId"));
            assertNotNull(bootId);
            assertFalse(bootId.isBlank(), "Initial /api/logs must include non-blank bootId");
            assertTrue(initialLogs.containsKey("tgSeq"));
            assertTrue(initialLogs.containsKey("vxSeq"));
            assertTrue(initialLogs.containsKey("appSeq"));
            assertNotNull(Json.asList(initialLogs.get("telegrams")));
            long tgSeq = ((Number) initialLogs.get("tgSeq")).longValue();
            long vxSeq = ((Number) initialLogs.get("vxSeq")).longValue();
            long appSeq = ((Number) initialLogs.get("appSeq")).longValue();

            // Unchanged cursor returns compact payload without re-sending unchanged log arrays
            Map<String, Object> noNewLogs = getJson(server,
                    "/api/logs?tgSeq=" + tgSeq + "&vxSeq=" + vxSeq + "&appSeq=" + appSeq);
            assertEquals(bootId, Json.asString(noNewLogs.get("bootId")));
            assertFalse(noNewLogs.containsKey("telegrams"));

            // Triggering a write creates a new telegram -> incremental poll returns only the new delta
            assertEquals(200, postJson(server, "/api/rooms/elutuba/mode", "{\"home\":true}").statusCode());
            Map<String, Object> deltaLogs = getJson(server,
                    "/api/logs?tgSeq=" + tgSeq + "&vxSeq=" + vxSeq + "&appSeq=" + appSeq);
            assertEquals(bootId, Json.asString(deltaLogs.get("bootId")));
            List<Object> deltaTgs = Json.asList(deltaLogs.get("telegrams"));
            assertNotNull(deltaTgs);
            assertTrue(deltaTgs.size() >= 1);
            assertTrue(((Number) deltaLogs.get("tgSeq")).longValue() > tgSeq);

            // A restarted server reports a distinct bootId so the UI can re-sync all log streams
            try (DemoServer restartedEnv = new DemoServer()) {
                Map<String, Object> restartedLogs = getJson(restartedEnv.server, "/api/logs");
                String restartedBootId = Json.asString(restartedLogs.get("bootId"));
                assertNotNull(restartedBootId);
                assertFalse(restartedBootId.isBlank());
                assertNotEquals(bootId, restartedBootId, "New server instance must expose a distinct bootId");
            }

            // SSE stream delivers slim initial state event (no logs arrays) and /api/events/close releases client immediately
            try (SseStream sseResp = openSse(server, "/api/events?cid=tab-test-1")) {
                assertEquals(200, sseResp.statusCode);
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(sseResp.body, StandardCharsets.UTF_8))) {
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
                    assertEquals("192.168.0.72", sseServer.get("endpoint"), "Initial SSE state must expose server.endpoint");
                    assertEquals(1, Json.asInt(sseServer.get("clients")), "Joining SSE client must be counted as active");
                    assertEquals(uiHash, sseServer.get("uiHash"), "Initial SSE state must include matching server.uiHash");
                    assertTrue(Json.asDouble(sseServer.get("cpuTempC")) > 0.0, "Demo server info must include cpuTempC");
                    assertTrue(Json.asInt(sseServer.get("uptimeSeconds")) > 0, "Demo server info must include uptimeSeconds");
                    assertTrue(Json.asInt(sseServer.get("freeMemoryMb")) > 0, "Demo server info must include freeMemoryMb");
                    assertTrue(Json.asInt(sseServer.get("totalMemoryMb")) > 0, "Demo server info must include totalMemoryMb");
                    assertEquals(ZoneId.systemDefault().getId(), sseServer.get("timeZone"),
                            "Initial SSE state must expose server.timeZone");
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
                    TestResponse closeResp = postJson(server, "/api/events/close?cid=tab-test-1", "");
                    assertEquals(200, closeResp.statusCode());
                    assertEquals(Boolean.TRUE, Json.parseObject(closeResp.body()).get("closed"));
                    assertEquals(0, env.sse.clientCount());
                }
            }
        }
    }

    @Test
    void controlsAutomaticCo2AndFireplaceAutoModeToggles() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            // Automatic CO2 mode control toggle API
            TestResponse badAutoResp = postJson(server, "/api/apartment/co2-auto", "{}");
            assertEquals(400, badAutoResp.statusCode());

            TestResponse enableAutoResp = postJson(server, "/api/apartment/co2-auto", "{\"enabled\":true}");
            assertEquals(200, enableAutoResp.statusCode());
            Map<String, Object> enabledBody = Json.parseObject(enableAutoResp.body());
            assertEquals(Boolean.TRUE, enabledBody.get("ok"));
            assertEquals(Boolean.TRUE, enabledBody.get("enabled"));
            assertEquals(Boolean.FALSE, enabledBody.get("paused"));
            assertEquals("Auto", enabledBody.get("pillLabel"));

            Map<String, Object> stateWithAuto = getJson(server, "/api/state?slim=1");
            Map<String, Object> autoInState = Json.asObject(
                    Json.asObject(stateWithAuto.get("apartment")).get("co2Auto"));
            assertEquals(Boolean.TRUE, autoInState.get("enabled"));
            assertEquals("Auto", autoInState.get("pillLabel"));

            TestResponse disableAutoResp = postJson(server, "/api/apartment/co2-auto", "{\"enabled\":false}");
            assertEquals(200, disableAutoResp.statusCode());
            assertEquals(Boolean.FALSE, Json.parseObject(disableAutoResp.body()).get("enabled"));

            // Automatic Fireplace mode toggle API and gating of /api/fireplace/* commands
            assertEquals(400, postJson(server, "/api/apartment/fireplace-auto", "{}").statusCode());

            // Defaults to enabled in state snapshot
            Map<String, Object> stateDefaultFpAuto = getJson(server, "/api/state?slim=1");
            Map<String, Object> fpAutoDefault = Json.asObject(
                    Json.asObject(stateDefaultFpAuto.get("apartment")).get("fireplaceAuto"));
            assertEquals(Boolean.TRUE, fpAutoDefault.get("enabled"));

            // Disable Automatic Fireplace mode
            TestResponse disableFpAutoResp = postJson(
                    server, "/api/apartment/fireplace-auto", "{\"enabled\":false}");
            assertEquals(200, disableFpAutoResp.statusCode());
            assertEquals(Boolean.FALSE, Json.parseObject(disableFpAutoResp.body()).get("enabled"));
            assertEquals(Boolean.FALSE, getJson(server, "/api/fireplace").get("automaticEnabled"));

            // GET /api/fireplace/on and POST /api/fireplace {"enabled":true} are ignored when disabled
            Map<String, Object> ignoredOnGet = getJson(server, "/api/fireplace/on");
            assertEquals(Boolean.TRUE, ignoredOnGet.get("ok"));
            assertEquals(Boolean.FALSE, ignoredOnGet.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOnGet.get("ignored"));
            assertEquals(Boolean.FALSE, ignoredOnGet.get("fireplaceActive"));
            assertFalse(ignoredOnGet.containsKey("durationMinutes"));

            TestResponse ignoredOnPostResp = postJson(server, "/api/fireplace", "{\"enabled\":true}");
            assertEquals(200, ignoredOnPostResp.statusCode());
            Map<String, Object> ignoredOnPost = Json.parseObject(ignoredOnPostResp.body());
            assertEquals(Boolean.FALSE, ignoredOnPost.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOnPost.get("ignored"));
            assertEquals(Boolean.FALSE, ignoredOnPost.get("fireplaceActive"));

            // Manual UI Fireplace button still activates Fireplace while Automatic Fireplace mode is disabled
            assertEquals(200, postJson(server, "/api/apartment/fireplace", "{}").statusCode());
            assertEquals(Boolean.TRUE, getJson(server, "/api/fireplace").get("fireplaceActive"));

            // GET /api/fireplace/off and POST /api/fireplace {"enabled":false} are ignored while disabled
            Map<String, Object> ignoredOffGet = getJson(server, "/api/fireplace/off");
            assertEquals(Boolean.FALSE, ignoredOffGet.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOffGet.get("ignored"));
            assertEquals(Boolean.TRUE, ignoredOffGet.get("fireplaceActive"));

            TestResponse ignoredOffPostResp = postJson(server, "/api/fireplace", "{\"enabled\":false}");
            assertEquals(200, ignoredOffPostResp.statusCode());
            Map<String, Object> ignoredOffPost = Json.parseObject(ignoredOffPostResp.body());
            assertEquals(Boolean.FALSE, ignoredOffPost.get("accepted"));
            assertEquals(Boolean.TRUE, ignoredOffPost.get("ignored"));
            assertEquals(Boolean.TRUE, ignoredOffPost.get("fireplaceActive"));

            // Re-enable Automatic Fireplace mode -> API commands are accepted again
            TestResponse enableFpAutoResp = postJson(
                    server, "/api/apartment/fireplace-auto", "{\"enabled\":true}");
            assertEquals(200, enableFpAutoResp.statusCode());
            assertEquals(Boolean.TRUE, Json.parseObject(enableFpAutoResp.body()).get("enabled"));

            Map<String, Object> acceptedOff = getJson(server, "/api/fireplace/off");
            assertEquals(Boolean.TRUE, acceptedOff.get("accepted"));
            assertEquals(Boolean.FALSE, acceptedOff.get("ignored"));
            assertEquals(Boolean.FALSE, acceptedOff.get("fireplaceActive"));

            Map<String, Object> acceptedOn = getJson(server, "/api/fireplace/on");
            assertEquals(Boolean.TRUE, acceptedOn.get("accepted"));
            assertEquals(Boolean.FALSE, acceptedOn.get("ignored"));
            assertEquals(Boolean.TRUE, acceptedOn.get("fireplaceActive"));
            assertEquals(59, Json.asInt(acceptedOn.get("durationMinutes")));

            assertEquals(200, getStatus(server, "/api/fireplace/off"));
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

        StaticAssetHandler staticAssets = new StaticAssetHandler();
        try (SseHub sse = new SseHub();
             ApartmentController controller = ApartmentController.builder(cfg, sse)
                     .valloxClient(vallox)
                     .uiHash(staticAssets.uiHash())
                     .build()) {
            WebRouter server = new WebRouter(controller, sse, staticAssets);
            controller.start();

            // Automatic Fireplace mode is ON, outdoor temp = -1.5 °C -> GET /api/fireplace/on ignored
            Map<String, Object> coldGetOn = getJson(server, "/api/fireplace/on");
            assertEquals(Boolean.TRUE, coldGetOn.get("ok"));
            assertEquals(Boolean.FALSE, coldGetOn.get("accepted"));
            assertEquals(Boolean.TRUE, coldGetOn.get("ignored"));
            assertEquals(Boolean.FALSE, coldGetOn.get("fireplaceActive"));
            assertFalse(coldGetOn.containsKey("durationMinutes"));
            assertTrue(String.valueOf(coldGetOn.get("reason")).contains("-1.5 °C"));

            // POST /api/fireplace {"enabled": true} at 0.0 °C -> ignored
            vallox.setOutdoorAirTempC(0.0);
            controller.valloxService().pollQuietly();
            TestResponse zeroPostOnResp = postJson(server, "/api/fireplace", "{\"enabled\":true}");
            assertEquals(200, zeroPostOnResp.statusCode());
            Map<String, Object> zeroPostOn = Json.parseObject(zeroPostOnResp.body());
            assertEquals(Boolean.FALSE, zeroPostOn.get("accepted"));
            assertEquals(Boolean.TRUE, zeroPostOn.get("ignored"));
            assertEquals(Boolean.FALSE, zeroPostOn.get("fireplaceActive"));
            assertTrue(String.valueOf(zeroPostOn.get("reason")).contains("0.0 °C"));

            // Above 0 °C (0.1 °C) -> accepted
            vallox.setOutdoorAirTempC(0.1);
            controller.valloxService().pollQuietly();
            Map<String, Object> warmGetOn = getJson(server, "/api/fireplace/on");
            assertEquals(Boolean.TRUE, warmGetOn.get("accepted"));
            assertEquals(Boolean.FALSE, warmGetOn.get("ignored"));
            assertEquals(Boolean.TRUE, warmGetOn.get("fireplaceActive"));
            assertEquals(59, Json.asInt(warmGetOn.get("durationMinutes")));
            assertFalse(warmGetOn.containsKey("reason"));

            // Temp drops to -3.0 °C while active -> GET /api/fireplace/off is STILL accepted
            vallox.setOutdoorAirTempC(-3.0);
            controller.valloxService().pollQuietly();
            Map<String, Object> coldGetOff = getJson(server, "/api/fireplace/off");
            assertEquals(Boolean.TRUE, coldGetOff.get("accepted"));
            assertEquals(Boolean.FALSE, coldGetOff.get("ignored"));
            assertEquals(Boolean.FALSE, coldGetOff.get("fireplaceActive"));
        }
    }

    @Test
    void vacationModeEndpointValidatesSavesDisablesAndAppearsInStateSnapshot() throws Exception {
        try (DemoServer env = new DemoServer()) {
            WebRouter server = env.server;

            Map<String, Object> initial = getJson(server, "/api/state?slim=1");
            Map<String, Object> initialApt = Json.asObject(initial.get("apartment"));
            Map<String, Object> initialVm = Json.asObject(initialApt.get("vacationMode"));
            assertNotNull(initialVm);
            assertEquals(Boolean.FALSE, initialVm.get("enabled"));
            assertEquals("off", initialVm.get("phase"));

            // Missing enabled field -> 400
            TestResponse badMissing = postJson(server, "/api/apartment/vacation-mode", "{}");
            assertEquals(400, badMissing.statusCode());

            // Past start date -> 400
            TestResponse badPast = postJson(server, "/api/apartment/vacation-mode",
                    "{\"enabled\":true,\"startAt\":\"2020-01-01T10:00\",\"endAt\":\"2099-01-02T10:00\"}");
            assertEquals(400, badPast.statusCode());

            // Valid future dates -> 200 scheduled
            TestResponse saved = postJson(server, "/api/apartment/vacation-mode",
                    "{\"enabled\":true,\"startAt\":\"2099-01-01T10:00\",\"endAt\":\"2099-01-05T18:30\"}");
            assertEquals(200, saved.statusCode());
            Map<String, Object> savedObj = Json.parseObject(saved.body());
            assertEquals(Boolean.TRUE, savedObj.get("enabled"));
            assertEquals("scheduled", savedObj.get("phase"));
            assertEquals("2099-01-01T10:00", savedObj.get("startAt"));
            assertEquals("2099-01-05T18:30", savedObj.get("endAt"));

            // Disable -> 200 off
            TestResponse disabled = postJson(server, "/api/apartment/vacation-mode", "{\"enabled\":false}");
            assertEquals(200, disabled.statusCode());
            Map<String, Object> disabledObj = Json.parseObject(disabled.body());
            assertEquals(Boolean.FALSE, disabledObj.get("enabled"));
            assertEquals("off", disabledObj.get("phase"));
        }
    }

    @Test
    void heatingFinetuneEndpointUpdatesSettingsAndExcludeFlag() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 60, true);
        SseHub sse = new SseHub();
        StaticAssetHandler staticAssets = new StaticAssetHandler();
        try (ApartmentController controller = ApartmentController.builder(cfg, sse)
                .uiHash(staticAssets.uiHash())
                .build()) {
            WebRouter server = new WebRouter(controller, sse, staticAssets);
            controller.start();

            Map<String, Object> initial = getJson(server, "/api/state?slim=1");
            Map<String, Object> initialHf = Json.asObject(
                    Json.asObject(initial.get("apartment")).get("heatingFinetune"));
            assertNotNull(initialHf);
            assertEquals(Boolean.FALSE, initialHf.get("enabled"));
            assertEquals(20.8, Json.asDouble(initialHf.get("targetTempC")), 0.01);

            // Empty payload -> 400
            assertEquals(400, postJson(server, "/api/apartment/heating-finetune", "{}").statusCode());

            // Out-of-range targetTempC -> 400
            assertEquals(400, postJson(server, "/api/apartment/heating-finetune",
                    "{\"targetTempC\":30.0}").statusCode());

            // Enable -> waitingForCycle = true
            TestResponse enabled = postJson(server, "/api/apartment/heating-finetune", "{\"enabled\":true}");
            assertEquals(200, enabled.statusCode());
            Map<String, Object> enabledObj = Json.parseObject(enabled.body());
            assertEquals(Boolean.TRUE, enabledObj.get("enabled"));
            assertEquals(Boolean.TRUE, enabledObj.get("waitingForCycle"));

            // Update targetTempC (2-decimal precision e.g. 20.86) + excludeCurrentDay + controlMode
            TestResponse updated = postJson(server, "/api/apartment/heating-finetune",
                    "{\"controlMode\":true,\"targetTempC\":20.86,\"excludeCurrentDay\":true}");
            assertEquals(200, updated.statusCode());
            Map<String, Object> updatedObj = Json.parseObject(updated.body());
            assertEquals(Boolean.TRUE, updatedObj.get("controlMode"));
            assertEquals(20.86, Json.asDouble(updatedObj.get("targetTempC")), 0.0001);
            assertEquals(Boolean.TRUE, updatedObj.get("excludeCurrentDay"));

            // Switch back to Observe mode
            TestResponse observe = postJson(server, "/api/apartment/heating-finetune", "{\"controlMode\":false}");
            assertEquals(200, observe.statusCode());
            assertEquals(Boolean.FALSE, Json.parseObject(observe.body()).get("controlMode"));
        }
    }

    @Test
    void sseHandlerUnregistersClientIfReconcileThrowsAfterActivation() throws Exception {
        AppConfig cfg = new AppConfig(
                "127.0.0.1", 3671, "http://127.0.0.1", Path.of("secret.json"),
                "127.0.0.1", 0, 30, true
        );
        SseHub sse = new SseHub();
        StaticAssetHandler staticAssets = new StaticAssetHandler();
        java.util.concurrent.atomic.AtomicBoolean threw = new java.util.concurrent.atomic.AtomicBoolean(false);
        ee.knx.vallox.DemoValloxClient delegate = new ee.knx.vallox.DemoValloxClient("192.168.0.193", 80);
        ee.knx.vallox.ValloxClient throwingOnReconcile = new ee.knx.vallox.ValloxClient() {
            @Override
            public String host() {
                return delegate.host();
            }

            @Override
            public int port() {
                return delegate.port();
            }

            @Override
            public boolean isConnected() {
                if (sse.clientCount() > 0) {
                    threw.set(true);
                    throw new IllegalStateException("Simulated reconcile failure");
                }
                return delegate.isConnected();
            }

            @Override
            public String lastError() {
                return delegate.lastError();
            }

            @Override
            public ee.knx.vallox.ValloxProtocol.ValloxData readTables() throws IOException {
                return delegate.readTables();
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                delegate.writeRegisters(registerValues);
            }

            @Override
            public void close() {
                delegate.close();
            }
        };

        try (sse;
             ApartmentController controller = ApartmentController.builder(cfg, sse)
                     .valloxClient(throwingOnReconcile)
                     .uiHash(staticAssets.uiHash())
                     .build()) {
            controller.start();
            WebRouter router = new WebRouter(controller, sse, staticAssets);
            InMemoryHttpExchange ex = InMemoryHttpExchange.buffered("GET", "/api/events?cid=reconcile-err", Map.of(), null);
            router.dispatch(ex);

            assertTrue(threw.get(), "Expected reconcileJoinedSseClient to throw after SSE activation");
            assertEquals(200, ex.getResponseCode());
            assertEquals(0, sse.clientCount(), "Client must be unregistered in finally if reconcile throws");
        }
    }

    private static TestResponse send(
            WebRouter server, String method, String path, Map<String, String> headers, String body) {
        InMemoryHttpExchange ex = InMemoryHttpExchange.buffered(method, path, headers, body);
        server.dispatch(ex);
        return new TestResponse(
                ex.getResponseCode(), ex.getResponseHeaders(), ex.responseBodyString(), ex.responseBodyBytes());
    }

    private static TestResponse get(WebRouter server, String path) {
        return send(server, "GET", path, Map.of(), null);
    }

    private static int getStatus(WebRouter server, String path) {
        return get(server, path).statusCode();
    }

    private static Map<String, Object> getJson(WebRouter server, String path) {
        TestResponse resp = get(server, path);
        assertEquals(200, resp.statusCode());
        return Json.parseObject(resp.body());
    }

    private static TestResponse postJson(WebRouter server, String path, String json) {
        return send(server, "POST", path, Map.of("Content-Type", "application/json"), json);
    }

    private static TestResponse putJson(WebRouter server, String path, String json) {
        return send(server, "PUT", path, Map.of("Content-Type", "application/json"), json);
    }

    private static TestResponse delete(WebRouter server, String path) {
        return send(server, "DELETE", path, Map.of(), null);
    }

    private static SseStream openSse(WebRouter server, String path) throws Exception {
        PipedOutputStream out = new PipedOutputStream();
        PipedInputStream in = new PipedInputStream(out, 64 * 1024);
        InMemoryHttpExchange ex = InMemoryHttpExchange.streaming("GET", path, out);
        Thread worker = Thread.ofVirtual().start(() -> server.dispatch(ex));
        assertTrue(ex.awaitHeadersSent(3000), "Timed out waiting for SSE response headers");
        return new SseStream(ex.getResponseCode(), in, worker);
    }
}
