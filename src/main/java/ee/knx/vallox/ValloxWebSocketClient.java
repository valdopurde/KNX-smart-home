package ee.knx.vallox;

import ee.knx.model.ConnectionState;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Minimal, zero-dependency RFC 6455 WebSocket client tailored for Vallox MV units (port 80).
 * Uses strict open -> single request -> close semantics with serialized socket access and
 * zero compression extensions, matching the Vallox embedded web server's requirements.
 */
public final class ValloxWebSocketClient implements ValloxClient {

    private static final int CONNECT_TIMEOUT_MS = 4_000;
    private static final int READ_TIMEOUT_MS = 5_000;
    private static final long MAX_MESSAGE_READ_NS = TimeUnit.MILLISECONDS.toNanos(10_000L);
    private static final int MAX_MESSAGE_BYTES = 131_072;
    private static final int MAX_HANDSHAKE_HEADER_BYTES = 8_192;
    private static final String WS_ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    interface Transport extends AutoCloseable {
        void connect(String host, int port, int connectTimeoutMs) throws IOException;

        InputStream inputStream() throws IOException;

        OutputStream outputStream() throws IOException;

        void setReadTimeout(int timeoutMs) throws IOException;

        @Override
        void close() throws IOException;
    }

    @FunctionalInterface
    interface TransportFactory {
        Transport create() throws IOException;
    }

    private final String host;
    private final int port;
    private final TransportFactory transportFactory;
    private final Object ioLock = new Object();
    private final SecureRandom random = new SecureRandom();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile @Nullable Transport activeTransport = null;
    private volatile ConnectionState connectionState = ConnectionState.INITIAL;

    public ValloxWebSocketClient(String host, int port) {
        this(host, port, SocketTransport::new);
    }

    ValloxWebSocketClient(String host, int port, TransportFactory transportFactory) {
        this.host = host;
        this.port = port;
        this.transportFactory = transportFactory;
    }

    @Override
    public String host() {
        return host;
    }

    @Override
    public int port() {
        return port;
    }

    @Override
    public ConnectionState connectionState() {
        return connectionState;
    }

    @Override
    public boolean isConnected() {
        return connectionState.connected();
    }

    @Override
    public @Nullable String lastError() {
        return connectionState.lastError();
    }

    @Override
    public ValloxProtocol.ValloxData readTables() throws IOException {
        synchronized (ioLock) {
            try {
                byte[] reply = exchangeLocked(ValloxProtocol.encodeReadTablesRequest());
                ValloxProtocol.ValloxData data = ValloxProtocol.decodeReadTablesResponse(reply);
                if (!closed.get()) {
                    this.connectionState = ConnectionState.CONNECTED;
                }
                return data;
            } catch (IOException ex) {
                String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                this.connectionState = ConnectionState.disconnected(err);
                throw ex;
            }
        }
    }

    @Override
    public void writeRegisters(Map<Integer, Integer> registerValues) throws IOException {
        synchronized (ioLock) {
            try {
                byte[] reply = exchangeLocked(ValloxProtocol.encodeWriteRequest(registerValues));
                ValloxProtocol.verifyWriteReply(reply);
                if (!closed.get()) {
                    this.connectionState = ConnectionState.CONNECTED;
                }
            } catch (IOException ex) {
                String err = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
                this.connectionState = ConnectionState.disconnected(err);
                throw ex;
            }
        }
    }

    @Override
    public void close() {
        closed.set(true);
        this.connectionState = ConnectionState.INITIAL;
        Transport transport = this.activeTransport;
        if (transport != null) {
            try {
                transport.close();
            } catch (IOException ignored) {
            }
        }
    }

    private byte[] exchangeLocked(byte[] requestPayload) throws IOException {
        if (closed.get()) {
            throw new IOException("Vallox WebSocket client is closed");
        }
        try (Transport transport = transportFactory.create()) {
            this.activeTransport = transport;
            if (closed.get()) {
                throw new IOException("Vallox WebSocket client is closed");
            }
            transport.connect(host, port, CONNECT_TIMEOUT_MS);
            long deadlineNs = System.nanoTime() + MAX_MESSAGE_READ_NS;
            updateSoTimeout(transport, deadlineNs);

            InputStream in = new BufferedInputStream(transport.inputStream(), 4096);
            OutputStream out = transport.outputStream();

            performHandshake(transport, in, out, deadlineNs);
            sendMaskedFrame(out, 0x02, requestPayload);
            byte[] response = readBinaryMessage(transport, in, out, deadlineNs);
            sendCloseQuietly(out);
            return response;
        } finally {
            this.activeTransport = null;
        }
    }

    private void performHandshake(Transport transport, InputStream in, OutputStream out, long deadlineNs) throws IOException {
        byte[] keyBytes = new byte[16];
        random.nextBytes(keyBytes);
        String wsKey = Base64.getEncoder().encodeToString(keyBytes);

        String hostHeader = (port == 80) ? host : (host + ":" + port);
        String req = "GET / HTTP/1.1\r\n"
                + "Host: " + hostHeader + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();

        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(256);
        int matchState = 0;
        while (headerBuf.size() < MAX_HANDSHAKE_HEADER_BYTES) {
            if (in.available() == 0) {
                updateSoTimeout(transport, deadlineNs);
            }
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Vallox closed connection during WebSocket handshake");
            }
            headerBuf.write(b);
            if ((matchState == 0 || matchState == 2) && b == '\r') {
                matchState++;
            } else if ((matchState == 1 || matchState == 3) && b == '\n') {
                matchState++;
                if (matchState == 4) {
                    break;
                }
            } else {
                matchState = (b == '\r') ? 1 : 0;
            }
        }
        if (matchState != 4) {
            throw new IOException("Vallox WebSocket handshake headers exceeded " + MAX_HANDSHAKE_HEADER_BYTES + " bytes");
        }
        String headers = headerBuf.toString(StandardCharsets.US_ASCII);
        String[] lines = headers.split("\r\n");
        String statusLine = lines.length > 0 ? lines[0] : headers;
        if (!statusLine.startsWith("HTTP/1.1 101")
                || (statusLine.length() > 12 && statusLine.charAt(12) != ' ')) {
            throw new IOException("Vallox WebSocket upgrade failed: " + statusLine);
        }
        boolean hasUpgrade = false;
        boolean hasConnection = false;
        String acceptHeader = null;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon <= 0) continue;
            String name = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = lines[i].substring(colon + 1).trim();
            if ("upgrade".equals(name) && val.toLowerCase(Locale.ROOT).contains("websocket")) {
                hasUpgrade = true;
            } else if ("connection".equals(name) && val.toLowerCase(Locale.ROOT).contains("upgrade")) {
                hasConnection = true;
            } else if ("sec-websocket-accept".equals(name)) {
                acceptHeader = val;
            }
        }
        if (!hasUpgrade || !hasConnection) {
            throw new IOException("Vallox WebSocket handshake missing Upgrade/Connection headers");
        }
        if (acceptHeader != null) {
            String expectedAccept = computeWebSocketAccept(wsKey);
            if (!expectedAccept.equals(acceptHeader)) {
                throw new IOException("Vallox WebSocket handshake Sec-WebSocket-Accept mismatch");
            }
        }
    }

    private void sendMaskedFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        int len = payload.length;
        int headerLen;
        if (len <= 125) {
            headerLen = 2 + 4;
        } else if (len <= 65535) {
            headerLen = 4 + 4;
        } else {
            throw new IllegalArgumentException("Payload too large: " + len);
        }
        byte[] frame = new byte[headerLen + len];
        int pos = 0;
        frame[pos++] = (byte) (0x80 | (opcode & 0x0F));
        if (len <= 125) {
            frame[pos++] = (byte) (0x80 | len);
        } else {
            frame[pos++] = (byte) (0x80 | 126);
            frame[pos++] = (byte) ((len >> 8) & 0xFF);
            frame[pos++] = (byte) (len & 0xFF);
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        System.arraycopy(mask, 0, frame, pos, 4);
        pos += 4;
        for (int i = 0; i < len; i++) {
            frame[pos + i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        out.write(frame);
        out.flush();
    }

    private byte[] readBinaryMessage(Transport transport, InputStream in, OutputStream out, long deadlineNs) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream(ValloxProtocol.READ_TABLES_BYTE_LEN);
        boolean collecting = false;

        while (true) {
            if (System.nanoTime() >= deadlineNs) {
                throw new IOException("Timed out reading complete Vallox WebSocket message");
            }
            int b0 = readByte(transport, in, deadlineNs);
            int b1 = readByte(transport, in, deadlineNs);
            if ((b0 & 0x70) != 0) {
                throw new IOException("Unsupported WebSocket RSV bits from Vallox: 0x" + Integer.toHexString(b0 & 0x70));
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            if (masked) {
                throw new IOException("Vallox server sent masked WebSocket frame");
            }
            long len = b1 & 0x7F;
            if (len == 126) {
                len = ((readByte(transport, in, deadlineNs) & 0xFF) << 8) | (readByte(transport, in, deadlineNs) & 0xFF);
            } else if (len == 127) {
                long l = 0;
                for (int i = 0; i < 8; i++) {
                    l = (l << 8) | (readByte(transport, in, deadlineNs) & 0xFF);
                }
                len = l;
            }
            if (len < 0 || len > MAX_MESSAGE_BYTES) {
                throw new IOException("Invalid Vallox WebSocket frame length: " + len);
            }
            if (opcode >= 0x08 && (!fin || len > 125)) {
                throw new IOException("Invalid WebSocket control frame from Vallox"
                        + " (opcode=" + opcode + ", fin=" + fin + ", len=" + len + ")");
            }
            byte[] payload = readFully(transport, in, (int) len, deadlineNs);

            if (opcode == 0x08) { // Close
                throw new EOFException("Vallox closed WebSocket before sending reply");
            } else if (opcode == 0x09) { // Ping -> Pong
                sendMaskedFrame(out, 0x0A, payload);
            } else if (opcode == 0x0A) { // Pong -> ignore
                continue;
            } else if (opcode == 0x02) {
                if (collecting) {
                    throw new IOException("Unexpected new binary frame while fragmented Vallox message is in progress");
                }
                collecting = true;
                if (message.size() + payload.length > MAX_MESSAGE_BYTES) {
                    throw new IOException("Vallox WebSocket message exceeds " + MAX_MESSAGE_BYTES + " bytes");
                }
                message.write(payload);
                if (fin) {
                    return message.toByteArray();
                }
            } else if (opcode == 0x00 && collecting) {
                if (message.size() + payload.length > MAX_MESSAGE_BYTES) {
                    throw new IOException("Vallox WebSocket fragmented message exceeds " + MAX_MESSAGE_BYTES + " bytes");
                }
                message.write(payload);
                if (fin) {
                    return message.toByteArray();
                }
            } else {
                throw new IOException("Unexpected WebSocket opcode from Vallox: 0x" + Integer.toHexString(opcode)
                        + (collecting ? " during fragmented message" : ""));
            }
        }
    }

    private void sendCloseQuietly(OutputStream out) {
        try {
            sendMaskedFrame(out, 0x08, new byte[0]);
        } catch (IOException ignored) {
        }
    }

    private static void updateSoTimeout(Transport transport, long deadlineNs) throws IOException {
        long remainingNs = deadlineNs - System.nanoTime();
        if (remainingNs <= 0) {
            throw new IOException("Timed out reading complete Vallox WebSocket message");
        }
        int timeoutMs = (int) Math.min(READ_TIMEOUT_MS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
        transport.setReadTimeout(timeoutMs);
    }

    private static String computeWebSocketAccept(String wsKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] digest = sha1.digest((wsKey + WS_ACCEPT_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 unavailable", ex);
        }
    }

    private static int readByte(Transport transport, InputStream in, long deadlineNs) throws IOException {
        if (in.available() == 0) {
            updateSoTimeout(transport, deadlineNs);
        }
        int b = in.read();
        if (b < 0) {
            throw new EOFException("Unexpected EOF from Vallox socket");
        }
        return b;
    }

    private static byte[] readFully(Transport transport, InputStream in, int length, long deadlineNs) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            if (in.available() == 0) {
                updateSoTimeout(transport, deadlineNs);
            }
            int n = in.read(buf, off, length - off);
            if (n < 0) {
                throw new EOFException("Unexpected EOF after " + off + "/" + length + " bytes");
            }
            off += n;
        }
        return buf;
    }

    private static final class SocketTransport implements Transport {
        private final Socket socket = new Socket();

        @Override
        public void connect(String host, int port, int connectTimeoutMs) throws IOException {
            socket.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            socket.setTcpNoDelay(true);
        }

        @Override
        public InputStream inputStream() throws IOException {
            return socket.getInputStream();
        }

        @Override
        public OutputStream outputStream() throws IOException {
            return socket.getOutputStream();
        }

        @Override
        public void setReadTimeout(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
