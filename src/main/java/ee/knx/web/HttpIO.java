package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shared HTTP JSON/query parsing and response helpers for WebServer route handlers.
 */
final class HttpIO {

    private static final Logger LOG = Logger.getLogger(HttpIO.class.getName());
    private static final int MAX_JSON_BODY_BYTES = 64 * 1024;

    private HttpIO() {}

    static Map<String, @Nullable Object> readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readNBytes(MAX_JSON_BODY_BYTES + 1);
        if (raw.length > MAX_JSON_BODY_BYTES) {
            throw new IllegalArgumentException(
                    "Request body exceeds maximum size of " + MAX_JSON_BODY_BYTES + " bytes");
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return Map.of();
        }
        return Json.parseObject(text);
    }

    static void sendOk(HttpExchange ex, int status, Record body) {
        sendOk(ex, status, Json.toMap(body));
    }

    static void sendOk(HttpExchange ex, int status, Map<String, ? extends @Nullable Object> body) {
        Map<String, @Nullable Object> resp = new LinkedHashMap<>(body);
        resp.put("ok", true);
        sendJson(ex, status, resp);
    }

    static void sendJson(HttpExchange ex, int status, Object obj) {
        byte[] bytes = Json.stringify(obj).getBytes(StandardCharsets.UTF_8);
        Headers h = ex.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        try {
            ex.sendResponseHeaders(status, bytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(bytes);
            }
        } catch (IOException ioe) {
            LOG.log(Level.FINE, "JSON response I/O error: " + ioe.getMessage());
        } finally {
            ex.close();
        }
    }

    static void sendError(HttpExchange ex, int status, @Nullable String message) {
        sendJson(ex, status, Map.of("ok", false, "error", message != null ? message : "Error"));
    }

    static @Nullable String queryParam(HttpExchange ex, String key) {
        String rawQuery = ex.getRequestURI().getRawQuery();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return null;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            if (key.equals(k)) {
                return eq >= 0 ? pair.substring(eq + 1) : "";
            }
        }
        return null;
    }

    static long parseLongQueryParam(HttpExchange ex, String key, long def) {
        String raw = queryParam(ex, key);
        if (raw == null || raw.isBlank()) {
            return def;
        }
        try {
            return Math.max(0L, Long.parseLong(raw.trim()));
        } catch (NumberFormatException nfe) {
            return def;
        }
    }

    static @Nullable String sanitizeClientId(@Nullable String raw) {
        if (raw == null || raw.isBlank() || raw.length() > 64) {
            return null;
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return null;
            }
        }
        return raw;
    }
}
