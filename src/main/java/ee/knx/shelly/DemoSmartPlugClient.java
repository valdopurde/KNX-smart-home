package ee.knx.shelly;

import ee.knx.http.HttpClients;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * In-memory simulated Shelly Plug S Gen3 client for --demo mode and deterministic unit tests.
 */
public final class DemoSmartPlugClient implements SmartPlugClient {

    private sealed interface State permits State.Reading, State.Failure {
        record Reading(boolean output, double activePowerWatts) implements State {}

        record Failure(IOException error) implements State {}
    }

    private final String baseUrl;
    private volatile State state = new State.Reading(true, 150.0);

    public DemoSmartPlugClient(@Nullable String baseUrl) {
        this.baseUrl = HttpClients.normalizeBaseUrl(baseUrl, ShellyPlugClient.DEFAULT_BASE_URL);
    }

    @Override
    public PlugStatus readStatus() throws IOException {
        return switch (this.state) {
            case State.Failure f -> throw f.error();
            case State.Reading r -> new PlugStatus(r.output(), r.output() ? r.activePowerWatts() : 0.0);
        };
    }

    public void setPowerWatts(double watts) {
        double clamped = Math.max(0.0, watts);
        this.state = new State.Reading(clamped > 0.0, clamped);
    }

    public void setStatus(boolean output, double watts) {
        this.state = new State.Reading(output, Math.max(0.0, watts));
    }

    public void setError(IOException error) {
        this.state = new State.Failure(error);
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }
}
