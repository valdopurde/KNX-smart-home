package ee.knx.service;

import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.knx.KnxBusStateStore;
import ee.knx.util.SystemMetricsReader;
import ee.knx.web.SseHub;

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
 * room-temperature history buckets, and cached Raspberry Pi system metrics.
 */
final class MinuteSampler {

    private static final Logger LOG = Logger.getLogger(MinuteSampler.class.getName());

    private final Map<String, GaValueState> states;
    private final KnxBusStateStore busStateStore;
    private final HeatingStatsStore heatingStatsStore;
    private final RoomTemperatureLogService roomTempLogService;
    private final SseHub sseHub;
    private final Clock clock;
    private final Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader;
    private final Supplier<Boolean> currentCellBypass;
    private final Supplier<Boolean> currentValloxHeating;
    private final IntSupplier currentValloxHeaterWatts;
    private final Supplier<Integer> currentFanPct;
    private final Runnable scheduleBusStateFlush;
    private final Runnable scheduleHeatingFlush;
    private final Runnable scheduleTempLogFlush;
    private final Runnable markStateDirty;

    private volatile long lastFlushBucket = Long.MIN_VALUE;
    private volatile long lastSystemMetricsBucket = Long.MIN_VALUE;
    private volatile SystemMetricsReader.SystemMetrics cachedSystemMetrics;

    MinuteSampler(
            Map<String, GaValueState> states,
            KnxBusStateStore busStateStore,
            HeatingStatsStore heatingStatsStore,
            RoomTemperatureLogService roomTempLogService,
            SseHub sseHub,
            Clock clock,
            Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader,
            Supplier<Boolean> currentCellBypass,
            Supplier<Boolean> currentValloxHeating,
            IntSupplier currentValloxHeaterWatts,
            Supplier<Integer> currentFanPct,
            Runnable scheduleBusStateFlush,
            Runnable scheduleHeatingFlush,
            Runnable scheduleTempLogFlush,
            Runnable markStateDirty
    ) {
        this.states = states;
        this.busStateStore = busStateStore;
        this.heatingStatsStore = heatingStatsStore;
        this.roomTempLogService = roomTempLogService;
        this.sseHub = sseHub;
        this.clock = clock;
        this.systemMetricsReader = systemMetricsReader;
        this.currentCellBypass = currentCellBypass;
        this.currentValloxHeating = currentValloxHeating;
        this.currentValloxHeaterWatts = currentValloxHeaterWatts;
        this.currentFanPct = currentFanPct;
        this.scheduleBusStateFlush = scheduleBusStateFlush;
        this.scheduleHeatingFlush = scheduleHeatingFlush;
        this.scheduleTempLogFlush = scheduleTempLogFlush;
        this.markStateDirty = markStateDirty;
    }

    SystemMetricsReader.SystemMetrics cachedSystemMetrics() {
        return cachedSystemMetrics;
    }

    void refreshSystemMetricsNow() {
        refreshSystemMetrics(currentMetricsBucket());
    }

    void refreshSystemMetricsIfStale() {
        long bucket = currentMetricsBucket();
        if (cachedSystemMetrics == null || lastSystemMetricsBucket != bucket) {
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

        long bucket = RoomTemperatureLogService.alignToBucket(now.getEpochSecond());
        boolean bucketRolled = false;
        long prevBucket = lastFlushBucket;
        if (prevBucket == Long.MIN_VALUE) {
            lastFlushBucket = bucket;
        } else if (bucket != prevBucket) {
            lastFlushBucket = bucket;
            bucketRolled = true;
        }

        if (bucketRolled && busStateStore.isDirty()) {
            if (asyncFlush) {
                scheduleBusStateFlush.run();
            } else {
                busStateStore.flushIfDirty();
            }
        }

        if (bucketRolled && heatingStatsStore.isDirty()) {
            if (asyncFlush) {
                scheduleHeatingFlush.run();
            } else {
                heatingStatsStore.flushIfDirty();
            }
        }

        boolean metricsUpdated = false;
        if (bucketRolled && sseHub.hasClients()) {
            metricsUpdated = refreshSystemMetrics(bucket);
        }

        RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                states, currentCellBypass.get(), currentValloxHeating.get(), currentFanPct.get(), now, !asyncFlush);
        if (res.newBucket() && asyncFlush) {
            scheduleTempLogFlush.run();
        }
        if (res.changed() || heatingUpdated || metricsUpdated) {
            markStateDirty.run();
        }
    }

    private long currentMetricsBucket() {
        return RoomTemperatureLogService.alignToBucket(clock.instant().getEpochSecond());
    }

    private boolean refreshSystemMetrics(long bucket) {
        SystemMetricsReader.SystemMetrics next = systemMetricsReader.get();
        boolean changed = !Objects.equals(cachedSystemMetrics, next);
        cachedSystemMetrics = next;
        lastSystemMetricsBucket = bucket;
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
