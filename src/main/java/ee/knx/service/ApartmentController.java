package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.shelly.DemoSmartPlugClient;
import ee.knx.shelly.ShellyPlugClient;
import ee.knx.shelly.SmartPlugClient;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import ee.knx.vallox.ValloxWebSocketClient;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Orchestrates BAOS 777 REST API, passive KNXnet/IP Tunnelling, persisted bus-only state,
 * weekly timers, optional demo simulation, and live SSE broadcasts.
 */
public final class ApartmentController implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ApartmentController.class.getName());

    public static final double MIN_SETPOINT_C = 18.0;
    public static final double MAX_SETPOINT_C = 26.0;

    private final AppConfig config;
    private final SseHub sseHub;
    private final Map<String, GaValueState> states = new ConcurrentHashMap<>();
    private final Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
    private final Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
    private final TelegramLog telegramLog = new TelegramLog();
    private final ValloxEventLog valloxEventLog = new ValloxEventLog();
    private final StateStore stateStore;
    private final TimerService timerService;
    private final DemoSimulator demoSimulator;
    private final ValloxClient valloxClient;
    private final CoolingService coolingService;
    private final CoolingTimerService coolingTimerService;
    private final ValloxTempTimerService valloxTempTimerService;
    private final RoomTemperatureLogService roomTempLogService;

    private final ScheduledExecutorService pollScheduler = Executors.newScheduledThreadPool(2, new java.util.concurrent.ThreadFactory() {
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
            new ThreadPoolExecutor.DiscardOldestPolicy()
    );

    private final ReentrantLock baosPollLock = new ReentrantLock();
    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);

    private volatile BaosRestClient baosClient;
    private volatile KnxTunnelClient knxTunnel;
    private volatile BaosRestClient.DeviceInfo deviceInfo;
    private volatile String apartmentTitle = "KNX Apartment";
    private volatile boolean baosDiscovered = false;
    private volatile Boolean lastBaosConnected;
    private volatile String lastBaosError;

    public ApartmentController(AppConfig config, SseHub sseHub) {
        this(config, sseHub,
                config.demoMode()
                        ? new DemoValloxClient(config.valloxHost(), config.valloxPort())
                        : new ValloxWebSocketClient(config.valloxHost(), config.valloxPort()),
                config.demoMode()
                        ? new DemoSmartPlugClient(config.shellyPlugUrl())
                        : new ShellyPlugClient(config.shellyPlugUrl()));
    }

    public ApartmentController(AppConfig config, SseHub sseHub, ValloxClient valloxClient) {
        this(config, sseHub, valloxClient,
                config.demoMode()
                        ? new DemoSmartPlugClient(config.shellyPlugUrl())
                        : new ShellyPlugClient(config.shellyPlugUrl()));
    }

    public ApartmentController(AppConfig config, SseHub sseHub, ValloxClient valloxClient, SmartPlugClient smartPlugClient) {
        this.config = config;
        this.sseHub = sseHub;
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
        this.stateStore = new StateStore(config.stateFile(), !config.demoMode());
        this.timerService = new TimerService(config.demoMode(), discoveredWriteDp, this::broadcastState);
        this.demoSimulator = new DemoSimulator(states, telegramLog, sseHub, this::broadcastState);
        this.valloxClient = valloxClient;
        this.coolingService = new CoolingService(valloxClient, smartPlugClient, states, discoveredRoomNames,
                valloxEventLog, sseHub, this::broadcastState);
        this.coolingTimerService = new CoolingTimerService(stateStore, coolingService, this::broadcastState);
        this.valloxTempTimerService = new ValloxTempTimerService(stateStore, coolingService, this::broadcastState);
        this.roomTempLogService = new RoomTemperatureLogService(config.tempLogFile(), !config.demoMode());
    }

    public void start() {
        if (config.demoMode()) {
            LOG.info("Starting in DEMO mode (simulated KNX bus, BAOS 777 & Vallox 096 MV L)");
            this.deviceInfo = demoSimulator.initState(timerService);
            this.roomTempLogService.initDemoHistory(Instant.now());
            this.roomTempLogService.recordFromStates(states, Instant.now());
            this.coolingTimerService.initDemoTimers();
            this.valloxTempTimerService.initDemoTimers();
            this.coolingService.pollQuietly();
            pollScheduler.scheduleAtFixedRate(demoSimulator::tick, 10, 10, TimeUnit.SECONDS);
            timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
            timerScheduler.scheduleAtFixedRate(this::sampleRoomTempsQuietly, 60, 60, TimeUnit.SECONDS);
            if (valloxClient instanceof DemoValloxClient demoVallox) {
                pollScheduler.scheduleAtFixedRate(() -> {
                    if (demoVallox.tickMinute()) {
                        coolingService.pollQuietly();
                    }
                }, 60, 60, TimeUnit.SECONDS);
            }
            return;
        }

        // Restore last known bus-only states, local app timers & 7-day room temperature log from disk.
        stateStore.loadInto(states);
        roomTempLogService.loadFromDisk();
        coolingTimerService.loadFromStore();
        valloxTempTimerService.loadFromStore();

        this.baosClient = new BaosRestClient(config.baosBaseUrl(), config.secretFile());
        this.timerService.attachBaosClient(this.baosClient);
        this.knxTunnel = new KnxTunnelClient(
                config.knxHost(),
                config.knxPort(),
                this::onKnxFrameFromTunnel,
                this::onTunnelStatusChanged
        );
        this.knxTunnel.start();

        // Separate network pollers from local timer execution so slow HTTP/WS calls cannot starve HH:MM timers.
        pollScheduler.scheduleWithFixedDelay(this::pollBaosQuietly, 0, config.pollIntervalSeconds(), TimeUnit.SECONDS);
        pollScheduler.scheduleWithFixedDelay(coolingService::pollQuietly, 0, config.valloxPollSeconds(), TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(this::checkAppTimersQuietly, 15, 15, TimeUnit.SECONDS);
        timerScheduler.scheduleAtFixedRate(this::sampleRoomTempsQuietly, 60, 60, TimeUnit.SECONDS);
    }

    private void sampleRoomTempsQuietly() {
        try {
            if (roomTempLogService.recordFromStates(states, Instant.now())) {
                broadcastState();
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Room temperature log error: " + ex.getMessage());
        }
    }

    private void checkAppTimersQuietly() {
        ZonedDateTime now = ZonedDateTime.now();
        try {
            coolingTimerService.checkAndTriggerDueTimers(now);
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Cooling timer scheduler error: " + ex.getMessage());
        }
        try {
            valloxTempTimerService.checkAndTriggerDueTimers(now);
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Vallox target temp timer scheduler error: " + ex.getMessage());
        }
    }

    private void onTunnelStatusChanged(KnxTunnelClient.TunnelStatus status) {
        // Strictly passive on connect/reconnect: never send automatic GroupValueRead frames.
        broadcastState();
    }

    private void onKnxFrameFromTunnel(CemiFrame frame) {
        handleKnxFrame(frame, true);
    }

    void onKnxFrame(CemiFrame frame) {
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

        TelegramLog.TelegramRecord rec = telegramLog.record(
                frame.kindName(),
                frame.source().toString(),
                gaStr,
                frame.apciName(),
                decodedText,
                label
        );
        broadcastTelegram(rec);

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
                if (isRoomTempSensorGa(gaStr)) {
                    RoomTemperatureLogService.RecordResult res =
                            roomTempLogService.recordFromStates(states, Instant.now(), !asyncSideEffects);
                    tempLogged = res.changed();
                    if (asyncSideEffects && res.newBucket()) {
                        submitSideEffect("roomTempLog flush", roomTempLogService::flushIfDirty);
                    }
                }
                if (GroupAddressRegistry.GA_VENTILATION.equals(gaStr) && decoded instanceof Boolean ventHome) {
                    Runnable ventTask = () -> {
                        try {
                            coolingService.onVentilationProfileSelected(ventHome);
                        } catch (IOException ex) {
                            LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
                        }
                    };
                    if (asyncSideEffects) {
                        submitSideEffect("ventilation profile sync", ventTask);
                    } else {
                        ventTask.run();
                    }
                }
                if (valueChanged) {
                    if (asyncSideEffects) {
                        submitSideEffect("cooling safety stop check", coolingService::enforceSafetyStopIfHeating);
                    } else {
                        coolingService.enforceSafetyStopIfHeating();
                    }
                }
                if (valueChanged || tempLogged) {
                    broadcastState();
                }
            }
        }
    }

    private void submitSideEffect(String name, Runnable task) {
        if (sideEffectExecutor.isShutdown()) {
            return;
        }
        try {
            sideEffectExecutor.execute(() -> {
                try {
                    task.run();
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, "Async side effect (" + name + ") failed: " + ex.getMessage());
                }
            });
        } catch (RuntimeException ignored) {
            // Shutting down
        }
    }

    private void pollBaosQuietly() {
        try {
            pollBaos();
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            LOG.log(Level.WARNING, "BAOS REST poll failed: " + err);
            boolean errorChanged = !Objects.equals(Boolean.FALSE, lastBaosConnected)
                    || !Objects.equals(err, lastBaosError);
            this.lastBaosConnected = Boolean.FALSE;
            this.lastBaosError = err;
            if (errorChanged) {
                broadcastState();
            }
        }
    }

    private void pollBaos() throws IOException {
        BaosRestClient client = this.baosClient;
        if (client == null) {
            return;
        }
        baosPollLock.lock();
        try {
            boolean stateChanged = false;
            if (!baosDiscovered) {
                Map<Integer, BaosRestClient.BaosDatapoint> dps = client.discoverDatapoints();
                updateDiscoveredWriteDps(dps);
                try {
                    BaosRestClient.StructuredView view = client.discoverStructuredView();
                    if (view.apartmentName() != null && !view.apartmentName().isBlank()) {
                        this.apartmentTitle = view.apartmentName();
                    }
                    this.discoveredRoomNames.putAll(view.roomDisplayNames());
                } catch (IOException ex) {
                    LOG.log(Level.FINE, "Optional BAOS structured rooms fetch failed: " + ex.getMessage());
                }
                baosDiscovered = true;
                stateChanged = true;
            }
            Map<Integer, Object> values = client.readAllValues();
            for (Map.Entry<Integer, Object> entry : values.entrySet()) {
                GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(entry.getKey());
                if (spec == null || entry.getValue() == null) continue;
                Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), entry.getValue());
                if (normalized != null) {
                    GaValueState st = states.get(spec.ga());
                    if (st != null && (!normalized.equals(st.value()) || st.updatedAt() == null)) {
                        st.update(normalized, "1.1.2 (DP " + entry.getKey() + ")", "BAOS_REST");
                        stateChanged = true;
                    }
                }
            }
            try {
                BaosRestClient.DeviceInfo prevInfo = this.deviceInfo;
                BaosRestClient.DeviceInfo nextInfo = client.getDeviceInfo();
                this.deviceInfo = nextInfo;
                if (!Objects.equals(prevInfo, nextInfo)) {
                    stateChanged = true;
                }
                long timerVer = timerService.mutationVersion();
                if (timerService.setTimersIfUnchanged(client.getTimers(), timerVer)) {
                    stateChanged = true;
                }
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Optional BAOS device/timers fetch failed: " + ex.getMessage());
            }
            boolean connChanged = !Objects.equals(Boolean.TRUE, lastBaosConnected) || lastBaosError != null;
            this.lastBaosConnected = Boolean.TRUE;
            this.lastBaosError = null;
            boolean tempLogged = roomTempLogService.recordFromStates(states, Instant.now());
            if (stateChanged || connChanged || tempLogged) {
                coolingService.enforceSafetyStopIfHeating();
                broadcastState();
            }
        } finally {
            baosPollLock.unlock();
        }
    }

    private void updateDiscoveredWriteDps(Map<Integer, BaosRestClient.BaosDatapoint> dps) {
        Map<String, List<BaosRestClient.BaosDatapoint>> byGa = new LinkedHashMap<>();
        for (BaosRestClient.BaosDatapoint dp : dps.values()) {
            for (String ga : dp.addresses()) {
                byGa.computeIfAbsent(ga, k -> new ArrayList<>()).add(dp);
            }
        }
        for (Map.Entry<String, List<BaosRestClient.BaosDatapoint>> entry : byGa.entrySet()) {
            GroupAddressSpec spec = GroupAddressRegistry.byGa(entry.getKey());
            if (spec == null || !spec.writable()) continue;
            Integer chosen = null;
            for (BaosRestClient.BaosDatapoint dp : entry.getValue()) {
                if (dp.writableHint()) {
                    chosen = dp.id();
                    break;
                }
            }
            if (chosen == null && !entry.getValue().isEmpty()) {
                chosen = entry.getValue().stream().mapToInt(BaosRestClient.BaosDatapoint::id).min().orElse(-1);
            }
            if (chosen != null && chosen > 0) {
                discoveredWriteDp.put(entry.getKey(), chosen);
            }
        }
    }

    /**
     * Whether an explicit user-initiated GroupValueRead on the KNX bus is safe for this GA.
     * - All BAOS-exposed GAs (including 5/0/2) are read passively via BAOS REST HTTP GET only.
     * - Bathroom controller objects 5/1/5 and 5/1/1 are passive-only: a GroupValueRead can trigger
     *   a GroupValueResponse 0 on the bus that overwrites Bathroom (1.1.11) back to Away.
     */
    public static boolean isSafeForManualBusRead(GroupAddressSpec spec) {
        if (spec == null) return false;
        if (spec.isBaosExposed()) return false;
        if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) return false;
        if (GroupAddressRegistry.GA_VANNITUBA_HOME.equals(spec.ga())) return false;
        if (GroupAddressRegistry.GA_VANNITUBA_STATUS.equals(spec.ga())) return false;
        return true;
    }

    public static int baseSecondForGroupAddress(GroupAddress ga) {
        return TimerService.baseSecondForGroupAddress(ga);
    }

    public static int chooseTimerSecond(
            GroupAddress ga, int hour, int minute, Integer excludeTimerId, List<BaosRestClient.BaosTimer> existingTimers
    ) {
        return TimerService.chooseTimerSecond(ga, hour, minute, excludeTimerId, existingTimers);
    }

    void loadPersistedState() {
        stateStore.loadInto(states);
        roomTempLogService.loadFromDisk();
        coolingTimerService.loadFromStore();
        valloxTempTimerService.loadFromStore();
    }

    public RoomTemperatureLogService roomTempLogService() {
        return roomTempLogService;
    }

    public void refreshAll() {
        if (config.demoMode()) {
            demoSimulator.tick();
            coolingService.pollQuietly();
            return;
        }
        // Coalesce concurrent refresh requests to avoid piling up virtual threads on Raspberry Pi.
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }
        // Strictly passive refresh: HTTP GET from BAOS REST + Vallox READ_TABLES only; never send bulk GroupValueRead on KNX.
        Thread.ofVirtual().name("knx-refresh-all").start(() -> {
            try {
                pollBaosQuietly();
                coolingService.pollQuietly();
            } finally {
                refreshInFlight.set(false);
            }
        });
    }

    public void readSingleGroupAddress(String ga) throws IOException {
        GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown group address: " + ga);
        }
        if (config.demoMode()) {
            if (!spec.isBaosExposed() && !isSafeForManualBusRead(spec)) {
                throw new IllegalArgumentException(
                        "Bus read disabled for " + ga + " (passive-only to protect Bathroom controller)");
            }
            GaValueState st = states.get(ga);
            TelegramLog.TelegramRecord rec = telegramLog.record("IND", spec.room().controllerPa(), ga,
                    "GroupValueResponse", KnxValueCodec.formatValue(spec.dpt(), st.value()), spec.label());
            broadcastTelegram(rec);
            broadcastState();
            return;
        }
        if (spec.isBaosExposed()) {
            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            pollBaos();
            return;
        }
        if (!isSafeForManualBusRead(spec)) {
            throw new IllegalArgumentException(
                    "Bus read disabled for " + ga + " (passive-only to prevent Bathroom controller reset)");
        }
        if (knxTunnel != null && knxTunnel.isConnected()) {
            knxTunnel.sendGroupRead(spec.parsedGa());
            TelegramLog.TelegramRecord rec = telegramLog.record(
                    "TX", localSourceLabel(), ga, "GroupValueRead", "", spec.label());
            broadcastTelegram(rec);
            return;
        }
        throw new IOException("KNX tunnel is not connected");
    }

    public void setRoomSetpoint(RoomId room, double setpoint) throws IOException {
        if (Double.isNaN(setpoint) || setpoint < MIN_SETPOINT_C || setpoint > MAX_SETPOINT_C) {
            throw new IllegalArgumentException("Setpoint must be between 18.0 and 26.0 °C");
        }
        double rounded = Math.round(setpoint * 10.0) / 10.0;
        writeGroupAddress(GroupAddressRegistry.roomSetpointGa(room), rounded);
    }

    public void setRoomMode(RoomId room, boolean home) throws IOException {
        writeGroupAddress(GroupAddressRegistry.roomHomeGa(room), home);
    }

    public void setVentilation(boolean home) throws IOException {
        writeGroupAddress(GroupAddressRegistry.GA_VENTILATION, home);
    }

    public CoolingService.CoolingStatus startVentilationCooling() throws IOException {
        return coolingService.startCooling();
    }

    public CoolingService.FireplaceStatus startVentilationFireplace() throws IOException {
        return coolingService.startFireplace();
    }

    public CoolingService.FireplaceStatus enableFireplaceFromApi() throws IOException {
        return coolingService.startFireplaceFromApi();
    }

    public CoolingService.FireplaceStatus disableFireplaceFromApi() throws IOException {
        return coolingService.stopFireplaceFromApi();
    }

    public CoolingService coolingService() {
        return coolingService;
    }

    public CoolingTimerService coolingTimerService() {
        return coolingTimerService;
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

    public ee.knx.vallox.ValloxProtocol.ValloxData setValloxHomeAwayTargetTemp(double targetTempC) throws IOException {
        return coolingService.setHomeAwayTargetTemp(targetTempC, "Settings UI");
    }

    public ee.knx.vallox.ValloxProtocol.ValloxData updateValloxModeSettings(
            String mode,
            Integer fanSpeedPct,
            Integer extractFanPct,
            Integer supplyFanPct,
            Double targetTempC
    ) throws IOException {
        return coolingService.updateModeSettings(mode, fanSpeedPct, extractFanPct, supplyFanPct, targetTempC);
    }

    public ValloxTempTimerService valloxTempTimerService() {
        return valloxTempTimerService;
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
        writeGroupAddress(GroupAddressRegistry.GA_COMFORT_MODE, on);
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
        List<String> targets = new ArrayList<>();
        targets.add(GroupAddressRegistry.GA_VANNITUBA_HOME);
        targets.add(GroupAddressRegistry.GA_ELUTUBA_HOME);
        targets.add(GroupAddressRegistry.GA_MAGAMISTUBA_HOME);
        if (includeVentilation) {
            targets.add(GroupAddressRegistry.GA_VENTILATION);
        }
        if (includeComfort) {
            targets.add(GroupAddressRegistry.GA_COMFORT_MODE);
        }

        List<String> written = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            String ga = targets.get(i);
            try {
                writeGroupAddress(ga, home);
                written.add(ga);
                if (i + 1 < targets.size() && !config.demoMode()) {
                    Thread.sleep(100);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted during batch write", ie);
            } catch (Exception ex) {
                errors.add(ga + ": " + ex.getMessage());
            }
        }
        if (!errors.isEmpty()) {
            throw new IOException("Some writes failed: " + String.join("; ", errors));
        }
        return written;
    }

    public void writeGroupAddress(String ga, Object rawValue) throws IOException {
        GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown group address: " + ga);
        }
        if (!spec.writable()) {
            throw new IllegalArgumentException("Group address is read-only: " + ga);
        }
        Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), rawValue);
        if (normalized == null) {
            throw new IllegalArgumentException("Invalid value for " + ga + ": " + rawValue);
        }
        if (spec.dpt() == DptType.DPT_9_001) {
            double v = (Double) normalized;
            if (v < MIN_SETPOINT_C || v > MAX_SETPOINT_C) {
                throw new IllegalArgumentException("Temperature out of safe range (18.0..26.0 °C): " + v);
            }
        }

        if (config.demoMode()) {
            if (GroupAddressRegistry.GA_VENTILATION.equals(ga) && normalized instanceof Boolean ventHome) {
                if (valloxClient instanceof DemoValloxClient demoVallox) {
                    demoVallox.setBaseProfileHome(ventHome);
                }
                coolingService.onVentilationProfileSelected(ventHome);
            }
            demoSimulator.applyWrite(spec, normalized);
            coolingService.enforceSafetyStopIfHeating();
            broadcastState();
            return;
        }

        boolean writtenViaBaos = false;
        IOException baosErr = null;
        if (spec.isBaosExposed() && baosClient != null) {
            Integer dpId = discoveredWriteDp.getOrDefault(ga, spec.defaultWriteDp());
            if (dpId != null) {
                try {
                    baosClient.writeDatapoint(dpId, normalized);
                    writtenViaBaos = true;
                    states.get(ga).update(normalized, "UI -> BAOS DP " + dpId, "BAOS_REST");
                    TelegramLog.TelegramRecord rec = telegramLog.record("TX", "BAOS DP " + dpId, ga,
                            "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), normalized), spec.label());
                    broadcastTelegram(rec);
                } catch (IOException ex) {
                    baosErr = ex;
                    LOG.log(Level.WARNING, "BAOS REST write failed for " + ga + ", falling back to KNX tunnel: " + ex.getMessage());
                }
            }
        }

        if (!writtenViaBaos) {
            if (knxTunnel == null || !knxTunnel.isConnected()) {
                String msg = baosErr != null
                        ? "BAOS REST failed (" + baosErr.getMessage() + ") and KNX tunnel is disconnected"
                        : "KNXnet/IP tunnel is not connected";
                throw new IOException(msg);
            }
            GroupAddress parsed = spec.parsedGa();
            if (spec.dpt() == DptType.DPT_1) {
                knxTunnel.sendGroupWriteBit(parsed, (Boolean) normalized);
            } else {
                knxTunnel.sendGroupWriteDpt9(parsed, (Double) normalized);
            }
            states.get(ga).update(normalized, localSourceLabel(), "KNX_BUS");
            if (!spec.isBaosExposed()) {
                stateStore.saveAsync(states);
            }
            TelegramLog.TelegramRecord rec = telegramLog.record("TX", localSourceLabel(), ga,
                    "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), normalized), spec.label());
            broadcastTelegram(rec);
        }

        if (GroupAddressRegistry.GA_VENTILATION.equals(ga) && normalized instanceof Boolean ventHome) {
            coolingService.onVentilationProfileSelected(ventHome);
        }

        broadcastState();
    }

    public Map<String, Object> snapshot() {
        return buildSnapshot(true);
    }

    private Map<String, Object> buildSnapshot(boolean includeLogsAndGroupAddresses) {
        return SnapshotBuilder.build(
                config,
                states,
                discoveredWriteDp,
                discoveredRoomNames,
                apartmentTitle,
                baosClient,
                deviceInfo,
                knxTunnel,
                coolingService,
                timerService.timers(),
                coolingTimerService,
                valloxTempTimerService,
                roomTempLogService,
                telegramLog,
                AppLog.global(),
                includeLogsAndGroupAddresses
        );
    }

    private void broadcastState() {
        if (!sseHub.hasClients()) {
            return;
        }
        sseHub.broadcast("state", Json.stringify(buildSnapshot(false), 8192));
    }

    private void broadcastTelegram(TelegramLog.TelegramRecord rec) {
        if (!sseHub.hasClients()) {
            return;
        }
        sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
    }

    private String localSourceLabel() {
        if (knxTunnel != null && knxTunnel.status().tunnelAddress() != null) {
            return knxTunnel.status().tunnelAddress();
        }
        return "tunnel";
    }

    private static boolean isRoomTempSensorGa(String ga) {
        return GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP.equals(ga)
                || GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP.equals(ga)
                || GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP.equals(ga)
                || GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP.equals(ga);
    }

    @Override
    public void close() {
        runQuietly("timerScheduler", timerScheduler::shutdownNow);
        runQuietly("pollScheduler", pollScheduler::shutdownNow);
        runQuietly("sideEffectExecutor", () -> {
            sideEffectExecutor.shutdown();
            try {
                if (!sideEffectExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    sideEffectExecutor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                sideEffectExecutor.shutdownNow();
            }
        });
        runQuietly("coolingService", coolingService::close);
        KnxTunnelClient tunnel = this.knxTunnel;
        if (tunnel != null) {
            runQuietly("knxTunnel", tunnel::close);
        }
        BaosRestClient baos = this.baosClient;
        if (baos != null) {
            runQuietly("baosClient", baos::close);
        }
        runQuietly("roomTempLogService", roomTempLogService::close);
        runQuietly("stateStore", stateStore::close);
    }

    private static void runQuietly(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable ex) {
            LOG.log(Level.WARNING, "Error closing " + name + ": " + ex.getMessage(), ex);
        }
    }
}
