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
import ee.knx.knx.KnxTunnelClient;
import ee.knx.logging.AppLog;
import ee.knx.logging.Co2EventLog;
import ee.knx.logging.TelegramLog;
import ee.knx.logging.ValloxEventLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.co2.Co2SensorService;
import ee.knx.service.finetune.HeatingFinetuneService;
import ee.knx.service.finetune.HeatingFinetuneStore;
import ee.knx.service.history.HeatingStatsStore;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.knx.BaosPoller;
import ee.knx.service.knx.KnxBusHandler;
import ee.knx.service.knx.KnxBusStateStore;
import ee.knx.service.knx.KnxWriteRouter;
import ee.knx.service.timer.LocalTimerStore;
import ee.knx.service.timer.TimerService;
import ee.knx.service.timer.ValloxTempTimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.shelly.ShellyPlugClient;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.util.LocalAddressResolver;
import ee.knx.util.SystemMetricsReader;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxProtocol;
import ee.knx.vallox.ValloxWebSocketClient;
import ee.knx.weather.DemoWeatherClient;
import ee.knx.weather.OpenMeteoClient;
import ee.knx.weather.WeatherClient;
import ee.knx.web.SseHub;
import org.jspecify.annotations.Nullable;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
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
 * Application wiring and lifecycle root: constructs domain services and per-domain stores,
 * manages background schedulers, and exposes domain facades to {@link ee.knx.web.WebServer}.
 */
public final class ApartmentController implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ApartmentController.class.getName());

    public static final long STATE_BROADCAST_INTERVAL_SECONDS = 60L;

    public static Builder builder(AppConfig config, SseHub sseHub) {
        return new Builder(config, sseHub);
    }

    public static final class Builder {
        private final AppConfig config;
        private final SseHub sseHub;
        private @Nullable ValloxClient valloxClient;
        private @Nullable SmartPlugClient smartPlugClient;
        private @Nullable Co2SensorClient co2SensorClient;
        private @Nullable WeatherClient weatherClient;
        private Clock clock = Clock.systemUTC();
        private @Nullable Supplier<SystemMetricsReader.SystemMetrics> metricsReader;
        private @Nullable Supplier<@Nullable String> serverEndpointReader;
        private String uiHash = "";

        private Builder(AppConfig config, SseHub sseHub) {
            this.config = config;
            this.sseHub = sseHub;
        }

        public Builder valloxClient(@Nullable ValloxClient valloxClient) {
            this.valloxClient = valloxClient;
            return this;
        }

        public Builder smartPlugClient(@Nullable SmartPlugClient smartPlugClient) {
            this.smartPlugClient = smartPlugClient;
            return this;
        }

        public Builder co2SensorClient(@Nullable Co2SensorClient co2SensorClient) {
            this.co2SensorClient = co2SensorClient;
            return this;
        }

        public Builder weatherClient(@Nullable WeatherClient weatherClient) {
            this.weatherClient = weatherClient;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        public Builder metricsReader(@Nullable Supplier<SystemMetricsReader.SystemMetrics> metricsReader) {
            this.metricsReader = metricsReader;
            return this;
        }

        public Builder serverEndpointReader(@Nullable Supplier<@Nullable String> serverEndpointReader) {
            this.serverEndpointReader = serverEndpointReader;
            return this;
        }

        public Builder uiHash(String uiHash) {
            this.uiHash = uiHash;
            return this;
        }

        public ApartmentController build() {
            return new ApartmentController(this);
        }
    }

    private final AppConfig config;
    private final SseHub sseHub;
    private final @Nullable HttpClient liveHttpClient;
    private final Map<String, GaValueState> states = new ConcurrentHashMap<>();
    private final Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
    private final Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
    private final TelegramLog telegramLog = new TelegramLog();
    private final ValloxEventLog valloxEventLog = new ValloxEventLog();
    private final Co2EventLog co2EventLog = new Co2EventLog();
    private final KnxBusStateStore busStateStore;
    private final SettingsStore settingsStore;
    private final HeatingStatsStore heatingStatsStore;
    private final HeatingFinetuneStore heatingFinetuneStore;
    private final WeatherClient weatherClient;
    private final HeatingFinetuneService heatingFinetuneService;
    private final TimerService timerService;
    private final DemoSimulator demoSimulator;
    private final DemoFireplaceHeater demoFireplaceHeater = new DemoFireplaceHeater();
    private final ValloxClient valloxClient;
    private final ValloxService valloxService;
    private final ValloxTempTimerService valloxTempTimerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final Co2SensorService co2SensorService;
    private final Co2AutoControlService co2AutoControlService;
    private final @Nullable BaosPoller baosPoller;
    private final @Nullable KnxTunnelClient knxTunnel;
    private final KnxWriteRouter writeRouter;
    private final VacationModeService vacationModeService;
    private final KnxBusHandler busHandler;
    private final SideEffectExecutor sideEffects = new SideEffectExecutor();
    private final PeriodicDiskFlusher diskFlusher = new PeriodicDiskFlusher(true);
    private final ExecutorService asyncTasks = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("knx-async-", 0).factory());
    private final MinuteSampler minuteSampler;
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
    private final AtomicBoolean valloxTimerCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean vacationCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean finetuneControlCheckInFlight = new AtomicBoolean(false);
    private final AtomicBoolean safetyStopPending = new AtomicBoolean(false);
    private volatile BaosRestClient.@Nullable DeviceInfo demoDeviceInfo;

    public ApartmentController(AppConfig config, SseHub sseHub) {
        this(builder(config, sseHub));
    }

    private ApartmentController(Builder b) {
        this.config = b.config;
        this.sseHub = b.sseHub;
        boolean persist = !config.demoMode();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }

        this.busStateStore = new KnxBusStateStore(config.busStateFile(), persist, states);
        this.settingsStore = new SettingsStore(config.settingsFile(), persist);
        this.heatingStatsStore = new HeatingStatsStore(config.heatingStatsFile(), persist);
        this.heatingFinetuneStore = new HeatingFinetuneStore(
                config.heatingFinetuneStateFile(), config.heatingFinetuneHistoryFile(), persist);
        this.demoSimulator = new DemoSimulator(states, telegramLog, this::markStateDirty);
        this.roomTempLogService = new RoomTemperatureLogService(config.tempLogFile(), persist);

        ValloxClient resolvedVallox;
        SmartPlugClient smartPlugClient;
        Co2SensorClient co2Client;
        WeatherClient resolvedWeather;
        BaosRestClient liveBaosClient;
        if (config.demoMode()) {
            this.liveHttpClient = null;
            resolvedVallox = b.valloxClient != null
                    ? b.valloxClient
                    : new DemoValloxClient(config.valloxHost(), config.valloxPort());
            smartPlugClient = b.smartPlugClient != null
                    ? b.smartPlugClient
                    : new DemoSmartPlugClient(config.shellyPlugUrl());
            co2Client = b.co2SensorClient != null
                    ? b.co2SensorClient
                    : new DemoCo2SensorClient();
            resolvedWeather = b.weatherClient != null
                    ? b.weatherClient
                    : new DemoWeatherClient();
            liveBaosClient = null;
            this.timerService = TimerService.demo(discoveredWriteDp, this::broadcastStateImmediate);
        } else {
            HttpClient http = HttpClients.createBoundedClient(Duration.ofSeconds(5));
            this.liveHttpClient = http;
            resolvedVallox = b.valloxClient != null
                    ? b.valloxClient
                    : new ValloxWebSocketClient(config.valloxHost(), config.valloxPort());
            smartPlugClient = b.smartPlugClient != null
                    ? b.smartPlugClient
                    : new ShellyPlugClient(config.shellyPlugUrl(), http);
            co2Client = b.co2SensorClient != null
                    ? b.co2SensorClient
                    : new Scd30SensorClient(config.co2I2cBus(), config.co2PollSeconds());
            resolvedWeather = b.weatherClient != null
                    ? b.weatherClient
                    : new OpenMeteoClient(http);
            liveBaosClient = new BaosRestClient(config.baosBaseUrl(), config.secretFile(), http);
            this.timerService = TimerService.live(liveBaosClient, discoveredWriteDp, this::broadcastStateImmediate);
        }

        this.weatherClient = resolvedWeather;
        this.valloxClient = resolvedVallox;
        this.co2SensorService = new Co2SensorService(co2Client, co2EventLog, this::onCo2Reading, this::markStateDirty);
        this.valloxService = new ValloxService(valloxClient, smartPlugClient, states, discoveredRoomNames,
                valloxEventLog, settingsStore, this::onValloxStateChanged);
        this.co2AutoControlService = new Co2AutoControlService(
                settingsStore, valloxService, this::broadcastStateImmediate, b.clock);
        this.valloxService.configureAutomationHooks(
                co2AutoControlService::pauseForManualOverride, this::broadcastStateImmediate);
        this.valloxTempTimerService = new ValloxTempTimerService(
                LocalTimerStore.valloxTempTimers(config.valloxTempTimersFile(), persist),
                valloxService, this::broadcastStateImmediate);
        this.busHandler = new KnxBusHandler(
                states, telegramLog, busStateStore, roomTempLogService, valloxService, co2AutoControlService,
                this::currentCellBypass, this::currentValloxHeating, this::currentFanPct,
                sideEffects::submit, this::scheduleSafetyStopCheck,
                this::markStateDirty, this::broadcastStateImmediate);
        if (liveBaosClient != null) {
            this.baosPoller = new BaosPoller(
                    liveBaosClient, states, discoveredWriteDp, discoveredRoomNames,
                    timerService, roomTempLogService, valloxService, this::markStateDirty);
            this.knxTunnel = new KnxTunnelClient(
                    config.knxHost(),
                    config.knxPort(),
                    frame -> busHandler.handleFrame(frame, true),
                    status -> markStateDirty()
            );
        } else {
            this.baosPoller = null;
            this.knxTunnel = null;
        }
        this.writeRouter = new KnxWriteRouter(
                config, states, discoveredWriteDp, telegramLog, busStateStore,
                demoSimulator, valloxClient, valloxService, baosPoller, busHandler,
                knxTunnel, rec -> {},
                home -> co2AutoControlService.pauseForManualOverride(home ? "Home" : "Away"),
                this::broadcastStateImmediate);
        this.heatingFinetuneService = new HeatingFinetuneService(
                settingsStore, heatingFinetuneStore, weatherClient, states,
                () -> valloxService.client().isConnected() ? valloxService.latestData() : null,
                timerService::timers, writeRouter::setRoomMode, this::broadcastStateImmediate,
                b.clock, ZoneId.systemDefault());
        this.co2AutoControlService.setOnAutoBoostStarted(
                () -> heatingFinetuneService.excludeCurrentDayForReason("Auto CO2 Boost"));
        this.vacationModeService = new VacationModeService(
                settingsStore, states, writeRouter::setRoomMode, co2AutoControlService,
                heatingFinetuneService, this::broadcastStateImmediate, b.clock, ZoneId.systemDefault(),
                config.demoMode() ? 0L : VacationModeService.DEFAULT_ROOM_WRITE_STAGGER_MS);
        this.diskFlusher.register("busState", busStateStore);
        this.diskFlusher.register("heatingStats", heatingStatsStore);
        this.diskFlusher.register("heatingFinetune", heatingFinetuneStore);
        this.diskFlusher.register("roomTempLog", roomTempLogService);

        Supplier<SystemMetricsReader.SystemMetrics> metricsReader = b.metricsReader != null
                ? b.metricsReader
                : (config.demoMode()
                        ? SystemMetricsReader.demo(b.clock)::read
                        : SystemMetricsReader.linux()::read);
        Supplier<@Nullable String> serverEndpointReader = b.serverEndpointReader != null
                ? b.serverEndpointReader
                : () -> LocalAddressResolver.resolve(config.knxHost(), config.knxPort());
        this.minuteSampler = new MinuteSampler(
                states, heatingStatsStore, roomTempLogService, diskFlusher, sseHub, b.clock,
                metricsReader, serverEndpointReader,
                this::currentCellBypass, this::currentValloxHeating, this::currentValloxHeaterWatts,
                this::currentFanPct, heatingFinetuneService, this::markStateDirty);
        this.snapshotBuilder = new SnapshotBuilder(new SnapshotBuilder.Sources(
                config, states, discoveredWriteDp, discoveredRoomNames,
                baosPoller, () -> this.demoDeviceInfo, knxTunnel, valloxService, co2SensorService, co2AutoControlService,
                valloxService::isFireplaceAutoEnabled, vacationModeService, heatingFinetuneService, timerService,
                valloxTempTimerService, roomTempLogService,
                heatingStatsStore, telegramLog, co2EventLog, AppLog.global(), sseHub::clientCount,
                b.uiHash, minuteSampler::cachedServerEndpoint, minuteSampler::cachedSystemMetrics));
        this.broadcaster = new StateBroadcaster(sseHub, snapshotBuilder, roomTempLogService, sideEffects);
        this.sseHub.setOnClientsChanged(broadcaster::onSseClientsChanged);
    }

    public ValloxService valloxService() { return valloxService; }
    public Co2SensorService co2SensorService() { return co2SensorService; }
    public Co2AutoControlService co2AutoControlService() { return co2AutoControlService; }
    public TimerService timerService() { return timerService; }
    public ValloxTempTimerService valloxTempTimerService() { return valloxTempTimerService; }
    public KnxWriteRouter writeRouter() { return writeRouter; }
    public VacationModeService vacationModeService() { return vacationModeService; }
    public HeatingFinetuneService heatingFinetuneService() { return heatingFinetuneService; }

    public void start() {
        minuteSampler.refreshSystemMetricsNow();
        if (config.demoMode()) {
            startDemoMode();
            return;
        }
        startLiveMode();
    }

    public void loadPersistedState() {
        busStateStore.loadInto();
        heatingStatsStore.loadFromDisk();
        roomTempLogService.loadFromDisk();
        valloxTempTimerService.loadFromStore();
        co2AutoControlService.loadFromStore();
        heatingFinetuneService.loadFromStore();
        vacationModeService.loadFromStore();
        valloxService.loadFireplaceAutoSetting();
    }

    public void refreshAll() {
        minuteSampler.refreshSystemMetricsNow();
        if (config.demoMode()) {
            demoSimulator.tick();
            valloxService.pollQuietly();
            co2SensorService.pollQuietly();
            broadcastStateImmediate();
            return;
        }
        BaosPoller poller = this.baosPoller;
        submitAsyncTask("manual refresh", refreshInFlight, () -> {
            if (poller != null) {
                poller.pollQuietly();
            }
            valloxService.pollQuietly();
            valloxService.pingSmartPlugQuietly();
            broadcastStateImmediate();
            if (co2SensorService.pollQuietly()) {
                broadcastStateImmediate();
            }
        });
    }

    public void onKnxFrame(CemiFrame frame) {
        busHandler.handleFrame(frame, false);
    }

    public Map<String, Object> snapshot() {
        return snapshotBuilder.build(true);
    }

    public Map<String, Object> sseInitialSnapshot() {
        return sseInitialSnapshot(null, 0L);
    }

    public Map<String, Object> sseInitialSnapshot(@Nullable String clientBootId, long sinceTempLogRev) {
        minuteSampler.refreshSystemMetricsIfStale();
        return snapshotBuilder.build(false, true, null, clientBootId, sinceTempLogRev);
    }

    public record JoiningSseSnapshot(
            Map<String, Object> snapshot,
            SnapshotBuilder.SectionPayloads sections,
            long tempLogRev
    ) {}

    public Map<String, Object> sseInitialSnapshotForJoiningClient() {
        return sseInitialSnapshotForJoiningClient(null, 0L);
    }

    public Map<String, Object> sseInitialSnapshotForJoiningClient(
            @Nullable String clientBootId, long sinceTempLogRev) {
        return prepareJoiningSseSnapshot(clientBootId, sinceTempLogRev).snapshot();
    }

    public JoiningSseSnapshot prepareJoiningSseSnapshot(
            @Nullable String clientBootId, long sinceTempLogRev) {
        minuteSampler.refreshSystemMetricsIfStale();
        Map<String, Object> snapshot = snapshotBuilder.build(
                false, true, sseHub.clientCount() + 1, clientBootId, sinceTempLogRev);
        SnapshotBuilder.SectionPayloads sections = SnapshotBuilder.extractSectionPayloads(snapshot);
        Object rawRev = snapshot.get("roomTempLogRev");
        long tempLogRev = rawRev instanceof Number n ? n.longValue() : roomTempLogService.revision();
        return new JoiningSseSnapshot(snapshot, sections, tempLogRev);
    }

    public void reconcileJoinedSseClient(SseHub.Client client, JoiningSseSnapshot joining) {
        broadcaster.reconcileJoinedClient(client, joining.sections(), joining.tempLogRev());
    }

    public Map<String, Object> logsSnapshot(long sinceTgSeq, long sinceVxSeq, long sinceAppSeq) {
        return snapshotBuilder.buildLogs(sinceTgSeq, sinceVxSeq, 0L, sinceAppSeq);
    }

    public Map<String, Object> logsSnapshot(long sinceTgSeq, long sinceVxSeq, long sinceCo2Seq, long sinceAppSeq) {
        return snapshotBuilder.buildLogs(sinceTgSeq, sinceVxSeq, sinceCo2Seq, sinceAppSeq);
    }

    void setDemoFireplaceHeatingDelayMs(long delayMs) {
        demoFireplaceHeater.setDelayMs(delayMs);
    }

    void sampleMinute(Instant now, boolean asyncFlush) {
        minuteSampler.sampleMinute(now, asyncFlush);
    }

    boolean flushPendingState() {
        return broadcaster.flushPendingState();
    }

    boolean runPeriodicBroadcastAndHeartbeat(long nowNs) {
        return broadcaster.runPeriodicBroadcastAndHeartbeat(nowNs);
    }

    @Override
    public void close() {
        if (valloxClient instanceof DemoValloxClient demoVallox) {
            demoFireplaceHeater.detach(demoVallox);
        } else {
            demoFireplaceHeater.cancel();
        }
        // 1. Stop periodic schedulers so no new polls, timer ticks, or broadcasts start.
        shutdownExecutor("timerScheduler", timerScheduler);
        shutdownExecutor("pollScheduler", pollScheduler);
        // 2. Stop inbound network/hardware producers before draining async tasks and side effects.
        runQuietly("valloxService", valloxService::close);
        runQuietly("co2SensorService", co2SensorService::close);
        if (knxTunnel != null) {
            runQuietly("knxTunnel", knxTunnel::close);
        }
        if (baosPoller != null) {
            runQuietly("baosPoller", baosPoller::close);
        }
        runQuietly("weatherClient", weatherClient::close);
        // 3. Join/interrupt background virtual tasks so no store mutations occur after flush.
        shutdownExecutor("asyncTasks", asyncTasks);
        runQuietly("heatingFinetuneService", heatingFinetuneService::close);
        // 4. Drain queued side effects, then close shared HTTP client.
        runQuietly("sideEffects", sideEffects::close);
        if (liveHttpClient != null) {
            runQuietly("liveHttpClient", () -> HttpClients.close(liveHttpClient));
        }
        // 5. Flush all remaining dirty stores synchronously (waiting for any in-flight flush).
        runQuietly("diskFlusher", diskFlusher::close);
    }

    private void startDemoMode() {
        LOG.info("Starting in DEMO mode (simulated KNX bus, BAOS 777 & Vallox 096 MV L)");
        this.demoDeviceInfo = demoSimulator.initState(timerService);
        roomTempLogService.initDemoHistory(Instant.now());
        demoSimulator.initDemoHeatingStats(heatingStatsStore);
        valloxTempTimerService.initDemoTimers();
        valloxService.pollQuietly();
        co2SensorService.pollQuietly();
        valloxService.pingSmartPlugQuietly();
        valloxService.startSmartPlugPingSchedule(
                ValloxService.SMART_PLUG_PING_INTERVAL_HOURS,
                ValloxService.SMART_PLUG_PING_INTERVAL_HOURS,
                TimeUnit.HOURS);
        roomTempLogService.recordFromStates(
                states, currentCellBypass(), currentValloxHeating(), currentFanPct(), Instant.now());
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
        loadPersistedState();
        broadcaster.syncTempLogRevision();

        if (knxTunnel != null) {
            knxTunnel.start();
        }
        if (baosPoller != null) {
            pollScheduler.scheduleWithFixedDelay(
                    baosPoller::pollQuietly, 0, config.pollIntervalSeconds(), TimeUnit.SECONDS);
        }
        pollScheduler.scheduleWithFixedDelay(valloxService::pollQuietly, 0, config.valloxPollSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(co2SensorService::pollQuietly, 0, config.co2PollSeconds(), TimeUnit.SECONDS);
        valloxService.startSmartPlugPingSchedule(0, ValloxService.SMART_PLUG_PING_INTERVAL_HOURS, TimeUnit.HOURS);
        scheduleLocalTimers();
    }

    private void scheduleLocalTimers() {
        timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(minuteSampler::sampleQuietly, 60, 60, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(broadcaster::runPeriodicBroadcastAndHeartbeatQuietly,
                STATE_BROADCAST_INTERVAL_SECONDS, STATE_BROADCAST_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void checkAppTimersQuietly() {
        if (co2AutoControlService.clearExpiredManualPause()) {
            broadcastStateImmediate();
        }
        ZonedDateTime now = ZonedDateTime.now();
        submitAsyncTask("Vallox target temp timer scheduler", valloxTimerCheckInFlight,
                () -> valloxTempTimerService.checkAndTriggerDueTimers(now));
        submitAsyncTask("Vacation Mode scheduler", vacationCheckInFlight,
                vacationModeService::checkAndRun);
        submitAsyncTask("Heating Finetune Control scheduler", finetuneControlCheckInFlight,
                heatingFinetuneService::checkAndRunControlActions);
    }

    private void submitAsyncTask(String name, AtomicBoolean inFlightFlag, Runnable task) {
        if (!inFlightFlag.compareAndSet(false, true)) {
            return;
        }
        try {
            asyncTasks.execute(() -> {
                try {
                    task.run();
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, name + " error: " + ex.getMessage());
                } finally {
                    inFlightFlag.set(false);
                }
            });
        } catch (RuntimeException ex) {
            inFlightFlag.set(false);
            if (!asyncTasks.isShutdown()) {
                LOG.log(Level.WARNING, "Could not start " + name + ": " + ex.getMessage());
            }
        }
    }

    private void onValloxStateChanged() {
        Boolean cellBypass = currentCellBypass();
        Boolean valloxHeating = currentValloxHeating();
        Integer fanPct = currentFanPct();
        if (cellBypass != null || valloxHeating != null || fanPct != null) {
            roomTempLogService.recordFromStates(
                    states, cellBypass, valloxHeating, fanPct, Instant.now());
        }
        markStateDirty();
    }

    private void onCo2Reading(Co2SensorClient.Co2Reading reading, Instant now) {
        if (reading == null) {
            return;
        }
        RoomTemperatureLogService.RecordResult res = roomTempLogService.recordCo2(now, reading.roundedPpm());
        if (res.changed()) {
            markStateDirty();
        }
        co2AutoControlService.onCo2Reading(reading);
    }

    private @Nullable Boolean currentCellBypass() {
        if (valloxService == null || !valloxService.client().isConnected()) {
            return null;
        }
        ValloxProtocol.ValloxData vd = valloxService.latestData();
        return vd != null ? vd.isBypass() : null;
    }

    private @Nullable Boolean currentValloxHeating() {
        return valloxService != null ? valloxService.valloxHeatingForLog() : null;
    }

    private int currentValloxHeaterWatts() {
        return valloxService != null ? valloxService.valloxHeaterWattsForLog() : 0;
    }

    private @Nullable Integer currentFanPct() {
        if (valloxService == null || !valloxService.client().isConnected()) {
            return null;
        }
        ValloxProtocol.ValloxData vd = valloxService.latestData();
        return vd != null ? vd.averageFanPct() : null;
    }

    private void scheduleSafetyStopCheck() {
        sideEffects.submitCoalesced(
                "cooling safety stop check", valloxService::enforceSafetyStopIfHeating, safetyStopPending);
    }

    private void markStateDirty() {
        broadcaster.markStateDirty();
    }

    private void broadcastStateImmediate() {
        broadcaster.broadcastStateImmediate();
    }

    private static void shutdownExecutor(String name, ExecutorService executor) {
        runQuietly(name, () -> {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    executor.awaitTermination(1, TimeUnit.SECONDS);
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
