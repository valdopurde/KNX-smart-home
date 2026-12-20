package ee.knx.service.knx;

import ee.knx.baos.BaosRestClient;
import ee.knx.config.AppConfig;
import ee.knx.demo.DemoSimulator;
import ee.knx.knx.GaValueState;
import ee.knx.knx.GroupAddress;
import ee.knx.knx.KnxTunnelClient;
import ee.knx.knx.KnxValueCodec;
import ee.knx.logging.TelegramLog;
import ee.knx.model.DptType;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.model.RoomId;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.DemoValloxClient;
import ee.knx.vallox.ValloxClient;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Routes outbound KNX reads and writes across BAOS 777 REST (with KNXnet/IP tunnel fallback),
 * bus-only tunnelling, and demo simulation.
 */
public final class KnxWriteRouter {

    private static final Logger LOG = Logger.getLogger(KnxWriteRouter.class.getName());

    public static final double MIN_SETPOINT_C = 18.0;
    public static final double MAX_SETPOINT_C = 26.0;

    private final AppConfig config;
    private final Map<String, GaValueState> states;
    private final Map<String, Integer> discoveredWriteDp;
    private final TelegramLog telegramLog;
    private final KnxBusStateStore busStateStore;
    private final DemoSimulator demoSimulator;
    private final ValloxClient valloxClient;
    private final ValloxService valloxService;
    private final BaosPoller baosPoller;
    private final @Nullable KnxBusHandler busHandler;
    private final Supplier<@Nullable KnxTunnelClient> tunnelSupplier;
    private final Consumer<TelegramLog.TelegramRecord> onTelegram;
    private final @Nullable Consumer<Boolean> onManualVentilationSelected;
    private final Runnable onStateChanged;

    public KnxWriteRouter(
            AppConfig config,
            Map<String, GaValueState> states,
            Map<String, Integer> discoveredWriteDp,
            TelegramLog telegramLog,
            KnxBusStateStore busStateStore,
            DemoSimulator demoSimulator,
            ValloxClient valloxClient,
            ValloxService valloxService,
            BaosPoller baosPoller,
            @Nullable KnxBusHandler busHandler,
            Supplier<@Nullable KnxTunnelClient> tunnelSupplier,
            Consumer<TelegramLog.TelegramRecord> onTelegram,
            @Nullable Consumer<Boolean> onManualVentilationSelected,
            Runnable onStateChanged
    ) {
        this.config = config;
        this.states = states;
        this.discoveredWriteDp = discoveredWriteDp;
        this.telegramLog = telegramLog;
        this.busStateStore = busStateStore;
        this.demoSimulator = demoSimulator;
        this.valloxClient = valloxClient;
        this.valloxService = valloxService;
        this.baosPoller = baosPoller;
        this.busHandler = busHandler;
        this.tunnelSupplier = tunnelSupplier;
        this.onTelegram = onTelegram;
        this.onManualVentilationSelected = onManualVentilationSelected;
        this.onStateChanged = onStateChanged;
    }

    /**
     * Whether an explicit user-initiated GroupValueRead on the KNX bus is safe for this GA.
     * - All BAOS-exposed GAs (including 5/0/2) are read passively via BAOS REST HTTP GET only.
     * - Bathroom controller objects 5/1/5 and 5/1/1 are passive-only: a GroupValueRead can trigger
     *   a GroupValueResponse 0 on the bus that overwrites Bathroom (1.1.11) back to Away.
     */
    public static boolean isSafeForManualBusRead(@Nullable GroupAddressSpec spec) {
        if (spec == null) return false;
        if (spec.isBaosExposed()) return false;
        if (GroupAddressRegistry.GA_COMFORT_MODE.equals(spec.ga())) return false;
        if (GroupAddressRegistry.GA_VANNITUBA_HOME.equals(spec.ga())) return false;
        if (GroupAddressRegistry.GA_VANNITUBA_STATUS.equals(spec.ga())) return false;
        return true;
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
                    "GroupValueResponse", KnxValueCodec.formatValue(spec.dpt(), st != null ? st.value() : null), spec.label());
            onTelegram.accept(rec);
            onStateChanged.run();
            return;
        }
        if (spec.isBaosExposed()) {
            baosPoller.poll();
            return;
        }
        if (!isSafeForManualBusRead(spec)) {
            throw new IllegalArgumentException(
                    "Bus read disabled for " + ga + " (passive-only to prevent Bathroom controller reset)");
        }
        KnxTunnelClient tunnel = tunnelSupplier.get();
        if (tunnel != null && tunnel.isConnected()) {
            tunnel.sendGroupRead(spec.parsedGa());
            TelegramLog.TelegramRecord rec = telegramLog.record(
                    "TX", localSourceLabel(tunnel), ga, "GroupValueRead", "", spec.label());
            onTelegram.accept(rec);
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

    public void setComfortMode(boolean on) throws IOException {
        writeGroupAddress(GroupAddressRegistry.GA_COMFORT_MODE, on);
    }

    public List<String> setAllMode(boolean home, boolean includeVentilation, boolean includeComfort) throws IOException {
        List<String> targets = new ArrayList<>();
        for (GroupAddressRegistry.RoomDescriptor rd : GroupAddressRegistry.rooms()) {
            targets.add(rd.homeGa());
        }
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
                valloxService.onVentilationProfileSelected(ventHome, stopped -> {
                    if (onManualVentilationSelected != null) {
                        onManualVentilationSelected.accept(ventHome);
                    }
                    return true;
                });
            }
            demoSimulator.applyWrite(spec, normalized);
            valloxService.enforceSafetyStopIfHeating();
            onStateChanged.run();
            return;
        }

        boolean isVentilationWrite = GroupAddressRegistry.GA_VENTILATION.equals(ga)
                && normalized instanceof Boolean;
        long ventEchoToken = (isVentilationWrite && busHandler != null)
                ? busHandler.expectLocalVentilationEcho((Boolean) normalized)
                : 0L;
        boolean sentOnBus = false;
        try {
            boolean writtenViaBaos = false;
            IOException baosErr = null;
            BaosRestClient baosClient = baosPoller.client();
            if (spec.isBaosExposed() && baosClient != null) {
                Integer dpId = discoveredWriteDp.getOrDefault(ga, spec.defaultWriteDp());
                if (dpId != null) {
                    try {
                        baosClient.writeDatapoint(dpId, normalized);
                        writtenViaBaos = true;
                        sentOnBus = true;
                        GaValueState st = states.get(ga);
                        if (st != null) {
                            st.update(normalized, "UI -> BAOS DP " + dpId, "BAOS_REST");
                        }
                        TelegramLog.TelegramRecord rec = telegramLog.record("TX", "BAOS DP " + dpId, ga,
                                "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), normalized), spec.label());
                        onTelegram.accept(rec);
                    } catch (IOException ex) {
                        baosErr = ex;
                        LOG.log(Level.WARNING, "BAOS REST write failed for " + ga + ", falling back to KNX tunnel: " + ex.getMessage());
                    }
                }
            }

            if (!writtenViaBaos) {
                KnxTunnelClient tunnel = tunnelSupplier.get();
                if (tunnel == null || !tunnel.isConnected()) {
                    String msg = baosErr != null
                            ? "BAOS REST failed (" + baosErr.getMessage() + ") and KNX tunnel is disconnected"
                            : "KNXnet/IP tunnel is not connected";
                    throw new IOException(msg);
                }
                GroupAddress parsed = spec.parsedGa();
                if (spec.dpt() == DptType.DPT_1) {
                    tunnel.sendGroupWriteBit(parsed, (Boolean) normalized);
                } else {
                    tunnel.sendGroupWriteDpt9(parsed, (Double) normalized);
                }
                sentOnBus = true;
                String src = localSourceLabel(tunnel);
                GaValueState st = states.get(ga);
                if (st != null) {
                    st.update(normalized, src, "KNX_BUS");
                }
                if (!spec.isBaosExposed()) {
                    busStateStore.markDirty(states);
                }
                TelegramLog.TelegramRecord rec = telegramLog.record("TX", src, ga,
                        "GroupValueWrite", KnxValueCodec.formatValue(spec.dpt(), normalized), spec.label());
                onTelegram.accept(rec);
            }
        } finally {
            if (!sentOnBus && ventEchoToken > 0L && busHandler != null) {
                busHandler.clearLocalVentilationEcho(ventEchoToken);
            }
        }

        if (GroupAddressRegistry.GA_VENTILATION.equals(ga) && normalized instanceof Boolean ventHome) {
            boolean pausedInLock = false;
            try {
                valloxService.onVentilationProfileSelected(ventHome, stopped -> {
                    if (onManualVentilationSelected != null) {
                        onManualVentilationSelected.accept(ventHome);
                    }
                    return true;
                });
                pausedInLock = true;
            } catch (IOException ex) {
                LOG.log(Level.WARNING, "KNX 5/0/3 write succeeded, but Vallox profile sync failed: " + ex.getMessage());
            }
            if (!pausedInLock && onManualVentilationSelected != null) {
                onManualVentilationSelected.accept(ventHome);
            }
        }

        onStateChanged.run();
    }

    private static String localSourceLabel(@Nullable KnxTunnelClient tunnel) {
        String addr = tunnel != null ? tunnel.status().tunnelAddress() : null;
        return addr != null ? addr : "tunnel";
    }
}
