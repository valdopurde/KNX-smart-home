package ee.knx.service;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.vallox.ValloxModels;
import ee.knx.util.SystemMetricsReader;
import ee.knx.web.SseHub;
import org.jspecify.annotations.Nullable;

import java.time.Clock;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 1-minute telemetry sampler accumulating monthly KNX/Vallox heating counters, 10-minute
 * room-temperature history buckets, cached Raspberry Pi system metrics, and driving the
 * central {@link PeriodicDiskFlusher} on 10-minute bucket rollovers.
 */
final class MinuteSampler {

    private static final Logger LOG = Logger.getLogger(MinuteSampler.class.getName());

    private record CachedHost(long bucket, SnapshotBuilder.HostSnapshot snapshot) {
        static final CachedHost EMPTY = new CachedHost(Long.MIN_VALUE, SnapshotBuilder.HostSnapshot.EMPTY);
    }

    private final Map<String, GaValueState> states;
    private final HeatingStatsStore heatingStatsStore;
    private final RoomTemperatureLogService roomTempLogService;
    private final PeriodicDiskFlusher diskFlusher;
    private final SseHub sseHub;
    private final Clock clock;
    private final Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader;
    private final Supplier<@Nullable String> serverEndpointReader;
    private final Supplier<ValloxModels.@Nullable ValloxLogTelemetry> valloxTelemetrySupplier;
    private final IntSupplier currentValloxHeaterWatts;
    private final HeatingFinetuneService heatingFinetuneService;
    private final Runnable markStateDirty;

    private volatile CachedHost cachedHost = CachedHost.EMPTY;

    MinuteSampler(
            Map<String, GaValueState> states,
            HeatingStatsStore heatingStatsStore,
            RoomTemperatureLogService roomTempLogService,
            PeriodicDiskFlusher diskFlusher,
            SseHub sseHub,
            Clock clock,
            Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader,
            Supplier<@Nullable String> serverEndpointReader,
            Supplier<ValloxModels.@Nullable ValloxLogTelemetry> valloxTelemetrySupplier,
            IntSupplier currentValloxHeaterWatts,
            HeatingFinetuneService heatingFinetuneService,
            Runnable markStateDirty
    ) {
        this.states = states;
        this.heatingStatsStore = heatingStatsStore;
        this.roomTempLogService = roomTempLogService;
        this.diskFlusher = diskFlusher;
        this.sseHub = sseHub;
        this.clock = clock;
        this.systemMetricsReader = systemMetricsReader;
        this.serverEndpointReader = serverEndpointReader;
        this.valloxTelemetrySupplier = valloxTelemetrySupplier;
        this.currentValloxHeaterWatts = currentValloxHeaterWatts;
        this.heatingFinetuneService = heatingFinetuneService;
        this.markStateDirty = markStateDirty;
    }

    SnapshotBuilder.HostSnapshot cachedHostSnapshot() {
        return cachedHost.snapshot();
    }

    void refreshSystemMetricsNow() {
        refreshSystemMetrics(currentMetricsBucket());
    }

    void refreshSystemMetricsIfStale() {
        long bucket = currentMetricsBucket();
        if (cachedHost.bucket() != bucket) {
            refreshSystemMetrics(bucket);
        }
    }

    void sampleQuietly() {
        try {
            sampleMinute(Instant.now(), true);
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Room temperature log error: " + ex.getMessage());
        }
    }

    void sampleMinute(Instant now, boolean asyncFlush) {
        YearMonth month = YearMonth.from(now.atZone(ZoneId.systemDefault()));
        int activeHeatingRooms = countActiveHeatingRooms();
        boolean heatingUpdated = false;
        if (activeHeatingRooms > 0) {
            heatingStatsStore.recordHeatingMinutes(month, activeHeatingRooms);
            heatingUpdated = true;
        }
        int valloxHeaterWatts = currentValloxHeaterWatts.getAsInt();
        if (valloxHeaterWatts > 0) {
            heatingStatsStore.recordValloxHeatingWattMinutes(month, valloxHeaterWatts);
            heatingUpdated = true;
        }

        ValloxModels.ValloxLogTelemetry telemetry = valloxTelemetrySupplier.get();
        RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                states,
                telemetry != null ? telemetry.cellBypass() : null,
                telemetry != null ? telemetry.heating().toLogBoolean() : null,
                telemetry != null ? telemetry.fanPct() : null,
                now);

        heatingFinetuneService.onMinuteSample(now, asyncFlush);

        boolean bucketRolled = diskFlusher.onTick(now, asyncFlush);

        boolean metricsUpdated = false;
        if (bucketRolled && sseHub.hasClients()) {
            metricsUpdated = refreshSystemMetrics(PeriodicDiskFlusher.alignToFlushBucket(now.getEpochSecond()));
        }

        if (res.changed() || heatingUpdated || metricsUpdated) {
            markStateDirty.run();
        }
    }

    private long currentMetricsBucket() {
        return PeriodicDiskFlusher.alignToFlushBucket(clock.instant().getEpochSecond());
    }

    private boolean refreshSystemMetrics(long bucket) {
        SnapshotBuilder.HostSnapshot nextSnapshot = new SnapshotBuilder.HostSnapshot(
                systemMetricsReader.get(), serverEndpointReader.get());
        CachedHost prev = this.cachedHost;
        boolean changed = !Objects.equals(prev.snapshot(), nextSnapshot);
        this.cachedHost = new CachedHost(bucket, nextSnapshot);
        return changed;
    }

    private int countActiveHeatingRooms() {
        int count = 0;
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            if (Boolean.TRUE.equals(GaValueState.boolVal(states, rd.heatingGa()))) {
                count++;
            }
        }
        return count;
    }
}
