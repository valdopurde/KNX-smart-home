package ee.knx.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class TelegramLogTest {

    @Test
    void retainsNewest100TelegramsInReverseChronologicalOrder() {
        TelegramLog log = new TelegramLog();
        for (int i = 0; i < 125; i++) {
            log.record("IND", "1.1." + i, "5/1/8", "GroupValueWrite", i + " °C", "Air");
        }

        List<Map<String, Object>> recent = log.recentMaps();
        assertEquals(100, recent.size());
        assertEquals("1.1.124", recent.get(0).get("source"));
        assertEquals("1.1.25", recent.get(99).get("source"));
    }
}
