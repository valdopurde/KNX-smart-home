package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.GZIPOutputStream;

/**
 * Shared HTTP JSON/query parsing and response helpers for WebServer route handlers.
 */
final class HttpIO {

    private static final Logger LOG = Logger.getLogger(HttpIO.class.getName());
    private static final int MAX_JSON_BODY_BYTES = 64 * 1024;
    static final int GZIP_MIN_BYTES = 1024;

    private HttpIO() {}

    static JsonMap readJsonBody(HttpExchange ex) throws IOException {
        byte[] raw = ex.getRequestBody().readNBytes(MAX_JSON_BODY_BYTES + 1);
        if (raw.length > MAX_JSON_BODY_BYTES) {
            throw new IllegalArgumentException(
                    "Request body exceeds maximum size of " + MAX_JSON_BODY_BYTES + " bytes");
        }
        String text = new String(raw, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            return JsonMap.EMPTY;
        }
        return Json.parseObject(text);
    }

    static void sendOk(HttpExchange ex, int status, Record body) {
        sendOk(ex, status, Json.toMap(body));
    }

    static void sendOk(HttpExchange ex, int status, JsonMap body) {
        JsonMap resp = JsonMap.copyOf(body);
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
            byte[] payload = bytes;
            if (bytes.length >= GZIP_MIN_BYTES) {
                h.set("Vary", "Accept-Encoding");
                if (acceptsGzip(ex.getRequestHeaders().get("Accept-Encoding"))) {
                    byte[] compressed = gzipCompress(bytes);
                    if (compressed.length < bytes.length) {
                        payload = compressed;
                        h.set("Content-Encoding", "gzip");
                    }
                }
            }
            ex.sendResponseHeaders(status, payload.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(payload);
            }
        } catch (IOException ioe) {
            LOG.log(Level.FINE, "JSON response I/O error: " + ioe.getMessage());
        } finally {
            ex.close();
        }
    }

    private enum GzipPreference {
        UNSET,
        ALLOWED,
        REJECTED
    }

    static boolean acceptsGzip(@Nullable List<String> headerValues) {
        if (headerValues == null || headerValues.isEmpty()) {
            return false;
        }
        GzipPreference explicitGzip = GzipPreference.UNSET;
        boolean wildcardAllowed = false;
        for (String header : headerValues) {
            if (header == null || header.isBlank()) {
                continue;
            }
            for (String item : header.split(",")) {
                String trimmed = item.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                int semi = trimmed.indexOf(';');
                String coding = (semi >= 0 ? trimmed.substring(0, semi) : trimmed)
                        .trim()
                        .toLowerCase(Locale.ROOT);
                boolean allowed = semi < 0 || parseQualityPositive(trimmed.substring(semi + 1));
                if ("gzip".equals(coding) || "x-gzip".equals(coding)) {
                    explicitGzip = allowed ? GzipPreference.ALLOWED : GzipPreference.REJECTED;
                } else if ("*".equals(coding)) {
                    wildcardAllowed = allowed;
                }
            }
        }
        return switch (explicitGzip) {
            case ALLOWED -> true;
            case REJECTED -> false;
            case UNSET -> wildcardAllowed;
        };
    }

    static byte[] gzipCompress(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        }
        return baos.toByteArray();
    }

    private static boolean parseQualityPositive(String params) {
        for (String param : params.split(";")) {
            String p = param.trim();
            int eq = p.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = p.substring(0, eq).trim();
            if (!"q".equalsIgnoreCase(key)) {
                continue;
            }
            String val = p.substring(eq + 1).trim();
            try {
                return Double.parseDouble(val) > 0.0;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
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
