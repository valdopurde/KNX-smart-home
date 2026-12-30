package ee.knx.model;

import org.jspecify.annotations.Nullable;

/**
 * Immutable connection health snapshot shared across gateway and device clients.
 */
public record ConnectionState(boolean connected, @Nullable String lastError) {

    public static final ConnectionState INITIAL = new ConnectionState(false, null);
    public static final ConnectionState CONNECTED = new ConnectionState(true, null);

    public static ConnectionState disconnected(@Nullable String error) {
        return new ConnectionState(false, error);
    }
}
