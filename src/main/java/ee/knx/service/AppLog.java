package ee.knx.service;

import java.time.Instant;
import java.util.LinkedHashMap;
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

    public record AppLogRecord(
            String time,
            long epochMs,
            String level,
            String logger,
            String message
    ) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("time", time);
            m.put("epochMs", epochMs);
            m.put("level", level);
            m.put("logger", logger);
            m.put("message", message);
            return m;
        }
    }

    private final RingLog<AppLogRecord> ring = new RingLog<>(MAX_ENTRIES);
    private final SimpleFormatter messageFormatter = new SimpleFormatter();
    private final ThreadLocal<Boolean> dispatching = new ThreadLocal<>();
    private volatile Consumer<AppLogRecord> listener;

    public static AppLog global() {
        return GLOBAL;
    }

    public void setListener(Consumer<AppLogRecord> listener) {
        this.listener = listener;
    }

    public AppLogRecord record(String level, String loggerName, String message) {
        return record(Instant.now(), level, loggerName, message);
    }

    public AppLogRecord record(Instant when, String level, String loggerName, String message) {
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

    public List<Map<String, Object>> recentMaps() {
        return ring.recentMaps(AppLogRecord::toMap);
    }

    public List<Map<String, Object>> recentMapsSince(long sinceSeq) {
        return ring.recentMapsSince(sinceSeq, AppLogRecord::toMap);
    }

    public Handler createHandler() {
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord r) {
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

    public static String shortName(String name) {
        if (name == null || name.isBlank()) {
            return "app";
        }
        int idx = name.lastIndexOf('.');
        return idx >= 0 ? name.substring(idx + 1) : name;
    }
}
