package ee.knx.shelly;

import java.io.IOException;

/**
 * In-memory simulated Shelly Plug S Gen3 client for --demo mode and deterministic unit tests.
 */
public final class DemoSmartPlugClient implements SmartPlugClient {

    private final String baseUrl;
    private volatile boolean output = true;
    private volatile double activePowerWatts = 150.0;
    private volatile IOException nextError = null;

    public DemoSmartPlugClient(String baseUrl) {
        String normalized = (baseUrl == null || baseUrl.isBlank()) ? ShellyPlugClient.DEFAULT_BASE_URL : baseUrl.trim();
        this.baseUrl = normalized.replaceAll("/+$", "");
    }

    @Override
    public PlugStatus readStatus() throws IOException {
        IOException err = this.nextError;
        if (err != null) {
            throw err;
        }
        return new PlugStatus(output, output ? activePowerWatts : 0.0);
    }

    public void setPowerWatts(double watts) {
        this.activePowerWatts = Math.max(0.0, watts);
        this.output = watts > 0.0;
        this.nextError = null;
    }

    public void setStatus(boolean output, double watts) {
        this.output = output;
        this.activePowerWatts = Math.max(0.0, watts);
        this.nextError = null;
    }

    public void setError(IOException error) {
        this.nextError = error;
    }

    @Override
    public String baseUrl() {
        return baseUrl;
    }
}
