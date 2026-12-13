package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.co2.Co2SensorClient;
import ee.knx.co2.DemoCo2SensorClient;
import ee.knx.co2.Scd30SensorClient;
import ee.knx.config.AppConfig;
import ee.knx.demo.DemoFireplaceHeater;
import ee.knx.demo.DemoSimulator;
import ee.knx.http.HttpClients;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.logging.AppLog;
import ee.knx.logging.Co2EventLog;
import ee.knx.logging.TelegramLog;
import ee.knx.logging.ValloxEventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.co2.Co2SensorService;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.knx.BaosPoller;
import ee.knx.service.knx.KnxBusHandler;
import ee.knx.service.knx.KnxWriteRouter;
import ee.knx.service.timer.CoolingTimerService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.timer.ValloxTempTimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.shelly.ShellyPlugClient;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.util.SystemMetricsReader;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.vallox.ValloxWebSocketClient;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Application wiring and lifecycle root coordinating BAOS 777 polling, KNXnet/IP tunnelling,
 * persisted state, timers, Vallox/Shelly/CO₂ services, and live SSE broadcasts.
 */
public final class ApartmentController implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ApartmentController.class.getName());

    public static final double MIN_SETPOINT_C = 18.0;
    public static final double MAX_SETPOINT_C = 26.0;
    public static final long STATE_BROADCAST_INTERVAL_SECONDS = 20L;
    public static final long DEMO_FIREPLACE_HEATING_DELAY_SECONDS = DemoFireplaceHeater.DEFAULT_DELAY_SECONDS;

    public record FireplaceApiOutcome(ValloxService.FireplaceStatus status, boolean accepted) {}

    public static Builder builder(AppConfig config, SseHub sseHub) {
        return new Builder(config, sseHub);
    }

    public static final class Builder {
        private final AppConfig config;
        private final SseHub sseHub;
        private ValloxClient valloxClient;
        private SmartPlugClient smartPlugClient;
        private Co2SensorClient co2SensorClient;
        private Clock clock = Clock.systemUTC();
        private Supplier<SystemMetricsReader.SystemMetrics> metricsReader;

        private Builder(AppConfig config, SseHub sseHub) {
            this.config = Objects.requireNonNull(config, "config must not be null");
            this.sseHub = Objects.requireNonNull(sseHub, "sseHub must not be null");
        }

        public Builder valloxClient(ValloxClient valloxClient) {
            this.valloxClient = valloxClient;
            return this;
        }

        public Builder smartPlugClient(SmartPlugClient smartPlugClient) {
            this.smartPlugClient = smartPlugClient;
            return this;
        }

        public Builder co2SensorClient(Co2SensorClient co2SensorClient) {
            this.co2SensorClient = co2SensorClient;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock must not be null");
            return this;
        }

        public Builder metricsReader(Supplier<SystemMetricsReader.SystemMetrics> metricsReader) {
            this.metricsReader = metricsReader;
            return this;
        }

        public ApartmentController build() {
            return new ApartmentController(this);
        }
    }

    private final AppConfig config;
    private final SseHub sseHub;
    private final HttpClient sharedHttpClient;
    private final Map<String, GaValueState> states = new ConcurrentHashMap<>();
    private final Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
    private final Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
    private final TelegramLog telegramLog = new TelegramLog();
    private final ValloxEventLog valloxEventLog = new ValloxEventLog();
    private final Co2EventLog co2EventLog = new Co2EventLog();
    private final StateStore stateStore;
    private final TimerService timerService;
    private final DemoSimulator demoSimulator;
    private final DemoFireplaceHeater demoFireplaceHeater = new DemoFireplaceHeater();
    private final ValloxClient valloxClient;
    private final ValloxService valloxService;
    private final CoolingTimerService coolingTimerService;
    private final ValloxTempTimerService valloxTempTimerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final Co2SensorService co2SensorService;
    private final Co2AutoControlService co2AutoControlService;
    private final BaosPoller baosPoller;
    private final KnxWriteRouter writeRouter;
    private final KnxBusHandler busHandler;
    private final SideEffectExecutor sideEffects = new SideEffectExecutor();
    private final Clock clock;
    private final Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader;
    private final SnapshotBuilder snapshotBuilder;
    private final StateBroadcaster broadcaster;

    private final ScheduledExecutorService pollScheduler = Executors.newScheduledThreadPool(3, new java.util.concurrent.ThreadFactory() {
        private final AtomicInteger seq = new AtomicInteger(1);
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "knx-poller-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    });

    private final ScheduledExecutorService timerScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "knx-timers");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private final AtomicBoolean coolingTimerCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean valloxTimerCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean tempLogFlushPending = new AtomicBoolean(false);
    private final AtomicBoolean heatingFlushPending = new AtomicBoolean(false);
    private final AtomicBoolean safetyStopPending = new AtomicBoolean(false);
    private final Object fireplaceAutoLock = new Object();
    private volatile boolean fireplaceAutoEnabled = true;
    private volatile long lastHeatingFlushBucket = Long.MIN_VALUE;
    private volatile long lastSystemMetricsBucket = Long.MIN_VALUE;
    private volatile SystemMetricsReader.SystemMetrics cachedSystemMetrics;
    private volatile KnxTunnelClient knxTunnel;
    private volatile String uiHash;

    public ApartmentController(AppConfig config, SseHub sseHub) {
        this(builder(config, sseHub));
    }

    public ApartmentController(AppConfig config, SseHub sseHub, ValloxClient valloxClient) {
        this(builder(config, sseHub).valloxClient(valloxClient));
    }

    public ApartmentController(
            AppConfig config, SseHub sseHub, ValloxClient valloxClient, SmartPlugClient smartPlugClient
    ) {
        this(builder(config, sseHub).valloxClient(valloxClient).smartPlugClient(smartPlugClient));
    }

    public ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Co2SensorClient co2SensorClient
    ) {
        this(builder(config, sseHub)
                .valloxClient(valloxClient)
                .smartPlugClient(smartPlugClient)
                .co2SensorClient(co2SensorClient));
    }

    public ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Co2SensorClient co2SensorClient,
            Clock clock
    ) {
        this(builder(config, sseHub)
                .valloxClient(valloxClient)
                .smartPlugClient(smartPlugClient)
                .co2SensorClient(co2SensorClient)
                .clock(clock));
    }

    ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Co2SensorClient co2SensorClient,
            Clock clock,
            Supplier<SystemMetricsReader.SystemMetrics> suppliedMetricsReader
    ) {
        this(builder(config, sseHub)
                .valloxClient(valloxClient)
                .smartPlugClient(smartPlugClient)
                .co2SensorClient(co2SensorClient)
                .clock(clock)
                .metricsReader(suppliedMetricsReader));
    }

    private ApartmentController(Builder b) {
        this.config = b.config;
        this.sseHub = b.sseHub;
        this.sharedHttpClient = config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5));
        this.clock = b.clock;
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }

        ValloxClient resolvedVallox = b.valloxClient != null
                ? b.valloxClient
                : (config.demoMode()
                        ? new DemoValloxClient(config.valloxHost(), config.valloxPort())
                        : new ValloxWebSocketClient(config.valloxHost(), config.valloxPort()));
        SmartPlugClient smartPlugClient = b.smartPlugClient != null
                ? b.smartPlugClient
                : (config.demoMode()
                        ? new DemoSmartPlugClient(config.shellyPlugUrl())
                        : new ShellyPlugClient(config.shellyPlugUrl(), sharedHttpClient));
        Co2SensorClient co2Client = b.co2SensorClient != null
                ? b.co2SensorClient
                : (config.demoMode()
                        ? new DemoCo2SensorClient()
                        : new Scd30SensorClient(config.co2I2cBus(), config.co2PollSeconds()));

        this.stateStore = new StateStore(config.stateFile(), !config.demoMode());
        this.timerService = new TimerService(config.demoMode(), discoveredWriteDp, this::broadcastStateImmediate);
        this.demoSimulator = new DemoSimulator(states, telegramLog, this::markStateDirty);
        this.valloxClient = resolvedVallox;
        this.roomTempLogService = new RoomTemperatureLogService(config.tempLogFile(), !config.demoMode());
        this.co2SensorService = new Co2SensorService(co2Client, co2EventLog, this::onCo2Reading, this::markStateDirty);
        this.valloxService = new ValloxService(valloxClient, smartPlugClient, states, discoveredRoomNames,
                valloxEventLog, this::onValloxStateChanged);
        this.co2AutoControlService = new Co2AutoControlService(
                stateStore, valloxService, this::broadcastStateImmediate, clock);
        this.coolingTimerService = new CoolingTimerService(stateStore, valloxService, this::broadcastStateImmediate);
        this.valloxTempTimerService = new ValloxTempTimerService(stateStore, valloxService, this::broadcastStateImmediate);
        this.baosPoller = new BaosPoller(
                states, discoveredWriteDp, discoveredRoomNames,
                timerService, roomTempLogService, valloxService, this::markStateDirty);
        this.writeRouter = new KnxWriteRouter(
                config, states, discoveredWriteDp, telegramLog, stateStore,
                demoSimulator, valloxClient, valloxService, baosPoller,
                () -> this.knxTunnel, rec -> {},
                home -> co2AutoControlService.pauseForManualOverride(home ? "Home" : "Away"),
                this::broadcastStateImmediate);
        this.busHandler = new KnxBusHandler(
                states, telegramLog, stateStore, roomTempLogService, valloxService, co2AutoControlService,
                this::currentCellBypass, this::currentValloxHeating, this::currentFanPct,
                sideEffects::submit, this::scheduleTempLogFlush, this::scheduleSafetyStopCheck,
                this::markStateDirty);
        this.systemMetricsReader = b.metricsReader != null
                ? b.metricsReader
                : (config.demoMode()
                        ? SystemMetricsReader.demo(clock)::read
                        : SystemMetricsReader.linux()::read);
        this.snapshotBuilder = new SnapshotBuilder(new SnapshotBuilder.Sources(
                config, states, discoveredWriteDp, discoveredRoomNames,
                baosPoller, () -> this.knxTunnel, valloxService, co2SensorService, co2AutoControlService,
                this::isFireplaceAutoEnabled, timerService,
                coolingTimerService, valloxTempTimerService, roomTempLogService,
                stateStore, telegramLog, co2EventLog, AppLog.global(), sseHub::clientCount, () -> this.uiHash,
                () -> this.cachedSystemMetrics));
        this.broadcaster = new StateBroadcaster(sseHub, snapshotBuilder, roomTempLogService, sideEffects);
        this.sseHub.setOnClientsChanged(broadcaster::onSseClientsChanged);
    }

    public void setUiHash(String uiHash) {
        this.uiHash = uiHash;
    }

    public void start() {
        refreshSystemMetrics(currentMetricsBucket());
        if (config.demoMode()) {
            startDemoMode();
            return;
        }
        startLiveMode();
    }

    private void startDemoMode() {
        LOG.info("Starting in DEMO mode (simulated KNX bus, BAOS 777 & Vallox 096 MV L)");
        baosPoller.setDemoDeviceInfo(demoSimulator.initState(timerService));
        roomTempLogService.initDemoHistory(Instant.now());
        demoSimulator.initDemoHeatingStats(stateStore);
        coolingTimerService.initDemoTimers();
        valloxTempTimerService.initDemoTimers();
        valloxService.pollQuietly();
        co2SensorService.pollQuietly();
        valloxService.pingSmartPlugQuietly();
        valloxService.startSmartPlugPingSchedule(
                ValloxService.SMART_PLUG_PING_INTERVAL_HOURS,
                ValloxService.SMART_PLUG_PING_INTERVAL_HOURS,
                TimeUnit.HOURS);
        roomTempLogService.recordFromStates(
                states, currentCellBypass(), currentValloxHeating(), currentFanPct(), Instant.now(), false);
        broadcaster.syncTempLogRevision();
        pollScheduler.scheduleAtFixedRate(demoSimulator::tick, 10, 10, TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(
                co2SensorService::pollQuietly, config.co2PollSeconds(), config.co2PollSeconds(), TimeUnit.SECONDS);
        scheduleLocalTimers();
        if (valloxClient instanceof DemoValloxClient demoVallox) {
            demoFireplaceHeater.attach(demoVallox, pollScheduler, () -> {
                valloxService.pollQuietly();
                broadcastStateImmediate();
            });
            pollScheduler.scheduleAtFixedRate(() -> {
                if (demoVallox.tickMinute()) {
                    valloxService.pollQuietly();
                }
            }, 60, 60, TimeUnit.SECONDS);
        }
    }

    private void startLiveMode() {
        // Restore last known bus-only states, local app timers & 7-day room temperature log from disk.
        loadPersistedState();
        broadcaster.syncTempLogRevision();

        BaosRestClient baosClient = new BaosRestClient(config.baosBaseUrl(), config.secretFile(), sharedHttpClient);
        baosPoller.attachClient(baosClient);
        timerService.attachBaosClient(baosClient);
        this.knxTunnel = new KnxTunnelClient(
                config.knxHost(),
                config.knxPort(),
                frame -> busHandler.handleFrame(frame, true),
                status -> markStateDirty()
        );
        this.knxTunnel.start();

        // Separate network pollers from local timer execution so slow HTTP/WS calls cannot starve HH:MM timers.
        pollScheduler.scheduleWithFixedDelay(baosPoller::pollQuietly, 0, config.pollIntervalSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(valloxService::pollQuietly, 0, config.valloxPollSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(co2SensorService::pollQuietly, 0, config.co2PollSeconds(), TimeUnit.SECONDS);
        valloxService.startSmartPlugPingSchedule(0, ValloxService.SMART_PLUG_PING_INTERVAL_HOURS, TimeUnit.HOURS);
        scheduleLocalTimers();
    }

    private void scheduleLocalTimers() {
        timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(this::sampleRoomTempsQuietly, 60, 60, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(broadcaster::flushPendingStateQuietly,
                STATE_BROADCAST_INTERVAL_SECONDS, STATE_BROADCAST_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    void setDemoFireplaceHeatingDelayMs(long delayMs) {
        demoFireplaceHeater.setDelayMs(delayMs);
    }

    private Boolean currentCellBypass() {
        if (valloxService == null || !valloxService.client().isConnected()) {
            return null;
        }
        ValloxProtocol.ValloxData vd = valloxService.latestData();
        return vd != null ? vd.isBypass() : null;
    }

    private Boolean currentValloxHeating() {
        return valloxService != null ? valloxService.valloxHeatingForLog() : null;
    }

    private int currentValloxHeaterWatts() {
        return valloxService != null ? valloxService.valloxHeaterWattsForLog() : 0;
    }

    private Integer currentFanPct() {
        if (valloxService == null || !valloxService.client().isConnected()) {
            return null;
        }
        ValloxProtocol.ValloxData vd = valloxService.latestData();
        return vd != null ? vd.averageFanPct() : null;
    }

    private void onValloxStateChanged() {
        Boolean cellBypass = currentCellBypass();
        Boolean valloxHeating = currentValloxHeating();
        Integer fanPct = currentFanPct();
        if (cellBypass != null || valloxHeating != null || fanPct != null) {
            RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                    states, cellBypass, valloxHeating, fanPct, Instant.now(), false);
            if (res.newBucket()) {
                scheduleTempLogFlush();
            }
        }
        markStateDirty();
    }

    private void onCo2Reading(Co2SensorClient.Co2Reading reading, Instant now) {
        if (reading == null) {
            return;
        }
        RoomTemperatureLogService.RecordResult res = roomTempLogService.recordCo2(now, reading.roundedPpm(), false);
        if (res.newBucket()) {
            scheduleTempLogFlush();
        }
        if (res.changed()) {
            markStateDirty();
        }
        co2AutoControlService.onCo2Reading(reading);
    }

    private void sampleRoomTempsQuietly() {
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
            stateStore.recordHeatingMinutes(month, activeHeatingRooms);
            heatingUpdated = true;
        }
        int valloxHeaterWatts = currentValloxHeaterWatts();
        if (valloxHeaterWatts > 0) {
            stateStore.recordValloxHeatingWattMinutes(month, valloxHeaterWatts);
            heatingUpdated = true;
        }

        long bucket = RoomTemperatureLogService.alignToBucket(now.getEpochSecond());
        boolean bucketRolled = false;
        long prevBucket = lastHeatingFlushBucket;
        if (prevBucket == Long.MIN_VALUE) {
            lastHeatingFlushBucket = bucket;
        } else if (bucket != prevBucket) {
            lastHeatingFlushBucket = bucket;
            bucketRolled = true;
        }

        if (bucketRolled && stateStore.isHeatingMinutesDirty()) {
            if (asyncFlush) {
                scheduleHeatingMinutesFlush();
            } else {
                stateStore.flushHeatingMinutesIfDirty();
            }
        }

        boolean metricsUpdated = false;
        if (bucketRolled && sseHub.hasClients()) {
            metricsUpdated = refreshSystemMetrics(bucket);
        }

        RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                states, currentCellBypass(), currentValloxHeating(), currentFanPct(), now, !asyncFlush);
        if (res.newBucket() && asyncFlush) {
            scheduleTempLogFlush();
        }
        if (res.changed() || heatingUpdated || metricsUpdated) {
            markStateDirty();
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

    private void refreshSystemMetricsIfStale() {
        long bucket = currentMetricsBucket();
        if (cachedSystemMetrics == null || lastSystemMetricsBucket != bucket) {
            refreshSystemMetrics(bucket);
        }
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

    private void scheduleHeatingMinutesFlush() {
        sideEffects.submitCoalesced(
                "heating minutes flush", stateStore::flushHeatingMinutesIfDirty, heatingFlushPending);
    }

    private void scheduleTempLogFlush() {
        sideEffects.submitCoalesced("roomTempLog flush", roomTempLogService::flushIfDirty, tempLogFlushPending);
    }

    private void scheduleSafetyStopCheck() {
        sideEffects.submitCoalesced(
                "cooling safety stop check", valloxService::enforceSafetyStopIfHeating, safetyStopPending);
    }

    private void checkAppTimersQuietly() {
        if (co2AutoControlService.clearExpiredManualPause()) {
            broadcastStateImmediate();
        }
        ZonedDateTime now = ZonedDateTime.now();
        if (coolingTimerCheckInFlight.compareAndSet(false, true)) {
            Thread.ofVirtual().name("knx-cooling-timer").start(() -> {
                try {
                    coolingTimerService.checkAndTriggerDueTimers(now);
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, "Cooling timer scheduler error: " + ex.getMessage());
                } finally {
                    coolingTimerCheckInFlight.set(false);
                }
            });
        }
        if (valloxTimerCheckInFlight.compareAndSet(false, true)) {
            Thread.ofVirtual().name("knx-vallox-temp-timer").start(() -> {
                try {
                    valloxTempTimerService.checkAndTriggerDueTimers(now);
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, "Vallox target temp timer scheduler error: " + ex.getMessage());
                } finally {
                    valloxTimerCheckInFlight.set(false);
                }
            });
        }
    }

    public void onKnxFrame(CemiFrame frame) {
        busHandler.handleFrame(frame, false);
    }

    public static boolean isSafeForManualBusRead(GroupAddressSpec spec) {
        return KnxWriteRouter.isSafeForManualBusRead(spec);
    }

    public static int baseSecondForGroupAddress(GroupAddress ga) {
        return TimerService.baseSecondForGroupAddress(ga);
    }

    public void loadPersistedState() {
        stateStore.loadInto(states);
        roomTempLogService.loadFromDisk();
        coolingTimerService.loadFromStore();
        valloxTempTimerService.loadFromStore();
        co2AutoControlService.loadFromStore();
        boolean restoredFireplaceAuto = stateStore.loadFireplaceAutoEnabled();
        synchronized (fireplaceAutoLock) {
            this.fireplaceAutoEnabled = restoredFireplaceAuto;
        }
        if (!restoredFireplaceAuto) {
            LOG.info("Restored Automatic Fireplace mode state: disabled");
        }
    }

    public void refreshAll() {
        refreshSystemMetrics(currentMetricsBucket());
        if (config.demoMode()) {
            demoSimulator.tick();
            valloxService.pollQuietly();
            co2SensorService.pollQuietly();
            broadcastStateImmediate();
            return;
        }
        // Coalesce concurrent refresh requests to avoid piling up virtual threads on Raspberry Pi.
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }
        // Strictly passive refresh: HTTP GET from BAOS REST + Vallox READ_TABLES only; never send bulk GroupValueRead on KNX.
        Thread.ofVirtual().name("knx-refresh-all").start(() -> {
            try {
                baosPoller.pollQuietly();
                valloxService.pollQuietly();
                valloxService.pingSmartPlugQuietly();
                broadcastStateImmediate();
                if (co2SensorService.pollQuietly()) {
                    broadcastStateImmediate();
                }
            } finally {
                refreshInFlight.set(false);
            }
        });
    }

    public void readSingleGroupAddress(String ga) throws IOException {
        writeRouter.readSingleGroupAddress(ga);
    }

    public void setRoomSetpoint(RoomId room, double setpoint) throws IOException {
        if (Double.isNaN(setpoint) || setpoint < MIN_SETPOINT_C || setpoint > MAX_SETPOINT_C) {
            throw new IllegalArgumentException("Setpoint must be between 18.0 and 26.0 °C");
        }
        double rounded = Math.round(setpoint * 10.0) / 10.0;
        writeRouter.writeGroupAddress(GroupAddressRegistry.roomSetpointGa(room), rounded);
    }

    public void setRoomMode(RoomId room, boolean home) throws IOException {
        writeRouter.writeGroupAddress(GroupAddressRegistry.roomHomeGa(room), home);
    }

    public void setVentilation(boolean home) throws IOException {
        writeRouter.writeGroupAddress(GroupAddressRegistry.GA_VENTILATION, home);
    }

    public ValloxService.CoolingStatus startVentilationCooling() throws IOException {
        ValloxService.CoolingStatus st = valloxService.startCooling();
        broadcastStateImmediate();
        return st;
    }

    public ValloxService.CoolingStatus extendVentilationCooling() throws IOException {
        ValloxService.CoolingStatus st = valloxService.extendCooling();
        broadcastStateImmediate();
        return st;
    }

    public ValloxService.BoostStatus startVentilationBoost() throws IOException {
        ValloxService.BoostStatus st = valloxService.startBoost();
        co2AutoControlService.pauseForManualOverride("Boost");
        broadcastStateImmediate();
        return st;
    }

    public ValloxService.BoostStatus extendVentilationBoost() throws IOException {
        ValloxService.BoostStatus st = valloxService.extendBoost();
        co2AutoControlService.pauseForManualOverride("Boost extend");
        broadcastStateImmediate();
        return st;
    }

    public ValloxService.FireplaceStatus startVentilationFireplace() throws IOException {
        ValloxService.FireplaceStatus st = valloxService.startFireplace();
        broadcastStateImmediate();
        return st;
    }

    public boolean isFireplaceAutoEnabled() {
        return fireplaceAutoEnabled;
    }

    public boolean setFireplaceAutoEnabled(boolean nextEnabled) {
        boolean changed;
        synchronized (fireplaceAutoLock) {
            changed = this.fireplaceAutoEnabled != nextEnabled;
            this.fireplaceAutoEnabled = nextEnabled;
        }
        stateStore.saveFireplaceAutoEnabled(nextEnabled);
        if (changed) {
            LOG.info("Automatic Fireplace mode " + (nextEnabled ? "enabled" : "disabled"));
            broadcastStateImmediate();
        }
        return nextEnabled;
    }

    public FireplaceApiOutcome handleFireplaceApiCommand(boolean enable) throws IOException {
        if (!isFireplaceAutoEnabled()) {
            String cmd = enable ? "ON" : "OFF";
            LOG.info("Ignored API Fireplace " + cmd + " command because Automatic Fireplace mode is disabled");
            valloxEventLog.record("RX", "API_IGNORED", "Fireplace " + cmd,
                    "Automatic Fireplace mode is disabled");
            return new FireplaceApiOutcome(valloxService.evaluateFireplace(), false);
        }
        ValloxService.FireplaceStatus st = enable
                ? valloxService.startFireplaceFromApi()
                : valloxService.stopFireplaceFromApi();
        broadcastStateImmediate();
        return new FireplaceApiOutcome(st, true);
    }

    public ValloxService.FireplaceStatus enableFireplaceFromApi() throws IOException {
        return handleFireplaceApiCommand(true).status();
    }

    public ValloxService.FireplaceStatus disableFireplaceFromApi() throws IOException {
        return handleFireplaceApiCommand(false).status();
    }

    public ValloxService valloxService() {
        return valloxService;
    }

    public Co2SensorService co2SensorService() {
        return co2SensorService;
    }

    public Co2AutoControlService co2AutoControlService() {
        return co2AutoControlService;
    }

    public TimerService timerService() {
        return timerService;
    }

    public CoolingTimerService coolingTimerService() {
        return coolingTimerService;
    }

    public ValloxTempTimerService valloxTempTimerService() {
        return valloxTempTimerService;
    }

    public Co2AutoControlService.AutoStatus setCo2AutoEnabled(boolean enabled) {
        return co2AutoControlService.setEnabled(enabled);
    }

    public int createCoolingTimer(
            String rawName, int durationMinutes, List<String> rawDays, int hour, int minute
    ) {
        return coolingTimerService.createTimer(rawName, durationMinutes, rawDays, hour, minute);
    }

    public void updateCoolingTimer(
            int timerId, String rawName, int durationMinutes, List<String> rawDays, int hour, int minute
    ) {
        coolingTimerService.updateTimer(timerId, rawName, durationMinutes, rawDays, hour, minute);
    }

    public void setCoolingTimerEnabled(int timerId, boolean enabled) {
        coolingTimerService.setTimerEnabled(timerId, enabled);
    }

    public void deleteCoolingTimer(int timerId) {
        coolingTimerService.deleteTimer(timerId);
    }

    public ValloxProtocol.ValloxData setValloxHomeAwayTargetTemp(double targetTempC) throws IOException {
        ValloxProtocol.ValloxData data = valloxService.setHomeAwayTargetTemp(targetTempC, "Settings UI", true);
        broadcastStateImmediate();
        return data;
    }

    public ValloxProtocol.ValloxData updateValloxModeSettings(
            String mode,
            Integer fanSpeedPct,
            Integer extractFanPct,
            Integer supplyFanPct,
            Double targetTempC
    ) throws IOException {
        ValloxProtocol.ValloxData data = valloxService.updateModeSettings(
                mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
        broadcastStateImmediate();
        return data;
    }

    public int createValloxTempTimer(
            String rawName, double targetTempC, List<String> rawDays, int hour, int minute
    ) {
        return valloxTempTimerService.createTimer(rawName, targetTempC, rawDays, hour, minute);
    }

    public void updateValloxTempTimer(
            int timerId, String rawName, double targetTempC, List<String> rawDays, int hour, int minute
    ) {
        valloxTempTimerService.updateTimer(timerId, rawName, targetTempC, rawDays, hour, minute);
    }

    public void setValloxTempTimerEnabled(int timerId, boolean enabled) {
        valloxTempTimerService.setTimerEnabled(timerId, enabled);
    }

    public void deleteValloxTempTimer(int timerId) {
        valloxTempTimerService.deleteTimer(timerId);
    }

    public void setComfortMode(boolean on) throws IOException {
        writeRouter.writeGroupAddress(GroupAddressRegistry.GA_COMFORT_MODE, on);
    }

    public int createWeeklyTimer(
            String rawName, int dpId, Object rawValue, List<String> rawDays, int hour, int minute
    ) throws IOException {
        return timerService.createWeeklyTimer(rawName, dpId, rawValue, rawDays, hour, minute);
    }

    public void updateWeeklyTimer(
            int timerId, String rawName, int dpId, Object rawValue, List<String> rawDays, int hour, int minute
    ) throws IOException {
        timerService.updateWeeklyTimer(timerId, rawName, dpId, rawValue, rawDays, hour, minute);
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        timerService.setTimerEnabled(timerId, enabled);
    }

    public void deleteTimer(int timerId) throws IOException {
        timerService.deleteTimer(timerId);
    }

    public List<String> setAllMode(boolean home, boolean includeVentilation, boolean includeComfort) throws IOException {
        return writeRouter.setAllMode(home, includeVentilation, includeComfort);
    }

    public void writeGroupAddress(String ga, Object rawValue) throws IOException {
        writeRouter.writeGroupAddress(ga, rawValue);
    }

    public Map<String, Object> snapshot() {
        return snapshotBuilder.build(true);
    }

    /**
     * Lightweight initial SSE / UI snapshot: includes live state and 7-day temp/cell log,
     * omitting Logs-tab ring buffers (fetched on demand via /api/logs when Logs tab is open).
     */
    public Map<String, Object> sseInitialSnapshot() {
        refreshSystemMetricsIfStale();
        return snapshotBuilder.build(false, true);
    }

    /**
     * Initial SSE snapshot prepared right before registering a new SSE client, so the
     * joining client immediately sees itself counted in {@code server.clients}.
     */
    public Map<String, Object> sseInitialSnapshotForJoiningClient() {
        refreshSystemMetricsIfStale();
        return snapshotBuilder.build(false, true, sseHub.clientCount() + 1);
    }

    /**
     * Incremental Logs-tab snapshot: returns only entries newer than the provided cursors.
     */
    public Map<String, Object> logsSnapshot(long sinceTgSeq, long sinceVxSeq, long sinceAppSeq) {
        return logsSnapshot(sinceTgSeq, sinceVxSeq, 0L, sinceAppSeq);
    }

    public Map<String, Object> logsSnapshot(long sinceTgSeq, long sinceVxSeq, long sinceCo2Seq, long sinceAppSeq) {
        long tgSeq = telegramLog.latestSeq();
        long vxSeq = valloxService != null ? valloxService.eventLog().latestSeq() : 0L;
        long co2Seq = co2EventLog.latestSeq();
        long appSeq = AppLog.global().latestSeq();

        List<TelegramLog.TelegramRecord> tg = telegramLog.recentSince(sinceTgSeq);
        List<ValloxEventLog.ValloxEventRecord> vx = valloxService != null
                ? valloxService.eventLog().recentSince(sinceVxSeq)
                : List.of();
        List<Co2EventLog.Co2EventRecord> co2 = co2EventLog.recentSince(sinceCo2Seq);
        List<AppLog.AppLogRecord> app = AppLog.global().recentSince(sinceAppSeq);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tgSeq", tgSeq);
        out.put("vxSeq", vxSeq);
        out.put("co2Seq", co2Seq);
        out.put("appSeq", appSeq);
        if (sinceTgSeq <= 0L || !tg.isEmpty()) {
            out.put("telegrams", tg);
        }
        if (sinceVxSeq <= 0L || !vx.isEmpty()) {
            out.put("valloxEvents", vx);
        }
        if (sinceCo2Seq <= 0L || !co2.isEmpty()) {
            out.put("co2Events", co2);
        }
        if (sinceAppSeq <= 0L || !app.isEmpty()) {
            out.put("appLogs", app);
        }
        return out;
    }

    private void markStateDirty() {
        broadcaster.markStateDirty();
    }

    boolean flushPendingState() {
        return broadcaster.flushPendingState();
    }

    private void broadcastStateImmediate() {
        broadcaster.broadcastStateImmediate();
    }

    @Override
    public void close() {
        if (valloxClient instanceof DemoValloxClient demoVallox) {
            demoFireplaceHeater.detach(demoVallox);
        } else {
            demoFireplaceHeater.cancel();
        }
        shutdownExecutor("timerScheduler", timerScheduler);
        shutdownExecutor("pollScheduler", pollScheduler);
        runQuietly("sideEffects", sideEffects::close);
        runQuietly("valloxService", valloxService::close);
        runQuietly("co2SensorService", co2SensorService::close);
        KnxTunnelClient tunnel = this.knxTunnel;
        if (tunnel != null) {
            runQuietly("knxTunnel", tunnel::close);
        }
        runQuietly("baosPoller", baosPoller::close);
        if (sharedHttpClient != null) {
            runQuietly("sharedHttpClient", () -> HttpClients.close(sharedHttpClient));
        }
        runQuietly("roomTempLogService", roomTempLogService::close);
        runQuietly("stateStore", stateStore::close);
    }

    private static void shutdownExecutor(String name, ExecutorService executor) {
        runQuietly(name, () -> {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        });
    }

    private static void runQuietly(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable ex) {
            LOG.log(Level.WARNING, "Error closing " + name + ": " + ex.getMessage(), ex);
        }
    }
}
