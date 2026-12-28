package ee.knx.service;

import ee.knx.json.Json;
import ee.knx.json.JsonMap;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.web.SseHub;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Coordinates dirty-flag section-level state diffing and incremental 7-day room-temperature
 * log delta broadcasts over {@link SseHub}.
 */
final class StateBroadcaster {

    private static final Logger LOG = Logger.getLogger(StateBroadcaster.class.getName());

    private record TempLogEvent(String eventName, String payload) {}

    private final SseHub sseHub;
    private final SnapshotBuilder snapshotBuilder;
    private final RoomTemperatureLogService roomTempLogService;
    private final SideEffectExecutor sideEffects;
    private final AtomicBoolean stateDirty = new AtomicBoolean(false);
    private final Object sectionDiffLock = new Object();
    private final Object tempLogBroadcastLock = new Object();
    private SnapshotBuilder.@Nullable SectionPayloads lastBroadcastSections;
    private volatile long lastBroadcastTempLogRev = 0L;

    StateBroadcaster(
            SseHub sseHub,
            SnapshotBuilder snapshotBuilder,
            RoomTemperatureLogService roomTempLogService,
            SideEffectExecutor sideEffects
    ) {
        this.sseHub = sseHub;
        this.snapshotBuilder = snapshotBuilder;
        this.roomTempLogService = roomTempLogService;
        this.sideEffects = sideEffects;
    }

    void syncTempLogRevision() {
        synchronized (tempLogBroadcastLock) {
            this.lastBroadcastTempLogRev = roomTempLogService.revision();
        }
    }

    /**
     * Reconciles a newly activated SSE client against any section updates or roomTempLog deltas
     * that occurred between capturing its initial snapshot and registering it in {@link SseHub}.
     */
    void reconcileJoinedClient(
            SseHub.Client client,
            SnapshotBuilder.SectionPayloads initialSections,
            long initialTempLogRev
    ) {
        synchronized (sectionDiffLock) {
            if (!client.isOpen()) {
                return;
            }
            boolean wasUnseeded = (this.lastBroadcastSections == null);
            SnapshotBuilder.SectionPayloads baseline = this.lastBroadcastSections;
            if (baseline == null) {
                baseline = snapshotBuilder.buildSectionPayloads();
                this.lastBroadcastSections = baseline;
            }
            // When another client is already connected, onSseClientsChanged(true, count > 1)
            // immediately broadcasts the authoritative server section (with updated client count),
            // so avoid downgrading this client's server section from an older baseline.
            boolean includeServer = wasUnseeded || sseHub.clientCount() <= 1;
            sendChangedSectionsToClient(client, initialSections, baseline, includeServer);
        }

        synchronized (tempLogBroadcastLock) {
            if (!client.isOpen()) {
                return;
            }
            long currentRev = roomTempLogService.revision();
            if (lastBroadcastTempLogRev > initialTempLogRev) {
                RoomTemperatureLogService.Delta delta = roomTempLogService.deltaSince(initialTempLogRev);
                sendTempLogDeltaToClient(client, delta);
            } else if (sseHub.clientCount() <= 1 && currentRev > initialTempLogRev) {
                RoomTemperatureLogService.Delta delta = roomTempLogService.deltaSince(initialTempLogRev);
                if (delta != null) {
                    lastBroadcastTempLogRev = delta.revision();
                    sendTempLogDeltaToClient(client, delta);
                }
            } else if (sseHub.clientCount() <= 1 && lastBroadcastTempLogRev < initialTempLogRev) {
                lastBroadcastTempLogRev = initialTempLogRev;
            }
        }
    }

    void markStateDirty() {
        stateDirty.set(true);
    }

    void runPeriodicBroadcastAndHeartbeatQuietly() {
        try {
            flushPendingState();
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Scheduled state broadcast error: " + ex.getMessage());
        }
        try {
            sseHub.runHeartbeatTick(System.nanoTime());
        } catch (Throwable ex) {
            LOG.log(Level.WARNING, "Scheduled SSE heartbeat error: " + ex.getMessage());
        }
    }

    boolean runPeriodicBroadcastAndHeartbeat(long nowNs) {
        boolean flushed = flushPendingState();
        sseHub.runHeartbeatTick(nowNs);
        return flushed;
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

    void broadcastStateImmediate() {
        stateDirty.set(false);
        flushStateToClients(true);
    }

    void onSseClientsChanged(boolean joined, int activeClients) {
        if (activeClients <= 0) {
            resetBaselinesIfEmpty();
            return;
        }
        // When the first client joins, it already received activeClients=1 in its initial snapshot.
        // Broadcast immediately when other clients are already connected so their Server -> Clients
        // count reflects joins and background/tab-close disconnects right away.
        boolean notifyOtherClients = !joined || activeClients > 1;
        if (!notifyOtherClients) {
            return;
        }
        if (!sideEffects.submit("SSE client count broadcast", this::broadcastStateImmediate)) {
            markStateDirty();
        }
    }

    private void resetBaselinesIfEmpty() {
        synchronized (sectionDiffLock) {
            if (!sseHub.hasClients()) {
                lastBroadcastSections = null;
            }
        }
        synchronized (tempLogBroadcastLock) {
            if (!sseHub.hasClients()) {
                lastBroadcastTempLogRev = roomTempLogService.revision();
            }
        }
    }

    private void flushStateToClients(boolean sendState) {
        if (!sseHub.hasClients()) {
            resetBaselinesIfEmpty();
            return;
        }
        if (sendState) {
            broadcastChangedSections();
        }
        maybeBroadcastTempLog();
    }

    private void broadcastChangedSections() {
        synchronized (sectionDiffLock) {
            SnapshotBuilder.SectionPayloads next = snapshotBuilder.buildSectionPayloads();
            SnapshotBuilder.SectionPayloads prev = this.lastBroadcastSections;
            this.lastBroadcastSections = next;
            String ts = Instant.now().toString();

            if (prev == null || !Objects.equals(prev.roomsJson(), next.roomsJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.ROOMS, "statePatch",
                        wrapSection(ts, "rooms", next.roomsJson()));
            }
            if (prev == null || !Objects.equals(prev.apartmentJson(), next.apartmentJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.APARTMENT, "statePatch",
                        wrapSection(ts, "apartment", next.apartmentJson()));
            }
            if (prev == null || !Objects.equals(prev.connKnxJson(), next.connKnxJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.CONN_KNX, "statePatch",
                        wrapSection(ts, "connections", next.connKnxJson()));
            }
            if (prev == null || !Objects.equals(prev.connValloxJson(), next.connValloxJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.CONN_VALLOX, "statePatch",
                        wrapSection(ts, "connections", next.connValloxJson()));
            }
            if (prev == null || !Objects.equals(prev.connCo2Json(), next.connCo2Json())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.CONN_CO2, "statePatch",
                        wrapSection(ts, "connections", next.connCo2Json()));
            }
            if (prev == null || !Objects.equals(prev.serverJson(), next.serverJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.SERVER, "statePatch",
                        wrapSection(ts, "server", next.serverJson()));
            }
            if (prev == null || !Objects.equals(prev.timersJson(), next.timersJson())) {
                sseHub.broadcastCoalesced(SseHub.CoalescedSlot.TIMERS, "statePatch",
                        wrapTimersBundle(ts, next.timersJson()));
            }
        }
    }

    private void sendChangedSectionsToClient(
            SseHub.Client client,
            SnapshotBuilder.SectionPayloads initial,
            SnapshotBuilder.SectionPayloads baseline,
            boolean includeServer
    ) {
        String ts = Instant.now().toString();
        if (!Objects.equals(initial.roomsJson(), baseline.roomsJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.ROOMS, "statePatch",
                    wrapSection(ts, "rooms", baseline.roomsJson()));
        }
        if (!Objects.equals(initial.apartmentJson(), baseline.apartmentJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.APARTMENT, "statePatch",
                    wrapSection(ts, "apartment", baseline.apartmentJson()));
        }
        if (!Objects.equals(initial.connKnxJson(), baseline.connKnxJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.CONN_KNX, "statePatch",
                    wrapSection(ts, "connections", baseline.connKnxJson()));
        }
        if (!Objects.equals(initial.connValloxJson(), baseline.connValloxJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.CONN_VALLOX, "statePatch",
                    wrapSection(ts, "connections", baseline.connValloxJson()));
        }
        if (!Objects.equals(initial.connCo2Json(), baseline.connCo2Json())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.CONN_CO2, "statePatch",
                    wrapSection(ts, "connections", baseline.connCo2Json()));
        }
        if (includeServer && !Objects.equals(initial.serverJson(), baseline.serverJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.SERVER, "statePatch",
                    wrapSection(ts, "server", baseline.serverJson()));
        }
        if (!Objects.equals(initial.timersJson(), baseline.timersJson())) {
            sseHub.sendCoalesced(client, SseHub.CoalescedSlot.TIMERS, "statePatch",
                    wrapTimersBundle(ts, baseline.timersJson()));
        }
    }

    private static String wrapSection(String timestamp, String key, String sectionJson) {
        StringBuilder sb = new StringBuilder(timestamp.length() + key.length() + sectionJson.length() + 24);
        sb.append("{\"timestamp\":\"").append(timestamp)
                .append("\",\"").append(key).append("\":").append(sectionJson).append('}');
        return sb.toString();
    }

    private static String wrapTimersBundle(String timestamp, String timersBundleJson) {
        if (timersBundleJson.length() >= 2 && timersBundleJson.charAt(0) == '{') {
            StringBuilder sb = new StringBuilder(timestamp.length() + timersBundleJson.length() + 18);
            sb.append("{\"timestamp\":\"").append(timestamp).append("\",")
                    .append(timersBundleJson, 1, timersBundleJson.length());
            return sb.toString();
        }
        return timersBundleJson;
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
            TempLogEvent event = formatTempLogDelta(delta);
            if (event != null) {
                sseHub.broadcast(event.eventName(), event.payload());
            }
        }
    }

    private void sendTempLogDeltaToClient(SseHub.Client client, RoomTemperatureLogService.@Nullable Delta delta) {
        if (delta == null) {
            return;
        }
        TempLogEvent event = formatTempLogDelta(delta);
        if (event != null) {
            sseHub.sendEvent(client, event.eventName(), event.payload());
        }
    }

    private static @Nullable TempLogEvent formatTempLogDelta(RoomTemperatureLogService.Delta delta) {
        if (delta.fullSnapshot()) {
            JsonMap body = new JsonMap();
            body.put("roomTempLog", delta.samples());
            body.put("rev", delta.revision());
            return new TempLogEvent("roomTempLog", Json.stringify(body, 65536));
        }
        if (delta.samples().size() == 1) {
            JsonMap body = new JsonMap();
            body.put("sample", delta.samples().get(0));
            body.put("rev", delta.revision());
            return new TempLogEvent("roomTempLogDelta", Json.stringify(body, 256));
        }
        if (!delta.samples().isEmpty()) {
            JsonMap body = new JsonMap();
            body.put("samples", delta.samples());
            body.put("rev", delta.revision());
            return new TempLogEvent("roomTempLogDelta", Json.stringify(body, 1024));
        }
        return null;
    }
}
