package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.knx.CemiFrame;
import ee.knx.knx.DptCodec;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.web.SseHub;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Coordinates BAOS 777 REST API, KNXnet/IP Tunnelling, cached apartment state,
 * optional demo simulation, and real-time SSE notifications.
 */
public final class ApartmentController implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(ApartmentController.class.getName());
    private static final int MAX_TELEGRAMS = 100;
    static final List<String> STARTUP_ROOM_MODE_GAS = List.of(
            GroupAddressRegistry.GA_VANNITUBA_HOME,
            GroupAddressRegistry.GA_ELUTUBA_HOME,
            GroupAddressRegistry.GA_MAGAMISTUBA_HOME
    );
    private static final List<String> ORDERED_DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    private static final Set<String> VALID_DAYS = Set.copyOf(ORDERED_DAYS);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    public static final class GaValueState {
        volatile Object value;
        volatile Instant updatedAt;
        volatile String lastSource;
        volatile String channel;

        GaValueState() {}

        void update(Object value, String lastSource, String channel) {
            this.value = value;
            this.updatedAt = Instant.now();
            this.lastSource = lastSource;
            this.channel = channel;
        }
    }

    public record TelegramRecord(
            String time,
            long epochMs,
            String kind,
            String source,
            String destination,
            String apci,
            String decoded,
            String label
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("time", time);
            m.put("epochMs", epochMs);
            m.put("kind", kind);
            m.put("source", source);
            m.put("destination", destination);
            m.put("apci", apci);
            m.put("decoded", decoded);
            m.put("label", label);
            return m;
        }
    }

    private final AppConfig config;
    private final SseHub sseHub;
    private final Map<String, GaValueState> states = new ConcurrentHashMap<>();
    private final Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
    private final Deque<TelegramRecord> telegrams = new ArrayDeque<>(MAX_TELEGRAMS);
    private final Object telegramLock = new Object();
    private final Object stateFileLock = new Object();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "knx-scheduler");
        t.setDaemon(true);
        return t;
    });

    private BaosRestClient baosClient;
    private KnxTunnelClient knxTunnel;
    private volatile BaosRestClient.DeviceInfo deviceInfo;
    private volatile List<BaosRestClient.BaosTimer> timers = List.of();
    private final Object timerLock = new Object();
    private volatile String apartmentTitle = "KNX Apartment";
    private final Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
    private volatile boolean baosDiscovered = false;
    private final AtomicBoolean initialRoomModeReadDone = new AtomicBoolean(false);

    public ApartmentController(AppConfig config, SseHub sseHub) {
        this.config = config;
        this.sseHub = sseHub;
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            states.put(spec.ga(), new GaValueState());
        }
    }

    public void start() {
        if (config.demoMode()) {
            LOG.info("Starting in DEMO mode (simulated KNX bus & BAOS 777 gateway)");
            initDemoState();
            scheduler.scheduleAtFixedRate(this::demoTick, 10, 10, TimeUnit.SECONDS);
            return;
        }

        // Restore last known bus-only states (e.g. per-room Away/Home) from local cache so
        // startup never needs to transmit GroupValueRead telegrams onto the KNX bus.
        loadPersistedState();

        this.baosClient = new BaosRestClient(config.baosBaseUrl(), config.secretFile());
        this.knxTunnel = new KnxTunnelClient(
                config.knxHost(),
                config.knxPort(),
                this::onKnxFrame,
                this::onTunnelStatusChanged
        );
        this.knxTunnel.start();

        // Initial BAOS poll immediately on background thread, then periodic refresh (HTTP GET only)
        scheduler.scheduleWithFixedDelay(this::pollBaosQuietly, 0, config.pollIntervalSeconds(), TimeUnit.SECONDS);
    }

    private void onTunnelStatusChanged(KnxTunnelClient.TunnelStatus status) {
        broadcastState();
        // Perform a single one-time GroupValueRead of the 3 per-room Away/Home GAs on startup
        // to refresh knx-state.json; never repeated on reconnects and never reads 5/0/2 or BAOS GAs.
        if (status.connected() && initialRoomModeReadDone.compareAndSet(false, true)) {
            Thread.ofVirtual().name("knx-startup-room-modes").start(this::readRoomModesOnceOnStartup);
        }
    }

    private void readRoomModesOnceOnStartup() {
        KnxTunnelClient tunnel = this.knxTunnel;
        if (tunnel == null || !tunnel.isConnected()) {
            return;
        }
        try {
            Thread.sleep(2000);
            for (int i = 0; i < STARTUP_ROOM_MODE_GAS.size(); i++) {
                if (!tunnel.isConnected()) {
                    return;
                }
                String ga = STARTUP_ROOM_MODE_GAS.get(i);
                GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
                if (spec == null) continue;
                try {
                    tunnel.sendGroupRead(spec.parsedGa());
                    TelegramRecord rec = recordTelegram("TX", localSourceLabel(), ga, "GroupValueRead", "", spec.label());
                    sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
                } catch (IOException ex) {
                    LOG.log(Level.WARNING, "Startup room mode read failed for " + ga + ": " + ex.getMessage());
                }
                if (i + 1 < STARTUP_ROOM_MODE_GAS.size()) {
                    Thread.sleep(3000);
                }
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private void onKnxFrame(CemiFrame frame) {
        String gaStr = frame.destination().toString();
        GroupAddressSpec spec = GroupAddressRegistry.byGa(gaStr);
        String label = spec != null ? spec.label() : "";

        Object decoded = null;
        String decodedText = "";
        if (frame.apci() != CemiFrame.APCI_GROUP_READ) {
            if (spec != null) {
                decoded = decodeForSpec(spec, frame);
                decodedText = formatValue(spec.dpt(), decoded);
            } else {
                decodedText = formatUnknownPayload(frame);
            }
        }

        TelegramRecord rec = recordTelegram(
                frame.kindName(),
                frame.source().toString(),
                gaStr,
                frame.apciName(),
                decodedText,
                label
        );
        sseHub.broadcast("telegram", Json.stringify(rec.toMap()));

        boolean usable = (frame.isIndication() || (frame.isConfirmation() && !frame.confirmError()))
                && (frame.apci() == CemiFrame.APCI_GROUP_WRITE || frame.apci() == CemiFrame.APCI_GROUP_RESPONSE);

        if (usable && spec != null && decoded != null) {
            GaValueState st = states.get(gaStr);
            if (st != null) {
                boolean valueChanged = !decoded.equals(st.value);
                boolean wasCached = "CACHE".equals(st.channel);
                st.update(decoded, frame.source().toString(), "KNX_BUS");
                if ((valueChanged || wasCached) && !spec.isBaosExposed()) {
                    savePersistedStateAsync();
                }
                broadcastState();
            }
        }
    }

    private Object decodeForSpec(GroupAddressSpec spec, CemiFrame frame) {
        if (spec.dpt() == DptType.DPT_1) {
            if (frame.payload().length == 0) {
                return DptCodec.decodeDpt1(frame.apciSmall());
            }
            return (frame.payload()[0] & 0x01) != 0;
        }
        if (spec.dpt() == DptType.DPT_9_001 && frame.payload().length >= 2) {
            return DptCodec.decodeDpt9(frame.payload());
        }
        return null;
    }

    private String formatUnknownPayload(CemiFrame frame) {
        byte[] p = frame.payload();
        if (p.length == 0) {
            return String.valueOf(frame.apciSmall());
        }
        if (p.length == 2) {
            return String.format("%.2f (2B)", DptCodec.decodeDpt9(p));
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format("%02x", p[i] & 0xFF));
        }
        return sb.toString();
    }

    private void pollBaosQuietly() {
        if (baosClient == null) return;
        try {
            if (!baosDiscovered) {
                Map<Integer, BaosRestClient.BaosDatapoint> dps = baosClient.discoverDatapoints();
                updateDiscoveredWriteDps(dps);
                try {
                    BaosRestClient.StructuredView view = baosClient.discoverStructuredView();
                    if (view.apartmentName() != null && !view.apartmentName().isBlank()) {
                        this.apartmentTitle = view.apartmentName();
                    }
                    this.discoveredRoomNames.putAll(view.roomDisplayNames());
                } catch (IOException ex) {
                    LOG.log(Level.FINE, "Optional BAOS structured rooms fetch failed: " + ex.getMessage());
                }
                baosDiscovered = true;
            }
            Map<Integer, Object> values = baosClient.readAllValues();
            boolean changed = false;
            for (Map.Entry<Integer, Object> entry : values.entrySet()) {
                GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(entry.getKey());
                if (spec == null || entry.getValue() == null) continue;
                Object normalized = normalizeValue(spec.dpt(), entry.getValue());
                if (normalized != null) {
                    GaValueState st = states.get(spec.ga());
                    if (st != null && (!normalized.equals(st.value) || st.updatedAt == null)) {
                        st.update(normalized, "1.1.2 (DP " + entry.getKey() + ")", "BAOS_REST");
                        changed = true;
                    }
                }
            }
            try {
                this.deviceInfo = baosClient.getDeviceInfo();
                this.timers = baosClient.getTimers();
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Optional BAOS device/timers fetch failed: " + ex.getMessage());
            }
            if (changed || this.deviceInfo != null) {
                broadcastState();
            }
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "BAOS REST poll failed: " + ex.getMessage());
            broadcastState();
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
     * - Unknown Bathroom status object 5/1/1 remains passive-only.
     */
    public static boolean isSafeForManualBusRead(GroupAddressSpec spec) {
        if (spec == null) return false;
        if (spec.isBaosExposed()) return false;
        if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) return false;
        if (GroupAddressRegistry.GA_VANNITUBA_STATUS.equals(spec.ga())) return false;
        return true;
    }

    public void refreshAll() throws IOException {
        if (config.demoMode()) {
            demoTick();
            broadcastState();
            return;
        }
        // Strictly passive refresh: HTTP GET from BAOS REST only; never send bulk GroupValueRead on KNX.
        Thread.ofVirtual().name("knx-refresh-all").start(this::pollBaosQuietly);
    }

    public void readSingleGroupAddress(String ga) throws IOException {
        GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown group address: " + ga);
        }
        if (config.demoMode()) {
            if (!spec.isBaosExposed() && !isSafeForManualBusRead(spec)) {
                throw new IllegalArgumentException("Bus read disabled for " + ga + " (passive-only to protect Bathroom controller)");
            }
            GaValueState st = states.get(ga);
            TelegramRecord rec = recordTelegram("IND", spec.room().controllerPa(), ga,
                    "GroupValueResponse", formatValue(spec.dpt(), st.value), spec.label());
            sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
            broadcastState();
            return;
        }
        // BAOS-exposed GAs (including 5/0/2) ALWAYS refresh via passive BAOS REST HTTP GET, never KNX bus read.
        if (spec.isBaosExposed()) {
            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            pollBaosQuietly();
            return;
        }
        if (!isSafeForManualBusRead(spec)) {
            throw new IllegalArgumentException(
                    "Bus read disabled for " + ga + " (passive-only to prevent Bathroom controller reset)");
        }
        if (knxTunnel != null && knxTunnel.isConnected()) {
            knxTunnel.sendGroupRead(spec.parsedGa());
            TelegramRecord rec = recordTelegram("TX", localSourceLabel(), ga, "GroupValueRead", "", spec.label());
            sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
            return;
        }
        throw new IOException("KNX tunnel is not connected");
    }

    void loadPersistedState() {
        Path file = config.stateFile();
        if (config.demoMode() || file == null || !Files.exists(file)) {
            return;
        }
        synchronized (stateFileLock) {
            try {
                String content = Files.readString(file, StandardCharsets.UTF_8).trim();
                if (content.isEmpty()) return;
                Map<String, Object> root = Json.parseObject(content);
                Map<String, Object> entries = Json.asObject(root.get("busOnlyStates"));
                if (entries == null) return;
                int restored = 0;
                for (Map.Entry<String, Object> e : entries.entrySet()) {
                    GroupAddressSpec spec = GroupAddressRegistry.byGa(e.getKey());
                    if (spec == null || spec.isBaosExposed()) continue;
                    Map<String, Object> item = Json.asObject(e.getValue());
                    if (item == null) continue;
                    Object normalized = normalizeValue(spec.dpt(), item.get("value"));
                    if (normalized == null) continue;
                    GaValueState st = states.get(spec.ga());
                    if (st != null && st.value == null) {
                        st.value = normalized;
                        String ts = Json.asString(item.get("updatedAt"));
                        try {
                            st.updatedAt = ts != null ? Instant.parse(ts) : Instant.now();
                        } catch (Exception ignored) {
                            st.updatedAt = Instant.now();
                        }
                        String src = Json.asString(item.get("lastSource"));
                        st.lastSource = src != null ? src : "cache";
                        st.channel = "CACHE";
                        restored++;
                    }
                }
                if (restored > 0) {
                    LOG.info("Restored " + restored + " cached bus-only KNX state(s) from " + file);
                }
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not load persisted KNX state from " + file + ": " + ex.getMessage());
            }
        }
    }

    private void savePersistedStateAsync() {
        if (config.demoMode() || config.stateFile() == null) {
            return;
        }
        Thread.ofVirtual().name("knx-state-save").start(this::savePersistedState);
    }

    void savePersistedState() {
        Path file = config.stateFile();
        if (config.demoMode() || file == null) {
            return;
        }
        synchronized (stateFileLock) {
            try {
                Map<String, Object> entries = new LinkedHashMap<>();
                for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                    if (spec.isBaosExposed()) continue;
                    GaValueState st = states.get(spec.ga());
                    if (st == null || st.value == null) continue;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("value", st.value);
                    item.put("lastSource", st.lastSource);
                    item.put("updatedAt", st.updatedAt != null ? st.updatedAt.toString() : null);
                    entries.put(spec.ga(), item);
                }
                Map<String, Object> root = new LinkedHashMap<>();
                root.put("savedAt", Instant.now().toString());
                root.put("busOnlyStates", entries);

                Path parent = file.toAbsolutePath().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Path tmp = file.resolveSibling(file.getFileName().toString() + ".tmp");
                Files.writeString(tmp, Json.stringify(root), StandardCharsets.UTF_8);
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Could not persist KNX state to " + file + ": " + ex.getMessage());
            }
        }
    }

    public static final double MIN_SETPOINT_C = 18.0;
    public static final double MAX_SETPOINT_C = 26.0;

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

    public void setComfortMode(boolean on) throws IOException {
        writeGroupAddress(GroupAddressRegistry.GA_COMFORT_MODE, on);
    }

    private record ValidatedWeeklyTimer(
            String name,
            GroupAddressSpec spec,
            int effectiveDpId,
            Object normalizedValue,
            List<String> normalizedDays,
            int hour,
            int minute
    ) {}

    /**
     * Deterministic 5-second slot (0..55) derived from the KNX group address so timers targeting
     * different rooms/devices at the same HH:MM do not collide on the BAOS 777 or KNX TP bus.
     */
    public static int baseSecondForGroupAddress(GroupAddress ga) {
        int slot = Math.floorMod(ga.middle() * 3 + ga.sub() * 5 + ga.main(), 12);
        return slot * 5;
    }

    /**
     * Pick a staggered second (0..59) for a timer at hour:minute, starting from the group address's
     * deterministic 5-second slot and shifting by +5s if another timer already fires within 5s.
     */
    public static int chooseTimerSecond(
            GroupAddress ga,
            int hour,
            int minute,
            Integer excludeTimerId,
            List<BaosRestClient.BaosTimer> existingTimers
    ) {
        int base = baseSecondForGroupAddress(ga);
        List<Integer> occupied = new ArrayList<>();
        if (existingTimers != null) {
            for (BaosRestClient.BaosTimer t : existingTimers) {
                if (excludeTimerId != null && t.id() == excludeTimerId) continue;
                if (t.hour() != null && t.minute() != null && t.hour() == hour && t.minute() == minute) {
                    occupied.add(t.second() != null ? Math.floorMod(t.second(), 60) : 0);
                }
            }
        }
        if (occupied.isEmpty()) {
            return base;
        }
        for (int step = 0; step < 12; step++) {
            int candidate = (base + step * 5) % 60;
            if (isSeparated(candidate, occupied, 5)) {
                return candidate;
            }
        }
        // Fallback if 12+ timers exist in the exact same minute: maximize minimum distance.
        int bestSec = base;
        int bestDist = -1;
        for (int s = 0; s < 60; s++) {
            int minDist = 60;
            for (int u : occupied) {
                minDist = Math.min(minDist, Math.abs(s - u));
            }
            if (minDist > bestDist) {
                bestDist = minDist;
                bestSec = s;
            }
        }
        return bestSec;
    }

    private static boolean isSeparated(int candidate, List<Integer> occupied, int minGapSeconds) {
        for (int u : occupied) {
            if (Math.abs(candidate - u) < minGapSeconds) {
                return false;
            }
        }
        return true;
    }

    private ValidatedWeeklyTimer validateWeeklyTimer(
            String rawName,
            int dpId,
            Object rawValue,
            List<String> rawDays,
            int hour,
            int minute
    ) {
        String name = rawName == null ? "" : rawName.trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Timer name is required");
        }
        if (name.length() > 64) {
            throw new IllegalArgumentException("Timer name must be 64 characters or fewer");
        }
        if (hour < 0 || hour > 23) {
            throw new IllegalArgumentException("Hour must be between 0 and 23");
        }
        if (minute < 0 || minute > 59) {
            throw new IllegalArgumentException("Minute must be between 0 and 59");
        }
        List<String> normalizedDays = normalizeDays(rawDays);
        if (normalizedDays.isEmpty()) {
            throw new IllegalArgumentException("Select at least one day of the week");
        }

        GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dpId);
        if (spec == null || !spec.writable()) {
            throw new IllegalArgumentException("Datapoint DP " + dpId + " is not a writable BAOS timer target");
        }
        int effectiveDpId = discoveredWriteDp.getOrDefault(spec.ga(),
                spec.defaultWriteDp() != null ? spec.defaultWriteDp() : dpId);

        Object normalizedVal = normalizeValue(spec.dpt(), rawValue);
        if (normalizedVal == null) {
            throw new IllegalArgumentException("Invalid target value: " + rawValue);
        }
        if (spec.dpt() == DptType.DPT_9_001) {
            double v = (Double) normalizedVal;
            if (v < MIN_SETPOINT_C || v > MAX_SETPOINT_C) {
                throw new IllegalArgumentException("Target temperature must be between 18.0 and 26.0 °C");
            }
        }
        return new ValidatedWeeklyTimer(name, spec, effectiveDpId, normalizedVal, normalizedDays, hour, minute);
    }

    public int createWeeklyTimer(
            String rawName,
            int dpId,
            Object rawValue,
            List<String> rawDays,
            int hour,
            int minute
    ) throws IOException {
        ValidatedWeeklyTimer v = validateWeeklyTimer(rawName, dpId, rawValue, rawDays, hour, minute);

        synchronized (timerLock) {
            List<BaosRestClient.BaosTimer> currentTimers = (!config.demoMode() && baosClient != null)
                    ? safeFetchTimers()
                    : this.timers;
            int second = chooseTimerSecond(v.spec().parsedGa(), v.hour(), v.minute(), null, currentTimers);

            if (config.demoMode()) {
                int nextId = timers.stream().mapToInt(BaosRestClient.BaosTimer::id).max().orElse(-1) + 1;
                LocalDateTime now = LocalDateTime.now();
                Map<String, Object> payload = BaosRestClient.buildWeeklyTimerPayload(
                        v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                        v.hour(), v.minute(), second, now);
                @SuppressWarnings("unchecked")
                Map<String, Object> createdMap = new LinkedHashMap<>((Map<String, Object>) Json.asList(payload.get("timers")).get(0));
                createdMap.put("id", nextId);
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers);
                updated.add(BaosRestClient.parseTimer(createdMap));
                this.timers = List.copyOf(updated);
                broadcastState();
                return nextId;
            }

            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            Integer createdId = baosClient.createWeeklyTimer(
                    v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                    v.hour(), v.minute(), second);
            this.timers = baosClient.getTimers();
            broadcastState();
            return createdId != null ? createdId : -1;
        }
    }

    public void updateWeeklyTimer(
            int timerId,
            String rawName,
            int dpId,
            Object rawValue,
            List<String> rawDays,
            int hour,
            int minute
    ) throws IOException {
        ValidatedWeeklyTimer v = validateWeeklyTimer(rawName, dpId, rawValue, rawDays, hour, minute);

        synchronized (timerLock) {
            List<BaosRestClient.BaosTimer> currentTimers = (!config.demoMode() && baosClient != null)
                    ? safeFetchTimers()
                    : this.timers;
            int second = chooseTimerSecond(v.spec().parsedGa(), v.hour(), v.minute(), timerId, currentTimers);

            if (config.demoMode()) {
                boolean found = false;
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                        Map<String, Object> payload = BaosRestClient.buildUpdateWeeklyTimerPayload(
                                timerId,
                                t.enabled(),
                                v.name(),
                                v.effectiveDpId(),
                                v.normalizedValue(),
                                v.normalizedDays(),
                                v.hour(),
                                v.minute(),
                                second,
                                t.startDate()
                        );
                        @SuppressWarnings("unchecked")
                        Map<String, Object> updatedMap = (Map<String, Object>) Json.asList(payload.get("timers")).get(0);
                        updated.add(BaosRestClient.parseTimer(updatedMap));
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                broadcastState();
                return;
            }

            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            baosClient.updateWeeklyTimer(
                    timerId, v.name(), v.effectiveDpId(), v.normalizedValue(), v.normalizedDays(),
                    v.hour(), v.minute(), second);
            this.timers = baosClient.getTimers();
            broadcastState();
        }
    }

    private List<BaosRestClient.BaosTimer> safeFetchTimers() {
        try {
            List<BaosRestClient.BaosTimer> fresh = baosClient.getTimers();
            this.timers = fresh;
            return fresh;
        } catch (IOException ex) {
            return this.timers;
        }
    }

    public void setTimerEnabled(int timerId, boolean enabled) throws IOException {
        synchronized (timerLock) {
            if (config.demoMode()) {
                boolean found = false;
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                        updated.add(new BaosRestClient.BaosTimer(
                                t.id(), t.description(), enabled, t.triggerType(), t.schedule(),
                                t.daysOfWeek(), t.hour(), t.minute(), t.second(), t.startDate(),
                                t.targetDpId(), t.targetValue(), t.rawConfiguration()
                        ));
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                broadcastState();
                return;
            }

            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            baosClient.setTimerEnabled(timerId, enabled);
            this.timers = baosClient.getTimers();
            broadcastState();
        }
    }

    public void deleteTimer(int timerId) throws IOException {
        synchronized (timerLock) {
            if (config.demoMode()) {
                List<BaosRestClient.BaosTimer> updated = new ArrayList<>(timers.size());
                boolean found = false;
                for (BaosRestClient.BaosTimer t : timers) {
                    if (t.id() == timerId) {
                        found = true;
                    } else {
                        updated.add(t);
                    }
                }
                if (!found) {
                    throw new IllegalArgumentException("Timer not found: " + timerId);
                }
                this.timers = List.copyOf(updated);
                broadcastState();
                return;
            }

            if (baosClient == null) {
                throw new IOException("BAOS REST client is not initialized");
            }
            baosClient.deleteTimer(timerId);
            this.timers = baosClient.getTimers();
            broadcastState();
        }
    }

    private static List<String> normalizeDays(List<String> rawDays) {
        if (rawDays == null || rawDays.isEmpty()) {
            return List.of();
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String d : rawDays) {
            if (d == null) continue;
            String clean = d.trim().toLowerCase();
            if (!VALID_DAYS.contains(clean)) {
                throw new IllegalArgumentException("Invalid day of week: " + d);
            }
            selected.add(clean);
        }
        List<String> ordered = new ArrayList<>();
        for (String day : ORDERED_DAYS) {
            if (selected.contains(day)) {
                ordered.add(day);
            }
        }
        return List.copyOf(ordered);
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
        Object normalized = normalizeValue(spec.dpt(), rawValue);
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
            applyDemoWrite(spec, normalized);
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
                    TelegramRecord rec = recordTelegram("TX", "BAOS DP " + dpId, ga,
                            "GroupValueWrite", formatValue(spec.dpt(), normalized), spec.label());
                    sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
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
                savePersistedStateAsync();
            }
            TelegramRecord rec = recordTelegram("TX", localSourceLabel(), ga,
                    "GroupValueWrite", formatValue(spec.dpt(), normalized), spec.label());
            sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
        }

        broadcastState();
    }

    public Map<String, Object> snapshot() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mode", config.demoMode() ? "demo" : "live");
        root.put("timestamp", Instant.now().toString());
        root.put("connections", buildConnectionsSnapshot());
        root.put("apartment", buildApartmentSnapshot());
        root.put("rooms", List.of(
                buildRoomSnapshot(RoomId.VANNITUBA, true),
                buildRoomSnapshot(RoomId.ELUTUBA, false),
                buildRoomSnapshot(RoomId.MAGAMISTUBA, false)
        ));
        root.put("groupAddresses", buildGroupAddressList());
        root.put("timers", buildTimersList());
        root.put("timerTargets", buildTimerTargets());
        root.put("telegrams", getRecentTelegrams());
        return root;
    }

    private Map<String, Object> buildConnectionsSnapshot() {
        Map<String, Object> baos = new LinkedHashMap<>();
        if (config.demoMode()) {
            baos.put("connected", true);
            baos.put("host", config.baosBaseUrl() + " (simulated)");
            baos.put("error", null);
        } else {
            baos.put("connected", baosClient != null && baosClient.isConnected());
            baos.put("host", config.baosBaseUrl());
            baos.put("error", baosClient != null ? baosClient.lastError() : null);
        }
        BaosRestClient.DeviceInfo info = this.deviceInfo;
        if (info != null) {
            baos.put("deviceName", info.name());
            baos.put("buildVersion", info.buildVersion());
            baos.put("systemTime", info.systemTime());
            baos.put("timeMode", info.timeMode());
            baos.put("timezone", info.timezone());
            baos.put("busConnected", info.busConnected());
            baos.put("configuredDatapoints", info.configuredDatapoints());
            baos.put("maxDatapoints", info.maxDatapoints());
        }

        Map<String, Object> tunnel = new LinkedHashMap<>();
        if (config.demoMode()) {
            tunnel.put("connected", true);
            tunnel.put("host", config.knxHost());
            tunnel.put("port", config.knxPort());
            tunnel.put("channelId", 1);
            tunnel.put("tunnelAddress", "1.1.250");
            tunnel.put("error", null);
        } else if (knxTunnel != null) {
            KnxTunnelClient.TunnelStatus st = knxTunnel.status();
            tunnel.put("connected", st.connected());
            tunnel.put("host", st.host());
            tunnel.put("port", st.port());
            tunnel.put("channelId", st.channelId());
            tunnel.put("tunnelAddress", st.tunnelAddress());
            tunnel.put("error", st.lastError());
        } else {
            tunnel.put("connected", false);
            tunnel.put("host", config.knxHost());
            tunnel.put("port", config.knxPort());
        }

        Map<String, Object> connections = new LinkedHashMap<>();
        connections.put("baosRest", baos);
        connections.put("knxTunnel", tunnel);
        return connections;
    }

    private Map<String, Object> buildApartmentSnapshot() {
        Boolean vHome = boolVal(GroupAddressRegistry.GA_VANNITUBA_HOME);
        Boolean eHome = boolVal(GroupAddressRegistry.GA_ELUTUBA_HOME);
        Boolean mHome = boolVal(GroupAddressRegistry.GA_MAGAMISTUBA_HOME);
        Boolean ventHome = boolVal(GroupAddressRegistry.GA_VENTILATION);
        Boolean comfort = boolVal(GroupAddressRegistry.GA_COMFORT_MODE);
        Boolean statusFlag = boolVal(GroupAddressRegistry.GA_APARTMENT_STATUS);

        int homeCount = 0;
        int knownRooms = 0;
        for (Boolean b : new Boolean[] {vHome, eHome, mHome}) {
            if (b != null) {
                knownRooms++;
                if (b) homeCount++;
            }
        }
        boolean anyHeating = Boolean.TRUE.equals(boolVal(GroupAddressRegistry.GA_VANNITUBA_HEATING))
                || Boolean.TRUE.equals(boolVal(GroupAddressRegistry.GA_ELUTUBA_HEATING))
                || Boolean.TRUE.equals(boolVal(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", apartmentTitle);
        m.put("comfortMode", comfort);
        m.put("ventilationHome", ventHome);
        m.put("statusFlag", statusFlag);
        m.put("roomsHomeCount", homeCount);
        m.put("roomsKnownCount", knownRooms);
        m.put("allRoomsHome", knownRooms == 3 && homeCount == 3);
        m.put("allRoomsAway", knownRooms == 3 && homeCount == 0);
        m.put("anyHeating", anyHeating);
        return m;
    }

    private Map<String, Object> buildRoomSnapshot(RoomId room, boolean hasFloorSensor) {
        String airGa;
        String setpointGa;
        String homeGa;
        String heatingGa;
        switch (room) {
            case VANNITUBA -> {
                airGa = GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_VANNITUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_VANNITUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_VANNITUBA_HEATING;
            }
            case ELUTUBA -> {
                airGa = GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_ELUTUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_ELUTUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_ELUTUBA_HEATING;
            }
            case MAGAMISTUBA -> {
                airGa = GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP;
                setpointGa = GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT;
                homeGa = GroupAddressRegistry.GA_MAGAMISTUBA_HOME;
                heatingGa = GroupAddressRegistry.GA_MAGAMISTUBA_HEATING;
            }
            default -> throw new IllegalArgumentException("Not a room: " + room);
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", room.id());
        m.put("name", discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
        m.put("englishName", room.englishName());
        m.put("controllerPa", room.controllerPa());
        m.put("hasFloorSensor", hasFloorSensor);
        m.put("airTemp", doubleVal(airGa));
        m.put("setpoint", doubleVal(setpointGa));
        m.put("home", boolVal(homeGa));
        m.put("heating", boolVal(heatingGa));

        Map<String, Object> gas = new LinkedHashMap<>();
        gas.put("airTemp", airGa);
        gas.put("setpoint", setpointGa);
        gas.put("home", homeGa);
        gas.put("heating", heatingGa);

        if (hasFloorSensor) {
            m.put("floorTemp", doubleVal(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP));
            m.put("floorUpdatedAt", updatedIso(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP));
            m.put("setpointMirror", doubleVal(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR));
            m.put("controllerStatus", boolVal(GroupAddressRegistry.GA_VANNITUBA_STATUS));
            gas.put("floorTemp", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
            gas.put("setpointMirror", GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR);
            gas.put("status", GroupAddressRegistry.GA_VANNITUBA_STATUS);
        }
        m.put("gas", gas);
        m.put("updatedAt", latestUpdatedIso(airGa, setpointGa, homeGa, heatingGa));
        return m;
    }

    private List<Map<String, Object>> buildGroupAddressList() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            GaValueState st = states.get(spec.ga());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ga", spec.ga());
            m.put("key", spec.key());
            m.put("room", spec.room().id());
            m.put("roomName", spec.room().displayName());
            m.put("dpt", spec.dpt().code());
            m.put("unit", spec.dpt().unit());
            m.put("baosDps", spec.baosDps());
            m.put("writable", spec.writable());
            m.put("busReadSafe", isSafeForManualBusRead(spec));
            m.put("label", spec.label());
            m.put("notes", spec.notes());
            m.put("value", st.value);
            m.put("formattedValue", formatValue(spec.dpt(), st.value));
            m.put("lastSource", st.lastSource);
            m.put("channel", st.channel);
            m.put("updatedAt", st.updatedAt != null ? st.updatedAt.toString() : null);
            list.add(m);
        }
        return list;
    }

    private List<Map<String, Object>> buildTimersList() {
        List<Map<String, Object>> list = new ArrayList<>(timers.size());
        for (BaosRestClient.BaosTimer t : timers) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.id());
            m.put("description", t.description());
            m.put("enabled", t.enabled());
            m.put("triggerType", t.triggerType());
            m.put("schedule", t.schedule());
            m.put("daysOfWeek", t.daysOfWeek());
            m.put("hour", t.hour());
            m.put("minute", t.minute());
            m.put("second", t.second());
            m.put("timeFormatted", (t.hour() != null && t.minute() != null)
                    ? String.format("%02d:%02d", t.hour(), t.minute())
                    : "—");
            m.put("targetDpId", t.targetDpId());
            m.put("targetValue", t.targetValue());
            GroupAddressSpec spec = t.targetDpId() != null ? GroupAddressRegistry.byBaosDp(t.targetDpId()) : null;
            m.put("targetLabel", spec != null ? spec.label() : (t.targetDpId() != null ? "DP " + t.targetDpId() : "-"));
            m.put("targetGa", spec != null ? spec.ga() : null);
            m.put("roomId", spec != null ? spec.room().id() : null);
            m.put("roomName", spec != null ? discoveredRoomNames.getOrDefault(spec.room().id(), spec.room().displayName()) : null);
            m.put("dpt", spec != null ? spec.dpt().code() : null);
            m.put("formattedValue", formatTimerValue(spec, t.targetValue()));
            list.add(m);
        }
        list.sort(Comparator
                .comparing(ApartmentController::timerRoomTargetSortKey, String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(m -> timerTimeSortSeconds(m))
                .thenComparing(m -> Json.asString(m.get("description")) != null ? Json.asString(m.get("description")) : "",
                        String.CASE_INSENSITIVE_ORDER)
                .thenComparingInt(m -> Json.asInt(m.get("id")) != null ? Json.asInt(m.get("id")) : 0));
        return list;
    }

    private static String timerRoomTargetSortKey(Map<String, Object> m) {
        String room = Json.asString(m.get("roomName"));
        String target = Json.asString(m.get("targetLabel"));
        if (room != null && !room.isBlank()) {
            return room + " · " + (target != null ? target : "");
        }
        return target != null ? target : "";
    }

    private static int timerTimeSortSeconds(Map<String, Object> m) {
        Integer h = Json.asInt(m.get("hour"));
        Integer min = Json.asInt(m.get("minute"));
        Integer sec = Json.asInt(m.get("second"));
        if (h == null || min == null) {
            return Integer.MAX_VALUE;
        }
        return h * 3600 + min * 60 + (sec != null ? sec : 0);
    }

    private List<Map<String, Object>> buildTimerTargets() {
        List<Map<String, Object>> rooms = new ArrayList<>();
        for (RoomId room : List.of(RoomId.VANNITUBA, RoomId.ELUTUBA, RoomId.MAGAMISTUBA, RoomId.APARTMENT)) {
            List<Map<String, Object>> datapoints = new ArrayList<>();
            for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
                if (spec.room() != room || !spec.writable() || !spec.isBaosExposed()) {
                    continue;
                }
                int dpId = discoveredWriteDp.getOrDefault(spec.ga(),
                        spec.defaultWriteDp() != null ? spec.defaultWriteDp() : spec.baosDps().get(0));
                Map<String, Object> dp = new LinkedHashMap<>();
                dp.put("dpId", dpId);
                dp.put("ga", spec.ga());
                String label;
                if (spec.dpt() == DptType.DPT_9_001) {
                    label = "Temperature Setpoint";
                } else if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) {
                    label = "All Rooms (Away / Home)";
                } else if (GroupAddressRegistry.GA_VENTILATION.equals(spec.ga())) {
                    label = "Ventilatsioon (Away / Home)";
                } else {
                    label = spec.label();
                }
                dp.put("label", label);
                dp.put("dpt", spec.dpt().code());
                dp.put("unit", spec.dpt().unit());
                if (spec.dpt() == DptType.DPT_1) {
                    dp.put("trueLabel", "Home");
                    dp.put("falseLabel", "Away");
                }
                datapoints.add(dp);
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("roomId", room.id());
            entry.put("name", room == RoomId.APARTMENT
                    ? room.displayName()
                    : discoveredRoomNames.getOrDefault(room.id(), room.displayName()));
            entry.put("englishName", room.englishName());
            entry.put("datapoints", datapoints);
            rooms.add(entry);
        }
        return rooms;
    }

    private static String formatTimerValue(GroupAddressSpec spec, Object value) {
        if (value == null) return "—";
        if (spec != null && spec.dpt() == DptType.DPT_9_001 && value instanceof Number n) {
            return String.format("%.1f °C", n.doubleValue());
        }
        if (spec != null && spec.dpt() == DptType.DPT_1) {
            boolean b = Boolean.TRUE.equals(Json.asBoolean(value));
            return b ? "Home" : "Away";
        }
        return String.valueOf(value);
    }

    private List<Map<String, Object>> getRecentTelegrams() {
        synchronized (telegramLock) {
            List<Map<String, Object>> list = new ArrayList<>(telegrams.size());
            for (TelegramRecord r : telegrams) {
                list.add(r.toMap());
            }
            return list;
        }
    }

    private TelegramRecord recordTelegram(
            String kind,
            String source,
            String destination,
            String apci,
            String decoded,
            String label
    ) {
        Instant now = Instant.now();
        TelegramRecord rec = new TelegramRecord(
                TIME_FMT.format(now),
                now.toEpochMilli(),
                kind,
                source,
                destination,
                apci,
                decoded,
                label
        );
        synchronized (telegramLock) {
            telegrams.addFirst(rec);
            while (telegrams.size() > MAX_TELEGRAMS) {
                telegrams.removeLast();
            }
        }
        return rec;
    }

    private void broadcastState() {
        sseHub.broadcast("state", Json.stringify(snapshot()));
    }

    private Boolean boolVal(String ga) {
        Object v = states.get(ga).value;
        return (v instanceof Boolean b) ? b : null;
    }

    private Double doubleVal(String ga) {
        Object v = states.get(ga).value;
        return (v instanceof Number n) ? n.doubleValue() : null;
    }

    private String updatedIso(String ga) {
        Instant t = states.get(ga).updatedAt;
        return t != null ? t.toString() : null;
    }

    private String latestUpdatedIso(String... gas) {
        Instant latest = null;
        for (String ga : gas) {
            Instant t = states.get(ga).updatedAt;
            if (t != null && (latest == null || t.isAfter(latest))) {
                latest = t;
            }
        }
        return latest != null ? latest.toString() : null;
    }

    private String localSourceLabel() {
        if (knxTunnel != null && knxTunnel.status().tunnelAddress() != null) {
            return knxTunnel.status().tunnelAddress();
        }
        return "tunnel";
    }

    private static Object normalizeValue(DptType dpt, Object raw) {
        if (raw == null) return null;
        return switch (dpt) {
            case DPT_1 -> Json.asBoolean(raw);
            case DPT_9_001 -> {
                Double d = Json.asDouble(raw);
                yield d == null ? null : Math.round(d * 100.0) / 100.0;
            }
        };
    }

    private static String formatValue(DptType dpt, Object value) {
        if (value == null) return "—";
        return switch (dpt) {
            case DPT_1 -> Boolean.TRUE.equals(value) ? "1 (ON / Home)" : "0 (OFF / Away)";
            case DPT_9_001 -> String.format("%.1f °C", ((Number) value).doubleValue());
        };
    }

    // --- Demo simulation mode ---

    private void initDemoState() {
        setDemo(GroupAddressRegistry.GA_APARTMENT_STATUS, true, "1.1.1");
        setDemo(GroupAddressRegistry.GA_COMFORT_MODE, true, "1.1.2");
        setDemo(GroupAddressRegistry.GA_VENTILATION, true, "1.1.2");

        setDemo(GroupAddressRegistry.GA_VANNITUBA_HOME, true, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP, 23.1, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP, 25.3, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_SETPOINT, 24.0, "1.1.11");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR, 24.0, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_HEATING, true, "1.1.1");
        setDemo(GroupAddressRegistry.GA_VANNITUBA_STATUS, false, "1.1.11");

        setDemo(GroupAddressRegistry.GA_ELUTUBA_HOME, true, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP, 21.8, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_SETPOINT, 21.5, "1.1.12");
        setDemo(GroupAddressRegistry.GA_ELUTUBA_HEATING, false, "1.1.12");

        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_HOME, true, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP, 20.2, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT, 20.5, "1.1.13");
        setDemo(GroupAddressRegistry.GA_MAGAMISTUBA_HEATING, true, "1.1.13");

        this.deviceInfo = new BaosRestClient.DeviceInfo(
                "KNX IP BAOS 777 (Demo)",
                "demo-v34",
                Instant.now().toString(),
                "manual",
                "Europe/Tallinn",
                true,
                10,
                1200
        );
        this.timers = List.of(
                demoTimer(0, "Vannituba_Day", true, 5, 23.5, ORDERED_DAYS, 7, 0),
                demoTimer(1, "Vannituba_Night", true, 5, 22.0, ORDERED_DAYS, 23, 0),
                demoTimer(2, "Elutuba_Morning", true, 8, 21.0, ORDERED_DAYS, 7, 0),
                demoTimer(3, "Elutuba_Night", false, 8, 19.0, List.of("mon", "tue", "wed", "thu", "fri"), 22, 30)
        );
        recordTelegram("IND", "1.1.1", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                "GroupValueWrite", "25.3 °C", "Vannituba Floor Temp");
    }

    private static BaosRestClient.BaosTimer demoTimer(
            int id, String name, boolean enabled, int dpId, Object value,
            List<String> days, int hour, int minute
    ) {
        GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dpId);
        int second = spec != null ? baseSecondForGroupAddress(spec.parsedGa()) : 0;
        Map<String, Object> payload = BaosRestClient.buildWeeklyTimerPayload(
                name, dpId, value, days, hour, minute, second, LocalDateTime.now());
        @SuppressWarnings("unchecked")
        Map<String, Object> m = new LinkedHashMap<>((Map<String, Object>) Json.asList(payload.get("timers")).get(0));
        m.put("id", id);
        m.put("enabled", enabled);
        return BaosRestClient.parseTimer(m);
    }

    private void setDemo(String ga, Object val, String src) {
        states.get(ga).update(val, src, "SIM");
    }

    private void applyDemoWrite(GroupAddressSpec spec, Object val) {
        states.get(spec.ga()).update(val, "1.1.250", "SIM");
        TelegramRecord tx = recordTelegram("TX", "1.1.250", spec.ga(),
                "GroupValueWrite", formatValue(spec.dpt(), val), spec.label());
        sseHub.broadcast("telegram", Json.stringify(tx.toMap()));

        // Mirror Vannituba setpoint on 5/1/0 like real 1.1.1
        if (GroupAddressRegistry.GA_VANNITUBA_SETPOINT.equals(spec.ga())) {
            states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT_MIRROR).update(val, "1.1.1", "SIM");
        }
        recalcDemoHeating(RoomId.VANNITUBA, GroupAddressRegistry.GA_VANNITUBA_AIR_TEMP,
                GroupAddressRegistry.GA_VANNITUBA_SETPOINT, GroupAddressRegistry.GA_VANNITUBA_HOME,
                GroupAddressRegistry.GA_VANNITUBA_HEATING, "1.1.1");
        recalcDemoHeating(RoomId.ELUTUBA, GroupAddressRegistry.GA_ELUTUBA_AIR_TEMP,
                GroupAddressRegistry.GA_ELUTUBA_SETPOINT, GroupAddressRegistry.GA_ELUTUBA_HOME,
                GroupAddressRegistry.GA_ELUTUBA_HEATING, "1.1.12");
        recalcDemoHeating(RoomId.MAGAMISTUBA, GroupAddressRegistry.GA_MAGAMISTUBA_AIR_TEMP,
                GroupAddressRegistry.GA_MAGAMISTUBA_SETPOINT, GroupAddressRegistry.GA_MAGAMISTUBA_HOME,
                GroupAddressRegistry.GA_MAGAMISTUBA_HEATING, "1.1.13");
        broadcastState();
    }

    private void recalcDemoHeating(RoomId room, String airGa, String spGa, String homeGa, String heatGa, String src) {
        Double air = doubleVal(airGa);
        Double sp = doubleVal(spGa);
        Boolean home = boolVal(homeGa);
        if (air == null || sp == null || home == null) return;
        double effectiveSp = home ? sp : (sp - 2.0);
        boolean shouldHeat = air < effectiveSp;
        Boolean current = boolVal(heatGa);
        if (current == null || current != shouldHeat) {
            states.get(heatGa).update(shouldHeat, src, "SIM");
            GroupAddressSpec heatSpec = GroupAddressRegistry.byGa(heatGa);
            TelegramRecord rec = recordTelegram("IND", src, heatGa, "GroupValueWrite",
                    formatValue(DptType.DPT_1, shouldHeat), heatSpec.label());
            sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
        }
    }

    private void demoTick() {
        Double floor = doubleVal(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP);
        if (floor == null) floor = 25.3;
        boolean heating = Boolean.TRUE.equals(boolVal(GroupAddressRegistry.GA_VANNITUBA_HEATING));
        double delta = heating ? 0.1 : -0.1;
        double next = Math.round(Math.max(21.5, Math.min(27.5, floor + delta)) * 10.0) / 10.0;
        states.get(GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP).update(next, "1.1.1", "SIM");
        TelegramRecord rec = recordTelegram("IND", "1.1.1", GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP,
                "GroupValueWrite", formatValue(DptType.DPT_9_001, next), "Vannituba Floor Temp");
        sseHub.broadcast("telegram", Json.stringify(rec.toMap()));
        broadcastState();
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        if (knxTunnel != null) {
            knxTunnel.close();
        }
        if (baosClient != null) {
            baosClient.close();
        }
    }
}
