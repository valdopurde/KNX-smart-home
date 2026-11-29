package ee.knx.config;

import java.nio.file.Files;
import java.nio.file.Path;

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
        boolean demoMode
) {
    public static final String DEFAULT_SHELLY_PLUG_URL = "http://192.168.0.190";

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
                DEFAULT_SHELLY_PLUG_URL, demoMode);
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
        int httpPort = intEnv("HTTP_PORT", 8080);
        int pollSeconds = intEnv("KNX_POLL_SECONDS", 300);
        String valloxHost = env("VALLOX_HOST", "192.168.0.193");
        int valloxPort = intEnv("VALLOX_PORT", 80);
        int valloxPollSeconds = intEnv("VALLOX_POLL_SECONDS", 60);
        String shellyPlugUrl = env("SHELLY_PLUG_URL", DEFAULT_SHELLY_PLUG_URL);
        boolean demo = boolEnv("KNX_DEMO", false);

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.startsWith("--secret=")) {
                secretFile = parseSecretPath(arg.substring("--secret=".length()));
                continue;
            }
            switch (arg) {
                case "--host" -> knxHost = nextArg(args, ++i, arg);
                case "--knx-port" -> knxPort = Integer.parseInt(nextArg(args, ++i, arg));
                case "--baos-url" -> baosBaseUrl = nextArg(args, ++i, arg);
                case "--secret" -> secretFile = parseSecretPath(nextArg(args, ++i, arg));
                case "--state-file" -> stateFile = Path.of(nextArg(args, ++i, arg));
                case "--bind" -> httpBind = nextArg(args, ++i, arg);
                case "--port", "--http-port" -> httpPort = Integer.parseInt(nextArg(args, ++i, arg));
                case "--poll-seconds" -> pollSeconds = Integer.parseInt(nextArg(args, ++i, arg));
                case "--vallox-host" -> valloxHost = nextArg(args, ++i, arg);
                case "--vallox-port" -> valloxPort = Integer.parseInt(nextArg(args, ++i, arg));
                case "--vallox-poll-seconds" -> valloxPollSeconds = Integer.parseInt(nextArg(args, ++i, arg));
                case "--shelly-url" -> shellyPlugUrl = nextArg(args, ++i, arg);
                case "--demo" -> demo = true;
                case "--help", "-h" -> {
                    printUsage();
                    System.exit(0);
                }
                default -> throw new IllegalArgumentException("Unknown argument: " + arg + " (use --help)");
            }
        }

        if (baosBaseUrl == null || baosBaseUrl.isBlank()) {
            baosBaseUrl = "http://" + knxHost;
        }
        baosBaseUrl = baosBaseUrl.replaceAll("/+$", "");

        if (stateFile == null) {
            stateFile = defaultStateFile(secretFile);
        }

        shellyPlugUrl = shellyPlugUrl.replaceAll("/+$", "");

        if (pollSeconds < 5) {
            pollSeconds = 5;
        }
        if (valloxPollSeconds < 20) {
            valloxPollSeconds = 20;
        }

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
        if (stateFile == null) {
            return Path.of("knx-temp-log.json");
        }
        String name = stateFile.getFileName().toString();
        if ("knx-state.json".equals(name)) {
            return stateFile.resolveSibling("knx-temp-log.json");
        }
        return stateFile.resolveSibling(name + ".temps.json");
    }

    private static Path resolveDefaultSecret(String envPath) {
        if (envPath != null && !envPath.isBlank()) {
            return Path.of(envPath);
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

    private static String nextArg(String[] args, int idx, String flag) {
        if (idx >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[idx];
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
                  --port <port>          HTTP UI port (default: 8080, env: HTTP_PORT)
                  --poll-seconds <sec>   BAOS REST poll interval (default: 300, env: KNX_POLL_SECONDS)
                  --vallox-host <ip>     Vallox 096 MV L IP address (default: 192.168.0.193, env: VALLOX_HOST)
                  --vallox-port <port>   Vallox WebSocket port (default: 80, env: VALLOX_PORT)
                  --vallox-poll-seconds  Vallox poll interval, min 20s (default: 60, env: VALLOX_POLL_SECONDS)
                  --shelly-url <url>     Shelly Plug S Gen3 URL (default: http://192.168.0.190, env: SHELLY_PLUG_URL)
                  --demo                 Run with simulated KNX bus & BAOS gateway (env: KNX_DEMO=true)
                  -h, --help             Show this help
                """);
    }
}
