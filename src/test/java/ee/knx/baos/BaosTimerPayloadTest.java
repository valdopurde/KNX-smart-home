package ee.knx.baos;

import ee.knx.json.Json;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaosTimerPayloadTest {

    @Test
    void buildsExactBaos777WeeklyCronTimerPayload() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 22, 0, 45, 19);
        Map<String, Object> payload = BaosRestClient.buildWeeklyTimerPayload(
                "Vannituba Morning",
                5,
                23.5,
                List.of("mon", "tue", "wed", "thu", "fri"),
                7,
                30,
                35,
                now
        );

        String json = Json.stringify(payload);
        Map<String, Object> parsed = Json.parseObject(json);
        List<Object> timers = Json.asList(parsed.get("timers"));
        assertNotNull(timers);
        assertEquals(1, timers.size());

        Map<String, Object> timer = Json.asObject(timers.get(0));
        assertEquals(Boolean.TRUE, timer.get("enabled"));
        assertFalse(timer.containsKey("id"));

        Map<String, Object> cfg = Json.asObject(timer.get("configuration"));
        assertEquals("Vannituba Morning", cfg.get("description"));

        Map<String, Object> trig = Json.asObject(cfg.get("trigger"));
        assertEquals("cron", trig.get("type"));
        Map<String, Object> tp = Json.asObject(trig.get("parameters"));
        assertEquals("mon,tue,wed,thu,fri", tp.get("day_of_week"));
        assertEquals("2026-11-22 00:45:19", tp.get("start_date"));
        assertFalse(tp.containsKey("end_date"));
        assertEquals(7, Json.asInt(tp.get("hour")));
        assertEquals(30, Json.asInt(tp.get("minute")));
        assertEquals(35, Json.asInt(tp.get("second")));

        Map<String, Object> job = Json.asObject(cfg.get("job"));
        assertEquals("set_datapoint_value", job.get("type"));
        Map<String, Object> jp = Json.asObject(job.get("parameters"));
        assertEquals(5, Json.asInt(jp.get("id")));
        assertEquals(23.5, Json.asDouble(jp.get("value")), 0.001);
    }

    @Test
    void parsesRealBaos777TimerAndBuildsTogglePayload() {
        String realBaosJson = """
                {
                  "configuration": {
                    "description": "Vannituba_Day",
                    "job": {
                      "parameters": { "id": 5, "value": 23.5 },
                      "type": "set_datapoint_value"
                    },
                    "trigger": {
                      "parameters": {
                        "day_of_week": "mon,tue,wed,thu,fri,sat,sun",
                        "hour": 7,
                        "minute": 0,
                        "second": 1,
                        "start_date": "2026-11-21T13:57:01"
                      },
                      "type": "cron"
                    }
                  },
                  "enabled": true,
                  "id": 0
                }
                """;
        Map<String, Object> raw = Json.parseObject(realBaosJson);
        BaosRestClient.BaosTimer parsed = BaosRestClient.parseTimer(raw);
        assertEquals(0, parsed.id());
        assertEquals("Vannituba_Day", parsed.description());
        assertTrue(parsed.enabled());
        assertEquals(7, parsed.hour());
        assertEquals(0, parsed.minute());
        assertEquals(1, parsed.second());
        assertEquals(7, parsed.daysOfWeek().size());
        assertEquals(5, parsed.targetDpId());
        assertEquals(23.5, Json.asDouble(parsed.targetValue()), 0.001);

        Map<String, Object> updatePayload = BaosRestClient.buildUpdateTimerEnabledPayload(
                parsed.id(), false, parsed.rawConfiguration());
        List<Object> timers = Json.asList(updatePayload.get("timers"));
        assertEquals(1, timers.size());
        Map<String, Object> updated = Json.asObject(timers.get(0));
        assertEquals(0, Json.asInt(updated.get("id")));
        assertEquals(Boolean.FALSE, updated.get("enabled"));
        assertEquals("Vannituba_Day", Json.asObject(updated.get("configuration")).get("description"));
    }

    @Test
    void buildsUpdateWeeklyTimerPayloadPreservingEnabledAndStartDate() {
        Map<String, Object> payload = BaosRestClient.buildUpdateWeeklyTimerPayload(
                4,
                false,
                "Elutuba_Evening",
                8,
                20.5,
                List.of("mon", "wed", "fri"),
                19,
                30,
                45,
                "2026-11-21T16:59:46"
        );
        List<Object> timers = Json.asList(payload.get("timers"));
        assertEquals(1, timers.size());
        Map<String, Object> timer = Json.asObject(timers.get(0));
        assertEquals(4, Json.asInt(timer.get("id")));
        assertEquals(Boolean.FALSE, timer.get("enabled"));

        Map<String, Object> cfg = Json.asObject(timer.get("configuration"));
        assertEquals("Elutuba_Evening", cfg.get("description"));
        Map<String, Object> tp = Json.asObject(Json.asObject(cfg.get("trigger")).get("parameters"));
        assertEquals("mon,wed,fri", tp.get("day_of_week"));
        assertEquals("2026-11-21T16:59:46", tp.get("start_date"));
        assertFalse(tp.containsKey("end_date"));
        assertEquals(19, Json.asInt(tp.get("hour")));
        assertEquals(30, Json.asInt(tp.get("minute")));
        assertEquals(45, Json.asInt(tp.get("second")));

        Map<String, Object> jp = Json.asObject(Json.asObject(cfg.get("job")).get("parameters"));
        assertEquals(8, Json.asInt(jp.get("id")));
        assertEquals(20.5, Json.asDouble(jp.get("value")), 0.001);
    }
}
