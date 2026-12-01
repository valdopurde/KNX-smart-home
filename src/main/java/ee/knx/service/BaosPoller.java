package ee.knx.service;

import ee.knx.baos.BaosRestClient;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Serialized single-flight BAOS 777 REST discovery and background polling collaborator.
 */
final class BaosPoller implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(BaosPoller.class.getName());

    private final Map<String, GaValueState> states;
    private final Map<String, Integer> discoveredWriteDp;
    private final Map<String, String> discoveredRoomNames;
    private final TimerService timerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final CoolingService coolingService;
    private final Runnable onStateChanged;
    private final ReentrantLock pollLock = new ReentrantLock();

    private volatile BaosRestClient baosClient;
    private volatile BaosRestClient.DeviceInfo deviceInfo;
    private volatile String apartmentTitle = "KNX Apartment";
    private volatile boolean baosDiscovered = false;
    private volatile Boolean lastBaosConnected;
    private volatile String lastBaosError;

    BaosPoller(
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            TimerService timerService,
            RoomTemperatureLogService roomTempLogService,
            CoolingService coolingService,
            Runnable onStateChanged
    ) {
        this.states = states;
        this.discoveredWriteDp = discoveredWriteDp;
        this.discoveredRoomNames = discoveredRoomNames;
        this.timerService = timerService;
        this.roomTempLogService = roomTempLogService;
        this.coolingService = coolingService;
        this.onStateChanged = onStateChanged;
    }

    void attachClient(BaosRestClient client) {
        this.baosClient = client;
    }

    void setDemoDeviceInfo(BaosRestClient.DeviceInfo info) {
        this.deviceInfo = info;
    }

    BaosRestClient client() {
        return baosClient;
    }

    BaosRestClient.DeviceInfo deviceInfo() {
        return deviceInfo;
    }

    String apartmentTitle() {
        return apartmentTitle;
    }

    void pollQuietly() {
        try {
            poll();
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            LOG.log(Level.WARNING, "BAOS REST poll failed: " + err);
            boolean errorChanged = !Objects.equals(Boolean.FALSE, lastBaosConnected)
                    || !Objects.equals(err, lastBaosError);
            this.lastBaosConnected = Boolean.FALSE;
            this.lastBaosError = err;
            if (errorChanged) {
                onStateChanged.run();
            }
        }
    }

    void poll() throws IOException {
        BaosRestClient client = this.baosClient;
        if (client == null) {
            throw new IOException("BAOS REST client is not initialized");
        }
        pollLock.lock();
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
                onStateChanged.run();
            }
        } finally {
            pollLock.unlock();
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

    @Override
    public void close() {
        BaosRestClient client = this.baosClient;
        if (client != null) {
            client.close();
        }
    }
}
