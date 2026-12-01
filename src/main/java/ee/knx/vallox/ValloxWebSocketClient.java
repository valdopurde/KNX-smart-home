package ee.knx.vallox;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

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

    private final String host;
    private final int port;
    private final Object ioLock = new Object();
    private final SecureRandom random = new SecureRandom();

    private volatile boolean connected = false;
    private volatile String lastError = null;

    public ValloxWebSocketClient(String host, int port) {
        this.host = host;
        this.port = port;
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
    public boolean isConnected() {
        return connected;
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public ValloxProtocol.ValloxData readTables() throws IOException {
        synchronized (ioLock) {
            try {
                byte[] reply = exchangeLocked(ValloxProtocol.encodeReadTablesRequest());
                ValloxProtocol.ValloxData data = ValloxProtocol.decodeReadTablesResponse(reply);
                this.connected = true;
                this.lastError = null;
                return data;
            } catch (IOException ex) {
                this.connected = false;
                this.lastError = ex.getMessage();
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
                this.connected = true;
                this.lastError = null;
            } catch (IOException ex) {
                this.connected = false;
                this.lastError = ex.getMessage();
                throw ex;
            }
        }
    }

    private byte[] exchangeLocked(byte[] requestPayload) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(READ_TIMEOUT_MS);
            socket.setTcpNoDelay(true);

            InputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
            OutputStream out = socket.getOutputStream();

            performHandshake(in, out);
            sendMaskedFrame(out, 0x02, requestPayload);
            byte[] response = readBinaryMessage(in, out);
            sendCloseQuietly(out);
            return response;
        }
    }

    private void performHandshake(InputStream in, OutputStream out) throws IOException {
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
        int lineEnd = headers.indexOf("\r\n");
        String statusLine = lineEnd > 0 ? headers.substring(0, lineEnd) : headers;
        if (!statusLine.contains(" 101 ")) {
            throw new IOException("Vallox WebSocket upgrade failed: " + statusLine);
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

    private byte[] readBinaryMessage(InputStream in, OutputStream out) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream(ValloxProtocol.READ_TABLES_BYTE_LEN);
        boolean collecting = false;
        long deadlineNs = System.nanoTime() + MAX_MESSAGE_READ_NS;

        while (true) {
            if (System.nanoTime() > deadlineNs) {
                throw new IOException("Timed out reading complete Vallox WebSocket message");
            }
            int b0 = in.read();
            if (b0 < 0) {
                throw new EOFException("Unexpected EOF reading Vallox WebSocket frame");
            }
            int b1 = in.read();
            if (b1 < 0) {
                throw new EOFException("Unexpected EOF reading Vallox WebSocket length");
            }
            if ((b0 & 0x70) != 0) {
                throw new IOException("Unsupported WebSocket RSV bits from Vallox: 0x" + Integer.toHexString(b0 & 0x70));
            }
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = ((readByte(in) & 0xFF) << 8) | (readByte(in) & 0xFF);
            } else if (len == 127) {
                long l = 0;
                for (int i = 0; i < 8; i++) {
                    l = (l << 8) | (readByte(in) & 0xFF);
                }
                len = l;
            }
            if (len < 0 || len > MAX_MESSAGE_BYTES) {
                throw new IOException("Invalid Vallox WebSocket frame length: " + len);
            }
            if (opcode >= 0x08 && (!fin || len > 125)) {
                throw new IOException("Invalid WebSocket control frame from Vallox (opcode=" + opcode + ", fin=" + fin + ", len=" + len + ")");
            }
            byte[] mask = null;
            if (masked) {
                mask = readFully(in, 4);
            }
            byte[] payload = readFully(in, (int) len);
            if (masked && mask != null) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
            }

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
            }
        }
    }

    private void sendCloseQuietly(OutputStream out) {
        try {
            sendMaskedFrame(out, 0x08, new byte[0]);
        } catch (IOException ignored) {
        }
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) {
            throw new EOFException("Unexpected EOF from Vallox socket");
        }
        return b;
    }

    private static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buf = new byte[length];
        int off = 0;
        while (off < length) {
            int n = in.read(buf, off, length - off);
            if (n < 0) {
                throw new EOFException("Unexpected EOF after " + off + "/" + length + " bytes");
            }
            off += n;
        }
        return buf;
    }
}
