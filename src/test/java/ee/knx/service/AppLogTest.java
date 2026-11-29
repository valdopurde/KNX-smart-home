package ee.knx.service;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.*;

class AppLogTest {

    @Test
    void capturesJulRecordsNewestFirstWithExceptionDetailAndBoundsSize() {
        AppLog log = new AppLog();
        List<AppLog.AppLogRecord> streamed = new ArrayList<>();
        log.setListener(streamed::add);

        Handler handler = log.createHandler();

        LogRecord fine = new LogRecord(Level.FINE, "ignored debug");
        fine.setLoggerName("ee.knx.service.Test");
        handler.publish(fine);
        assertEquals(0, log.recentMaps().size());

        LogRecord info = new LogRecord(Level.INFO, "Connected to {0}");
        info.setParameters(new Object[] { "BAOS 777" });
        info.setLoggerName("ee.knx.baos.BaosRestClient");
        handler.publish(info);

        LogRecord warn = new LogRecord(Level.WARNING, "Poll failed");
        warn.setLoggerName("ee.knx.service.CoolingService");
        warn.setThrown(new IOException("connection refused"));
        handler.publish(warn);

        List<Map<String, Object>> recent = log.recentMaps();
        assertEquals(2, recent.size());
        assertEquals(2, streamed.size());

        // Newest first
        assertEquals("WARNING", recent.get(0).get("level"));
        assertEquals("CoolingService", recent.get(0).get("logger"));
        assertEquals("Poll failed (IOException: connection refused)", recent.get(0).get("message"));

        assertEquals("INFO", recent.get(1).get("level"));
        assertEquals("BaosRestClient", recent.get(1).get("logger"));
        assertEquals("Connected to BAOS 777", recent.get(1).get("message"));

        // Bounded to 200 entries
        for (int i = 0; i < 210; i++) {
            log.record("INFO", "ee.knx.Main", "msg-" + i);
        }
        List<Map<String, Object>> capped = log.recentMaps();
        assertEquals(200, capped.size());
        assertEquals("msg-209", capped.get(0).get("message"));
        assertEquals("msg-10", capped.get(199).get("message"));
    }

    @Test
    void preventsInfiniteRecursionWhenListenerLogs() {
        AppLog log = new AppLog();
        List<String> seen = new ArrayList<>();
        log.setListener(rec -> {
            seen.add(rec.message());
            // Re-entrant record call inside listener must not re-invoke listener
            log.record("WARNING", "SseHub", "nested");
        });

        log.record("INFO", "Main", "outer");
        assertEquals(List.of("outer"), seen);
        assertEquals(2, log.recentMaps().size());
    }
}
