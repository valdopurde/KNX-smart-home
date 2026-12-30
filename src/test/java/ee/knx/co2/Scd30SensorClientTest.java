package ee.knx.co2;

import ee.knx.logging.Co2EventLog;
import ee.knx.service.co2.Co2SensorService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class Scd30SensorClientTest {

    @Test
    void parsesValidAndRejectsInvalidReadingJson() throws Exception {
        Co2SensorClient.Co2Reading reading = Scd30SensorClient.parseReadingJson(
                "{\"co2Ppm\":642.6,\"tempC\":22.15,\"rhPct\":44.3}\n");
        assertEquals(642.6, reading.co2Ppm(), 0.01);
        assertEquals(643, reading.roundedPpm());
        assertEquals(22.15, reading.tempC(), 0.01);
        assertEquals(44.3, reading.rhPct(), 0.01);

        // Handles optional trailing line after diagnostic text
        Co2SensorClient.Co2Reading multiline = Scd30SensorClient.parseReadingJson(
                "warmup\n{\"co2Ppm\":510.0,\"tempC\":null,\"rhPct\":null}");
        assertEquals(510, multiline.roundedPpm());
        assertNull(multiline.tempC());
        assertNull(multiline.rhPct());

        // Rejects empty, malformed, zero, non-numeric, or out-of-range readings as IOException
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson(""));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{not-json"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":0.0}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":15000.0}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"tempC\":21.5}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":\"bad\"}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":500.0,\"tempC\":\"NaN\"}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":500.0,\"rhPct\":[]}"));
    }

    @Test
    void passesInitFlagOnlyUntilFirstSuccessfulReadAndPropagatesErrors() throws Exception {
        String stubScript = """
                import json, sys
                args = sys.argv[1:]
                has_init = "--init" in args
                bus = int(args[args.index("--bus") + 1])
                interval = int(args[args.index("--interval") + 1])
                co2 = 600.0 + bus * 10 + interval + (1.0 if has_init else 2.0)
                print(json.dumps({"co2Ppm": co2, "tempC": 21.5, "rhPct": 43.0}))
                """;
        try (Scd30SensorClient client = new Scd30SensorClient(
                1, 60, Path.of("/dev/i2c-1"), p -> true, List.of("python3", "-"),
                stubScript.getBytes(StandardCharsets.UTF_8), 5L, 5L)) {
            Co2SensorClient.Co2Reading first = client.readMeasurement();
            assertEquals(671.0, first.co2Ppm(), 0.01, "First call must include --init");

            Co2SensorClient.Co2Reading second = client.readMeasurement();
            assertEquals(672.0, second.co2Ppm(), 0.01, "Subsequent call must omit --init");
        }
        assertEquals(60, Scd30SensorClient.DEFAULT_MEASUREMENT_INTERVAL_SECONDS);
        assertEquals(160L, Scd30SensorClient.defaultInitTimeoutSeconds(60));
        assertEquals(230L, Scd30SensorClient.defaultSteadyTimeoutSeconds(60));
        assertEquals(80L, Scd30SensorClient.defaultInitTimeoutSeconds(20));
        assertEquals(110L, Scd30SensorClient.defaultSteadyTimeoutSeconds(20));

        // Fails cleanly when configured /dev/i2c device is absent
        try (Scd30SensorClient missingDev = new Scd30SensorClient(
                99, 20, Path.of("/nonexistent/i2c-99"), p -> false, List.of("python3", "-"),
                stubScript.getBytes(StandardCharsets.UTF_8), 5L, 5L)) {
            IOException ex = assertThrows(IOException.class, missingDev::readMeasurement);
            assertTrue(ex.getMessage().contains("I2C device not found"));
        }

        // Propagates stderr from failing reader process
        String failingScript = "import sys; print('clock stretch timeout', file=sys.stderr); sys.exit(1)\n";
        try (Scd30SensorClient failing = new Scd30SensorClient(
                1, 20, Path.of("/dev/i2c-1"), p -> true, List.of("python3", "-"),
                failingScript.getBytes(StandardCharsets.UTF_8), 5L, 5L)) {
            IOException ex = assertThrows(IOException.class, failing::readMeasurement);
            assertTrue(ex.getMessage().contains("clock stretch timeout"));
        }
    }

    @Test
    void bundledPythonScd30CodecComputesSensirionCrcAndDecodesMeasurements() throws Exception {
        byte[] scriptBytes;
        try (InputStream is = Scd30SensorClient.class.getResourceAsStream("/scripts/scd30_read.py")) {
            assertNotNull(is, "Bundled /scripts/scd30_read.py resource must exist");
            scriptBytes = is.readAllBytes();
        }
        String scriptText = new String(scriptBytes, StandardCharsets.UTF_8);
        String verifyCode = """
                import struct, sys
                src = sys.stdin.read()
                ns = {"__name__": "scd30_read"}
                exec(compile(src, "scd30_read.py", "exec"), ns)
                crc8 = ns["crc8"]
                build_command = ns["build_command"]
                decode_measurement = ns["decode_measurement"]
                is_valid_co2 = ns["is_valid_co2"]
                CMD_START_PERIODIC = ns["CMD_START_PERIODIC"]
                CMD_SET_INTERVAL = ns["CMD_SET_INTERVAL"]

                # Sensirion SCD30 datasheet CRC-8 test vectors
                assert crc8(bytes([0xBE, 0xEF])) == 0x92
                assert crc8(bytes([0x00, 0x00])) == 0x81
                assert build_command(CMD_START_PERIODIC, 0) == bytes([0x00, 0x10, 0x00, 0x00, 0x81])
                assert build_command(CMD_SET_INTERVAL, 20) == bytes([0x46, 0x00, 0x00, 0x14, crc8(bytes([0x00, 0x14]))])

                # Encode synthetic 18-byte SCD30 measurement frame (CO2=684.5, Temp=21.75, RH=45.5)
                def pack_float(val):
                    b = struct.pack(">f", val)
                    return b[0:2] + bytes([crc8(b[0:2])]) + b[2:4] + bytes([crc8(b[2:4])])

                frame = pack_float(684.5) + pack_float(21.75) + pack_float(45.5)
                co2, temp, rh = decode_measurement(frame)
                assert abs(co2 - 684.5) < 0.01
                assert abs(temp - 21.75) < 0.01
                assert abs(rh - 45.5) < 0.01
                assert is_valid_co2(co2)
                assert not is_valid_co2(0.0)
                assert not is_valid_co2(float("nan"))

                # Corrupt 1 byte -> must raise OSError CRC mismatch
                bad = bytearray(frame)
                bad[2] ^= 0xFF
                try:
                    decode_measurement(bytes(bad))
                    raise AssertionError("Expected CRC mismatch error")
                except OSError as e:
                    assert "CRC mismatch" in str(e)

                # Default timeout math gives steady-state recovery enough room for restart + 0.0 ppm warmup + valid read
                default_timeout = ns["default_timeout_seconds"]
                default_restart = ns["default_restart_after_seconds"]
                read_sample = ns["read_sample"]
                assert default_restart(60) == 75
                assert default_timeout(60, True) == 140.0
                assert default_timeout(60, False) == 215.0
                assert default_timeout(20, True) == 60.0
                assert default_timeout(20, False) == 95.0

                # Fake clock + fake SCD30 device: verify zero EEPROM writes when interval already matches
                # and full recovery across restart -> 0.0 ppm warmup -> valid reading within steady timeout.
                now = [0.0]
                def fake_clock():
                    return now[0]
                def fake_sleep(sec):
                    now[0] += sec

                class FakeDev:
                    def __init__(self, stored_interval, schedule):
                        self.stored_interval = stored_interval
                        self.schedule = list(schedule)
                        self.interval_reads = 0
                        self.interval_writes = 0
                        self.periodic_starts = 0
                        self.restarted_at = None
                    def __enter__(self):
                        return self
                    def __exit__(self, exc_type, exc, tb):
                        return False
                    def get_measurement_interval(self):
                        self.interval_reads += 1
                        return self.stored_interval
                    def set_measurement_interval(self, seconds):
                        self.interval_writes += 1
                        self.stored_interval = seconds
                    def ensure_measurement_interval(self, seconds):
                        return ns["Scd30I2c"].ensure_measurement_interval(self, seconds)
                    def start_periodic_measurement(self, pressure_mbar=0):
                        self.periodic_starts += 1
                        self.restarted_at = now[0]
                    def get_data_ready(self):
                        return bool(self.schedule) and now[0] >= self.schedule[0][0]
                    def read_measurement(self):
                        _, co2, temp, rh = self.schedule.pop(0)
                        return co2, temp, rh

                # Case 1: --init with interval already stored as 60 -> 0 EEPROM writes
                now[0] = 0.0
                dev1 = FakeDev(60, [(60.0, 0.0, 21.0, 40.0), (120.0, 650.0, 21.5, 42.0)])
                res1 = read_sample(1, 60, True, default_timeout(60, True),
                                   dev_factory=lambda b: dev1, clock=fake_clock, sleeper=fake_sleep)
                assert res1["co2Ppm"] == 650.0
                assert dev1.interval_reads == 1
                assert dev1.interval_writes == 0
                assert dev1.periodic_starts == 1

                # Case 2: --init on factory-default (2s) sensor -> writes EEPROM once to 60s
                now[0] = 0.0
                dev2 = FakeDev(2, [(60.0, 700.0, 22.0, 45.0)])
                res2 = read_sample(1, 60, True, default_timeout(60, True),
                                   dev_factory=lambda b: dev2, clock=fake_clock, sleeper=fake_sleep)
                assert res2["co2Ppm"] == 700.0
                assert dev2.interval_writes == 1
                assert dev2.stored_interval == 60

                # Case 3: Steady-state recovery after power glitch: silent until 75s restart, then 0.0 ppm at 135s,
                # then valid sample at 195s -> succeeds within 215s steady timeout with 0 EEPROM writes!
                now[0] = 0.0
                dev3 = FakeDev(60, [(135.0, 0.0, 21.0, 40.0), (195.0, 612.4, 21.8, 43.2)])
                res3 = read_sample(1, 60, False, default_timeout(60, False),
                                   dev_factory=lambda b: dev3, clock=fake_clock, sleeper=fake_sleep)
                assert res3["co2Ppm"] == 612.4
                assert dev3.periodic_starts == 1
                assert dev3.restarted_at == 75.0
                assert dev3.interval_writes == 0

                # Case 4: Sensor producing invalid 0.0 ppm samples on steady-state poll -> does not rewrite EEPROM or restart
                now[0] = 0.0
                dev4 = FakeDev(60, [(10.0, 0.0, 21.0, 40.0), (70.0, 0.0, 21.0, 40.0)])
                try:
                    read_sample(1, 60, False, default_timeout(60, False),
                                dev_factory=lambda b: dev4, clock=fake_clock, sleeper=fake_sleep)
                    raise AssertionError("Expected TimeoutError on persistent 0.0 ppm readings")
                except TimeoutError:
                    pass
                assert dev4.interval_writes == 0
                assert dev4.periodic_starts == 0

                print("PYTHON_SCD30_CODEC_OK")
                """;

        Process p = new ProcessBuilder("python3", "-c", verifyCode).start();
        try (var os = p.getOutputStream()) {
            os.write(scriptText.getBytes(StandardCharsets.UTF_8));
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        String err = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertEquals(0, p.waitFor(), "Python self-test failed: " + err);
        assertTrue(out.endsWith("PYTHON_SCD30_CODEC_OK"), "Unexpected output: " + out);
    }

    @Test
    void co2SensorServiceTracksConnectivityAndInvokesCallbacks() {
        DemoCo2SensorClient demo = new DemoCo2SensorClient();
        demo.setReading(712.4, 21.9, 42.5);
        AtomicInteger readingCalls = new AtomicInteger();
        AtomicInteger stateChanges = new AtomicInteger();

        try (Co2SensorService svc = new Co2SensorService(
                demo,
                (reading, now) -> readingCalls.incrementAndGet(),
                stateChanges::incrementAndGet)) {
            assertTrue(svc.pollQuietly());
            assertTrue(svc.isConnected());
            assertNull(svc.lastError());
            assertEquals(712, svc.latestReading().roundedPpm());
            assertEquals(1, readingCalls.get());
            assertEquals(1, stateChanges.get());

            // Failure transitions connected -> false and notifies once for same error
            demo.setError(new IOException("I2C read failed"));
            assertFalse(svc.pollQuietly());
            assertFalse(svc.isConnected());
            assertEquals("I2C read failed", svc.lastError());
            assertEquals(2, stateChanges.get());

            // Repeated identical failure suppresses redundant state change notifications
            assertFalse(svc.pollQuietly());
            assertEquals(2, stateChanges.get());

            // Recovery updates reading and connected flag
            demo.setReading(655.0, 22.0, 44.0);
            assertTrue(svc.pollQuietly());
            assertTrue(svc.isConnected());
            assertNull(svc.lastError());
            assertEquals(655, svc.latestReading().roundedPpm());
            assertEquals(2, readingCalls.get());
            assertEquals(3, stateChanges.get());

            // Event log records every poll (readings with CO2/temp/RH and errors) newest-first
            assertEquals(4L, svc.eventLog().latestSeq());
            var events = svc.eventLog().recent();
            assertEquals(4, events.size());
            Co2EventLog.Co2Event.Reading ev0 = assertInstanceOf(Co2EventLog.Co2Event.Reading.class, events.get(0));
            assertEquals("RX", ev0.kind());
            assertEquals(655.0, ev0.co2Ppm(), 0.01);
            assertEquals(22.0, ev0.tempC(), 0.01);
            assertEquals(44.0, ev0.rhPct(), 0.01);
            Co2EventLog.Co2Event.Error ev1 = assertInstanceOf(Co2EventLog.Co2Event.Error.class, events.get(1));
            assertEquals("ERR", ev1.kind());
            assertEquals("I2C read failed", ev1.summary());
            Co2EventLog.Co2Event.Reading ev3 = assertInstanceOf(Co2EventLog.Co2Event.Reading.class, events.get(3));
            assertEquals("RX", ev3.kind());
            assertEquals(712.4, ev3.co2Ppm(), 0.01);
            assertEquals(21.9, ev3.tempC(), 0.01);
            assertEquals(42.5, ev3.rhPct(), 0.01);

            // Incremental cursor returns only newer events
            var delta = svc.eventLog().recentSince(3L);
            assertEquals(1, delta.size());
            Co2EventLog.Co2Event.Reading delta0 = assertInstanceOf(Co2EventLog.Co2Event.Reading.class, delta.get(0));
            assertEquals(655.0, delta0.co2Ppm(), 0.01);
        }
    }

    @Test
    void closeTerminatesAndReapsInFlightSubprocess(@TempDir Path tempDir) throws Exception {
        Path pidFile = tempDir.resolve("scd30-close.pid");
        String sleepScript = """
                import os, pathlib, time
                pathlib.Path(%s).write_text(str(os.getpid()), encoding="utf-8")
                time.sleep(30)
                """.formatted(pythonStringLiteral(pidFile));

        Scd30SensorClient client = new Scd30SensorClient(
                1, 60, Path.of("/dev/i2c-1"), p -> true, List.of("python3", "-"),
                sleepScript.getBytes(StandardCharsets.UTF_8), 30L, 30L);
        CompletableFuture<Throwable> readFailure = new CompletableFuture<>();
        Thread reader = Thread.ofVirtual().name("test-scd30-close").start(() -> {
            try {
                client.readMeasurement();
                readFailure.complete(null);
            } catch (Throwable t) {
                readFailure.complete(t);
            }
        });

        long pid = awaitPidFile(pidFile);
        assertTrue(isProcessAlive(pid), "Stub subprocess should be running before close()");

        client.close();
        assertFalse(isProcessAlive(pid), "Subprocess must be terminated and reaped before close() returns");

        Throwable thrown = readFailure.get(3, TimeUnit.SECONDS);
        assertInstanceOf(IOException.class, thrown);
        assertTrue(thrown.getMessage().contains("closed"), "Unexpected error: " + thrown.getMessage());
        reader.join(2000L);
        assertFalse(reader.isAlive());

        IOException afterClose = assertThrows(IOException.class, client::readMeasurement);
        assertTrue(afterClose.getMessage().contains("closed"));
    }

    @Test
    void timeoutAndInterruptTerminateAndReapSubprocess(@TempDir Path tempDir) throws Exception {
        Path timeoutPidFile = tempDir.resolve("scd30-timeout.pid");
        String timeoutScript = """
                import os, pathlib, time
                pathlib.Path(%s).write_text(str(os.getpid()), encoding="utf-8")
                time.sleep(30)
                """.formatted(pythonStringLiteral(timeoutPidFile));

        try (Scd30SensorClient timeoutClient = new Scd30SensorClient(
                1, 60, Path.of("/dev/i2c-1"), p -> true, List.of("python3", "-"),
                timeoutScript.getBytes(StandardCharsets.UTF_8), 1L, 1L)) {
            IOException ex = assertThrows(IOException.class, timeoutClient::readMeasurement);
            assertTrue(ex.getMessage().contains("timed out"), "Unexpected error: " + ex.getMessage());
            long pid = awaitPidFile(timeoutPidFile);
            assertFalse(isProcessAlive(pid), "Timed-out subprocess must be terminated and reaped before returning");
        }

        Path interruptPidFile = tempDir.resolve("scd30-interrupt.pid");
        String interruptScript = """
                import os, pathlib, time
                pathlib.Path(%s).write_text(str(os.getpid()), encoding="utf-8")
                time.sleep(30)
                """.formatted(pythonStringLiteral(interruptPidFile));

        AtomicReference<Throwable> thrownRef = new AtomicReference<>();
        AtomicReference<Boolean> interruptedFlagRef = new AtomicReference<>(false);
        try (Scd30SensorClient interruptClient = new Scd30SensorClient(
                1, 60, Path.of("/dev/i2c-1"), p -> true, List.of("python3", "-"),
                interruptScript.getBytes(StandardCharsets.UTF_8), 30L, 30L)) {
            Thread worker = new Thread(() -> {
                try {
                    interruptClient.readMeasurement();
                } catch (Throwable t) {
                    thrownRef.set(t);
                    interruptedFlagRef.set(Thread.currentThread().isInterrupted());
                }
            }, "test-scd30-interrupt");
            worker.start();

            long pid = awaitPidFile(interruptPidFile);
            assertTrue(isProcessAlive(pid), "Stub subprocess should be running before interrupt");

            worker.interrupt();
            worker.join(3000L);
            assertFalse(worker.isAlive(), "Interrupted reader thread must exit promptly");
            assertFalse(isProcessAlive(pid), "Interrupted subprocess must be terminated and reaped before returning");
            assertInstanceOf(IOException.class, thrownRef.get());
            assertTrue(thrownRef.get().getMessage().contains("Interrupted"),
                    "Unexpected error: " + thrownRef.get().getMessage());
            assertTrue(interruptedFlagRef.get(), "Interrupt status must be preserved");
        }
    }

    private static String pythonStringLiteral(Path path) {
        return "\"" + path.toAbsolutePath().toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static long awaitPidFile(Path pidFile) throws Exception {
        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadlineNs) {
            if (Files.exists(pidFile)) {
                String raw = Files.readString(pidFile, StandardCharsets.UTF_8).trim();
                if (!raw.isEmpty()) {
                    return Long.parseLong(raw);
                }
            }
            Thread.sleep(20L);
        }
        throw new AssertionError("Timed out waiting for subprocess PID file " + pidFile);
    }

    private static boolean isProcessAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }
}
