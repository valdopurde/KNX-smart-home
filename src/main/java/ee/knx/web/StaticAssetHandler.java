package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Loads, caches, ETag-hashes, and serves allowlisted static web UI assets from the classpath.
 */
final class StaticAssetHandler {

    private static final Logger LOG = Logger.getLogger(StaticAssetHandler.class.getName());
    private static final Pattern VERSIONED_ASSET_ATTR =
            Pattern.compile("(href|src)=\"(/(?:css/[^\"?]+\\.css|js/[^\"?]+\\.js))\"");
    static final Set<String> STATIC_ALLOWLIST = Set.of(
            "/index.html",
            "/favicon.svg",
            "/css/base.css",
            "/css/components.css",
            "/css/dashboard.css",
            "/css/info.css",
            "/css/schedule.css",
            "/css/tokens.css",
            "/css/views.css",
            "/js/core/api.js",
            "/js/core/dom.js",
            "/js/core/mech-font.js",
            "/js/core/sse-lifecycle.js",
            "/js/core/time.js",
            "/js/core/tooltips.js",
            "/js/core/touch-guard.js",
            "/js/core/ui-update.js",
            "/js/dashboard/room-cards.js",
            "/js/dashboard/room-svg.js",
            "/js/dashboard/ventilation.js",
            "/js/main.js",
            "/js/schedule/schedule-chart.js",
            "/js/schedule/schedule-data.js",
            "/js/schedule/schedule-svg.js",
            "/js/schedule/schedule-tooltip.js",
            "/js/timers/timer-kinds.js",
            "/js/timers/timer-modal.js",
            "/js/timers/timers.js",
            "/js/views/bus-monitor.js",
            "/js/views/cost-chart.js",
            "/js/views/gateway-info.js",
            "/js/views/settings.js"
    );

    private record CachedAsset(byte[] bytes, String contentType, String etag) {}

    private final Map<String, CachedAsset> staticAssets;
    private final String uiHash;

    StaticAssetHandler() throws IOException {
        Map<String, byte[]> rawByPath = new LinkedHashMap<>();
        MessageDigest assetDigest;
        MessageDigest bundleDigest;
        try {
            assetDigest = MessageDigest.getInstance("SHA-256");
            bundleDigest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        List<String> sortedPaths = STATIC_ALLOWLIST.stream().sorted().toList();
        for (String path : sortedPaths) {
            try (InputStream is = StaticAssetHandler.class.getResourceAsStream("/static" + path)) {
                if (is == null) {
                    LOG.warning("Missing static web asset on classpath: /static" + path);
                    continue;
                }
                byte[] bytes = is.readAllBytes();
                rawByPath.put(path, bytes);
                bundleDigest.update(path.getBytes(StandardCharsets.UTF_8));
                bundleDigest.update((byte) 0);
                bundleDigest.update(bytes);
                bundleDigest.update((byte) 0);
            }
        }
        this.uiHash = HexFormat.of().formatHex(bundleDigest.digest(), 0, 8);

        Map<String, CachedAsset> map = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : rawByPath.entrySet()) {
            String path = entry.getKey();
            byte[] bytes = entry.getValue();
            if ("/index.html".equals(path)) {
                bytes = injectUiHashIntoIndexHtml(bytes, uiHash);
            }
            byte[] hash = assetDigest.digest(bytes);
            String etag = "\"" + HexFormat.of().formatHex(hash, 0, 8) + "\"";
            map.put(path, new CachedAsset(bytes, contentTypeFor(path), etag));
        }
        this.staticAssets = Map.copyOf(map);
    }

    String uiHash() {
        return uiHash;
    }

    void handle(HttpExchange ex) {
        try {
            String method = ex.getRequestMethod();
            if (!"GET".equals(method) && !"HEAD".equals(method)) {
                HttpIO.sendError(ex, 405, "Method not allowed");
                return;
            }
            String reqPath = ex.getRequestURI().getPath();
            if ("/".equals(reqPath) || reqPath.isEmpty()) {
                reqPath = "/index.html";
            }
            if (reqPath.contains("..") || reqPath.contains("\\")) {
                HttpIO.sendError(ex, 400, "Invalid path");
                return;
            }
            CachedAsset asset = staticAssets.get(reqPath);
            if (asset == null) {
                HttpIO.sendError(ex, 404, "Not found");
                return;
            }
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", asset.contentType());
            h.set("Cache-Control", "no-cache");
            h.set("ETag", asset.etag());
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");

            String ifNoneMatch = ex.getRequestHeaders().getFirst("If-None-Match");
            if (etagMatches(ifNoneMatch, asset.etag())) {
                ex.sendResponseHeaders(304, -1);
                return;
            }
            if ("HEAD".equals(method)) {
                h.set("Content-Length", String.valueOf(asset.bytes().length));
                ex.sendResponseHeaders(200, -1);
            } else {
                ex.sendResponseHeaders(200, asset.bytes().length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(asset.bytes());
                }
            }
        } catch (IOException ioe) {
            LOG.log(Level.FINE, "Static response I/O error: " + ioe.getMessage());
        } finally {
            ex.close();
        }
    }

    private static byte[] injectUiHashIntoIndexHtml(byte[] rawBytes, String uiHash) {
        String html = new String(rawBytes, StandardCharsets.UTF_8);
        return injectUiHashIntoIndexHtml(html, uiHash).getBytes(StandardCharsets.UTF_8);
    }

    static String injectUiHashIntoIndexHtml(String html, String uiHash) {
        String replaced = html.replace("__UI_HASH__", uiHash);
        String quotedHash = Matcher.quoteReplacement(uiHash);
        return VERSIONED_ASSET_ATTR.matcher(replaced)
                .replaceAll("$1=\"$2?v=" + quotedHash + "\"");
    }

    private static boolean etagMatches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        String trimmed = ifNoneMatch.trim();
        if ("*".equals(trimmed)) {
            return true;
        }
        for (String part : trimmed.split(",")) {
            String token = part.trim();
            if (token.startsWith("W/")) {
                token = token.substring(2).trim();
            }
            if (token.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    private static String contentTypeFor(String path) {
        if (path.endsWith(".html"))
            return "text/html; charset=utf-8";
        if (path.endsWith(".css"))
            return "text/css; charset=utf-8";
        if (path.endsWith(".js"))
            return "application/javascript; charset=utf-8";
        if (path.endsWith(".svg"))
            return "image/svg+xml";
        if (path.endsWith(".json"))
            return "application/json; charset=utf-8";
        if (path.endsWith(".ico"))
            return "image/x-icon";
        return "application/octet-stream";
    }
}
