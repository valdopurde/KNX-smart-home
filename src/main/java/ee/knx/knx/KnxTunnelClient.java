package ee.knx.knx;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight KNXnet/IP Tunnelling client (UDP 3671) for Weinzierl KNX IP BAOS 777.
 * Handles connect, monotonic keepalive heartbeats, strict KNXnet/IP sequence validation,
 * FIFO inbound frame dispatch, outbound reads/writes with reconnect-on-ACK-failure,
 * automatic reconnect with backoff, and clean disconnect on close.
 */
public final class KnxTunnelClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(KnxTunnelClient.class.getName());

    private static final int SVC_CONNECT_REQUEST = 0x0205;
    private static final int SVC_CONNECT_RESPONSE = 0x0206;
    private static final int SVC_CONNECTIONSTATE_REQUEST = 0x0207;
    private static final int SVC_CONNECTIONSTATE_RESPONSE = 0x0208;
    private static final int SVC_DISCONNECT_REQUEST = 0x0209;
    private static final int SVC_DISCONNECT_RESPONSE = 0x020A;
    private static final int SVC_TUNNELING_REQUEST = 0x0420;
    private static final int SVC_TUNNELING_ACK = 0x0421;

    private static final long HEARTBEAT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(45L);
    private static final long HEARTBEAT_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(100L);
    private static final int MAX_QUEUED_FRAMES = 512;

    enum InboundSeqAction {
        PROCESS_AND_ACK,
        DUPLICATE_ACK_ONLY,
        DISCARD_NO_ACK
    }

    public sealed interface TunnelStatus permits TunnelStatus.Connected, TunnelStatus.Disconnected {
        String host();

        int port();

        record Connected(
                String host,
                int port,
                int channelId,
                @Nullable String tunnelAddress
        ) implements TunnelStatus {}

        record Disconnected(
                String host,
                int port,
                @Nullable String lastError
        ) implements TunnelStatus {}
    }

    private final String host;
    private final int port;
    private final Consumer<CemiFrame> onFrame;
    private final Consumer<TunnelStatus> onStatus;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object sendLock = new Object();
    private final Object lifecycleLock = new Object();
    private final LinkedBlockingQueue<CemiFrame> frameQueue = new LinkedBlockingQueue<>(MAX_QUEUED_FRAMES);

    private sealed interface ConnectionState
            permits ConnectionState.Idle, ConnectionState.Connecting, ConnectionState.Connected {
        record Idle(@Nullable String lastError, @Nullable String forcedReason) implements ConnectionState {
            static final Idle INITIAL = new Idle(null, null);
        }

        record Connecting(SocketBinding binding, @Nullable String lastError) implements ConnectionState {}

        record Connected(ActiveSession session) implements ConnectionState {}
    }

    private record RunningThreads(Thread worker, Thread dispatch) {}

    private volatile ConnectionState connectionState = ConnectionState.Idle.INITIAL;
    private volatile long reconnectBackoffMs = 2_000L;
    private volatile long sessionStartNs = 0L;

    // Guarded by sendLock
    private int sendSeq = 0;
    private volatile long sessionGeneration = 0L;

    // Owned by workerThread
    private int expectedRecvSeq = 0;

    private volatile @Nullable PendingAck pendingAck;
    private volatile long lastHeartbeatOkNs;
    // Guarded by lifecycleLock
    private @Nullable RunningThreads threads;

    private record SocketBinding(
            DatagramSocket socket,
            InetSocketAddress remoteAddress,
            byte[] localHpai
    ) {}

    private record ActiveSession(
            DatagramSocket socket,
            InetSocketAddress remoteAddress,
            InetSocketAddress dataAddress,
            byte[] localHpai,
            int channelId,
            @Nullable String tunnelAddress,
            long generation
    ) {}

    private static final class PendingAck {
        final int channelId;
        final int seq;
        final CompletableFuture<Integer> status = new CompletableFuture<>();

        PendingAck(int channelId, int seq) {
            this.channelId = channelId;
            this.seq = seq;
        }
    }

    public KnxTunnelClient(
            String host,
            int port,
            Consumer<CemiFrame> onFrame,
            Consumer<TunnelStatus> onStatus
    ) {
        this.host = host;
        this.port = port;
        this.onFrame = onFrame;
        this.onStatus = onStatus;
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            Thread dispatch = Thread.ofPlatform()
                    .name("knx-frame-dispatch").daemon(true).unstarted(this::dispatchLoop);
            Thread worker = Thread.ofPlatform()
                    .name("knx-tunnel").daemon(true).unstarted(this::runLoop);
            this.threads = new RunningThreads(worker, dispatch);
            dispatch.start();
            worker.start();
        }
    }

    public boolean isConnected() {
        return connectionState instanceof ConnectionState.Connected;
    }

    public TunnelStatus status() {
        return switch (connectionState) {
            case ConnectionState.Connected(ActiveSession session) -> new TunnelStatus.Connected(
                    host,
                    port,
                    session.channelId(),
                    session.tunnelAddress()
            );
            case ConnectionState.Connecting connecting -> new TunnelStatus.Disconnected(
                    host, port, connecting.lastError());
            case ConnectionState.Idle idle -> new TunnelStatus.Disconnected(
                    host, port, idle.lastError());
        };
    }

    private @Nullable ActiveSession currentSession() {
        return connectionState instanceof ConnectionState.Connected c ? c.session() : null;
    }

    public void sendGroupRead(GroupAddress ga) throws IOException {
        LOG.info("KNX TX GroupValueRead -> " + ga);
        sendCemi(CemiFrame.buildGroupRead(ga));
    }

    public void sendGroupWriteBit(GroupAddress ga, boolean value) throws IOException {
        LOG.info("KNX TX GroupValueWrite -> " + ga + " = " + (value ? 1 : 0));
        sendCemi(CemiFrame.buildGroupWriteBit(ga, value));
    }

    public void sendGroupWriteDpt9(GroupAddress ga, double value) throws IOException {
        LOG.info("KNX TX GroupValueWrite -> " + ga + " = " + value);
        byte[] payload = DptCodec.encodeDpt9(value);
        sendCemi(CemiFrame.buildGroupWriteBytes(ga, payload));
    }

    public void sendCemi(byte[] cemi) throws IOException {
        long failedGen = -1L;
        IOException failureToReport = null;
        boolean interruptedFailure = false;

        synchronized (sendLock) {
            ActiveSession session = currentSession();
            if (session == null || session.socket().isClosed()) {
                throw new IOException("KNXnet/IP tunnel is not connected");
            }
            DatagramSocket sock = session.socket();
            InetSocketAddress dataTarget = session.dataAddress();
            int chan = session.channelId();
            long gen = session.generation();
            int seq = sendSeq & 0xFF;
            byte[] packet = buildTunnelingRequest(chan, seq, cemi);

            IOException lastEx = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                if (currentSession() != session || sock.isClosed()) {
                    throw lastEx != null ? lastEx : new IOException("KNXnet/IP tunnel disconnected during send");
                }
                PendingAck ack = new PendingAck(chan, seq);
                this.pendingAck = ack;
                try {
                    sock.send(new DatagramPacket(packet, packet.length, dataTarget));
                    int ackStatus = ack.status.get(1500, TimeUnit.MILLISECONDS);
                    if (ackStatus == 0) {
                        if (this.sessionGeneration == gen) {
                            sendSeq = (sendSeq + 1) & 0xFF;
                        }
                        return;
                    }
                    lastEx = new IOException(String.format("KNX TUNNELING_ACK error status=0x%02x", ackStatus));
                } catch (TimeoutException te) {
                    lastEx = new IOException("Timed out waiting for KNX TUNNELING_ACK (seq=" + seq + ")");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    failureToReport = new IOException("Interrupted waiting for KNX TUNNELING_ACK", ie);
                    failedGen = gen;
                    interruptedFailure = true;
                    break;
                } catch (ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    throw (cause instanceof IOException ioe)
                            ? ioe
                            : new IOException("KNX tunnel disconnected while awaiting ACK", cause);
                } catch (IOException ioe) {
                    lastEx = ioe;
                    break;
                } finally {
                    if (this.pendingAck == ack) {
                        this.pendingAck = null;
                    }
                }
            }
            if (failureToReport == null) {
                failureToReport = lastEx != null ? lastEx : new IOException("Failed sending KNX telegram");
                failedGen = gen;
            }
        }

        // Per KNXnet/IP Tunnelling spec (03_08_04 §2.6): if retry also fails/times out,
        // do NOT advance sendSeq on a desynchronized channel — force a clean reconnect outside sendLock.
        if (!interruptedFailure || running.get()) {
            String reason = failureToReport.getMessage() != null
                    ? failureToReport.getMessage()
                    : failureToReport.getClass().getSimpleName();
            triggerReconnectAfterSendFailure(failedGen, reason);
        }
        throw failureToReport;
    }

    private void triggerReconnectAfterSendFailure(long failedGen, String reason) {
        LOG.warning("KNX outbound ACK failed (" + reason + "); forcing tunnel reconnect to prevent sequence desync");
        disconnectGeneration(failedGen, reason);
    }

    private void dispatchLoop() {
        while (running.get() || !frameQueue.isEmpty()) {
            try {
                CemiFrame frame = frameQueue.poll(250, TimeUnit.MILLISECONDS);
                if (frame == null) {
                    continue;
                }
                try {
                    onFrame.accept(frame);
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, "Error in KNX frame listener", ex);
                }
            } catch (InterruptedException ie) {
                if (!running.get()) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    void enqueueFrame(@Nullable CemiFrame frame) {
        if (frame == null) {
            return;
        }
        if (!frameQueue.offer(frame)) {
            frameQueue.poll();
            if (frameQueue.offer(frame)) {
                LOG.warning("KNX inbound frame queue full (" + MAX_QUEUED_FRAMES + "); dropped oldest frame");
            }
        }
    }

    private void runLoop() {
        this.reconnectBackoffMs = 2_000L;
        while (running.get()) {
            boolean forced = false;
            String errorToRecord = null;
            try {
                connectAndListen();
                synchronized (lifecycleLock) {
                    forced = this.connectionState instanceof ConnectionState.Idle idle
                            && idle.forcedReason() != null;
                }
            } catch (Exception ex) {
                synchronized (lifecycleLock) {
                    if (this.connectionState instanceof ConnectionState.Idle idle
                            && idle.forcedReason() != null) {
                        forced = true;
                    } else {
                        errorToRecord = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                    }
                }
                if (errorToRecord != null) {
                    LOG.log(Level.WARNING, "KNX tunnel disconnected/error: " + errorToRecord);
                }
            } finally {
                if (shouldResetReconnectBackoff(forced, sessionStartNs, System.nanoTime())) {
                    this.reconnectBackoffMs = 2_000L;
                }
                this.sessionStartNs = 0L;
                disconnectAndRecordError(errorToRecord);
            }
            if (!running.get()) {
                break;
            }
            long delayMs = this.reconnectBackoffMs;
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            this.reconnectBackoffMs = Math.min(delayMs * 2, 30_000L);
        }
    }

    static boolean shouldResetReconnectBackoff(boolean forced, long sessionStartNs, long nowNs) {
        return !forced && sessionStartNs > 0L
                && (nowNs - sessionStartNs) >= TimeUnit.SECONDS.toNanos(5L);
    }

    private void connectAndListen() throws IOException {
        InetAddress remoteIp = InetAddress.getByName(host);
        InetSocketAddress remote = new InetSocketAddress(remoteIp, port);
        InetAddress localIp = resolveLocalAddress(remote);

        DatagramSocket sock = new DatagramSocket(0);
        int localPort = sock.getLocalPort();
        byte[] hpai = makeHpai(localIp, localPort);

        synchronized (lifecycleLock) {
            if (!running.get()) {
                sock.close();
                return;
            }
            String prevErr = currentLastErrorLocked();
            this.connectionState = new ConnectionState.Connecting(new SocketBinding(sock, remote, hpai), prevErr);
        }

        // CONNECT_REQUEST (0x0205): TUNNEL_CONNECTION (0x04), TUNNEL_LINKLAYER (0x02)
        byte[] cri = new byte[] {0x04, 0x04, 0x02, 0x00};
        byte[] body = new byte[hpai.length * 2 + cri.length];
        System.arraycopy(hpai, 0, body, 0, hpai.length);
        System.arraycopy(hpai, 0, body, hpai.length, hpai.length);
        System.arraycopy(cri, 0, body, hpai.length * 2, cri.length);
        byte[] connectPkt = makeFrame(SVC_CONNECT_REQUEST, body);
        sock.send(new DatagramPacket(connectPkt, connectPkt.length, remote));

        byte[] buf = new byte[2048];
        DatagramPacket respPkt = receiveFromRemote(sock, buf, remoteIp, 4000L);

        int len = respPkt.getLength();
        if (len < 8 || !hasValidHeader(buf, len) || readU16(buf, 2) != SVC_CONNECT_RESPONSE || (buf[7] & 0xFF) != 0) {
            int status = len >= 8 ? (buf[7] & 0xFF) : -1;
            throw new IOException(String.format("KNXnet/IP CONNECT_RESPONSE failed (len=%d, status=0x%02x)", len, status));
        }

        int frameLen = readU16(buf, 4);
        int newChan = buf[6] & 0xFF;
        InetSocketAddress resolvedDataAddr = parseDataEndpoint(buf, frameLen, remote);
        String newTunnelAddr = null;
        if (frameLen >= 20 && (buf[16] & 0xFF) == 0x04 && (buf[17] & 0xFF) == 0x04) {
            newTunnelAddr = PhysicalAddress.fromBytes(buf[18], buf[19]).toString();
        }

        ActiveSession session;
        synchronized (lifecycleLock) {
            synchronized (sendLock) {
                if (!running.get() || sock.isClosed()
                        || !(this.connectionState instanceof ConnectionState.Connecting connecting)
                        || connecting.binding().socket() != sock) {
                    sendDisconnectQuietly(sock, newChan, remote, hpai);
                    sock.close();
                    return;
                }
                long nextGen = ++this.sessionGeneration;
                session = new ActiveSession(sock, remote, resolvedDataAddr, hpai, newChan, newTunnelAddr, nextGen);
                this.connectionState = new ConnectionState.Connected(session);
                this.sendSeq = 0;
            }
        }
        this.expectedRecvSeq = 0;
        long nowNs = System.nanoTime();
        this.sessionStartNs = nowNs;
        this.lastHeartbeatOkNs = nowNs;

        sock.setSoTimeout(1000);
        LOG.info("Connected to KNXnet/IP tunnel " + host + ":" + port
                + " (channel=" + newChan + ", PA=" + newTunnelAddr + ")");
        notifyStatus();

        long lastHeartbeatSentNs = nowNs;
        while (running.get() && currentSession() == session) {
            long currentNs = System.nanoTime();
            if (currentNs - lastHeartbeatOkNs > HEARTBEAT_TIMEOUT_NS) {
                throw new IOException("KNXnet/IP heartbeat timeout");
            }
            if (currentNs - lastHeartbeatSentNs >= HEARTBEAT_INTERVAL_NS) {
                byte[] hbBody = new byte[2 + hpai.length];
                hbBody[0] = (byte) newChan;
                hbBody[1] = 0x00;
                System.arraycopy(hpai, 0, hbBody, 2, hpai.length);
                byte[] hbPkt = makeFrame(SVC_CONNECTIONSTATE_REQUEST, hbBody);
                sock.send(new DatagramPacket(hbPkt, hbPkt.length, remote));
                lastHeartbeatSentNs = currentNs;
            }

            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            try {
                sock.receive(pkt);
            } catch (SocketTimeoutException ignored) {
                continue;
            }
            if (!remoteIp.equals(pkt.getAddress())) {
                continue;
            }

            int pktLen = pkt.getLength();
            if (!hasValidHeader(buf, pktLen)) {
                continue;
            }
            int pktFrameLen = readU16(buf, 4);
            int svc = readU16(buf, 2);
            switch (svc) {
                case SVC_TUNNELING_REQUEST -> handleTunnelingRequest(session, pkt, buf, pktFrameLen);
                case SVC_TUNNELING_ACK -> handleTunnelingAck(buf, pktFrameLen);
                case SVC_CONNECTIONSTATE_RESPONSE -> {
                    if (pktFrameLen >= 8 && (buf[6] & 0xFF) == newChan) {
                        int st = buf[7] & 0xFF;
                        if (st == 0) {
                            lastHeartbeatOkNs = System.nanoTime();
                        } else {
                            throw new IOException(String.format("KNX heartbeat rejected (status=0x%02x)", st));
                        }
                    }
                }
                case SVC_DISCONNECT_REQUEST -> {
                    if (pktFrameLen >= 8 && (buf[6] & 0xFF) == newChan) {
                        byte[] discResp = makeFrame(SVC_DISCONNECT_RESPONSE, new byte[] {(byte) newChan, 0x00});
                        sock.send(new DatagramPacket(discResp, discResp.length, pkt.getSocketAddress()));
                        throw new IOException("Gateway requested disconnect");
                    }
                }
                default -> { /* ignore other KNXnet/IP frames */ }
            }
        }
    }

    private static DatagramPacket receiveFromRemote(
            DatagramSocket sock, byte[] buf, InetAddress remoteIp, long timeoutMs
    ) throws IOException {
        long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (true) {
            long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
            if (remMs <= 0) {
                throw new SocketTimeoutException("Receive timed out");
            }
            sock.setSoTimeout((int) Math.max(1L, remMs));
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            sock.receive(pkt);
            if (remoteIp.equals(pkt.getAddress())) {
                return pkt;
            }
        }
    }

    private static InetSocketAddress parseDataEndpoint(byte[] buf, int frameLen, InetSocketAddress fallback) {
        if (frameLen < 16 || (buf[8] & 0xFF) != 0x08 || (buf[9] & 0xFF) != 0x01) {
            return fallback;
        }
        int port = readU16(buf, 14);
        boolean anyIp = buf[10] == 0 && buf[11] == 0 && buf[12] == 0 && buf[13] == 0;
        if (anyIp || port <= 0) {
            return fallback;
        }
        try {
            byte[] ipBytes = Arrays.copyOfRange(buf, 10, 14);
            return new InetSocketAddress(InetAddress.getByAddress(ipBytes), port);
        } catch (IOException ex) {
            return fallback;
        }
    }

    static boolean hasValidHeader(byte[] buf, int pktLen) {
        if (buf == null || pktLen < 6) {
            return false;
        }
        if ((buf[0] & 0xFF) != 0x06 || (buf[1] & 0xFF) != 0x10) {
            return false;
        }
        int totalLen = readU16(buf, 4);
        return totalLen >= 6 && totalLen <= pktLen;
    }

    /**
     * Evaluates an inbound TUNNELING_REQUEST sequence number per KNXnet/IP spec 03_08_04 §2.6:
     * - seq == expected: ACK and process (advance expected)
     * - seq == (expected - 1) & 0xFF: duplicate retransmission -> ACK only, do not process
     * - any other seq: out-of-sequence -> discard without ACK
     */
    static InboundSeqAction classifyInboundSequence(int seq, int expectedSeq) {
        int s = seq & 0xFF;
        int exp = expectedSeq & 0xFF;
        if (s == exp) {
            return InboundSeqAction.PROCESS_AND_ACK;
        }
        if (s == ((exp - 1) & 0xFF)) {
            return InboundSeqAction.DUPLICATE_ACK_ONLY;
        }
        return InboundSeqAction.DISCARD_NO_ACK;
    }

    private void handleTunnelingRequest(ActiveSession session, DatagramPacket pkt, byte[] buf, int pktLen) throws IOException {
        if (pktLen < 10) {
            return;
        }
        // Validate connection header length (must be 4) and channel ID before ACKing
        if ((buf[6] & 0xFF) != 0x04) {
            return;
        }
        int reqChan = buf[7] & 0xFF;
        if (reqChan != session.channelId()) {
            return;
        }
        int seq = buf[8] & 0xFF;
        InboundSeqAction action = classifyInboundSequence(seq, expectedRecvSeq);
        if (action == InboundSeqAction.DISCARD_NO_ACK) {
            LOG.fine("Discarding out-of-sequence KNX TUNNELING_REQUEST seq=" + seq + " (expected=" + expectedRecvSeq + ")");
            return;
        }

        byte[] ack = makeFrame(SVC_TUNNELING_ACK, new byte[] {0x04, (byte) reqChan, (byte) seq, 0x00});
        session.socket().send(new DatagramPacket(ack, ack.length, pkt.getSocketAddress()));

        if (action == InboundSeqAction.DUPLICATE_ACK_ONLY) {
            return;
        }
        expectedRecvSeq = (expectedRecvSeq + 1) & 0xFF;

        byte[] cemiCopy = Arrays.copyOfRange(buf, 10, pktLen);
        CemiFrame frame = CemiFrame.parse(cemiCopy, 0, cemiCopy.length);
        if (frame != null) {
            enqueueFrame(frame);
        }
    }

    private void handleTunnelingAck(byte[] buf, int pktLen) {
        if (pktLen < 10 || (buf[6] & 0xFF) != 0x04) {
            return;
        }
        int ackChan = buf[7] & 0xFF;
        int ackSeq = buf[8] & 0xFF;
        int ackStatus = buf[9] & 0xFF;
        PendingAck pending = this.pendingAck;
        if (pending != null && ackChan == pending.channelId && ackSeq == pending.seq) {
            pending.status.complete(ackStatus);
        }
    }

    private void disconnectGeneration(long expectedGeneration, String forcedReason) {
        boolean shouldNotify;
        synchronized (lifecycleLock) {
            if (this.sessionGeneration != expectedGeneration) {
                return;
            }
            shouldNotify = closeConnectionLocked(forcedReason, forcedReason);
        }
        if (shouldNotify) {
            notifyStatus();
        }
    }

    private void disconnectAndRecordError(@Nullable String errorToRecord) {
        boolean shouldNotify;
        synchronized (lifecycleLock) {
            String nextErr = errorToRecord != null ? errorToRecord : currentLastErrorLocked();
            shouldNotify = closeConnectionLocked(nextErr, null);
        }
        if (shouldNotify) {
            notifyStatus();
        }
    }

    private boolean closeConnectionLocked(@Nullable String nextLastError, @Nullable String nextForcedReason) {
        ConnectionState prev = this.connectionState;
        this.connectionState = new ConnectionState.Idle(nextLastError, nextForcedReason);

        PendingAck pending = this.pendingAck;
        this.pendingAck = null;
        if (pending != null) {
            pending.status.completeExceptionally(new IOException("KNXnet/IP tunnel disconnected"));
        }

        return switch (prev) {
            case ConnectionState.Connected(ActiveSession session) -> {
                if (!session.socket().isClosed()) {
                    try {
                        sendDisconnectQuietly(
                                session.socket(), session.channelId(), session.remoteAddress(), session.localHpai());
                    } finally {
                        session.socket().close();
                    }
                }
                yield true;
            }
            case ConnectionState.Connecting connecting -> {
                DatagramSocket sock = connecting.binding().socket();
                if (!sock.isClosed()) {
                    sock.close();
                }
                yield true;
            }
            case ConnectionState.Idle ignored -> false;
        };
    }

    private @Nullable String currentLastErrorLocked() {
        return switch (this.connectionState) {
            case ConnectionState.Idle idle -> idle.lastError();
            case ConnectionState.Connecting connecting -> connecting.lastError();
            case ConnectionState.Connected ignored -> null;
        };
    }

    private static void sendDisconnectQuietly(DatagramSocket sock, int chan, InetSocketAddress remote, byte[] hpai) {
        try {
            byte[] body = new byte[2 + hpai.length];
            body[0] = (byte) chan;
            body[1] = 0x00;
            System.arraycopy(hpai, 0, body, 2, hpai.length);
            byte[] disc = makeFrame(SVC_DISCONNECT_REQUEST, body);
            sock.send(new DatagramPacket(disc, disc.length, remote));
        } catch (Exception ignored) {
        }
    }

    private void notifyStatus() {
        try {
            onStatus.accept(status());
        } catch (Exception ex) {
            LOG.log(Level.WARNING, "Error in tunnel status listener", ex);
        }
    }

    private static InetAddress resolveLocalAddress(InetSocketAddress remote) throws IOException {
        try (DatagramSocket probe = new DatagramSocket()) {
            probe.connect(remote);
            InetAddress local = probe.getLocalAddress();
            if (local != null && !local.isAnyLocalAddress()) {
                return local;
            }
        }
        InetAddress fallback = InetAddress.getLocalHost();
        if (fallback.isLoopbackAddress() || fallback.isAnyLocalAddress()) {
            LOG.warning("KNX local IP resolved to " + fallback.getHostAddress() + "; gateway replies may require NAT mode");
        }
        return fallback;
    }

    private static byte[] makeHpai(InetAddress ip, int port) {
        byte[] addr = ip.getAddress();
        int effectivePort = port;
        if (addr.length != 4) {
            addr = new byte[] {0, 0, 0, 0};
            effectivePort = 0; // NAT mode requires 0.0.0.0:0
        }
        return new byte[] {
                0x08, 0x01,
                addr[0], addr[1], addr[2], addr[3],
                (byte) ((effectivePort >> 8) & 0xFF),
                (byte) (effectivePort & 0xFF)
        };
    }

    private static byte[] buildTunnelingRequest(int channelId, int seq, byte[] cemi) {
        byte[] body = new byte[4 + cemi.length];
        body[0] = 0x04;
        body[1] = (byte) channelId;
        body[2] = (byte) (seq & 0xFF);
        body[3] = 0x00;
        System.arraycopy(cemi, 0, body, 4, cemi.length);
        return makeFrame(SVC_TUNNELING_REQUEST, body);
    }

    private static byte[] makeFrame(int serviceType, byte[] body) {
        int totalLen = 6 + body.length;
        byte[] frame = new byte[totalLen];
        frame[0] = 0x06; // header length
        frame[1] = 0x10; // protocol version 1.0
        frame[2] = (byte) ((serviceType >> 8) & 0xFF);
        frame[3] = (byte) (serviceType & 0xFF);
        frame[4] = (byte) ((totalLen >> 8) & 0xFF);
        frame[5] = (byte) (totalLen & 0xFF);
        System.arraycopy(body, 0, frame, 6, body.length);
        return frame;
    }

    private static int readU16(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 8) | (buf[offset + 1] & 0xFF);
    }

    @Override
    public void close() {
        RunningThreads toStop;
        synchronized (lifecycleLock) {
            running.set(false);
            toStop = this.threads;
            this.threads = null;
        }
        disconnectAndRecordError(null);
        if (toStop != null) {
            toStop.worker().interrupt();
            toStop.dispatch().interrupt();
            joinQuietly(toStop.worker());
            joinQuietly(toStop.dispatch());
        }
    }

    private static void joinQuietly(Thread t) {
        if (t == Thread.currentThread()) {
            return;
        }
        try {
            t.join(2_000L);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}
