package ee.knx.baos;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaosTimerPayloadTest {

    @Test
    void buildsExactBaos777WeeklyCronTimerPayload() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 22, 0, 45, 19);
        Map<String, Object> payload = BaosTimerCodec.buildWeeklyTimerPayload(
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
        JsonMap raw = Json.parseObject(realBaosJson);
        BaosRestClient.BaosTimer parsed = BaosTimerCodec.parseTimer(raw);
        assertEquals(0, parsed.id());
        assertEquals("Vannituba_Day", parsed.description());
        assertTrue(parsed.enabled());
        assertNotNull(parsed.cronTime());
        assertEquals(7, parsed.cronTime().hour());
        assertEquals(0, parsed.cronTime().minute());
        assertEquals(1, parsed.cronTime().second());
        assertEquals(7, parsed.daysOfWeek().size());
        assertNotNull(parsed.target());
        assertEquals(5, parsed.target().dpId());
        assertEquals(23.5, Json.asDouble(parsed.target().value()), 0.001);

        Map<String, Object> updatePayload = BaosTimerCodec.buildUpdateTimerEnabledPayload(
                parsed.id(), false, raw.getObject("configuration"));
        List<Object> timers = Json.asList(updatePayload.get("timers"));
        assertEquals(1, timers.size());
        Map<String, Object> updated = Json.asObject(timers.get(0));
        assertEquals(0, Json.asInt(updated.get("id")));
        assertEquals(Boolean.FALSE, updated.get("enabled"));
        assertEquals("Vannituba_Day", Json.asObject(updated.get("configuration")).get("description"));
    }

    @Test
    void buildsUpdateWeeklyTimerPayloadPreservingEnabledAndStartDate() {
        Map<String, Object> payload = BaosTimerCodec.buildUpdateWeeklyTimerPayload(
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

    @Test
    void stripsEmptyEndDateOnEnableToggle() {
        String rawJson = """
                {
                  "id": 2,
                  "enabled": false,
                  "configuration": {
                    "description": "Legacy_Timer",
                    "trigger": {
                      "type": "cron",
                      "parameters": {
                        "day_of_week": "mon,tue",
                        "start_date": "2026-11-21T13:57:01",
                        "end_date": "",
                        "hour": 7,
                        "minute": 0,
                        "second": 15
                      }
                    },
                    "job": {
                      "type": "set_datapoint_value",
                      "parameters": { "id": 5, "value": 24.0 }
                    }
                  }
                }
                """;
        JsonMap raw = Json.parseObject(rawJson);
        BaosRestClient.BaosTimer parsed = BaosTimerCodec.parseTimer(raw);
        Map<String, Object> payload = BaosTimerCodec.buildUpdateTimerEnabledPayload(
                parsed.id(), true, raw.getObject("configuration"));

        Map<String, Object> timer = Json.asObject(Json.asList(payload.get("timers")).get(0));
        assertEquals(Boolean.TRUE, timer.get("enabled"));
        Map<String, Object> tp = Json.asObject(
                Json.asObject(Json.asObject(timer.get("configuration")).get("trigger")).get("parameters"));
        assertFalse(tp.containsKey("end_date"), "Empty end_date must be stripped for BAOS 777 cron execution");
    }

    @Test
    void buildsBooleanAwayTimerAndGeneratesStartDateWhenBlankOnUpdate() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 8, 5, 0);
        Map<String, Object> createPayload = BaosTimerCodec.buildWeeklyTimerPayload(
                "All Rooms Away", 1, false, List.of("mon", "fri"), 9, 0, -5, now);
        Map<String, Object> createdTimer = Json.asObject(Json.asList(createPayload.get("timers")).get(0));
        Map<String, Object> createdCfg = Json.asObject(createdTimer.get("configuration"));
        Map<String, Object> createdTp = Json.asObject(Json.asObject(createdCfg.get("trigger")).get("parameters"));
        Map<String, Object> createdJp = Json.asObject(Json.asObject(createdCfg.get("job")).get("parameters"));

        assertEquals(55, Json.asInt(createdTp.get("second")), "Negative second wraps cleanly with floorMod");
        assertEquals(1, Json.asInt(createdJp.get("id")));
        assertEquals(Boolean.FALSE, createdJp.get("value"));

        Map<String, Object> updatePayload = BaosTimerCodec.buildUpdateWeeklyTimerPayload(
                7, true, "Vent Home", 19, true, List.of("sat", "sun"), 10, 30, 125, "   ");
        Map<String, Object> updatedCfg = Json.asObject(
                Json.asObject(Json.asList(updatePayload.get("timers")).get(0)).get("configuration"));
        Map<String, Object> updatedTp = Json.asObject(Json.asObject(updatedCfg.get("trigger")).get("parameters"));
        String startDate = Json.asString(updatedTp.get("start_date"));
        assertNotNull(startDate);
        assertFalse(startDate.isBlank());
        LocalDateTime parsedStart = LocalDateTime.parse(startDate, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        assertTrue(!parsedStart.isAfter(LocalDate.now().atStartOfDay()),
                "Fallback start_date must be in the past to avoid BAOS timezone skew, got: " + startDate);
        assertEquals(0, parsedStart.getHour());
        assertEquals(0, parsedStart.getMinute());
        assertEquals(0, parsedStart.getSecond());
        assertEquals(5, Json.asInt(updatedTp.get("second")));
    }

    @Test
    void buildUpdateTimerEnabledPayloadDoesNotMutateUnmodifiableCallerMaps() {
        Map<String, Object> triggerParams = Map.of(
                "day_of_week", "mon,tue",
                "start_date", "2026-11-21T13:57:01",
                "end_date", "",
                "hour", 7,
                "minute", 0,
                "second", 15
        );
        Map<String, Object> trigger = Map.of("type", "cron", "parameters", triggerParams);
        Map<String, Object> job = Map.of("type", "set_datapoint_value", "parameters", Map.of("id", 5, "value", 24.0));
        JsonMap rawConfig = JsonMap.unmodifiableCopy(
                Map.of("description", "Immutable_Timer", "trigger", trigger, "job", job));

        Map<String, Object> payload = BaosTimerCodec.buildUpdateTimerEnabledPayload(9, true, rawConfig);

        // Caller map remained untouched
        assertEquals("", triggerParams.get("end_date"));
        // Returned payload stripped blank end_date without throwing UnsupportedOperationException
        Map<String, Object> outTimer = Json.asObject(Json.asList(payload.get("timers")).get(0));
        Map<String, Object> outTp = Json.asObject(
                Json.asObject(Json.asObject(outTimer.get("configuration")).get("trigger")).get("parameters"));
        assertFalse(outTp.containsKey("end_date"));
        assertEquals("mon,tue", outTp.get("day_of_week"));
    }

    @Test
    void parsesNonIntegerCronFieldsWithoutThrowing() {
        String wildcardJson = """
                {
                  "id": 12,
                  "enabled": true,
                  "configuration": {
                    "description": "Every_15m",
                    "trigger": {
                      "type": "cron",
                      "parameters": {
                        "day_of_week": "mon,tue",
                        "hour": "*",
                        "minute": "*/15",
                        "second": "0,30"
                      }
                    },
                    "job": {
                      "type": "set_datapoint_value",
                      "parameters": { "id": 5, "value": 21.0 }
                    }
                  }
                }
                """;
        BaosRestClient.BaosTimer parsed = BaosTimerCodec.parseTimer(Json.parseObject(wildcardJson));
        assertEquals(12, parsed.id());
        assertTrue(parsed.enabled());
        assertNull(parsed.cronTime());
        assertEquals("*:*/15:0,30 (mon,tue)", parsed.schedule());
        assertNotNull(parsed.target());
        assertEquals(5, parsed.target().dpId());
    }
}
