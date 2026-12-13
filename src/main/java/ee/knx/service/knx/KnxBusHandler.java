package ee.knx.service.knx;

import ee.knx.knx.CemiFrame;
import ee.knx.knx.GaValueState;
import ee.knx.knx.KnxValueCodec;
import ee.knx.logging.TelegramLog;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.model.GroupAddressSpec;
import ee.knx.service.StateStore;
import ee.knx.service.co2.Co2AutoControlService;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.vallox.ValloxService;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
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

    private final Map<String, GaValueState> states;
    private final TelegramLog telegramLog;
    private final StateStore stateStore;
    private final RoomTemperatureLogService roomTempLogService;
    private final ValloxService valloxService;
    private final Co2AutoControlService co2AutoControlService;
    private final Supplier<Boolean> currentCellBypass;
    private final Supplier<Boolean> currentValloxHeating;
    private final Supplier<Integer> currentFanPct;
    private final BiConsumer<String, Runnable> submitSideEffect;
    private final Runnable scheduleTempLogFlush;
    private final Runnable scheduleSafetyStopCheck;
    private final Runnable markStateDirty;

    public KnxBusHandler(
            Map<String, GaValueState> states,
            TelegramLog telegramLog,
            StateStore stateStore,
            RoomTemperatureLogService roomTempLogService,
            ValloxService valloxService,
            Co2AutoControlService co2AutoControlService,
            Supplier<Boolean> currentCellBypass,
            Supplier<Boolean> currentValloxHeating,
            Supplier<Integer> currentFanPct,
            BiConsumer<String, Runnable> submitSideEffect,
            Runnable scheduleTempLogFlush,
            Runnable scheduleSafetyStopCheck,
            Runnable markStateDirty
    ) {
        this.states = states;
        this.telegramLog = telegramLog;
        this.stateStore = stateStore;
        this.roomTempLogService = roomTempLogService;
        this.valloxService = valloxService;
        this.co2AutoControlService = co2AutoControlService;
        this.currentCellBypass = currentCellBypass;
        this.currentValloxHeating = currentValloxHeating;
        this.currentFanPct = currentFanPct;
        this.submitSideEffect = submitSideEffect;
        this.scheduleTempLogFlush = scheduleTempLogFlush;
        this.scheduleSafetyStopCheck = scheduleSafetyStopCheck;
        this.markStateDirty = markStateDirty;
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
        // Skip triggering StateStore rewrites on ~10s floor-temp broadcasts to reduce SD wear;
        // floor temp is already persisted in the 10-minute RoomTemperatureLogService.
        if (valueChanged && !spec.isBaosExposed()
                && !GroupAddressRegistry.GA_VANNITUBA_FLOOR_TEMP.equals(gaStr)) {
            stateStore.saveAsync(states);
        }

        boolean tempLogged = false;
        if (GroupAddressRegistry.isRoomTempSensorGa(gaStr)) {
            RoomTemperatureLogService.RecordResult res = roomTempLogService.recordFromStates(
                    states, currentCellBypass.get(), currentValloxHeating.get(), currentFanPct.get(),
                    Instant.now(), !asyncSideEffects);
            tempLogged = res.changed();
            if (asyncSideEffects && res.newBucket()) {
                scheduleTempLogFlush.run();
            }
        }

        boolean ventStoppedOverride = handleVentilationFrame(
                frame, gaStr, decoded, valueChanged, asyncSideEffects);

        if (valueChanged
                && GroupAddressRegistry.isHeatingGa(gaStr)
                && Boolean.TRUE.equals(decoded)) {
            if (asyncSideEffects) {
                scheduleSafetyStopCheck.run();
            } else {
                valloxService.enforceSafetyStopIfHeating();
            }
        }
        if (valueChanged || tempLogged || ventStoppedOverride) {
            markStateDirty.run();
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
        if (asyncSideEffects) {
            submitSideEffect.accept("ventilation profile sync", () -> {
                boolean stopped = false;
                try {
                    stopped = valloxService.onVentilationProfileSelected(ventHome);
                } catch (IOException ex) {
                    LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
                }
                boolean paused = false;
                if (valueChanged || stopped) {
                    paused = co2AutoControlService.pauseForManualOverride(
                            "KNX 5/0/3 " + (ventHome ? "Home" : "Away"));
                }
                if (stopped || paused) {
                    markStateDirty.run();
                }
            });
            return false;
        }
        boolean ventStoppedOverride = false;
        try {
            ventStoppedOverride = valloxService.onVentilationProfileSelected(ventHome);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "Failed stopping Vallox cooling on 5/0/3 frame: " + ex.getMessage());
        }
        if (valueChanged || ventStoppedOverride) {
            ventStoppedOverride |= co2AutoControlService.pauseForManualOverride(
                    "KNX 5/0/3 " + (ventHome ? "Home" : "Away"));
        }
        return ventStoppedOverride;
    }
}
