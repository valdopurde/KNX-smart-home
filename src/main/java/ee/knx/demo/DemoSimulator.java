package ee.knx.demo;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.logging.TelegramLog;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.timer.TimerService;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Simulated KNX bus & BAOS 777 gateway used when running with --demo.
 */
public final class DemoSimulator {

    private final Map<String, GaValueState> states;
    private final TelegramLog telegramLog;
    private final Runnable onStateChanged;

    public DemoSimulator(
            Map<String, GaValueState> states,
            TelegramLog telegramLog,
            Runnable onStateChanged) {
        this.states = states;
        this.telegramLog = telegramLog;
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
                1200);
    }

    public void initDemoHeatingStats(HeatingStatsStore heatingStatsStore) {
        YearMonth curMonth = YearMonth.now(ZoneId.systemDefault());
        Map<String, Integer> demoHeating = new LinkedHashMap<>();
        demoHeating.put(curMonth.minusMonths(3).toString(), 610);
        demoHeating.put(curMonth.minusMonths(2).toString(), 1180);
        demoHeating.put(curMonth.minusMonths(1).toString(), 1420);
        demoHeating.put(curMonth.toString(), 485);
        heatingStatsStore.initDemoHeatingMinutes(demoHeating);

        Map<String, Integer> demoValloxHeating = new LinkedHashMap<>();
        demoValloxHeating.put(curMonth.minusMonths(3).toString(), 185_400);
        demoValloxHeating.put(curMonth.minusMonths(2).toString(), 412_800);
        demoValloxHeating.put(curMonth.minusMonths(1).toString(), 648_000);
        demoValloxHeating.put(curMonth.toString(), 216_000);
        heatingStatsStore.initDemoValloxHeatingWattMinutes(demoValloxHeating);
    }

    public void applyWrite(GroupAddressSpec spec, Object val) {
        stateFor(spec.ga()).update(val, "1.1.250", "SIM");
        telegramLog.record("TX", "1.1.250", spec.ga(),
                "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), val), spec.label());

        if (GroupAddressRegistry.GA_VANNITUBA_SETPOINT.equals(spec.ga())) {
            stateFor(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR).update(val, "1.1.1", "SIM");
        }
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            recalcHeating(rd.airTempGa(), rd.setpointGa(), rd.homeGa(), rd.heatingGa(), rd.heatingSourcePa());
        }
        onStateChanged.run();
    }

    public void tick() {
        Object rawFloor = stateFor(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).value();
        double floor = (rawFloor instanceof Number n) ? n.doubleValue() : 25.3;
        boolean heating = Boolean.TRUE.equals(stateFor(GroupAddressRegistry.GA_VANNITUBA_HEATING).value());
        double delta = heating ? 0.1 : -0.1;
        double next = Math.round(Math.max(21.5, Math.min(27.5, floor + delta)) * 10.0) / 10.0;
        stateFor(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(next, "1.1.1", "SIM");
        telegramLog.record("IND", "1.1.1", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                "GroupValueWrite", KnxValueCodec.formatValue(DptType.DPT_9_001, next), "Vannituba Floor Temp");
        onStateChanged.run();
    }

    private GaValueState stateFor(String ga) {
        GaValueState st = states.get(ga);
        if (st == null) {
            throw new IllegalStateException("Missing GaValueState for " + ga);
        }
        return st;
    }

    private void setDemo(String ga, Object val, String src) {
        stateFor(ga).update(val, src, "SIM");
    }

    private void recalcHeating(String airGa, String spGa, String homeGa, String heatGa, String src) {
        Object rawAir = stateFor(airGa).value();
        Object rawSp = stateFor(spGa).value();
        Object rawHome = stateFor(homeGa).value();
        if (!(rawAir instanceof Number air) || !(rawSp instanceof Number sp) || !(rawHome instanceof Boolean home)) {
            return;
        }
        double effectiveSp = home ? sp.doubleValue() : (sp.doubleValue() - 2.0);
        boolean shouldHeat = air.doubleValue() < effectiveSp;
        Object current = stateFor(heatGa).value();
        if (!(current instanceof Boolean b) || b != shouldHeat) {
            stateFor(heatGa).update(shouldHeat, src, "SIM");
            GroupAddressSpec heatSpec = GroupAddressRegistry.byGa(heatGa);
            telegramLog.record("IND", src, heatGa, "GroupValueWrite",
                    KnxValueCodec.formatValue(DptType.DPT_1, shouldHeat),
                    heatSpec != null ? heatSpec.label() : heatGa);
        }
    }
}
