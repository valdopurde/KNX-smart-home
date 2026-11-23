package ee.knx.knx;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight KNXnet/IP Tunnelling client (UDP 3671) for Weinzierl KNX IP BAOS 777.
 * Handles connect, keepalive heartbeats, inbound indications/confirmations, outbound reads/writes,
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

    private static final long HEARTBEAT_INTERVAL_MS = 45_000L;
    private static final long HEARTBEAT_TIMEOUT_MS = 100_000L;

    public record TunnelStatus(
            boolean connected,
            String host,
            int port,
            Integer channelId,
            String tunnelAddress,
            String lastError
    ) {}

    private final String host;
    private final int port;
    private final Consumer<CemiFrame> onFrame;
    private final Consumer<TunnelStatus> onStatus;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object sendLock = new Object();

    private volatile DatagramSocket socket;
    private volatile InetSocketAddress remoteAddress;
    private volatile byte[] localHpai;
    private volatile int channelId = -1;
    private volatile String tunnelAddress;
    private volatile boolean connected;
    private volatile String lastError;

    private int sendSeq = 0;
    private int lastRecvSeq = -1;
    private volatile PendingAck pendingAck;
    private volatile long lastHeartbeatOkMs;
    private Thread workerThread;

    private static final class PendingAck {
        final int seq;
        final CompletableFuture<Integer> status = new CompletableFuture<>();

        PendingAck(int seq) {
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
        if (!running.compareAndSet(false, true)) {
            return;
        }
        workerThread = Thread.ofPlatform().name("knx-tunnel").daemon(true).start(this::runLoop);
    }

    public boolean isConnected() {
        return connected;
    }

    public TunnelStatus status() {
        return new TunnelStatus(
                connected,
                host,
                port,
                channelId >= 0 ? channelId : null,
                tunnelAddress,
                lastError
        );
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
        synchronized (sendLock) {
            DatagramSocket sock = this.socket;
            InetSocketAddress remote = this.remoteAddress;
            int chan = this.channelId;
            if (!connected || sock == null || remote == null || chan < 0) {
                throw new IOException("KNXnet/IP tunnel is not connected");
            }
            int seq = sendSeq & 0xFF;
            byte[] packet = buildTunnelingRequest(chan, seq, cemi);

            IOException lastEx = null;
            for (int attempt = 0; attempt < 2; attempt++) {
                PendingAck ack = new PendingAck(seq);
                this.pendingAck = ack;
                try {
                    sock.send(new DatagramPacket(packet, packet.length, remote));
                    int ackStatus = ack.status.get(1500, TimeUnit.MILLISECONDS);
                    if (ackStatus == 0) {
                        sendSeq = (sendSeq + 1) & 0xFF;
                        return;
                    }
                    lastEx = new IOException(String.format("KNX TUNNELING_ACK error status=0x%02x", ackStatus));
                } catch (TimeoutException te) {
                    lastEx = new IOException("Timed out waiting for KNX TUNNELING_ACK (seq=" + seq + ")");
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for KNX TUNNELING_ACK", ie);
                } catch (Exception ex) {
                    lastEx = new IOException("Failed sending KNX telegram: " + ex.getMessage(), ex);
                } finally {
                    this.pendingAck = null;
                }
            }
            sendSeq = (sendSeq + 1) & 0xFF;
            throw lastEx != null ? lastEx : new IOException("Failed sending KNX telegram");
        }
    }

    private void runLoop() {
        long backoffMs = 2_000L;
        while (running.get()) {
            try {
                connectAndListen();
                backoffMs = 2_000L;
            } catch (Exception ex) {
                lastError = ex.getMessage();
                LOG.log(Level.WARNING, "KNX tunnel disconnected/error: " + ex.getMessage());
            } finally {
                disconnectQuietly();
            }
            if (!running.get()) {
                break;
            }
            try {
                Thread.sleep(backoffMs);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            backoffMs = Math.min(backoffMs * 2, 30_000L);
        }
    }

    private void connectAndListen() throws IOException {
        InetAddress remoteIp = InetAddress.getByName(host);
        InetSocketAddress remote = new InetSocketAddress(remoteIp, port);
        InetAddress localIp = resolveLocalAddress(remote);

        DatagramSocket sock = new DatagramSocket(0);
        sock.setSoTimeout(1000);
        int localPort = sock.getLocalPort();
        byte[] hpai = makeHpai(localIp, localPort);

        this.socket = sock;
        this.remoteAddress = remote;
        this.localHpai = hpai;

        // CONNECT_REQUEST (0x0205): TUNNEL_CONNECTION (0x04), TUNNEL_LINKLAYER (0x02)
        byte[] cri = new byte[] {0x04, 0x04, 0x02, 0x00};
        byte[] body = new byte[hpai.length * 2 + cri.length];
        System.arraycopy(hpai, 0, body, 0, hpai.length);
        System.arraycopy(hpai, 0, body, hpai.length, hpai.length);
        System.arraycopy(cri, 0, body, hpai.length * 2, cri.length);
        byte[] connectPkt = makeFrame(SVC_CONNECT_REQUEST, body);
        sock.send(new DatagramPacket(connectPkt, connectPkt.length, remote));

        byte[] buf = new byte[2048];
        DatagramPacket respPkt = new DatagramPacket(buf, buf.length);
        sock.setSoTimeout(4000);
        sock.receive(respPkt);

        int len = respPkt.getLength();
        if (len < 8 || readU16(buf, 2) != SVC_CONNECT_RESPONSE || (buf[7] & 0xFF) != 0) {
            int status = len >= 8 ? (buf[7] & 0xFF) : -1;
            throw new IOException(String.format("KNXnet/IP CONNECT_RESPONSE failed (len=%d, status=0x%02x)", len, status));
        }

        this.channelId = buf[6] & 0xFF;
        this.tunnelAddress = (len >= 20) ? PhysicalAddress.fromBytes(buf[18], buf[19]).toString() : null;
        this.sendSeq = 0;
        this.lastRecvSeq = -1;
        this.lastError = null;
        this.lastHeartbeatOkMs = System.currentTimeMillis();
        this.connected = true;

        sock.setSoTimeout(1000);
        LOG.info("Connected to KNXnet/IP tunnel " + host + ":" + port
                + " (channel=" + channelId + ", PA=" + tunnelAddress + ")");
        notifyStatus();

        long lastHeartbeatSent = System.currentTimeMillis();
        while (running.get() && connected) {
            long now = System.currentTimeMillis();
            if (now - lastHeartbeatOkMs > HEARTBEAT_TIMEOUT_MS) {
                throw new IOException("KNXnet/IP heartbeat timeout");
            }
            if (now - lastHeartbeatSent >= HEARTBEAT_INTERVAL_MS) {
                byte[] hbBody = new byte[2 + hpai.length];
                hbBody[0] = (byte) channelId;
                hbBody[1] = 0x00;
                System.arraycopy(hpai, 0, hbBody, 2, hpai.length);
                byte[] hbPkt = makeFrame(SVC_CONNECTIONSTATE_REQUEST, hbBody);
                sock.send(new DatagramPacket(hbPkt, hbPkt.length, remote));
                lastHeartbeatSent = now;
            }

            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            try {
                sock.receive(pkt);
            } catch (SocketTimeoutException ignored) {
                continue;
            }

            int pktLen = pkt.getLength();
            if (pktLen < 6) {
                continue;
            }
            int svc = readU16(buf, 2);
            switch (svc) {
                case SVC_TUNNELING_REQUEST -> handleTunnelingRequest(sock, pkt, buf, pktLen);
                case SVC_TUNNELING_ACK -> handleTunnelingAck(buf, pktLen);
                case SVC_CONNECTIONSTATE_RESPONSE -> {
                    if (pktLen >= 8 && (buf[6] & 0xFF) == channelId) {
                        int st = buf[7] & 0xFF;
                        if (st == 0) {
                            lastHeartbeatOkMs = System.currentTimeMillis();
                        } else {
                            throw new IOException(String.format("KNX heartbeat rejected (status=0x%02x)", st));
                        }
                    }
                }
                case SVC_DISCONNECT_REQUEST -> {
                    if (pktLen >= 8 && (buf[6] & 0xFF) == channelId) {
                        byte[] discResp = makeFrame(SVC_DISCONNECT_RESPONSE, new byte[] {(byte) channelId, 0x00});
                        sock.send(new DatagramPacket(discResp, discResp.length, pkt.getSocketAddress()));
                        throw new IOException("Gateway requested disconnect");
                    }
                }
                default -> { /* ignore other KNXnet/IP frames */ }
            }
        }
    }

    private void handleTunnelingRequest(DatagramSocket sock, DatagramPacket pkt, byte[] buf, int pktLen) throws IOException {
        if (pktLen < 10) {
            return;
        }
        int reqChan = buf[7] & 0xFF;
        int seq = buf[8] & 0xFF;
        byte[] ack = makeFrame(SVC_TUNNELING_ACK, new byte[] {0x04, (byte) reqChan, (byte) seq, 0x00});
        sock.send(new DatagramPacket(ack, ack.length, pkt.getSocketAddress()));

        if (reqChan != channelId) {
            return;
        }
        if (seq == lastRecvSeq) {
            // Duplicate retransmission already handled
            return;
        }
        lastRecvSeq = seq;

        byte[] cemiCopy = Arrays.copyOfRange(buf, 10, pktLen);
        CemiFrame frame = CemiFrame.parse(cemiCopy, 0, cemiCopy.length);
        if (frame != null && onFrame != null) {
            Thread.ofVirtual().start(() -> {
                try {
                    onFrame.accept(frame);
                } catch (Exception ex) {
                    LOG.log(Level.WARNING, "Error in KNX frame listener", ex);
                }
            });
        }
    }

    private void handleTunnelingAck(byte[] buf, int pktLen) {
        if (pktLen < 10) {
            return;
        }
        int ackChan = buf[7] & 0xFF;
        int ackSeq = buf[8] & 0xFF;
        int ackStatus = buf[9] & 0xFF;
        PendingAck pending = this.pendingAck;
        if (pending != null && ackChan == channelId && ackSeq == pending.seq) {
            pending.status.complete(ackStatus);
        }
    }

    private void disconnectQuietly() {
        boolean wasConnected = connected;
        connected = false;
        DatagramSocket sock = this.socket;
        InetSocketAddress remote = this.remoteAddress;
        byte[] hpai = this.localHpai;
        int chan = this.channelId;
        this.channelId = -1;
        this.socket = null;

        if (sock != null && !sock.isClosed()) {
            try {
                if (wasConnected && chan >= 0 && remote != null && hpai != null) {
                    byte[] body = new byte[2 + hpai.length];
                    body[0] = (byte) chan;
                    body[1] = 0x00;
                    System.arraycopy(hpai, 0, body, 2, hpai.length);
                    byte[] disc = makeFrame(SVC_DISCONNECT_REQUEST, body);
                    sock.send(new DatagramPacket(disc, disc.length, remote));
                }
            } catch (Exception ignored) {
            } finally {
                sock.close();
            }
        }
        notifyStatus();
    }

    private void notifyStatus() {
        if (onStatus != null) {
            try {
                onStatus.accept(status());
            } catch (Exception ex) {
                LOG.log(Level.WARNING, "Error in tunnel status listener", ex);
            }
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
        return InetAddress.getLocalHost();
    }

    private static byte[] makeHpai(InetAddress ip, int port) {
        byte[] addr = ip.getAddress();
        if (addr.length != 4) {
            addr = new byte[] {0, 0, 0, 0};
        }
        return new byte[] {
                0x08, 0x01,
                addr[0], addr[1], addr[2], addr[3],
                (byte) ((port >> 8) & 0xFF),
                (byte) (port & 0xFF)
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
        running.set(false);
        disconnectQuietly();
        if (workerThread != null) {
            workerThread.interrupt();
        }
    }
}
