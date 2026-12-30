package ee.knx.service.vallox;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class FireplaceMonitorTest {

    @Test
    void supportsFireplaceModeIndependentlyOfHeatingAndCancelsOnHomeOrAway() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        // Cold winter + room heating: Cooling is DISABLED, but Fireplace MUST still be ENABLED
        states.get(GroupAddressRegistry.GA_ELUTUBA_HEATING).update(true, "1.1.12", "KNX_BUS");
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setOutdoorAirTempC(-5.0);
        try (ValloxService svc = new ValloxService(vallox, states, Map.of(), () -> {})) {

            // Before first poll -> DISABLED
            assertEquals(ValloxService.STATE_DISABLED, svc.evaluateFireplace().state());

            svc.pollQuietly();
            assertEquals(ValloxService.STATE_DISABLED, svc.evaluateCooling().state());
            ValloxModels.FireplaceStatus ready = svc.evaluateFireplace();
            assertEquals(ValloxService.STATE_ENABLED, ready.state());
            assertEquals("Fireplace", ready.buttonLabel());

            // Start Fireplace -> 15 min countdown
            ValloxModels.FireplaceStatus started = svc.startFireplace();
            assertEquals(ValloxService.STATE_RUNNING, started.state());
            assertEquals(15, started.remainingMinutes());
            assertEquals("Fireplace 15min", started.buttonLabel());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());

            // Tick 1 min -> 14 min; duplicate click while running does not reset; room heating does NOT stop Fireplace
            vallox.tickMinute();
            svc.pollQuietly();
            assertEquals("Fireplace 14min", svc.evaluateFireplace().buttonLabel());
            assertEquals(14, svc.startFireplace().remainingMinutes());
            svc.enforceSafetyStopIfHeating();
            assertEquals(14, vallox.readTables().fireplaceTimerMinutes());

            // Switching Ventilation to Away stops Fireplace and sets Away profile
            svc.onVentilationProfileSelected(false);
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertEquals(ValloxService.STATE_ENABLED, svc.evaluateFireplace().state());

            // Starting Fireplace while Cooling is running stops Cooling (4614=0) and activates Fireplace (4613=15)
            vallox.setOutdoorAirTempC(11.5);
            ValloxTestSupport.setAllRoomsEligibleForCooling(states);
            svc.pollQuietly();
            svc.startCooling();
            assertEquals(25, vallox.readTables().extraTimerMinutes());
            svc.startFireplace();
            assertEquals(0, vallox.readTables().extraTimerMinutes());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
        }
    }

    @Test
    void apiFireplaceRuns59MinPollsSmartPlugRenewsOver100WAndExitsWhenUnder100W() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(142.5);

        try (ValloxService svc = new ValloxService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();

            // 1. Turning ON via API starts Fireplace for 59 minutes and enables 1-minute smart-plug polling
            ValloxModels.FireplaceStatus started = svc.startFireplaceFromApi();
            assertEquals(ValloxService.STATE_RUNNING, started.state());
            assertEquals(59, started.remainingMinutes());
            assertEquals("Fireplace 59min", started.buttonLabel());
            assertTrue(started.isActive());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // 2. Poll while > 100W and timer > 1 min -> stays in Fireplace mode without resetting timer
            vallox.tickMinute(); // 58 min left
            svc.pollSmartPlugForFireplace();
            assertEquals(58, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(142.5, svc.lastPlugWatts(), 0.01);

            // 3. Countdown reaches renewal threshold (<= 3 min) with plug > 100W -> renews to 59 min!
            for (int i = 0; i < 55; i++) {
                vallox.tickMinute();
            }
            assertEquals(3, vallox.readTables().fireplaceTimerMinutes());
            plug.setPowerWatts(105.0);
            svc.pollSmartPlugForFireplace();
            // Seamlessly renews to 59 minutes with drift/retry margin before reaching 0
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // 3b. If Fireplace timer hits 0 on Vallox while Shelly still reports > 100W -> turns Fireplace back ON!
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0));
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            svc.pollSmartPlugForFireplace();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // 4. Plug drops to <= 100W (e.g. 100.0W boundary) -> exits Fireplace and restores previous Away profile
            plug.setPowerWatts(100.0);
            svc.pollSmartPlugForFireplace();
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // 5. Explicit API OFF while running also stops Fireplace and restores previous Home profile
            vallox.setBaseProfileHome(true);
            svc.pollQuietly();
            plug.setPowerWatts(180.0);
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            ValloxModels.FireplaceStatus stopped = svc.stopFireplaceFromApi();
            assertEquals(ValloxService.STATE_ENABLED, stopped.state());
            assertFalse(stopped.isActive());
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

            // 6. Unreachable smart plug: 1 failure stays active, a success resets counter, 2 consecutive failures exit Fireplace
            vallox.setBaseProfileHome(false);
            svc.pollQuietly();
            plug.setPowerWatts(160.0);
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // 1st failure -> stays in Fireplace mode
            plug.setError(new IOException("Connection timed out"));
            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Successful poll resets consecutive failure counter
            plug.setPowerWatts(155.0);
            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertNull(svc.lastPlugError());

            // Now 2 consecutive failures -> exits Fireplace and restores Away profile
            plug.setError(new IOException("No route to host"));
            svc.pollSmartPlugForFireplace(); // failure 1/2
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            svc.pollSmartPlugForFireplace(); // failure 2/2 -> exit!
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());
        }
    }

    @Test
    void generalFireplacePlugPollingTurnsOffAccidentalAppOrValloxFireplaceAfterFirstPoll() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false); // Previous profile is Away
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(2.5); // Appliance is OFF (<= 100W)

        try (ValloxService svc = new ValloxService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // Case 1: Accidental Fireplace click from App Web UI -> starts 1-minute plug polling,
            // and exits Fireplace on the very first poll (<= 100W), restoring Away
            ValloxModels.FireplaceStatus uiStarted = svc.startFireplace();
            assertEquals(ValloxService.STATE_RUNNING, uiStarted.state());
            assertEquals(15, uiStarted.remainingMinutes());
            assertTrue(uiStarted.isActive());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            svc.pollSmartPlugForFireplace();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_AWAY, vallox.readTables().state());

            // Case 2: Accidental Fireplace activation on Vallox controller / MyVallox Web UI ->
            // pollQuietly() detects active Fireplace, starts 1-minute plug polling, and first poll turns it off
            vallox.setBaseProfileHome(true); // Previous profile is Home
            svc.pollQuietly();
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());

            svc.pollSmartPlugForFireplace();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());
            assertEquals(ValloxProtocol.STATE_HOME, vallox.readTables().state());

            // Case 3: External Vallox activation while appliance IS running (> 100W) -> stays in Fireplace mode
            plug.setPowerWatts(145.0);
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            svc.pollSmartPlugForFireplace();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes());
        }
    }

    @Test
    void staleInFlightSmartPlugPollDoesNotKillRestartedFireplaceSession() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        vallox.setBaseProfileHome(false);

        CountDownLatch pollInFlight = new CountDownLatch(1);
        CountDownLatch releasePoll = new CountDownLatch(1);
        AtomicBoolean blockNext = new AtomicBoolean(false);
        AtomicReference<SmartPlugClient.PlugStatus> nextStatus =
                new AtomicReference<>(new SmartPlugClient.PlugStatus(true, 0.0));

        SmartPlugClient blockingPlug = new SmartPlugClient() {
            @Override
            public String baseUrl() { return "http://192.168.0.190"; }
            @Override
            public PlugStatus readStatus() {
                if (blockNext.compareAndSet(true, false)) {
                    pollInFlight.countDown();
                    try {
                        releasePoll.await(3, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return nextStatus.get();
            }
        };

        try (ValloxService svc = new ValloxService(vallox, blockingPlug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startFireplaceFromApi();
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Launch a poll that will block in readStatus() and eventually return 0.0W (<= 100W)
            blockNext.set(true);
            Thread stalePollThread = new Thread(svc::pollSmartPlugForFireplace);
            stalePollThread.start();
            assertTrue(pollInFlight.await(2, TimeUnit.SECONDS));

            // While that poll is in flight, Fireplace is stopped and restarted as a fresh session
            svc.stopFireplaceFromApi();
            svc.startFireplaceFromApi();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());

            // Release the stale 0.0W poll — it must be ignored and NOT kill the new Fireplace session
            releasePoll.countDown();
            stalePollThread.join(3000);

            assertTrue(svc.isFireplaceActive(), "Stale plug poll must not stop a restarted Fireplace session");
            assertTrue(svc.isPlugPollingActive(), "Stale plug poll must not cancel new plug polling");
            assertEquals(59, vallox.readTables().fireplaceTimerMinutes());
            assertNull(svc.lastPlugWatts(), "Stale plug poll must not overwrite new session telemetry");
        }
    }

    @Test
    void smartPlugPingTracksConnectedStateWithoutAffectingFireplace() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(2.4);

        AtomicInteger stateChanges = new AtomicInteger();
        try (ValloxService svc = new ValloxService(vallox, plug, states, Map.of(), stateChanges::incrementAndGet)) {
            svc.pollQuietly();
            assertFalse(svc.isPlugConnected(), "Initially disconnected before first ping");

            // Successful ping marks connected, updates power & timestamp, and leaves Fireplace untouched
            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected());
            assertEquals(2.4, svc.lastPlugWatts(), 0.01);
            assertNull(svc.lastPlugError());
            assertNotNull(svc.evaluateFireplace().lastPlugPollAt());
            assertFalse(svc.isFireplaceActive());

            // Failed ping flips connected to false and records error
            plug.setError(new IOException("Connection timed out"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            assertEquals("Connection timed out", svc.lastPlugError());

            // Subsequent successful ping recovers connected state and clears error
            plug.setPowerWatts(0.0);
            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected());
            assertNull(svc.lastPlugError());

            // Starting Fireplace via API (/api/fireplace/on) after a failed ping marks Shelly connected immediately
            plug.setError(new IOException("Brief Wi-Fi hiccup"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            assertNotNull(svc.lastPlugError());

            svc.startFireplaceFromApi();
            assertTrue(svc.isPlugConnected(), "API Fireplace trigger from Shelly must immediately mark Shelly connected");
            assertNull(svc.lastPlugError());
            assertTrue(svc.isFireplaceActive());
            svc.stopFireplaceFromApi();

            // Startup/external Fireplace while disconnected: passive ping still probes and marks connected without stopping Fireplace
            plug.setError(new IOException("Offline before start"));
            svc.pingSmartPlug();
            assertFalse(svc.isPlugConnected());
            plug.setPowerWatts(2.4); // below 100W, passive ping must NOT exit Fireplace
            vallox.writeRegisters(Map.of(ValloxProtocol.A_CYC_FIREPLACE_TIMER, 15));
            svc.pollQuietly();
            assertTrue(svc.isPlugPollingActive());
            assertFalse(svc.isPlugConnected());

            svc.pingSmartPlug();
            assertTrue(svc.isPlugConnected(), "Passive ping must still recover disconnected state during active polling");
            assertNull(svc.lastPlugError());
            assertTrue(svc.isFireplaceActive(), "Passive ping must not exit Fireplace");
        }
    }

    @Test
    void fireplaceSmartPlugPollDoesNotClobberExternallyStartedBoost() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(450.0);

        try (ValloxService svc = new ValloxService(vallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startFireplaceFromApi();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // Externally replace Fireplace with Boost directly on Vallox (without ValloxService seeing it yet)
            vallox.writeRegisters(Map.of(
                    ValloxProtocol.A_CYC_FIREPLACE_TIMER, 0,
                    ValloxProtocol.A_CYC_BOOST_TIMER, 20
            ));

            // 1-minute Shelly poll reads >100W and inspects Vallox: must NOT overwrite Boost with Fireplace
            svc.pollSmartPlugForFireplace();

            ValloxProtocol.ValloxData after = vallox.readTables();
            assertEquals(20, after.boostTimerMinutes(), "Externally started Boost must not be clobbered");
            assertEquals(0, after.fireplaceTimerMinutes(), "Fireplace must not be renewed while Boost is active");
            assertFalse(svc.isPlugPollingActive(), "Plug polling must stop once Boost replaced Fireplace");
        }
    }

    @Test
    void plugPollingStatusAndPassivePingDoNotBlockWhileValloxPollHoldsGatewayLock() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        CountDownLatch readEntered = new CountDownLatch(1);
        CountDownLatch allowReadFinish = new CountDownLatch(1);
        AtomicBoolean blockNextRead = new AtomicBoolean(false);

        ValloxClient blockingVallox = new ValloxClient() {
            @Override
            public String host() { return delegate.host(); }

            @Override
            public int port() { return delegate.port(); }

            @Override
            public boolean isConnected() { return delegate.isConnected(); }

            @Override
            public String lastError() { return delegate.lastError(); }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                if (blockNextRead.compareAndSet(true, false)) {
                    readEntered.countDown();
                    try {
                        allowReadFinish.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return delegate.readTables();
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                delegate.writeRegisters(registerValues);
            }

            @Override
            public void close() { delegate.close(); }
        };

        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(12.5);

        try (ValloxService svc = new ValloxService(blockingVallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();

            blockNextRead.set(true);
            Thread slowPoll = new Thread(svc::pollQuietly, "test-slow-vallox-poll");
            slowPoll.start();
            assertTrue(readEntered.await(2, TimeUnit.SECONDS),
                    "Background Vallox poll should hold gateway lock inside readTables()");

            CountDownLatch nonBlockingDone = new CountDownLatch(1);
            Thread probe = new Thread(() -> {
                assertFalse(svc.isPlugPollingActive());
                svc.pingSmartPlug();
                assertTrue(svc.isPlugConnected());
                assertEquals(12.5, svc.lastPlugWatts(), 0.01);
                nonBlockingDone.countDown();
            }, "test-plug-probe");
            probe.start();

            try {
                assertTrue(nonBlockingDone.await(1, TimeUnit.SECONDS),
                        "isPlugPollingActive() and pingSmartPlug() must not block on ValloxGatewayService.lock");
            } finally {
                allowReadFinish.countDown();
                slowPoll.join(2000);
                probe.join(2000);
            }
        }
    }

    @Test
    void stopsPlugPollingWhenValloxGoesOfflineAndResumesIfStillActiveOnReconnect() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient delegate = new DemoValloxClient("192.168.0.193", 80);
        AtomicBoolean offline = new AtomicBoolean(false);
        AtomicInteger writeAttemptsWhileOffline = new AtomicInteger(0);

        ValloxClient flakyVallox = new ValloxClient() {
            private volatile boolean connected = false;
            private volatile String lastError = null;

            @Override public String host() { return delegate.host(); }
            @Override public int port() { return delegate.port(); }
            @Override public boolean isConnected() { return connected; }
            @Override public String lastError() { return lastError; }

            @Override
            public ValloxProtocol.ValloxData readTables() throws IOException {
                if (offline.get()) {
                    connected = false;
                    lastError = "Connect timed out";
                    throw new IOException("Connect timed out");
                }
                ValloxProtocol.ValloxData d = delegate.readTables();
                connected = true;
                lastError = null;
                return d;
            }

            @Override
            public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
                if (offline.get()) {
                    writeAttemptsWhileOffline.incrementAndGet();
                    connected = false;
                    lastError = "Connect timed out";
                    throw new IOException("Connect timed out");
                }
                delegate.writeRegisters(registerValues);
                connected = true;
                lastError = null;
            }
        };

        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(160.0);

        try (ValloxService svc = new ValloxService(flakyVallox, plug, states, Map.of(), () -> {})) {
            svc.pollQuietly();
            svc.startFireplaceFromApi();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // Vallox goes offline -> pollQuietly() stops 1-minute Shelly polling immediately
            offline.set(true);
            svc.pollQuietly();
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // Even if plug drops <= 100W and plug poller runs, must not loop or try writing to offline Vallox
            plug.setPowerWatts(5.0);
            svc.pollSmartPlugForFireplace();
            assertEquals(0, writeAttemptsWhileOffline.get());
            assertFalse(svc.isPlugPollingActive());

            // Vallox comes back online while Fireplace is still active -> 1-minute plug polling resumes automatically
            offline.set(false);
            svc.pollQuietly();
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // If Vallox drops right as Shelly tries to stop Fireplace, plug polling must stop instead of looping
            offline.set(true);
            svc.pollSmartPlugForFireplace();
            assertFalse(svc.isPlugPollingActive());
            assertFalse(svc.isFireplaceActive());
        }
    }

    @Test
    void automaticFireplaceApiOnRequiresOutdoorTempAboveZeroWhileApiOffStillWorks() throws Exception {
        Map<String, GaValueState> states = ValloxTestSupport.newStates();
        DemoValloxClient vallox = new DemoValloxClient("192.168.0.193", 80);
        DemoSmartPlugClient plug = new DemoSmartPlugClient("http://192.168.0.190");
        plug.setPowerWatts(160.0);

        try (ValloxService svc = new ValloxService(vallox, plug, states, Map.of(), () -> {})) {
            assertTrue(svc.isFireplaceAutoEnabled());

            // 1. Even before initial pollQuietly(), API ON refreshes Vallox data and rejects <= 0.0 °C
            vallox.setOutdoorAirTempC(-2.5);
            ValloxModels.FireplaceApiOutcome.Ignored coldBeforePoll = assertInstanceOf(
                    ValloxModels.FireplaceApiOutcome.Ignored.class, svc.handleFireplaceApiCommand(true),
                    "API ON must be ignored at -2.5 °C");
            assertTrue(coldBeforePoll.reason().contains("-2.5 °C"));
            assertTrue(coldBeforePoll.reason().contains("> 0.0 °C"));
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive(), "Ignored API ON must not start Shelly plug polling");
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());

            // 2. Exact boundary 0.0 °C (not strictly above 0) -> ignored
            vallox.setOutdoorAirTempC(0.0);
            svc.pollQuietly();
            ValloxModels.FireplaceApiOutcome.Ignored atZero = assertInstanceOf(
                    ValloxModels.FireplaceApiOutcome.Ignored.class, svc.handleFireplaceApiCommand(true),
                    "API ON must be ignored at exactly 0.0 °C");
            assertTrue(atZero.reason().contains("0.0 °C"));
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());

            // Negative zero edge case -> ignored cleanly without '-0.0 °C'
            vallox.setOutdoorAirTempC(-0.0);
            svc.pollQuietly();
            ValloxModels.FireplaceApiOutcome.Ignored atNegZero = assertInstanceOf(
                    ValloxModels.FireplaceApiOutcome.Ignored.class, svc.handleFireplaceApiCommand(true));
            assertFalse(atNegZero.reason().contains("-0.0"));

            // 3. Manual UI Fireplace still works at <= 0 °C, and API ON while manual runs must not extend to 59 min
            vallox.setOutdoorAirTempC(-5.0);
            svc.pollQuietly();
            ValloxModels.FireplaceStatus manualStarted = svc.startFireplace();
            assertTrue(manualStarted.isActive());
            assertEquals(15, manualStarted.remainingMinutes());

            ValloxModels.FireplaceApiOutcome coldApiOnWhileManual = svc.handleFireplaceApiCommand(true);
            assertFalse(coldApiOnWhileManual.isAccepted());
            assertTrue(coldApiOnWhileManual.status().isActive());
            assertEquals(15, vallox.readTables().fireplaceTimerMinutes(),
                    "Ignored API ON must not overwrite active manual Fireplace timer");

            // 4. API OFF is STILL accepted when outdoor temp <= 0 °C (safety stop always allowed when auto is ON)
            ValloxModels.FireplaceApiOutcome.Accepted coldApiOff = assertInstanceOf(
                    ValloxModels.FireplaceApiOutcome.Accepted.class, svc.handleFireplaceApiCommand(false),
                    "API OFF must still be accepted when outdoor temp <= 0 °C");
            assertFalse(coldApiOff.status().isActive());
            assertFalse(svc.isFireplaceActive());
            assertFalse(svc.isPlugPollingActive());
            assertEquals(0, vallox.readTables().fireplaceTimerMinutes());

            // 5. Just above 0 °C (0.1 °C) -> accepted!
            vallox.setOutdoorAirTempC(0.1);
            svc.pollQuietly();
            ValloxModels.FireplaceApiOutcome.Accepted aboveZero = assertInstanceOf(
                    ValloxModels.FireplaceApiOutcome.Accepted.class, svc.handleFireplaceApiCommand(true),
                    "API ON must be accepted at 0.1 °C (> 0 °C)");
            assertTrue(aboveZero.status().isActive());
            assertEquals(59, aboveZero.status().remainingMinutes());
            assertTrue(svc.isFireplaceActive());
            assertTrue(svc.isPlugPollingActive());

            // Verify API_IGNORED events were recorded in ValloxEventLog
            boolean hasTempIgnoredEvent = svc.eventLog().recentMaps().stream()
                    .anyMatch(e -> "API_IGNORED".equals(e.get("command"))
                            && "Fireplace ON".equals(e.get("summary"))
                            && String.valueOf(e.get("details")).contains("> 0.0 °C"));
            assertTrue(hasTempIgnoredEvent, "Expected API_IGNORED event for outdoor temperature guard");
        }
    }
}
