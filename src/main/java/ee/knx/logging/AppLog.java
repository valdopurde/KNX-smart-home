package ee.knx.logging;

import ee.knx.json.Json;
import ee.knx.json.JsonObject;
import ee.knx.util.RingLog;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;

/**
 * Thread-safe bounded ring buffer of recent application server logs captured from java.util.logging.
 */
public final class AppLog {

    private static final int MAX_ENTRIES = 200;
    private static final AppLog GLOBAL = new AppLog();

    @JsonObject
    public record AppLogRecord(
            String time,
            long epochMs,
            String level,
            String logger,
            String message
    ) {}

    private final RingLog<AppLogRecord> ring = new RingLog<>(MAX_ENTRIES);
    private final SimpleFormatter messageFormatter = new SimpleFormatter();
    private final ThreadLocal<Boolean> dispatching = new ThreadLocal<>();
    private volatile @Nullable Consumer<AppLogRecord> listener;

    public static AppLog global() {
        return GLOBAL;
    }

    public void setListener(@Nullable Consumer<AppLogRecord> listener) {
        this.listener = listener;
    }

    public AppLogRecord record(@Nullable String level, @Nullable String loggerName, @Nullable String message) {
        return record(Instant.now(), level, loggerName, message);
    }

    public AppLogRecord record(
            @Nullable Instant when, @Nullable String level, @Nullable String loggerName, @Nullable String message) {
        Instant ts = when != null ? when : Instant.now();
        AppLogRecord rec = new AppLogRecord(
                RingLog.formatTime(ts),
                ts.toEpochMilli(),
                level != null ? level : "INFO",
                shortName(loggerName),
                message != null ? message : ""
        );
        ring.append(rec);
        Consumer<AppLogRecord> l = this.listener;
        if (l != null && !Boolean.TRUE.equals(dispatching.get())) {
            dispatching.set(Boolean.TRUE);
            try {
                l.accept(rec);
            } catch (Exception ignored) {
                // Never break JUL logging if SSE broadcast throws
            } finally {
                dispatching.remove();
            }
        }
        return rec;
    }

    public long latestSeq() {
        return ring.latestSeq();
    }

    public List<AppLogRecord> recent() {
        return ring.recent();
    }

    public List<AppLogRecord> recentSince(long sinceSeq) {
        return ring.recentSince(sinceSeq);
    }

    public List<Map<String, @Nullable Object>> recentMaps() {
        return ring.recentMaps(Json::toMap);
    }

    public List<Map<String, @Nullable Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, Json::toMap);
    }

    public Handler createHandler() {
        Handler handler = new Handler() {
            @Override
            public void publish(@Nullable LogRecord r) {
                if (r == null || !isLoggable(r)) {
                    return;
                }
                String msg = messageFormatter.formatMessage(r);
                if (msg == null) {
                    msg = "";
                }
                Throwable thrown = r.getThrown();
                if (thrown != null) {
                    String errDetail = thrown.getMessage() != null && !thrown.getMessage().isBlank()
                            ? thrown.getClass().getSimpleName() + ": " + thrown.getMessage()
                            : thrown.getClass().getSimpleName();
                    msg = msg.isEmpty() ? errDetail : msg + " (" + errDetail + ")";
                }
                record(Instant.ofEpochMilli(r.getMillis()),
                        r.getLevel() != null ? r.getLevel().getName() : "INFO",
                        r.getLoggerName(),
                        msg);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        handler.setLevel(Level.INFO);
        return handler;
    }

    public static String shortName(@Nullable String name) {
        if (name == null || name.isBlank()) {
            return "app";
        }
        int idx = name.lastIndexOf('.');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }
}
