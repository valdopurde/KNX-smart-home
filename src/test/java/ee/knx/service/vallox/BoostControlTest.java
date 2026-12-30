package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BoostControlTest {

    @Test
    void supportsBoostModeCountdownExtendSettingsAndCancelsOnHomeAwayOrOtherModes() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        // Boost works even in cold weather while rooms are heating (no Cooling blockers)
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setOutdoorAirTempC(-4.0);
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {
            // Before first poll -> DISABLED
            assertEquals(ValloxService.STATE_DISABLED, svc.evaluateBoost().state());
            assertEquals("Boost 25min", svc.evaluateBoost().buttonLabel());

            svc.pollQuietly();
            ValloxModels.BoostStatus ready = svc.evaluateBoost();
            assertEquals(ValloxService.STATE_ENABLED, ready.state());
            assertEquals("Boost 25min", ready.buttonLabel());

            // Update Boost settings (fan % and target temp)
            ValloxProtocol.ValloxData afterSettings = svc.updateModeSettings(
                    new ValloxModels.ModeSettingsUpdate.Boost(80, 16.5));
            assertEquals(80, afterSettings.boostSpeedPct());
            assertEquals(16.5, afterSettings.boostTargetTempC(), 0.05);
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Boost(9, null)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Boost(101, null)));
            assertThrows(IllegalArgumentException.class,
                    () -> svc.updateModeSettings(new ValloxModels.ModeSettingsUpdate.Boost(null, 19.0)));

            // Start Boost -> 25 min countdown, offers +15 extend
            ValloxModels.BoostStatus started = svc.startBoost();
            assertEquals(ValloxService.STATE_RUNNING, started.state());
            assertEquals(25, started.remainingMinutes());
            assertTrue(started.canExtend());
            assertEquals(15, started.extendMinutes());
            assertEquals("Boost 25min | +15", started.buttonLabel());
            assertTrue(svc.isBoostActive());
            assertEquals(80, vallox.readTables().fanSpeedPct());

            // Tick 1 minute -> 24 min; duplicate startBoost does not reset; room heating does not stop Boost
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Boost 24min | +15", svc.evaluateBoost().buttonLabel());
            assertEquals(24, svc.startBoost().remainingMinutes());
            svc.enforceSafetyStopIfHeating();
            assertEquals(24, vallox.readTables().boostTimerMinutes());

            // Extend +15 -> 39, +15 -> 54 (+5 offered), +5 -> 59 (max, cannot extend further)
            ValloxModels.BoostStatus ext39 = svc.extendBoost();
            assertEquals(39, ext39.remainingMinutes());
            assertEquals("Boost 39min | +15", ext39.buttonLabel());

            ValloxModels.BoostStatus ext54 = svc.extendBoost();
            assertEquals(54, ext54.remainingMinutes());
            assertEquals(5, ext54.extendMinutes());
            assertEquals("Boost 54min | +5", ext54.buttonLabel());

            ValloxModels.BoostStatus ext59 = svc.extendBoost();
            assertEquals(59, ext59.remainingMinutes());
            assertFalse(ext59.canExtend());
            assertEquals(0, ext59.extendMinutes());
            assertEquals("Boost 59min", ext59.buttonLabel());
            assertThrows(IllegalArgumentException.class, svc::extendBoost);

            // Switching to Away stops Boost and sets Away profile
            assertTrue(svc.onVentilationProfileSelected(false));
            assertEquals(0, vallox.readTables().boostTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertEquals(ValloxService.STATE_ENABLED, svc.evaluateBoost().state());

            // Starting Boost clears active Fireplace and vice versa; starting Cooling clears Boost
            svc.startFireplace();
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
            svc.startBoost();
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(25, vallox.readTables().boostTimerMinutes());

            vallox.setOutdoorAirTempC(12.0);
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);
            svc.pollQuietly();
            svc.startCooling();
            assertEquals(0, vallox.readTables().boostTimerMinutes());
            assertEquals(25, vallox.readTables().extraTimerMinutes());

            svc.startBoost();
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertEquals(25, vallox.readTables().boostTimerMinutes());
        }
    }
}
