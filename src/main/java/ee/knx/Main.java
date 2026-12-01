package ee.knx;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import ee.knx.service.AppLog;
import ee.knx.web.SseHub;
import ee.knx.web.WebServer;

import java.util.concurrent.CountDownLatch;
import java.util.logging.ConsoleHandler;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Lite Java 21 web control panel for Weinzierl KNX IP BAOS 777.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        configureLogging();
        AppConfig config = AppConfig.fromArgsAndEnv(args);

        Logger log = Logger.getLogger(Main.class.getName());
        log.info("Starting KNX Apartment Control (mode=" + (config.demoMode() ? "DEMO" : "LIVE")
                + ", gateway=" + config.knxHost() + ":" + config.knxPort()
                + ", baos=" + config.baosBaseUrl()
                + ", vallox=" + config.valloxHost() + ":" + config.valloxPort()
                + ", shelly=" + config.shellyPlugUrl()
                + ", secret=" + config.secretFile()
                + ", http=" + config.httpBind() + ":" + config.httpPort() + ")");

        SseHub sseHub = new SseHub();
        AppLog.global().setListener(rec -> {
            if (sseHub.hasClients()) {
                sseHub.broadcast("appLog", Json.stringify(rec.toMap()));
            }
        });
        ApartmentController controller = new ApartmentController(config, sseHub);
        WebServer webServer = new WebServer(config.httpBind(), config.httpPort(), controller, sseHub);

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down KNX Apartment Control...");
            AppLog.global().setListener(null);
            sseHub.close();
            webServer.close();
            controller.close();
            shutdownLatch.countDown();
        }, "shutdown-hook"));

        controller.start();
        webServer.start();
        shutdownLatch.await();
    }

    private static void configureLogging() {
        Logger root = Logger.getLogger("");
        root.setLevel(Level.INFO);
        for (var h : root.getHandlers()) {
            root.removeHandler(h);
        }
        ConsoleHandler ch = new ConsoleHandler();
        ch.setLevel(Level.INFO);
        ch.setFormatter(new Formatter() {
            @Override
            public String format(LogRecord r) {
                return String.format("%1$tF %1$tT [%2$-7s] %3$s - %4$s%n",
                        r.getMillis(),
                        r.getLevel().getName(),
                        shortName(r.getLoggerName()),
                        formatMessage(r));
            }

            private String shortName(String name) {
                if (name == null) return "app";
                int idx = name.lastIndexOf('.');
                return idx >= 0 ? name.substring(idx + 1) : name;
            }
        });
        root.addHandler(ch);
        root.addHandler(AppLog.global().createHandler());
    }
}
