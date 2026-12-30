package ee.knx.service.knx;

import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.logging.TelegramLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.vallox.ValloxModels;
import ee.knx.service.vallox.ValloxService;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Processes incoming KNXnet/IP cEMI frames: logs telegrams, updates live GA caches,
 * persists bus-only states, logs room temperatures, syncs Vallox ventilation profile changes,
 * and triggers heating safety checks.
 */
public final class KnxBusHandler {

    private static final Logger LOG = Logger.getLogger(KnxBusHandler.class.getName());
    static final long LOCAL_VENT_ECHO_WINDOW_NS = TimeUnit.SECONDS.toNanos(3);
    private static final int MAX_PENDING_LOCAL_VENT_ECHOES = 8;

    private record PendingLocalVentEcho(long token, boolean ventHome, long expiresAtNs) {}

    private final Map<String, GaValueState> states;
    private final TelegramLog telegramLog;
    private final KnxBusStateStore busStateStore;
    private final RoomTemperatureLogService roomTempLogService;
    private final ValloxService valloxService;
    private final Co2AutoControlService co2AutoControlService;
    private final Supplier<ValloxModels.@Nullable ValloxLogTelemetry> valloxTelemetrySupplier;
    private final BiConsumer<String, Runnable> submitSideEffect;
    private final Runnable scheduleSafetyStopCheck;
    private final Runnable markStateDirty;
    private final Runnable broadcastStateImmediate;
    private final Deque<PendingLocalVentEcho> pendingLocalVentEchoes = new ArrayDeque<>();
    private long nextEchoToken = 1L;

    public KnxBusHandler(
            Map<String, GaValueState> states,
            TelegramLog telegramLog,
            KnxBusStateStore busStateStore,
            RoomTemperatureLogService roomTempLogService,
            ValloxService valloxService,
            Co2AutoControlService co2AutoControlService,
            Supplier<ValloxModels.@Nullable ValloxLogTelemetry> valloxTelemetrySupplier,
            BiConsumer<String, Runnable> submitSideEffect,
            Runnable scheduleSafetyStopCheck,
            Runnable markStateDirty,
            Runnable broadcastStateImmediate
    ) {
        this.states = states;
        this.telegramLog = telegramLog;
        this.busStateStore = busStateStore;
        this.roomTempLogService = roomTempLogService;
        this.valloxService = valloxService;
        this.co2AutoControlService = co2AutoControlService;
        this.valloxTelemetrySupplier = valloxTelemetrySupplier;
        this.submitSideEffect = submitSideEffect;
        this.scheduleSafetyStopCheck = scheduleSafetyStopCheck;
        this.markStateDirty = markStateDirty;
        this.broadcastStateImmediate = broadcastStateImmediate;
    }

    public void handleFrame(CemiFrame frame, boolean asyncSideEffects) {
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

        if (!usable || spec == null || decoded == null) {
            return;
        }
        GaValueState st = states.get(gaStr);
        if (st == null) {
            return;
        }

        boolean valueChanged = !decoded.equals(st.value());
        st.update(decoded, frame.source().toString(), "KNX_BUS");
        // Skip triggering bus state rewrites on ~10s floor-temp broadcasts to reduce SD wear;
        // floor temp is already persisted in the 10-minute RoomTemperatureLogService.
        if (valueChanged && !spec.isBaosExposed()
                && !GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP.equals(gaStr)) {
            busStateStore.markDirty();
        }

        boolean tempLogged = false;
        if (GroupAddressRegistry.isRoomTempSensorGa(gaStr)) {
            ValloxModels.ValloxLogTelemetry telemetry = valloxTelemetrySupplier.get();
            RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                    states,
                    telemetry != null ? telemetry.cellBypass() : null,
                    telemetry != null ? telemetry.heating().toLogBoolean() : null,
                    telemetry != null ? telemetry.fanPct() : null,
                    Instant.now());
            tempLogged = res.changed();
        }

        boolean ventStoppedOverride = handleVentilationFrame(
                frame, gaStr, decoded, valueChanged, asyncSideEffects);

        boolean heatingChanged = valueChanged && GroupAddressRegistry.isHeatingGa(gaStr);
        if (heatingChanged && Boolean.TRUE.equals(decoded)) {
            if (asyncSideEffects) {
                scheduleSafetyStopCheck.run();
            } else {
                valloxService.enforceSafetyStopIfHeating();
            }
        }
        if (heatingChanged) {
            if (asyncSideEffects) {
                markStateDirty.run();
                submitSideEffect.accept("heating state broadcast", broadcastStateImmediate);
            } else {
                broadcastStateImmediate.run();
            }
        } else if (valueChanged || tempLogged || ventStoppedOverride) {
            markStateDirty.run();
        }
    }

    long expectLocalVentilationEcho(boolean ventHome) {
        long nowNs = System.nanoTime();
        synchronized (pendingLocalVentEchoes) {
            pruneExpiredEchoesLocked(nowNs);
            while (pendingLocalVentEchoes.size() >= MAX_PENDING_LOCAL_VENT_ECHOES) {
                pendingLocalVentEchoes.removeFirst();
            }
            long token = nextEchoToken++;
            pendingLocalVentEchoes.addLast(
                    new PendingLocalVentEcho(token, ventHome, nowNs + LOCAL_VENT_ECHO_WINDOW_NS));
            return token;
        }
    }

    void clearLocalVentilationEcho(long token) {
        if (token <= 0L) {
            return;
        }
        synchronized (pendingLocalVentEchoes) {
            pendingLocalVentEchoes.removeIf(e -> e.token() == token);
        }
    }

    private boolean consumeLocalVentilationEcho(boolean ventHome) {
        long nowNs = System.nanoTime();
        synchronized (pendingLocalVentEchoes) {
            pruneExpiredEchoesLocked(nowNs);
            var it = pendingLocalVentEchoes.iterator();
            while (it.hasNext()) {
                if (it.next().ventHome() == ventHome) {
                    it.remove();
                    return true;
                }
            }
            return false;
        }
    }

    private void pruneExpiredEchoesLocked(long nowNs) {
        while (!pendingLocalVentEchoes.isEmpty()
                && pendingLocalVentEchoes.peekFirst().expiresAtNs() - nowNs <= 0L) {
            pendingLocalVentEchoes.removeFirst();
        }
    }

    private boolean handleVentilationFrame(
            CemiFrame frame,
            String gaStr,
            Object decoded,
            boolean valueChanged,
            boolean asyncSideEffects
    ) {
        if (!frame.isIndication()
                || frame.apci() != CemiFrame.APCI_GROUP_WRITE
                || !GroupAddressRegistry.GA_VENTILATION.equals(gaStr)
                || !(decoded instanceof Boolean ventHome)) {
            return false;
        }
        if (consumeLocalVentilationEcho(ventHome)) {
            return false;
        }
        if (asyncSideEffects) {
            submitSideEffect.accept("ventilation profile sync", () -> {
                if (applyVentilationProfileSync(ventHome, valueChanged)) {
                    markStateDirty.run();
                }
            });
            return false;
        }
        return applyVentilationProfileSync(ventHome, valueChanged);
    }

    private boolean applyVentilationProfileSync(boolean ventHome, boolean valueChanged) {
        String reason = "KNX 5/0/3 " + (ventHome ? "Home" : "Away");
        boolean stopped = false;
        boolean paused = false;
        boolean hookEvaluated = false;
        try {
            ValloxModels.VentilationProfileResult res = valloxService.onVentilationProfileSelected(
                    ventHome,
                    valloxUpdated -> (valueChanged || valloxUpdated)
                            && co2AutoControlService.pauseForManualOverride(reason));
            stopped = res.valloxUpdated();
            paused = res.hookTriggered();
            hookEvaluated = true;
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
        }
        if (!hookEvaluated && valueChanged) {
            paused = co2AutoControlService.pauseForManualOverride(reason);
        }
        return stopped || paused;
    }
}
