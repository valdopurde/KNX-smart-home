package ee.knx.config;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AppConfigTest {

    @Test
    void parsesCliFlagsClampsPollIntervalAndResolvesDefaultStateFile() {
        AppConfig cfg = AppConfig.fromArgsAndEnv(new String[] {
                "--host", "10.0.0.10",
                "--knx-port", "3672",
                "--baos-url", "http://10.0.0.10:8088///",
                "--secret", "/etc/knx/secret.json",
                "--bind", "127.0.0.1",
                "--port", "9090",
                "--poll-seconds", "1",
                "--vallox-host", "10.0.0.50",
                "--vallox-port", "8081",
                "--vallox-poll-seconds", "5",
                "--co2-i2c-bus", "3",
                "--co2-poll-seconds", "5",
                "--demo"
        });

        assertEquals("10.0.0.10", cfg.knxHost());
        assertEquals(3672, cfg.knxPort());
        assertEquals("http://10.0.0.10:8088", cfg.baosBaseUrl());
        assertEquals(Path.of("/etc/knx/secret.json"), cfg.secretFile());
        assertEquals(Path.of("/etc/knx/knx-state.json"), cfg.stateFile());
        assertEquals("127.0.0.1", cfg.httpBind());
        assertEquals(9090, cfg.httpPort());
        assertEquals(5, cfg.pollIntervalSeconds(), "Poll interval must clamp to minimum 5s");
        assertEquals("10.0.0.50", cfg.valloxHost());
        assertEquals(8081, cfg.valloxPort());
        assertEquals(20, cfg.valloxPollSeconds(), "Vallox poll interval must clamp to minimum 20s");
        assertEquals(3, cfg.co2I2cBus());
        assertEquals(20, cfg.co2PollSeconds(), "CO2 poll interval must clamp to minimum 20s");
        assertTrue(cfg.demoMode());
    }

    @Test
    void supportsEqualsSyntaxForSecretFlagAndRejectsBlankSecret() {
        AppConfig cfg = AppConfig.fromArgsAndEnv(new String[] {
                "--secret=/opt/knx/my-secret.json"
        });
        assertEquals(Path.of("/opt/knx/my-secret.json"), cfg.secretFile());
        assertEquals(Path.of("/opt/knx/knx-state.json"), cfg.stateFile());
        assertEquals(80, cfg.httpPort());
        assertEquals(60, cfg.co2PollSeconds());

        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.fromArgsAndEnv(new String[] { "--secret=" }));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.fromArgsAndEnv(new String[] { "--secret", "   " }));
    }

    @Test
    void rejectsUnknownOrIncompleteCliArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.fromArgsAndEnv(new String[] { "--unknown-flag" }));
        assertThrows(IllegalArgumentException.class,
                () -> AppConfig.fromArgsAndEnv(new String[] { "--host" }));
    }
}
