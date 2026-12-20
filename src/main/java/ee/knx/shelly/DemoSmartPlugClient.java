package ee.knx.shelly;

import ee.knx.http.HttpClients;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * In-memory simulated Shelly Plug S Gen3 client for --demo mode and deterministic unit tests.
 */
public final class DemoSmartPlugClient implements SmartPlugClient {

    private record State(boolean output, double activePowerWatts, @Nullable IOException nextError) {}

    private final String baseUrl;
    private volatile State state = new State(true, 150.0, null);

    public DemoSmartPlugClient(@Nullable String baseUrl) {
        this.baseUrl = HttpClients.normalizeBaseUrl(baseUrl, ShellyPlugClient.DEFAULT_BASE_URL);
    }

    @Override
    public PlugStatus readStatus() throws IOException {
        State s = this.state;
        if (s.nextError() != null) {
            throw s.nextError();
        }
        return new PlugStatus(s.output(), s.output() ? s.activePowerWatts() : 0.0);
    }

    public void setPowerWatts(double watts) {
        double clamped = Math.max(0.0, watts);
        this.state = new State(clamped > 0.0, clamped, null);
    }

    public void setStatus(boolean output, double watts) {
        this.state = new State(output, Math.max(0.0, watts), null);
    }

    public void setError(@Nullable IOException error) {
        State cur = this.state;
        this.state = new State(cur.output(), cur.activePowerWatts(), error);
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }
}
