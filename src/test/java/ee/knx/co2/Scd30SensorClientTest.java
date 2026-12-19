package ee.knx.co2;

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

        // Rejects empty, malformed, zero, or out-of-range readings
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson(""));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{not-json"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":0.0}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"co2Ppm\":15000.0}"));
        assertThrows(IOException.class, () -> Scd30SensorClient.parseReadingJson("{\"tempC\":21.5}"));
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
                1, 60, null, List.of("python3", "-"),
                stubScript.getBytes(StandardCharsets.UTF_8), 5L, 5L)) {
            Co2SensorClient.Co2Reading first = client.readMeasurement();
            assertEquals(671.0, first.co2Ppm(), 0.01, "First call must include --init");

            Co2SensorClient.Co2Reading second = client.readMeasurement();
            assertEquals(672.0, second.co2Ppm(), 0.01, "Subsequent call must omit --init");
        }
        assertEquals(60, Scd30SensorClient.DEFAULT_MEASUREMENT_INTERVAL_SECONDS);
        assertEquals(160L, Scd30SensorClient.defaultInitTimeoutSeconds(60));
        assertEquals(150L, Scd30SensorClient.defaultSteadyTimeoutSeconds(60));

        // Fails cleanly when configured /dev/i2c device is absent
        try (Scd30SensorClient missingDev = new Scd30SensorClient(
                99, 20, Path.of("/nonexistent/i2c-99"), List.of("python3", "-"),
                stubScript.getBytes(StandardCharsets.UTF_8), 5L, 5L)) {
            IOException ex = assertThrows(IOException.class, missingDev::readMeasurement);
            assertTrue(ex.getMessage().contains("I2C device not found"));
        }

        // Propagates stderr from failing reader process
        String failingScript = "import sys; print('clock stretch timeout', file=sys.stderr); sys.exit(1)\n";
        try (Scd30SensorClient failing = new Scd30SensorClient(
                1, 20, null, List.of("python3", "-"),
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
            assertEquals("RX", events.get(0).kind());
            assertEquals(655.0, events.get(0).co2Ppm(), 0.01);
            assertEquals(22.0, events.get(0).tempC(), 0.01);
            assertEquals(44.0, events.get(0).rhPct(), 0.01);
            assertEquals("ERR", events.get(1).kind());
            assertEquals("I2C read failed", events.get(1).summary());
            assertEquals("RX", events.get(3).kind());
            assertEquals(712.4, events.get(3).co2Ppm(), 0.01);
            assertEquals(21.9, events.get(3).tempC(), 0.01);
            assertEquals(42.5, events.get(3).rhPct(), 0.01);

            // Incremental cursor returns only newer events
            var delta = svc.eventLog().recentSince(3L);
            assertEquals(1, delta.size());
            assertEquals(655.0, delta.get(0).co2Ppm(), 0.01);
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
                1, 60, null, List.of("python3", "-"),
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
                1, 60, null, List.of("python3", "-"),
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
                1, 60, null, List.of("python3", "-"),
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
