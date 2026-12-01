package ee.knx;

import ee.knx.config.AppConfig;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import ee.knx.service.AppLog;
import ee.knx.web.SseHub;
import ee.knx.web.WebServer;

import java.io.PrintWriter;
import java.io.StringWriter;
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
        WebServer webServer;
        try {
            webServer = new WebServer(config.httpBind(), config.httpPort(), controller, sseHub);
        } catch (Throwable ex) {
            closeQuietly(log, "sseHub", sseHub);
            closeQuietly(log, "controller", controller);
            throw ex;
        }

        CountDownLatch shutdownLatch = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down KNX Apartment Control...");
            try {
                AppLog.global().setListener(null);
            } catch (Throwable ignored) {
            }
            // Close SSE clients first so active HTTP SSE handlers unblock before server.stop(1).
            closeQuietly(log, "sseHub", sseHub);
            closeQuietly(log, "webServer", webServer);
            closeQuietly(log, "controller", controller);
            shutdownLatch.countDown();
        }, "shutdown-hook"));

        try {
            controller.start();
            webServer.start();
        } catch (Throwable ex) {
            closeQuietly(log, "sseHub", sseHub);
            closeQuietly(log, "webServer", webServer);
            closeQuietly(log, "controller", controller);
            throw ex;
        }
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
                String line = String.format("%1$tF %1$tT [%2$-7s] %3$s - %4$s%n",
                        r.getMillis(),
                        r.getLevel().getName(),
                        AppLog.shortName(r.getLoggerName()),
                        formatMessage(r));
                Throwable thrown = r.getThrown();
                if (thrown == null) {
                    return line;
                }
                StringWriter sw = new StringWriter();
                sw.write(line);
                thrown.printStackTrace(new PrintWriter(sw));
                return sw.toString();
            }
        });
        root.addHandler(ch);
        root.addHandler(AppLog.global().createHandler());
    }

    private static void closeQuietly(Logger log, String name, AutoCloseable resource) {
        try {
            resource.close();
        } catch (Throwable ex) {
            log.log(Level.WARNING, "Error closing " + name + ": " + ex.getMessage(), ex);
        }
    }
}
