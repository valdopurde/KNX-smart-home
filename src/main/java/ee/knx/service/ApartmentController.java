package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.co2.Co2SensorClient;
import ee.knx.co2.DemoCo2SensorClient;
import ee.knx.co2.Scd30SensorClient;
import ee.knx.config.AppConfig;
import ee.knx.demo.DemoSimulator;
import ee.knx.http.HttpClients;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.knx.KnxValueCodec;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Orchestrates BAOS 777 REST polling, passive KNXnet/IP Tunnelling, persisted bus-only state,
 * weekly timers, Vallox/Shelly control, optional demo simulation, and live SSE broadcasts.
 */
public final class ApartmentController implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ApartmentController.class.getName());

    public static final double MIN_SETPOINT_C = 18.0;
    public static final double MAX_SETPOINT_C = 26.0;
    public static final long STATE_BROADCAST_INTERVAL_SECONDS = 20L;
    public static final long DEMO_FIREPLACE_HEATING_DELAY_SECONDS = 10L;

    public record FireplaceApiOutcome(ValloxService.FireplaceStatus status, boolean accepted) {}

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
    private final ValloxClient valloxClient;
    private final ValloxService valloxService;
    private final CoolingTimerService coolingTimerService;
    private final ValloxTempTimerService valloxTempTimerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final Co2SensorService co2SensorService;
    private final Co2AutoControlService co2AutoControlService;
    private final BaosPoller baosPoller;
    private final KnxWriteRouter writeRouter;
    private final Clock clock;
    private final Supplier<SystemMetricsReader.SystemMetrics> systemMetricsReader;
    private final SnapshotBuilder snapshotBuilder;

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

    private final ExecutorService sideEffectExecutor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "knx-side-effects");
                t.setDaemon(true);
                return t;
            },
            ApartmentController::handleRejectedSideEffect
    );

    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);
    private final AtomicBoolean coolingTimerCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean valloxTimerCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean tempLogFlushPending = new AtomicBoolean(false);
    private final AtomicBoolean heatingFlushPending = new AtomicBoolean(false);
    private final AtomicBoolean safetyStopPending = new AtomicBoolean(false);
    private final AtomicBoolean stateDirty = new AtomicBoolean(false);
    private final Object tempLogBroadcastLock = new Object();
    private final Object demoFireplaceHeatingLock = new Object();
    private final Object fireplaceAutoLock = new Object();
    private volatile boolean fireplaceAutoEnabled = true;
    private ScheduledFuture<?> demoFireplaceHeatingFuture;
    private long demoFireplaceHeatingGeneration = 0L;
    private volatile long demoFireplaceHeatingDelayMs = TimeUnit.SECONDS.toMillis(DEMO_FIREPLACE_HEATING_DELAY_SECONDS);
    private volatile long lastBroadcastTempLogRev = 0L;
    private volatile long lastHeatingFlushBucket = Long.MIN_VALUE;
    private volatile long lastSystemMetricsBucket = Long.MIN_VALUE;
    private volatile SystemMetricsReader.SystemMetrics cachedSystemMetrics;
    private volatile KnxTunnelClient knxTunnel;
    private volatile String uiHash;

    public ApartmentController(AppConfig config, SseHub sseHub) {
        this(config, sseHub,
                config.demoMode()
                        ? new DemoValloxClient(config.valloxHost(), config.valloxPort())
                        : new ValloxWebSocketClient(config.valloxHost(), config.valloxPort()),
                null,
                null,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)));
    }

    public ApartmentController(AppConfig config, SseHub sseHub, ValloxClient valloxClient) {
        this(config, sseHub, valloxClient, null, null,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)));
    }

    public ApartmentController(AppConfig config, SseHub sseHub, ValloxClient valloxClient, SmartPlugClient smartPlugClient) {
        this(config, sseHub, valloxClient, smartPlugClient, null,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)));
    }

    public ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Co2SensorClient co2SensorClient
    ) {
        this(config, sseHub, valloxClient, smartPlugClient, co2SensorClient,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)),
                Clock.systemUTC());
    }

    public ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient smartPlugClient,
            Co2SensorClient co2SensorClient,
            Clock clock
    ) {
        this(config, sseHub, valloxClient, smartPlugClient, co2SensorClient,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)),
                clock, null);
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
        this(config, sseHub, valloxClient, smartPlugClient, co2SensorClient,
                config.demoMode() ? null : HttpClients.createBoundedClient(Duration.ofSeconds(5)),
                clock, suppliedMetricsReader);
    }

    private ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient suppliedSmartPlug,
            Co2SensorClient suppliedCo2Sensor,
            HttpClient sharedHttpClient
    ) {
        this(config, sseHub, valloxClient, suppliedSmartPlug, suppliedCo2Sensor, sharedHttpClient, Clock.systemUTC(), null);
    }

    private ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient suppliedSmartPlug,
            Co2SensorClient suppliedCo2Sensor,
            HttpClient sharedHttpClient,
            Clock clock
    ) {
        this(config, sseHub, valloxClient, suppliedSmartPlug, suppliedCo2Sensor, sharedHttpClient, clock, null);
    }

    private ApartmentController(
            AppConfig config,
            SseHub sseHub,
            ValloxClient valloxClient,
            SmartPlugClient suppliedSmartPlug,
            Co2SensorClient suppliedCo2Sensor,
            HttpClient sharedHttpClient,
            Clock clock,
            Supplier<SystemMetricsReader.SystemMetrics> suppliedMetricsReader
    ) {
        this.config = config;
        this.sseHub = sseHub;
        this.sharedHttpClient = sharedHttpClient;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        SmartPlugClient smartPlugClient = suppliedSmartPlug != null
                ? suppliedSmartPlug
                : (config.demoMode()
                        ? new DemoSmartPlugClient(config.shellyPlugUrl())
                        : new ShellyPlugClient(config.shellyPlugUrl(), sharedHttpClient));
        Co2SensorClient co2Client = suppliedCo2Sensor != null
                ? suppliedCo2Sensor
                : (config.demoMode()
                        ? new DemoCo2SensorClient()
                        : new Scd30SensorClient(
                                config.co2I2cBus(),
                                config.co2PollSeconds()));

        this.stateStore = new StateStore(config.stateFile(), !config.demoMode());
        this.timerService = new TimerService(config.demoMode(), discoveredWriteDp, this::broadcastStateImmediate);
        this.demoSimulator = new DemoSimulator(states, telegramLog, this::markStateDirty);
        this.valloxClient = valloxClient;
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
        this.systemMetricsReader = suppliedMetricsReader != null
                ? suppliedMetricsReader
                : (config.demoMode()
                        ? SystemMetricsReader.demo(clock)::read
                        : SystemMetricsReader.linux()::read);
        this.snapshotBuilder = new SnapshotBuilder(
                config, states, discoveredWriteDp, discoveredRoomNames,
                baosPoller, () -> this.knxTunnel, valloxService, co2SensorService, co2AutoControlService,
                this::isFireplaceAutoEnabled, timerService,
                coolingTimerService, valloxTempTimerService, roomTempLogService,
                stateStore, telegramLog, co2EventLog, AppLog.global(), sseHub::clientCount, () -> this.uiHash,
                () -> this.cachedSystemMetrics);
        this.sseHub.setOnClientsChanged(this::onSseClientsChanged);
    }

    public void setUiHash(String uiHash) {
        this.uiHash = uiHash;
    }

    public void start() {
        refreshSystemMetrics(currentMetricsBucket());
        if (config.demoMode()) {
            LOG.info("Starting in DEMO mode (simulated KNX bus, BAOS 777 & Vallox 096 MV L)");
            baosPoller.setDemoDeviceInfo(demoSimulator.initState(timerService));
            roomTempLogService.initDemoHistory(Instant.now());
            YearMonth curMonth = YearMonth.now(ZoneId.systemDefault());
            Map<String, Integer> demoHeating = new LinkedHashMap<>();
            demoHeating.put(curMonth.minusMonths(3).toString(), 610);
            demoHeating.put(curMonth.minusMonths(2).toString(), 1180);
            demoHeating.put(curMonth.minusMonths(1).toString(), 1420);
            demoHeating.put(curMonth.toString(), 485);
            stateStore.initDemoHeatingMinutes(demoHeating);
            Map<String, Integer> demoValloxHeating = new LinkedHashMap<>();
            demoValloxHeating.put(curMonth.minusMonths(3).toString(), 185_400);
            demoValloxHeating.put(curMonth.minusMonths(2).toString(), 412_800);
            demoValloxHeating.put(curMonth.minusMonths(1).toString(), 648_000);
            demoValloxHeating.put(curMonth.toString(), 216_000);
            stateStore.initDemoValloxHeatingWattMinutes(demoValloxHeating);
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
            lastBroadcastTempLogRev = roomTempLogService.revision();
            pollScheduler.scheduleAtFixedRate(demoSimulator::tick, 10, 10, TimeUnit.SECONDS);
            pollScheduler.scheduleWithFixedDelay(
                    co2SensorService::pollQuietly, config.co2PollSeconds(), config.co2PollSeconds(), TimeUnit.SECONDS);
            timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
            timerScheduler.scheduleAtFixedRate(this::sampleRoomTempsQuietly, 60, 60, TimeUnit.SECONDS);
            timerScheduler.scheduleAtFixedRate(this::flushPendingStateQuietly,
                    STATE_BROADCAST_INTERVAL_SECONDS, STATE_BROADCAST_INTERVAL_SECONDS, TimeUnit.SECONDS);
            if (valloxClient instanceof DemoValloxClient demoVallox) {
                demoVallox.setOnFireplaceActiveChanged(active -> onDemoFireplaceActiveChanged(demoVallox, active));
                pollScheduler.scheduleAtFixedRate(() -> {
                    if (demoVallox.tickMinute()) {
                        valloxService.pollQuietly();
                    }
                }, 60, 60, TimeUnit.SECONDS);
            }
            return;
        }

        // Restore last known bus-only states, local app timers & 7-day room temperature log from disk.
        loadPersistedState();
        lastBroadcastTempLogRev = roomTempLogService.revision();

        BaosRestClient baosClient = new BaosRestClient(config.baosBaseUrl(), config.secretFile(), sharedHttpClient);
        baosPoller.attachClient(baosClient);
        timerService.attachBaosClient(baosClient);
        this.knxTunnel = new KnxTunnelClient(
                config.knxHost(),
                config.knxPort(),
                this::onKnxFrameFromTunnel,
                status -> onTunnelStatusChanged()
        );
        this.knxTunnel.start();

        // Separate network pollers from local timer execution so slow HTTP/WS calls cannot starve HH:MM timers.
        pollScheduler.scheduleWithFixedDelay(baosPoller::pollQuietly, 0, config.pollIntervalSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(valloxService::pollQuietly, 0, config.valloxPollSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(co2SensorService::pollQuietly, 0, config.co2PollSeconds(), TimeUnit.SECONDS);
        valloxService.startSmartPlugPingSchedule(0, ValloxService.SMART_PLUG_PING_INTERVAL_HOURS, TimeUnit.HOURS);
        timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(this::sampleRoomTempsQuietly, 60, 60, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(this::flushPendingStateQuietly,
                STATE_BROADCAST_INTERVAL_SECONDS, STATE_BROADCAST_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    void setDemoFireplaceHeatingDelayMs(long delayMs) {
        this.demoFireplaceHeatingDelayMs = Math.max(0L, delayMs);
    }

    private void onDemoFireplaceActiveChanged(DemoValloxClient demoVallox, boolean active) {
        synchronized (demoFireplaceHeatingLock) {
            demoFireplaceHeatingGeneration++;
            if (demoFireplaceHeatingFuture != null) {
                demoFireplaceHeatingFuture.cancel(false);
                demoFireplaceHeatingFuture = null;
            }
            if (!active || pollScheduler.isShutdown()) {
                return;
            }
            long expectedGen = demoFireplaceHeatingGeneration;
            long delayMs = this.demoFireplaceHeatingDelayMs;
            demoFireplaceHeatingFuture = pollScheduler.schedule(() -> {
                boolean activated;
                synchronized (demoFireplaceHeatingLock) {
                    if (demoFireplaceHeatingGeneration != expectedGen) {
                        return;
                    }
                    demoFireplaceHeatingFuture = null;
                    activated = demoVallox.activateFireplaceDemoHeater();
                }
                if (activated) {
                    valloxService.pollQuietly();
                    broadcastStateImmediate();
                }
            }, delayMs, TimeUnit.MILLISECONDS);
        }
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
        if (heatingFlushPending.compareAndSet(false, true)) {
            submitSideEffect("heating minutes flush", stateStore::flushHeatingMinutesIfDirty, heatingFlushPending);
        }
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

    private void onTunnelStatusChanged() {
        // Strictly passive on connect/reconnect: never send automatic GroupValueRead frames.
        markStateDirty();
    }

    private void onKnxFrameFromTunnel(CemiFrame frame) {
        handleKnxFrame(frame, true);
    }

    public void onKnxFrame(CemiFrame frame) {
        handleKnxFrame(frame, false);
    }

    private void handleKnxFrame(CemiFrame frame, boolean asyncSideEffects) {
        String gaStr = frame.destination().toString();
        GroupAddressSpec spec = GroupAddressRegistry.byGa(gaStr);
        String label = spec != null ? spec.label() : "";

        Object decoded = null;
        String decodedText = "";
        if (frame.apci() != CemiFrame.APCI_GROUP_READ) {
            if (spec != null) {
                decoded = KnxValueCodec.decodeForSpec(spec, frame);
                decodedText = KnxValueCodec.formatValue(spec.dpt(), decoded);
            } else {
                decodedText = KnxValueCodec.formatUnknownPayload(frame);
            }
        }

        telegramLog.record(
                frame.kindName(),
                frame.source().toString(),
                gaStr,
                frame.apciName(),
                decodedText,
                label
        );

        boolean usable = (frame.isIndication() || (frame.isConfirmation() && !frame.confirmError()))
                && (frame.apci() == CemiFrame.APCI_GROUP_WRITE || frame.apci() == CemiFrame.APCI_GROUP_RESPONSE);

        if (usable && spec != null && decoded != null) {
            GaValueState st = states.get(gaStr);
            if (st != null) {
                boolean valueChanged = !decoded.equals(st.value());
                st.update(decoded, frame.source().toString(), "KNX_BUS");
                // Skip triggering StateStore rewrites on ~10s floor-temp broadcasts to reduce SD wear;
                // floor temp is already persisted in the 10-minute RoomTemperatureLogService.
                if (valueChanged && !spec.isBaosExposed()
                        && !GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP.equals(gaStr)) {
                    stateStore.saveAsync(states);
                }
                boolean tempLogged = false;
                if (GroupAddressRegistry.isRoomTempSensorGa(gaStr)) {
                    RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                            states, currentCellBypass(), currentValloxHeating(), currentFanPct(),
                            Instant.now(), !asyncSideEffects);
                    tempLogged = res.changed();
                    if (asyncSideEffects && res.newBucket()) {
                        scheduleTempLogFlush();
                    }
                }
                boolean ventStoppedOverride = false;
                if (frame.isIndication()
                        && frame.apci() == CemiFrame.APCI_GROUP_WRITE
                        && GroupAddressRegistry.GA_VENTILATION.equals(gaStr)
                        && decoded instanceof Boolean ventHome) {
                    if (asyncSideEffects) {
                        boolean changedOnBus = valueChanged;
                        submitSideEffect("ventilation profile sync", () -> {
                            boolean stopped = false;
                            try {
                                stopped = valloxService.onVentilationProfileSelected(ventHome);
                            } catch (IOException ex) {
                                LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
                            }
                            boolean paused = false;
                            if (changedOnBus || stopped) {
                                paused = co2AutoControlService.pauseForManualOverride(
                                        "KNX 5/0/3 " + (ventHome ? "Home" : "Away"));
                            }
                            if (stopped || paused) {
                                markStateDirty();
                            }
                        });
                    } else {
                        try {
                            ventStoppedOverride = valloxService.onVentilationProfileSelected(ventHome);
                        } catch (IOException ex) {
                            LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
                        }
                        if (valueChanged || ventStoppedOverride) {
                            ventStoppedOverride |= co2AutoControlService.pauseForManualOverride(
                                    "KNX 5/0/3 " + (ventHome ? "Home" : "Away"));
                        }
                    }
                }
                if (valueChanged
                        && GroupAddressRegistry.isHeatingGa(gaStr)
                        && Boolean.TRUE.equals(decoded)) {
                    if (asyncSideEffects) {
                        scheduleSafetyStopCheck();
                    } else {
                        valloxService.enforceSafetyStopIfHeating();
                    }
                }
                if (valueChanged || tempLogged || ventStoppedOverride) {
                    markStateDirty();
                }
            }
        }
    }

    private void scheduleTempLogFlush() {
        if (tempLogFlushPending.compareAndSet(false, true)) {
            submitSideEffect("roomTempLog flush", roomTempLogService::flushIfDirty, tempLogFlushPending);
        }
    }

    private void scheduleSafetyStopCheck() {
        if (safetyStopPending.compareAndSet(false, true)) {
            submitSideEffect("cooling safety stop check", valloxService::enforceSafetyStopIfHeating, safetyStopPending);
        }
    }

    private boolean submitSideEffect(String name, Runnable task) {
        return submitSideEffect(name, task, null);
    }

    private boolean submitSideEffect(String name, Runnable task, AtomicBoolean pendingFlag) {
        SideEffectTask wrapped = new SideEffectTask(name, task, pendingFlag);
        if (sideEffectExecutor.isShutdown()) {
            wrapped.onDropped();
            return false;
        }
        try {
            sideEffectExecutor.execute(wrapped);
            return true;
        } catch (RuntimeException ex) {
            wrapped.onDropped();
            if (!sideEffectExecutor.isShutdown()) {
                LOG.log(Level.WARNING, "Rejected async side effect (" + name + "): " + ex.getMessage());
            }
            return false;
        }
    }

    static final class SideEffectTask implements Runnable {
        private final String name;
        private final Runnable delegate;
        private final AtomicBoolean pendingFlag;

        SideEffectTask(String name, Runnable delegate, AtomicBoolean pendingFlag) {
            this.name = name;
            this.delegate = delegate;
            this.pendingFlag = pendingFlag;
        }

        boolean hasPendingFlag() {
            return pendingFlag != null;
        }

        @Override
        public void run() {
            if (pendingFlag != null) {
                pendingFlag.set(false);
            }
            try {
                delegate.run();
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Async side effect (" + name + ") failed: " + ex.getMessage());
            }
        }

        void onDropped() {
            if (pendingFlag != null) {
                pendingFlag.set(false);
            }
        }
    }

    static void handleRejectedSideEffect(Runnable rejectedTask, ThreadPoolExecutor executor) {
        if (executor.isShutdown()) {
            dropSideEffect(rejectedTask);
            return;
        }
        BlockingQueue<Runnable> queue = executor.getQueue();
        Runnable evicted = evictExpendableSideEffect(queue);
        if (evicted != null) {
            dropSideEffect(evicted);
            if (queue.offer(rejectedTask)) {
                return;
            }
        }
        dropSideEffect(rejectedTask);
        LOG.log(Level.WARNING, "Dropped async side effect because queue is full");
    }

    private static Runnable evictExpendableSideEffect(BlockingQueue<Runnable> queue) {
        for (Runnable r : queue) {
            if (r instanceof SideEffectTask st && !st.hasPendingFlag() && queue.remove(r)) {
                return r;
            }
        }
        return queue.poll();
    }

    private static void dropSideEffect(Runnable task) {
        if (task instanceof SideEffectTask st) {
            st.onDropped();
        }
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

    private void onSseClientsChanged(boolean joined, int activeClients) {
        // When the first client joins, it already received activeClients=1 in its initial snapshot.
        // Broadcast immediately when other clients are already connected so their Server -> Clients
        // count reflects joins and background/tab-close disconnects right away.
        boolean notifyOtherClients = (!joined && activeClients > 0) || (joined && activeClients > 1);
        if (!notifyOtherClients) {
            return;
        }
        if (!submitSideEffect("SSE client count broadcast", this::broadcastStateImmediate)) {
            markStateDirty();
        }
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

        Map<String, Object> out = new java.util.LinkedHashMap<>();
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
        stateDirty.set(true);
    }

    private void flushPendingStateQuietly() {
        try {
            flushPendingState();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Scheduled state broadcast error: " + ex.getMessage());
        }
    }

    boolean flushPendingState() {
        boolean dirty = stateDirty.getAndSet(false);
        boolean tempChanged = roomTempLogService.revision() != lastBroadcastTempLogRev;
        if (!dirty && !tempChanged) {
            return false;
        }
        flushStateToClients(dirty);
        return true;
    }

    private void broadcastStateImmediate() {
        stateDirty.set(false);
        flushStateToClients(true);
    }

    private void flushStateToClients(boolean sendState) {
        if (!sseHub.hasClients()) {
            lastBroadcastTempLogRev = roomTempLogService.revision();
            return;
        }
        if (sendState) {
            String payload = Json.stringify(snapshotBuilder.build(false, false), 8192);
            sseHub.broadcast("state", payload);
        }
        maybeBroadcastTempLog();
    }

    private void maybeBroadcastTempLog() {
        long tempRev = roomTempLogService.revision();
        if (tempRev == lastBroadcastTempLogRev) {
            return;
        }
        synchronized (tempLogBroadcastLock) {
            RoomTemperatureLogService.Delta delta = roomTempLogService.deltaSince(lastBroadcastTempLogRev);
            if (delta == null) {
                return;
            }
            lastBroadcastTempLogRev = delta.revision();
            if (delta.fullSnapshot()) {
                String payload = Json.stringify(Map.of("roomTempLog", delta.samples()), 65536);
                sseHub.broadcast("roomTempLog", payload);
            } else if (delta.samples().size() == 1) {
                String payload = Json.stringify(Map.of("sample", delta.samples().get(0)), 256);
                sseHub.broadcast("roomTempLogDelta", payload);
            } else if (!delta.samples().isEmpty()) {
                String payload = Json.stringify(Map.of("samples", delta.samples()), 1024);
                sseHub.broadcast("roomTempLogDelta", payload);
            }
        }
    }

    @Override
    public void close() {
        if (valloxClient instanceof DemoValloxClient demoVallox) {
            demoVallox.setOnFireplaceActiveChanged(null);
        }
        synchronized (demoFireplaceHeatingLock) {
            demoFireplaceHeatingGeneration++;
            if (demoFireplaceHeatingFuture != null) {
                demoFireplaceHeatingFuture.cancel(false);
                demoFireplaceHeatingFuture = null;
            }
        }
        shutdownExecutor("timerScheduler", timerScheduler);
        shutdownExecutor("pollScheduler", pollScheduler);
        shutdownExecutor("sideEffectExecutor", sideEffectExecutor);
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
