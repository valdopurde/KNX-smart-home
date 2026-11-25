package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.json.Json;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.web.SseHub;

import java.time.Instant;
import java.util.Map;

/**
 * Simulated KNX bus & BAOS 777 gateway used when running with --demo.
 */
public final class DemoSimulator {

    private final Map<String, GaValueState> states;
    private final TelegramLog telegramLog;
    private final SseHub sseHub;
    private final Runnable onStateChanged;

    public DemoSimulator(
            Map<String, GaValueState> states,
            TelegramLog telegramLog,
            SseHub sseHub,
            Runnable onStateChanged
    ) {
        this.states = states;
        this.telegramLog = telegramLog;
        this.sseHub = sseHub;
        this.onStateChanged = onStateChanged;
    }

    public BaosRestClient.DeviceInfo initState(TimerService timerService) {
        setDemo(GroupAddressRegistry.GA_APARTMENT_STATUS, true, "1.1.1");
        setDemo(GroupAddressRegistry.GA_COMFORT_MODE, true, "1.1.2");
        setDemo(GroupAddressRegistry.GA_VENTILATION, true, "1.1.2");

        setDemo(GroupAddressRegistry.GA_VANNITUBA_HOME, true, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 23.1, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, 25.3, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_SETPOINT, 24.0, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR, 24.0, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_HEATING, true, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_STATUS, false, "1.1.11");

        setDemo(GroupAddressRegistry.GA_ELUTUBA_HOME, true, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.8, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 21.5, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_HEATING, false, "1.1.12");

        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_HOME, true, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP, 20.2, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT, 20.5, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING, true, "1.1.13");

        timerService.initDemoTimers();
        telegramLog.record("IND", "1.1.1", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                "GroupValueWrite", "25.3 °C", "Vannituba Floor Temp");

        return new BaosRestClient.DeviceInfo(
                "KNX IP BAOS 777 (Demo)",
                "demo-v34",
                Instant.now().toString(),
                "manual",
                "Europe/Tallinn",
                true,
                10,
                1200
        );
    }

    public void applyWrite(GroupAddressSpec spec, Object val) {
        states.get(spec.ga()).update(val, "1.1.250", "SIM");
        TelegramLog.TelegramRecord tx = telegramLog.record("TX", "1.1.250", spec.ga(),
                "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), val), spec.label());
        sseHub.broadcast("telegram", Json.stringify(tx.toMap()));

        if (GroupAddressRegistry.GA_VANNITUBA_SETPOINT.equals(spec.ga())) {
            states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR).update(val, "1.1.1", "SIM");
        }
        recalcHeating(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP,
                GroupAddressRegistry.GA_VANNITUBA_SETPOINT, GroupAddressRegistry.GA_VANNITUBA_HOME,
                GroupAddressRegistry.GA_VANNITUBA_HEATING, "1.1.1");
        recalcHeating(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP,
                GroupAddressRegistry.GA_ELUTUBA_SETPOINT, GroupAddressRegistry.GA_ELUTUBA_HOME,
                GroupAddressRegistry.GA_ELUTUBA_HEATING, "1.1.12");
        recalcHeating(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP,
                GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT, GroupAddressRegistry.GA_MAGAMISTUBA_HOME,
                GroupAddressRegistry.GA_MAGAMISTUBA_HEATING, "1.1.13");
        onStateChanged.run();
    }

    public void tick() {
        Object rawFloor = states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).value();
        double floor = (rawFloor instanceof Number n) ? n.doubleValue() : 25.3;
        boolean heating = Boolean.TRUE.equals(states.get(GroupAddressRegistry.GA_VANNITUBA_HEATING).value());
        double delta = heating ? 0.1 : -0.1;
        double next = Math.round(Math.max(21.5, Math.min(27.5, floor + delta)) * 10.0) / 10.0;
        states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(next, "1.1.1", "SIM");
        TelegramLog.TelegramRecord rec = telegramLog.record("IND", "1.1.1", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                "GroupValueWrite", KnxValueCodec.formatValue(DptType.DPT_9_001, next), "Vannituba Floor Temp");
        sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
        onStateChanged.run();
    }

    private void setDemo(String ga, Object val, String src) {
        states.get(ga).update(val, src, "SIM");
    }

    private void recalcHeating(String airGa, String spGa, String homeGa, String heatGa, String src) {
        Object rawAir = states.get(airGa).value();
        Object rawSp = states.get(spGa).value();
        Object rawHome = states.get(homeGa).value();
        if (!(rawAir instanceof Number air) || !(rawSp instanceof Number sp) || !(rawHome instanceof Boolean home)) {
            return;
        }
        double effectiveSp = home ? sp.doubleValue() : (sp.doubleValue() - 2.0);
        boolean shouldHeat = air.doubleValue() < effectiveSp;
        Object current = states.get(heatGa).value();
        if (!(current instanceof Boolean b) || b != shouldHeat) {
            states.get(heatGa).update(shouldHeat, src, "SIM");
            GroupAddressSpec heatSpec = GroupAddressRegistry.byGa(heatGa);
            TelegramLog.TelegramRecord rec = telegramLog.record("IND", src, heatGa, "GroupValueWrite",
                    KnxValueCodec.formatValue(DptType.DPT_1, shouldHeat), heatSpec.label());
            sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
        }
    }
}
