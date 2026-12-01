package ee.knx.shelly;

import java.io.IOException;

/**
 * Read-only client for querying a Shelly Plug S Gen3 smart plug's live power consumption.
 */
public interface SmartPlugClient extends AutoCloseable {

    record PlugStatus(boolean output, double activePowerWatts) {}

    PlugStatus readStatus() throws IOException;

    String baseUrl();

    @Override
    default void close() {}
}
