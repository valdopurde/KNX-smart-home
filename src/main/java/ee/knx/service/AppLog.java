package ee.knx.service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());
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

    private final Deque<AppLogRecord> entries = new ArrayDeque<>(MAX_ENTRIES);
    private final Object lock = new Object();
    private final SimpleFormatter messageFormatter = new SimpleFormatter();
    private final ThreadLocal<Boolean> dispatching = ThreadLocal.withInitial(() -> Boolean.FALSE);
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
                TIME_FMT.format(ts),
                ts.toEpochMilli(),
                level != null ? level : "INFO",
                shortName(loggerName),
                message != null ? message : ""
        );
        synchronized (lock) {
            entries.addFirst(rec);
            while (entries.size() > MAX_ENTRIES) {
                entries.removeLast();
            }
        }
        Consumer<AppLogRecord> l = this.listener;
        if (l != null && !dispatching.get()) {
            dispatching.set(true);
            try {
                l.accept(rec);
            } catch (Exception ignored) {
                // Never break JUL logging if SSE broadcast throws
            } finally {
                dispatching.set(false);
            }
        }
        return rec;
    }

    public List<Map<String, Object>> recentMaps() {
        synchronized (lock) {
            List<Map<String, Object>> list = new ArrayList<>(entries.size());
            for (AppLogRecord r : entries) {
                list.add(r.toMap());
            }
            return list;
        }
    }

    public void clear() {
        synchronized (lock) {
            entries.clear();
        }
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
