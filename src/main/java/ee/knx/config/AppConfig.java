package ee.knx.config;

import ee.knx.co2.Scd30SensorClient;
import ee.knx.http.HttpClients;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

public record AppConfig(
        String knxHost,
        int knxPort,
        String baosBaseUrl,
        Path secretFile,
        Path stateFile,
        String httpBind,
        int httpPort,
        int pollIntervalSeconds,
        String valloxHost,
        int valloxPort,
        int valloxPollSeconds,
        String shellyPlugUrl,
        int co2I2cBus,
        int co2PollSeconds,
        boolean demoMode
) {
    public static final String DEFAULT_SHELLY_PLUG_URL = "http://192.168.0.190";
    public static final int DEFAULT_CO2_I2C_BUS = Scd30SensorClient.DEFAULT_I2C_BUS;
    public static final int DEFAULT_CO2_POLL_SECONDS = 60;

    public AppConfig {
        knxHost = requireNonBlank(knxHost, "knxHost");
        validatePort(knxPort, "knxPort", false);
        baosBaseUrl = validateHttpUrl(baosBaseUrl, "baosBaseUrl");
        Objects.requireNonNull(secretFile, "secretFile must not be null");
        stateFile = stateFile != null ? stateFile : defaultStateFile(secretFile);
        httpBind = requireNonBlank(httpBind, "httpBind");
        validatePort(httpPort, "httpPort", true);
        pollIntervalSeconds = Math.max(5, pollIntervalSeconds);
        valloxHost = requireNonBlank(valloxHost, "valloxHost");
        validatePort(valloxPort, "valloxPort", false);
        valloxPollSeconds = Math.max(20, valloxPollSeconds);
        shellyPlugUrl = validateHttpUrl(
                (shellyPlugUrl == null || shellyPlugUrl.isBlank()) ? DEFAULT_SHELLY_PLUG_URL : shellyPlugUrl,
                "shellyPlugUrl");
        if (co2I2cBus < 0) {
            throw new IllegalArgumentException("co2I2cBus must be >= 0: " + co2I2cBus);
        }
        co2PollSeconds = Math.max(20, co2PollSeconds);
    }

    public AppConfig(
            String knxHost,
            int knxPort,
            String baosBaseUrl,
            Path secretFile,
            Path stateFile,
            String httpBind,
            int httpPort,
            int pollIntervalSeconds,
            String valloxHost,
            int valloxPort,
            int valloxPollSeconds,
            String shellyPlugUrl,
            boolean demoMode
    ) {
        this(knxHost, knxPort, baosBaseUrl, secretFile, stateFile,
                httpBind, httpPort, pollIntervalSeconds,
                valloxHost, valloxPort, valloxPollSeconds,
                shellyPlugUrl, DEFAULT_CO2_I2C_BUS, DEFAULT_CO2_POLL_SECONDS, demoMode);
    }

    public AppConfig(
            String knxHost,
            int knxPort,
            String baosBaseUrl,
            Path secretFile,
            Path stateFile,
            String httpBind,
            int httpPort,
            int pollIntervalSeconds,
            String valloxHost,
            int valloxPort,
            int valloxPollSeconds,
            boolean demoMode
    ) {
        this(knxHost, knxPort, baosBaseUrl, secretFile, stateFile,
                httpBind, httpPort, pollIntervalSeconds,
                valloxHost, valloxPort, valloxPollSeconds,
                DEFAULT_SHELLY_PLUG_URL, DEFAULT_CO2_I2C_BUS, DEFAULT_CO2_POLL_SECONDS, demoMode);
    }

    public AppConfig(
            String knxHost,
            int knxPort,
            String baosBaseUrl,
            Path secretFile,
            Path stateFile,
            String httpBind,
            int httpPort,
            int pollIntervalSeconds,
            boolean demoMode
    ) {
        this(knxHost, knxPort, baosBaseUrl, secretFile, stateFile,
                httpBind, httpPort, pollIntervalSeconds,
                "192.168.0.193", 80, 60, DEFAULT_SHELLY_PLUG_URL, demoMode);
    }

    public AppConfig(
            String knxHost,
            int knxPort,
            String baosBaseUrl,
            Path secretFile,
            String httpBind,
            int httpPort,
            int pollIntervalSeconds,
            boolean demoMode
    ) {
        this(knxHost, knxPort, baosBaseUrl, secretFile, defaultStateFile(secretFile),
                httpBind, httpPort, pollIntervalSeconds, demoMode);
    }

    public static AppConfig fromArgsAndEnv(String[] args) {
        String knxHost = env("KNX_HOST", "192.168.0.18");
        int knxPort = intEnv("KNX_TUNNEL_PORT", 3671);
        String baosBaseUrl = System.getenv("KNX_BAOS_URL");
        Path secretFile = resolveDefaultSecret(System.getenv("KNX_SECRET_FILE"));
        String stateEnv = System.getenv("KNX_STATE_FILE");
        Path stateFile = (stateEnv != null && !stateEnv.isBlank()) ? Path.of(stateEnv.trim()) : null;
        String httpBind = env("HTTP_BIND", "0.0.0.0");
        int httpPort = intEnv("HTTP_PORT", 80);
        int pollSeconds = intEnv("KNX_POLL_SECONDS", 300);
        String valloxHost = env("VALLOX_HOST", "192.168.0.193");
        int valloxPort = intEnv("VALLOX_PORT", 80);
        int valloxPollSeconds = intEnv("VALLOX_POLL_SECONDS", 60);
        String shellyPlugUrl = env("SHELLY_PLUG_URL", DEFAULT_SHELLY_PLUG_URL);
        int co2I2cBus = intEnv("CO2_I2C_BUS", DEFAULT_CO2_I2C_BUS);
        int co2PollSeconds = intEnv("CO2_POLL_SECONDS", DEFAULT_CO2_POLL_SECONDS);
        boolean demo = boolEnv("KNX_DEMO", false);

        for (int i = 0; i < args.length; i++) {
            String rawArg = args[i];
            String flag = rawArg;
            String inlineVal = null;
            if (rawArg.startsWith("--")) {
                int eq = rawArg.indexOf('=');
                if (eq > 0) {
                    flag = rawArg.substring(0, eq);
                    inlineVal = rawArg.substring(eq + 1);
                }
            }
            switch (flag) {
                case "--host" -> knxHost = requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag);
                case "--knx-port" -> knxPort = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--baos-url" -> baosBaseUrl = requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag);
                case "--secret" -> secretFile = parseSecretPath(readFlagValue(args, ++i, flag, inlineVal));
                case "--state-file" -> stateFile = Path.of(requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag));
                case "--bind" -> httpBind = requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag);
                case "--port", "--http-port" -> httpPort = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--poll-seconds" -> pollSeconds = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--vallox-host" -> valloxHost = requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag);
                case "--vallox-port" -> valloxPort = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--vallox-poll-seconds" -> valloxPollSeconds = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--shelly-url" -> shellyPlugUrl = requireNonBlank(readFlagValue(args, ++i, flag, inlineVal), flag);
                case "--co2-i2c-bus" -> co2I2cBus = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--co2-poll-seconds" -> co2PollSeconds = Integer.parseInt(readFlagValue(args, ++i, flag, inlineVal).trim());
                case "--demo" -> {
                    if (inlineVal != null) throw new IllegalArgumentException(flag + " does not accept a value");
                    demo = true;
                }
                case "--help", "-h" -> {
                    if (inlineVal != null) throw new IllegalArgumentException(flag + " does not accept a value");
                    printUsage();
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + rawArg + " (use --help)");
            }
            if (inlineVal != null) {
                i--;
            }
        }

        if (baosBaseUrl == null || baosBaseUrl.isBlank()) {
            baosBaseUrl = "http://" + knxHost.trim();
        }
        baosBaseUrl = HttpClients.normalizeBaseUrl(baosBaseUrl, null);

        if (stateFile == null) {
            stateFile = defaultStateFile(secretFile);
        }

        shellyPlugUrl = HttpClients.normalizeBaseUrl(shellyPlugUrl, DEFAULT_SHELLY_PLUG_URL);

        return new AppConfig(
                knxHost,
                knxPort,
                baosBaseUrl,
                secretFile,
                stateFile,
                httpBind,
                httpPort,
                pollSeconds,
                valloxHost,
                valloxPort,
                valloxPollSeconds,
                shellyPlugUrl,
                co2I2cBus,
                co2PollSeconds,
                demo
        );
    }

    private static Path defaultStateFile(Path secretFile) {
        if (secretFile != null && secretFile.getParent() != null) {
            return secretFile.getParent().resolve("knx-state.json");
        }
        return Path.of("knx-state.json");
    }

    public Path tempLogFile() {
        return stateSiblingFile("knx-temp-log.jsonl", "temps.jsonl");
    }

    public Path busStateFile() {
        return stateSiblingFile("knx-bus-state.json", "bus.json");
    }

    public Path coolingTimersFile() {
        return stateSiblingFile("cooling-timers.json", "cooling-timers.json");
    }

    public Path valloxTempTimersFile() {
        return stateSiblingFile("vallox-temp-timers.json", "vallox-temp-timers.json");
    }

    public Path settingsFile() {
        return stateSiblingFile("knx-settings.json", "settings.json");
    }

    public Path heatingStatsFile() {
        return stateSiblingFile("knx-heating-stats.json", "heating.json");
    }

    public Path heatingFinetuneStateFile() {
        return stateSiblingFile("knx-finetune-state.json", "finetune-state.json");
    }

    public Path heatingFinetuneHistoryFile() {
        return stateSiblingFile("knx-finetune-history.jsonl", "finetune-history.jsonl");
    }

    private Path stateSiblingFile(String standardName, String customSuffix) {
        if (stateFile == null || stateFile.getFileName() == null) {
            return Path.of(standardName);
        }
        String name = stateFile.getFileName().toString();
        if ("knx-state.json".equals(name)) {
            return stateFile.resolveSibling(standardName);
        }
        return stateFile.resolveSibling(name + "." + customSuffix);
    }

    private static Path resolveDefaultSecret(String envPath) {
        if (envPath != null && !envPath.isBlank()) {
            return Path.of(envPath.trim());
        }
        Path local = Path.of("secret.json");
        if (Files.exists(local)) {
            return local;
        }
        Path parent = Path.of("..", "secret.json");
        if (Files.exists(parent)) {
            return parent.normalize();
        }
        return local;
    }

    private static Path parseSecretPath(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("--secret path must not be blank");
        }
        return Path.of(raw.trim());
    }

    private static String readFlagValue(String[] args, int nextIdx, String flag, String inlineVal) {
        if (inlineVal != null) {
            return inlineVal;
        }
        if (nextIdx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[nextIdx];
    }

    private static String requireNonBlank(String val, String field) {
        if (val == null || val.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return val.trim();
    }

    private static void validatePort(int port, String field, boolean allowZero) {
        int min = allowZero ? 0 : 1;
        if (port < min || port > 65_535) {
            throw new IllegalArgumentException(field + " out of range " + min + "..65535: " + port);
        }
    }

    private static String validateHttpUrl(String rawUrl, String field) {
        String normalized = HttpClients.normalizeBaseUrl(rawUrl, null);
        URI uri;
        try {
            uri = URI.create(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid " + field + ": " + rawUrl, ex);
        }
        String scheme = uri.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException(field + " must be a valid http(s) URL with host: " + rawUrl);
        }
        return normalized;
    }

    private static String env(String key, String def) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? def : val.trim();
    }

    private static int intEnv(String key, int def) {
        String val = System.getenv(key);
        return (val == null || val.isBlank()) ? def : Integer.parseInt(val.trim());
    }

    private static boolean boolEnv(String key, boolean def) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            return def;
        }
        return val.equalsIgnoreCase("true") || val.equals("1") || val.equalsIgnoreCase("yes");
    }

    public static void printUsage() {
        System.out.println("""
                KNX Apartment Control (Java 21)
                Usage: java -jar knx-control.jar [options]

                Options:
                  --host <ip>            BAOS 777 IP address (default: 192.168.0.18, env: KNX_HOST)
                  --knx-port <port>      KNXnet/IP UDP port (default: 3671, env: KNX_TUNNEL_PORT)
                  --baos-url <url>       BAOS REST base URL (default: http://<host>, env: KNX_BAOS_URL)
                  --secret <path>        Path to secret.json (default: ./secret.json, env: KNX_SECRET_FILE)
                  --state-file <path>    Path to persisted bus-only state cache (default: knx-state.json, env: KNX_STATE_FILE)
                  --bind <ip>            HTTP bind address (default: 0.0.0.0, env: HTTP_BIND)
                  --port <port>          HTTP UI port (default: 80, env: HTTP_PORT)
                  --poll-seconds <sec>   BAOS REST poll interval (default: 300, env: KNX_POLL_SECONDS)
                  --vallox-host <ip>     Vallox 096 MV L IP address (default: 192.168.0.193, env: VALLOX_HOST)
                  --vallox-port <port>   Vallox WebSocket port (default: 80, env: VALLOX_PORT)
                  --vallox-poll-seconds  Vallox poll interval, min 20s (default: 60, env: VALLOX_POLL_SECONDS)
                  --shelly-url <url>     Shelly Plug S Gen3 URL (default: http://192.168.0.190, env: SHELLY_PLUG_URL)
                  --co2-i2c-bus <num>    SCD30 Linux I2C bus number (default: 1, env: CO2_I2C_BUS)
                  --co2-poll-seconds <s> SCD30 CO2 poll interval, min 20s (default: 60, env: CO2_POLL_SECONDS)
                  --demo                 Run with simulated KNX bus & BAOS gateway (env: KNX_DEMO=true)
                  -h, --help             Show this help
                """);
    }
}
