package ee.knx.service.knx;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.vallox.ValloxModels;
import ee.knx.service.vallox.ValloxService;
import org.jspecify.annotations.Nullable;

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
public final class BaosPoller implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(BaosPoller.class.getName());

    public static final String DEFAULT_APARTMENT_TITLE = "KNX Apartment";

    private sealed interface PollHealth permits PollHealth.Unknown, PollHealth.Connected, PollHealth.Failed {
        enum Unknown implements PollHealth { INSTANCE }

        enum Connected implements PollHealth { INSTANCE }

        record Failed(String error) implements PollHealth {}
    }

    private final BaosRestClient baosClient;
    private final Map<String, GaValueState> states;
    private final Map<String, Integer> discoveredWriteDp;
    private final Map<String, String> discoveredRoomNames;
    private final TimerService timerService;
    private final RoomTemperatureLogService roomTempLogService;
    private final ValloxService valloxService;
    private final Runnable onStateChanged;
    private final ReentrantLock pollLock = new ReentrantLock();

    private volatile BaosRestClient.@Nullable DeviceInfo deviceInfo;
    private volatile String apartmentTitle = DEFAULT_APARTMENT_TITLE;
    private volatile boolean baosDiscovered = false;
    private volatile boolean structuredViewDiscovered = false;
    // Guarded by pollLock
    private PollHealth pollHealth = PollHealth.Unknown.INSTANCE;

    public BaosPoller(
            BaosRestClient baosClient,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            Map<String, String> discoveredRoomNames,
            TimerService timerService,
            RoomTemperatureLogService roomTempLogService,
            ValloxService valloxService,
            Runnable onStateChanged
    ) {
        this.baosClient = baosClient;
        this.states = states;
        this.discoveredWriteDp = discoveredWriteDp;
        this.discoveredRoomNames = discoveredRoomNames;
        this.timerService = timerService;
        this.roomTempLogService = roomTempLogService;
        this.valloxService = valloxService;
        this.onStateChanged = onStateChanged;
    }

    public BaosRestClient client() {
        return baosClient;
    }

    public BaosRestClient.@Nullable DeviceInfo deviceInfo() {
        return deviceInfo;
    }

    public String apartmentTitle() {
        return apartmentTitle;
    }

    public void pollQuietly() {
        try {
            poll();
        } catch (Exception ex) {
            String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            LOG.log(Level.WARNING, "BAOS REST poll failed: " + err);
            boolean errorChanged;
            pollLock.lock();
            try {
                PollHealth next = new PollHealth.Failed(err);
                errorChanged = !pollHealth.equals(next);
                this.pollHealth = next;
            } finally {
                pollLock.unlock();
            }
            if (errorChanged) {
                onStateChanged.run();
            }
        }
    }

    public void poll() throws IOException {
        boolean stateChanged = false;
        boolean connChanged;
        boolean tempLogged;
        pollLock.lock();
        try {
            if (!baosDiscovered) {
                Map<Integer, BaosRestClient.BaosDatapoint> dps = baosClient.discoverDatapoints();
                updateDiscoveredWriteDps(dps);
                baosDiscovered = true;
                stateChanged = true;
            }
            if (!structuredViewDiscovered) {
                try {
                    BaosRestClient.StructuredView view = baosClient.discoverStructuredView();
                    if (view.apartmentName() != null && !view.apartmentName().isBlank()) {
                        this.apartmentTitle = view.apartmentName();
                    }
                    this.discoveredRoomNames.putAll(view.roomDisplayNames());
                    structuredViewDiscovered = true;
                    stateChanged = true;
                } catch (IOException ex) {
                    LOG.log(Level.FINE, "Optional BAOS structured rooms fetch failed: " + ex.getMessage());
                }
            }
            Map<String, GaValueState.Snapshot> prePollSnapshots = snapshotBaosStates();
            Instant pollStartedAt = Instant.now();
            Map<Integer, @Nullable Object> values = baosClient.readAllValues();
            stateChanged |= applyDatapointValuesLocked(values, prePollSnapshots, pollStartedAt);
            try {
                BaosRestClient.DeviceInfo prevInfo = this.deviceInfo;
                BaosRestClient.DeviceInfo nextInfo = baosClient.getDeviceInfo();
                this.deviceInfo = nextInfo;
                if (!Objects.equals(prevInfo, nextInfo)) {
                    stateChanged = true;
                }
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Optional BAOS device info fetch failed: " + ex.getMessage());
            }
            try {
                long timerVer = timerService.mutationVersion();
                if (timerService.setTimersIfUnchanged(baosClient.getTimers(), timerVer)) {
                    stateChanged = true;
                }
            } catch (IOException ex) {
                LOG.log(Level.FINE, "Optional BAOS timers fetch failed: " + ex.getMessage());
            }
            connChanged = pollHealth != PollHealth.Connected.INSTANCE;
            this.pollHealth = PollHealth.Connected.INSTANCE;
            ValloxModels.ValloxLogTelemetry telemetry = valloxService.currentLogTelemetry();
            RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                    states,
                    telemetry != null ? telemetry.cellBypass() : null,
                    telemetry != null ? telemetry.heating().toLogBoolean() : null,
                    telemetry != null ? telemetry.fanPct() : null,
                    Instant.now());
            tempLogged = res.changed();
        } finally {
            pollLock.unlock();
        }
        boolean stoppedCooling = valloxService.enforceSafetyStopIfHeating();
        if (!stoppedCooling && (stateChanged || connChanged || tempLogged)) {
            onStateChanged.run();
        }
    }

    private Map<String, GaValueState.Snapshot> snapshotBaosStates() {
        Map<String, GaValueState.Snapshot> snapshots = new LinkedHashMap<>();
        for (GroupAddressSpec spec : GroupAddressRegistry.all()) {
            if (!spec.isBaosExposed()) {
                continue;
            }
            GaValueState st = states.get(spec.ga());
            if (st != null) {
                snapshots.put(spec.ga(), st.snapshot());
            }
        }
        return snapshots;
    }

    private boolean applyDatapointValuesLocked(
            Map<Integer, @Nullable Object> values,
            Map<String, GaValueState.Snapshot> prePollSnapshots,
            Instant pollStartedAt
    ) {
        if (values == null || values.isEmpty()) {
            return false;
        }
        // Pick one canonical DP per GA (preferring status/last DP in spec.baosDps) so paired DPs cannot oscillate.
        Map<String, Integer> chosenDpByGa = new LinkedHashMap<>();
        for (Integer dpId : values.keySet()) {
            GroupAddressSpec spec = GroupAddressRegistry.byBaosDp(dpId);
            if (spec == null || values.get(dpId) == null) continue;
            String ga = spec.ga();
            Integer existingDp = chosenDpByGa.get(ga);
            if (existingDp == null) {
                chosenDpByGa.put(ga, dpId);
            } else {
                List<Integer> dps = spec.baosDps();
                int existingIdx = dps.indexOf(existingDp);
                int candidateIdx = dps.indexOf(dpId);
                if (candidateIdx > existingIdx) {
                    chosenDpByGa.put(ga, dpId);
                }
            }
        }
        boolean changed = false;
        for (Map.Entry<String, Integer> entry : chosenDpByGa.entrySet()) {
            String ga = entry.getKey();
            int dpId = entry.getValue();
            GroupAddressSpec spec = GroupAddressRegistry.byGa(ga);
            Object rawVal = values.get(dpId);
            if (spec == null || rawVal == null) continue;
            Object normalized = KnxValueCodec.normalizeValue(spec.dpt(), rawVal);
            if (normalized != null) {
                GaValueState st = states.get(ga);
                GaValueState.Snapshot expected = prePollSnapshots.get(ga);
                boolean unchanged = expected instanceof GaValueState.Snapshot.Reading r
                        && normalized.equals(r.value());
                if (st != null && expected != null
                        && !unchanged
                        && st.compareAndUpdate(expected, normalized, pollStartedAt,
                                "1.1.2 (DP " + dpId + ")", "BAOS_REST")) {
                    changed = true;
                }
            }
        }
        return changed;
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
        baosClient.close();
    }
}
