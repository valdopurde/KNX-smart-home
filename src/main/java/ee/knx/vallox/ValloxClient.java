package ee.knx.vallox;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.Map;

/**
 * Abstraction over Vallox 096 MV L register access for live WebSocket transport and test/demo simulation.
 */
public interface ValloxClient extends AutoCloseable {

    record ConnectionState(boolean connected, @Nullable String lastError) {
        public static final ConnectionState INITIAL = new ConnectionState(false, null);
        public static final ConnectionState CONNECTED = new ConnectionState(true, null);

        public static ConnectionState disconnected(@Nullable String error) {
            return new ConnectionState(false, error);
        }
    }

    ValloxProtocol.ValloxData readTables() throws IOException;

    void writeRegisters(Map<Integer, Integer> registerValues) throws IOException;

    default void setExtraTimer(int minutes) throws IOException {
        if (minutes < 0 || minutes > 65535) {
            throw new IllegalArgumentException("Extra timer minutes out of range: " + minutes);
        }
        writeRegisters(Map.of(ValloxProtocol.A_CYC_EXTRA_TIMER, minutes));
    }

    String host();

    int port();

    default ConnectionState connectionState() {
        return new ConnectionState(isConnected(), lastError());
    }

    boolean isConnected();

    @Nullable String lastError();

    @Override
    default void close() {}
}
