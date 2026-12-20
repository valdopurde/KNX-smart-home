package ee.knx.co2;

import ee.knx.json.Json;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Reads Sensirion SCD30 CO₂ measurements over Linux I²C ({@code /dev/i2c-<bus>}) by invoking
 * the bundled zero-dependency Python 3 reader script ({@code /scripts/scd30_read.py}).
 *
 * <p>On the first successful read, the sensor's measurement interval and continuous periodic
 * measurement mode are initialized once (avoiding repeated EEPROM writes). Subsequent reads
 * fetch the latest ready measurement directly and leave periodic mode running so Automatic
 * Self-Calibration (ASC) continues undisturbed.
 */
public final class Scd30SensorClient implements Co2SensorClient {

    public static final int DEFAULT_I2C_BUS = 1;
    public static final int DEFAULT_MEASUREMENT_INTERVAL_SECONDS = 60;
    public static final double MIN_VALID_CO2_PPM = 250.0;
    public static final double MAX_VALID_CO2_PPM = 10_000.0;

    private static final String BUNDLED_SCRIPT_RESOURCE = "/scripts/scd30_read.py";
    private static final int MAX_OUTPUT_BYTES = 16 * 1024;
    private static final long DESTROY_WAIT_SECONDS = 2L;
    private static final long READER_JOIN_SECONDS = 1L;

    private final int i2cBus;
    private final int measurementIntervalSeconds;
    private final @Nullable Path i2cDevicePath;
    private final List<String> baseCommand;
    private final byte @Nullable [] stdinScriptBytes;
    private final long initTimeoutSeconds;
    private final long steadyTimeoutSeconds;
    private final AtomicBoolean initialized = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ReentrantLock processLock = new ReentrantLock();
    private @Nullable Process activeProcess;

    public Scd30SensorClient(int i2cBus, int measurementIntervalSeconds) {
        this(
                i2cBus,
                measurementIntervalSeconds,
                Path.of("/dev/i2c-" + i2cBus),
                List.of("python3", "-"),
                loadBundledScript(),
                defaultInitTimeoutSeconds(measurementIntervalSeconds),
                defaultSteadyTimeoutSeconds(measurementIntervalSeconds)
        );
    }

    static long defaultInitTimeoutSeconds(int measurementIntervalSeconds) {
        int clamped = Math.max(2, Math.min(1800, measurementIntervalSeconds));
        return Math.max(65L, clamped * 2L + 40L);
    }

    static long defaultSteadyTimeoutSeconds(int measurementIntervalSeconds) {
        int clamped = Math.max(2, Math.min(1800, measurementIntervalSeconds));
        long restartAfter = Math.max(clamped + 15L, 20L);
        long recoveryWindow = Math.max(clamped * 2L + 20L, 45L);
        return restartAfter + recoveryWindow + 15L;
    }

    Scd30SensorClient(
            int i2cBus,
            int measurementIntervalSeconds,
            @Nullable Path i2cDevicePath,
            List<String> baseCommand,
            byte @Nullable [] stdinScriptBytes,
            long initTimeoutSeconds,
            long steadyTimeoutSeconds
    ) {
        if (i2cBus < 0) {
            throw new IllegalArgumentException("i2cBus must be >= 0: " + i2cBus);
        }
        this.i2cBus = i2cBus;
        this.measurementIntervalSeconds = Math.max(2, Math.min(1800, measurementIntervalSeconds));
        this.i2cDevicePath = i2cDevicePath;
        this.baseCommand = List.copyOf(baseCommand);
        this.stdinScriptBytes = stdinScriptBytes;
        this.initTimeoutSeconds = Math.max(1L, initTimeoutSeconds);
        this.steadyTimeoutSeconds = Math.max(1L, steadyTimeoutSeconds);
    }

    @Override
    public Co2Reading readMeasurement() throws IOException {
        if (closed.get()) {
            throw new IOException("SCD30 sensor client is closed");
        }
        if (i2cDevicePath != null && !Files.exists(i2cDevicePath)) {
            throw new IOException("I2C device not found: " + i2cDevicePath);
        }

        boolean needInit = !initialized.get();
        List<String> cmd = new ArrayList<>(baseCommand.size() + 6);
        cmd.addAll(baseCommand);
        cmd.add("--bus");
        cmd.add(String.valueOf(i2cBus));
        cmd.add("--interval");
        cmd.add(String.valueOf(measurementIntervalSeconds));
        if (needInit) {
            cmd.add("--init");
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        Process process;
        processLock.lock();
        try {
            if (closed.get()) {
                throw new IOException("SCD30 sensor client is closed");
            }
            try {
                process = pb.start();
            } catch (IOException ex) {
                throw new IOException("Failed to start SCD30 reader process: " + ex.getMessage(), ex);
            }
            this.activeProcess = process;
        } finally {
            processLock.unlock();
        }

        Thread outReader = null;
        Thread errReader = null;
        try {
            AtomicReference<String> stdoutRef = new AtomicReference<>("");
            AtomicReference<String> stderrRef = new AtomicReference<>("");
            outReader = Thread.ofVirtual().name("scd30-stdout").start(() ->
                    stdoutRef.set(readBoundedQuietly(process.getInputStream())));
            errReader = Thread.ofVirtual().name("scd30-stderr").start(() ->
                    stderrRef.set(readBoundedQuietly(process.getErrorStream())));

            if (stdinScriptBytes != null) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(stdinScriptBytes);
                    os.flush();
                } catch (IOException ignored) {
                    // Process may exit early before consuming stdin; exit code and stderr report the reason.
                }
            } else {
                closeQuietly(process.getOutputStream());
            }

            long timeoutSec = needInit ? initTimeoutSeconds : steadyTimeoutSeconds;
            boolean finished = process.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (closed.get()) {
                throw new IOException("SCD30 sensor client is closed");
            }
            if (!finished) {
                throw new IOException("SCD30 reader timed out after " + timeoutSec + "s");
            }
            joinQuietly(outReader);
            joinQuietly(errReader);

            int exitCode = process.exitValue();
            String stdout = stdoutRef.get().trim();
            String stderr = stderrRef.get().trim();
            if (exitCode != 0) {
                String detail = !stderr.isEmpty() ? stderr : (!stdout.isEmpty() ? stdout : "exit code " + exitCode);
                throw new IOException("SCD30 read failed: " + detail);
            }

            Co2Reading reading = parseReadingJson(stdout);
            if (closed.get()) {
                throw new IOException("SCD30 sensor client is closed");
            }
            initialized.set(true);
            return reading;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (closed.get()) {
                throw new IOException("SCD30 sensor client is closed", ie);
            }
            throw new IOException("Interrupted while reading SCD30 sensor", ie);
        } finally {
            processLock.lock();
            try {
                if (this.activeProcess == process) {
                    this.activeProcess = null;
                }
            } finally {
                processLock.unlock();
            }
            terminateAndReap(process, outReader, errReader);
        }
    }

    static Co2Reading parseReadingJson(@Nullable String rawJson) throws IOException {
        if (rawJson == null || rawJson.isBlank()) {
            throw new IOException("SCD30 reader returned empty output");
        }
        String line = rawJson.trim();
        int lastNl = line.lastIndexOf('\n');
        if (lastNl >= 0) {
            line = line.substring(lastNl + 1).trim();
        }
        Map<String, @Nullable Object> obj;
        Double co2;
        Double tempC;
        Double rhPct;
        try {
            obj = Json.parseObject(line);
            co2 = Json.asDouble(obj.get("co2Ppm"));
            tempC = Json.asDouble(obj.get("tempC"));
            rhPct = Json.asDouble(obj.get("rhPct"));
        } catch (IllegalArgumentException ex) {
            throw new IOException("Invalid JSON from SCD30 reader: " + ex.getMessage(), ex);
        }
        if (co2 == null || !Double.isFinite(co2) || co2 < MIN_VALID_CO2_PPM || co2 > MAX_VALID_CO2_PPM) {
            throw new IOException("Invalid SCD30 co2Ppm reading: " + obj.get("co2Ppm"));
        }
        return new Co2Reading(co2, tempC, rhPct);
    }

    @Override
    public String sourceDescription() {
        return "SCD30 /dev/i2c-" + i2cBus;
    }

    @Override
    public void close() {
        Process toStop;
        processLock.lock();
        try {
            closed.set(true);
            toStop = this.activeProcess;
        } finally {
            processLock.unlock();
        }
        if (toStop != null) {
            toStop.destroyForcibly();
            awaitProcessExit(toStop, DESTROY_WAIT_SECONDS);
        }
    }

    private static void terminateAndReap(Process process, @Nullable Thread outReader, @Nullable Thread errReader) {
        if (process.isAlive()) {
            process.destroyForcibly();
            awaitProcessExit(process, DESTROY_WAIT_SECONDS);
        }
        closeQuietly(process.getOutputStream());
        joinQuietly(outReader);
        joinQuietly(errReader);
    }

    private static void awaitProcessExit(Process process, long timeoutSeconds) {
        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        boolean interrupted = false;
        try {
            while (process.isAlive()) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    return;
                }
                try {
                    process.waitFor(remainingNs, TimeUnit.NANOSECONDS);
                    return;
                } catch (InterruptedException ie) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void closeQuietly(OutputStream os) {
        try {
            os.close();
        } catch (IOException ignored) {
        }
    }

    private static byte[] loadBundledScript() {
        try (InputStream is = Scd30SensorClient.class.getResourceAsStream(BUNDLED_SCRIPT_RESOURCE)) {
            if (is == null) {
                throw new IllegalStateException("Missing bundled resource: " + BUNDLED_SCRIPT_RESOURCE);
            }
            return is.readAllBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("Failed loading bundled resource: " + BUNDLED_SCRIPT_RESOURCE, ex);
        }
    }

    private static String readBoundedQuietly(InputStream is) {
        try (is) {
            byte[] bytes = is.readNBytes(MAX_OUTPUT_BYTES);
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            return "";
        }
    }

    private static void joinQuietly(@Nullable Thread t) {
        if (t == null) {
            return;
        }
        long deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(READER_JOIN_SECONDS);
        boolean interrupted = false;
        try {
            while (t.isAlive()) {
                long remainingNs = deadlineNs - System.nanoTime();
                if (remainingNs <= 0L) {
                    return;
                }
                long millis = remainingNs / 1_000_000L;
                int nanos = (int) (remainingNs % 1_000_000L);
                try {
                    t.join(millis, nanos);
                    return;
                } catch (InterruptedException ie) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
