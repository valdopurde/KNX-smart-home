package ee.knx.vallox;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class ValloxWebSocketClientTest {

    private static final int PIPE_BUFFER_BYTES = 16 * 1024;

    @Test
    void exchangesMinimalRfc6455ReadTablesAndWriteExtraTimerFrames() throws Exception {
        AtomicReference<List<String>> capturedHeaders = new AtomicReference<>();
        AtomicReference<byte[]> capturedWritePayload = new AtomicReference<>();
        AtomicReference<Throwable> serverErr = new AtomicReference<>();

        InMemoryServer server = new InMemoryServer();
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                // Connection 1: READ_TABLES (also sends a Ping before the 1410-byte reply)
                try (PeerConnection s = server.accept()) {
                    capturedHeaders.set(acceptHandshake(s));
                    byte[] req = readClientBinaryFrame(s.in());
                    assertArrayEquals(ValloxProtocol.encodeReadTablesRequest(), req);

                    // Send server Ping frame (0x89, len=2) -> client must answer Pong and continue reading
                    OutputStream out = s.out();
                    out.write(new byte[] {(byte) 0x89, 0x02, 0x4F, 0x4B});
                    out.flush();

                    // Read client's Pong (0x8A)
                    int pongOp = s.in().read() & 0x0F;
                    assertEquals(0x0A, pongOp);
                    int pongLen = s.in().read() & 0x7F;
                    s.in().readNBytes(4 + pongLen);

                    // Send 1410-byte READ_TABLES response (extended 16-bit WebSocket length = 126)
                    ByteBuffer buf = ByteBuffer.allocate(ValloxProtocol.READ_TABLES_BYTE_LEN).order(ByteOrder.BIG_ENDIAN);
                    short[] words = new short[ValloxProtocol.READ_TABLES_WORD_COUNT];
                    words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_EXTRA_TIMER)] = 25;
                    words[ValloxProtocol.calculateOffset(ValloxProtocol.A_CYC_CELL_STATE)] = ValloxProtocol.CELL_HEAT_RECOVERY;
                    for (short w : words) {
                        buf.putShort(w);
                    }
                    sendServerBinaryFrame(out, buf.array());
                }

                // Connection 2: WRITE_DATA (setExtraTimer 25)
                try (PeerConnection s = server.accept()) {
                    acceptHandshake(s);
                    capturedWritePayload.set(readClientBinaryFrame(s.in()));
                    byte[] ack = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
                            .putShort((short) 2).putShort((short) ValloxProtocol.REPLY_ACK).putShort((short) 247)
                            .array();
                    sendServerBinaryFrame(s.out(), ack);
                }
            } catch (Throwable t) {
                serverErr.set(t);
            }
        });

        try (ValloxWebSocketClient client = new ValloxWebSocketClient("vallox.test", 80, server.clientFactory())) {
            ValloxProtocol.ValloxData data = client.readTables();
            assertTrue(client.isConnected());
            assertNull(client.lastError());
            assertEquals(25, data.extraTimerMinutes());

            // Handshake must NOT send compression extensions
            List<String> hdrs = capturedHeaders.get();
            assertNotNull(hdrs);
            assertTrue(hdrs.stream().noneMatch(h -> h.toLowerCase().contains("sec-websocket-extensions")));

            client.setExtraTimer(25);
            ByteBuffer le = ByteBuffer.wrap(capturedWritePayload.get()).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals(4, le.getShort() & 0xFFFF);
            assertEquals(ValloxProtocol.CMD_WRITE_DATA, le.getShort() & 0xFFFF);
            assertEquals(ValloxProtocol.A_CYC_EXTRA_TIMER, le.getShort() & 0xFFFF);
            assertEquals(25, le.getShort() & 0xFFFF);
        }
        serverThread.join(3000);
        assertFalse(serverThread.isAlive(), "Mock Vallox server thread should have terminated");
        assertNull(serverErr.get(), "Mock Vallox server thread failed");
    }

    @Test
    void rejectsUnexpectedOpcodeAndMaskedServerFrameAndClosedClient() throws Exception {
        InMemoryServer server = new InMemoryServer();
        Thread serverThread = Thread.ofVirtual().start(() -> {
            try {
                // Connection 1: send unexpected text frame (0x81)
                try (PeerConnection s = server.accept()) {
                    acceptHandshake(s);
                    readClientBinaryFrame(s.in());
                    OutputStream out = s.out();
                    out.write(new byte[] {(byte) 0x81, 0x02, 'h', 'i'});
                    out.flush();
                }
                // Connection 2: send masked server binary frame (forbidden by RFC 6455 §5.1)
                try (PeerConnection s = server.accept()) {
                    acceptHandshake(s);
                    readClientBinaryFrame(s.in());
                    OutputStream out = s.out();
                    out.write(new byte[] {(byte) 0x82, (byte) 0x82, 0x01, 0x02, 0x03, 0x04, 0x00, 0x00});
                    out.flush();
                }
            } catch (Throwable ignored) {
            }
        });

        ValloxWebSocketClient client = new ValloxWebSocketClient("vallox.test", 80, server.clientFactory());
        try (client) {
            Exception ex1 = assertThrows(IOException.class, client::readTables);
            assertTrue(ex1.getMessage().contains("Unexpected WebSocket opcode"), ex1.getMessage());

            Exception ex2 = assertThrows(IOException.class, client::readTables);
            assertTrue(ex2.getMessage().contains("masked"), ex2.getMessage());
        }
        assertThrows(IOException.class, client::readTables);
        serverThread.join(3000);
    }

    private static List<String> acceptHandshake(PeerConnection s) throws Exception {
        BufferedReader reader = new BufferedReader(new InputStreamReader(s.in(), StandardCharsets.US_ASCII));
        List<String> headers = new ArrayList<>();
        String line;
        while ((line = reader.readLine()) != null && !line.isEmpty()) {
            headers.add(line);
        }
        String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n\r\n";
        s.out().write(resp.getBytes(StandardCharsets.US_ASCII));
        s.out().flush();
        return headers;
    }

    private static byte[] readClientBinaryFrame(InputStream in) throws Exception {
        int b0 = in.read();
        int b1 = in.read();
        assertEquals(0x82, b0 & 0xFF);
        assertTrue((b1 & 0x80) != 0, "Client frames must be masked per RFC 6455");
        int len = b1 & 0x7F;
        byte[] mask = in.readNBytes(4);
        byte[] payload = in.readNBytes(len);
        for (int i = 0; i < len; i++) {
            payload[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        return payload;
    }

    private static void sendServerBinaryFrame(OutputStream out, byte[] payload) throws Exception {
        ByteArrayOutputStream frame = new ByteArrayOutputStream(payload.length + 4);
        frame.write(0x82);
        if (payload.length <= 125) {
            frame.write(payload.length);
        } else {
            frame.write(126);
            frame.write((payload.length >> 8) & 0xFF);
            frame.write(payload.length & 0xFF);
        }
        frame.write(payload);
        out.write(frame.toByteArray());
        out.flush();
    }

    private static final class InMemoryServer {
        private final BlockingQueue<PeerConnection> pending = new LinkedBlockingQueue<>();

        ValloxWebSocketClient.TransportFactory clientFactory() {
            return () -> {
                PipedOutputStream clientOut = new PipedOutputStream();
                PipedInputStream serverIn = new PipedInputStream(clientOut, PIPE_BUFFER_BYTES);
                PipedOutputStream serverOut = new PipedOutputStream();
                PipedInputStream clientIn = new PipedInputStream(serverOut, PIPE_BUFFER_BYTES);
                PeerConnection serverPeer = new PeerConnection(serverIn, serverOut);
                return new ValloxWebSocketClient.Transport() {
                    @Override
                    public void connect(String host, int port, int connectTimeoutMs) {
                        pending.add(serverPeer);
                    }

                    @Override
                    public InputStream inputStream() {
                        return clientIn;
                    }

                    @Override
                    public OutputStream outputStream() {
                        return clientOut;
                    }

                    @Override
                    public void setReadTimeout(int timeoutMs) {
                        // No socket timeout needed for in-memory pipes.
                    }

                    @Override
                    public void close() throws IOException {
                        try {
                            clientOut.close();
                        } finally {
                            clientIn.close();
                        }
                    }
                };
            };
        }

        PeerConnection accept() throws InterruptedException, IOException {
            PeerConnection conn = pending.poll(3, TimeUnit.SECONDS);
            if (conn == null) {
                throw new IOException("Timed out waiting for in-memory client connection");
            }
            return conn;
        }
    }

    private record PeerConnection(InputStream in, OutputStream out) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            try {
                out.close();
            } finally {
                in.close();
            }
        }
    }
}
