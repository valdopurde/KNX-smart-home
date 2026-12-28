package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Lightweight embedded Java 21 HTTP server using virtual threads.
 * Dispatches static UI assets, SSE live streams, and domain REST route handlers.
 */
public final class WebServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WebServer.class.getName());

    private final @Nullable HttpServer server;
    private final ExecutorService executor;
    private final ApartmentController controller;
    private final SseHub sseHub;
    private final StaticAssetHandler staticAssets;
    private final KnxRoutes knxRoutes;
    private final ValloxRoutes valloxRoutes;
    private final TimerRoutes timerRoutes;

    public WebServer(String bindAddress, int port, ApartmentController controller, SseHub sseHub) throws IOException {
        this(controller, sseHub, HttpServer.create(new InetSocketAddress(bindAddress, port), 0));
    }

    static WebServer createInMemory(ApartmentController controller, SseHub sseHub) throws IOException {
        return new WebServer(controller, sseHub, null);
    }

    private WebServer(ApartmentController controller, SseHub sseHub, @Nullable HttpServer server) throws IOException {
        this.controller = controller;
        this.sseHub = sseHub;
        this.staticAssets = new StaticAssetHandler();
        this.controller.setUiHash(this.staticAssets.uiHash());
        this.knxRoutes = new KnxRoutes(
                controller.writeRouter(),
                controller.vacationModeService(),
                controller.heatingFinetuneService(),
                controller::refreshAll);
        this.valloxRoutes = new ValloxRoutes(controller.valloxService(), controller.co2AutoControlService());
        this.timerRoutes = new TimerRoutes(
                controller.timerService(), controller.valloxTempTimerService());

        this.server = server;
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        if (this.server != null) {
            this.server.setExecutor(executor);
            this.server.createContext("/api/", this::handleApi);
            this.server.createContext("/", staticAssets::handle);
        }
    }

    void dispatch(HttpExchange ex) {
        String path = ex.getRequestURI().getPath();
        if (path != null && path.startsWith("/api/")) {
            handleApi(ex);
        } else {
            staticAssets.handle(ex);
        }
    }

    public String uiHash() {
        return staticAssets.uiHash();
    }

    public void start() {
        if (server == null) {
            return;
        }
        server.start();
        InetSocketAddress addr = server.getAddress();
        LOG.info("KNX Control UI listening on http://" + addr.getHostString() + ":" + addr.getPort());
    }

    public int port() {
        return server != null ? server.getAddress().getPort() : -1;
    }

    private void handleApi(HttpExchange ex) {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getPath();
        try {
            if ("GET".equals(method) && "/api/state".equals(path)) {
                boolean slim = "1".equals(HttpIO.queryParam(ex, "slim"))
                        || "true".equalsIgnoreCase(HttpIO.queryParam(ex, "slim"));
                if (slim) {
                    long sinceTempRev = HttpIO.parseLongQueryParam(ex, "tempRev", 0L);
                    String clientBootId = HttpIO.sanitizeClientId(HttpIO.queryParam(ex, "bootId"));
                    HttpIO.sendJson(ex, 200, controller.sseInitialSnapshot(clientBootId, sinceTempRev));
                } else {
                    HttpIO.sendJson(ex, 200, controller.snapshot());
                }
                return;
            }
            if ("GET".equals(method) && "/api/logs".equals(path)) {
                long tgSeq = HttpIO.parseLongQueryParam(ex, "tgSeq", 0L);
                long vxSeq = HttpIO.parseLongQueryParam(ex, "vxSeq", 0L);
                long co2Seq = HttpIO.parseLongQueryParam(ex, "co2Seq", 0L);
                long appSeq = HttpIO.parseLongQueryParam(ex, "appSeq", 0L);
                HttpIO.sendJson(ex, 200, controller.logsSnapshot(tgSeq, vxSeq, co2Seq, appSeq));
                return;
            }
            if ("GET".equals(method) && "/api/events".equals(path)) {
                handleSse(ex);
                return;
            }
            if ("POST".equals(method) && "/api/events/close".equals(path)) {
                String cid = HttpIO.sanitizeClientId(HttpIO.queryParam(ex, "cid"));
                boolean closed = cid != null && sseHub.unregisterById(cid);
                HttpIO.sendJson(ex, 200, Map.of("ok", true, "closed", closed));
                return;
            }
            if ("GET".equals(method) && "/api/health".equals(path)) {
                HttpIO.sendJson(ex, 200, Map.of("status", "ok"));
                return;
            }
            if (valloxRoutes.handle(ex, method, path)) {
                return;
            }
            if (knxRoutes.handle(ex, method, path)) {
                return;
            }
            if (timerRoutes.handle(ex, method, path)) {
                return;
            }
            HttpIO.sendError(ex, 404, "Endpoint not found: " + method + " " + path);
        } catch (IllegalArgumentException iae) {
            HttpIO.sendError(ex, 400, iae.getMessage());
        } catch (IOException ioe) {
            LOG.log(Level.WARNING, "API I/O error on " + method + " " + path + ": " + ioe.getMessage());
            HttpIO.sendError(ex, 502, ioe.getMessage() != null ? ioe.getMessage() : "Gateway communication error");
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Unexpected API error on " + method + " " + path, e);
            HttpIO.sendError(ex, 500, "Internal server error");
        }
    }

    private void handleSse(HttpExchange ex) throws IOException {
        SseHub.Reservation reservation = sseHub.tryReserve();
        if (reservation == null) {
            HttpIO.sendError(ex, 503, "Too many live SSE clients");
            return;
        }
        SseHub.Client client;
        ApartmentController.JoiningSseSnapshot joining;
        try (reservation) {
            // Build initial snapshot (state + full or cursor-delta 7-day temp/cell log, omitting unused Logs buffers)
            // BEFORE committing 200 headers so any error returns a clean HTTP error and frees the slot.
            long sinceTempRev = HttpIO.parseLongQueryParam(ex, "tempRev", 0L);
            String clientBootId = HttpIO.sanitizeClientId(HttpIO.queryParam(ex, "bootId"));
            joining = controller.prepareJoiningSseSnapshot(clientBootId, sinceTempRev);
            String initialStateJson = Json.stringify(joining.snapshot(), 8192);

            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", "text/event-stream; charset=utf-8");
            h.set("Cache-Control", "no-cache, no-transform");
            h.set("Connection", "keep-alive");
            h.set("X-Accel-Buffering", "no");
            ex.sendResponseHeaders(200, 0);

            OutputStream out = ex.getResponseBody();
            String clientId = HttpIO.sanitizeClientId(HttpIO.queryParam(ex, "cid"));
            client = reservation.activate(clientId, out, "state", initialStateJson);
        }
        if (client == null) {
            ex.close();
            return;
        }
        controller.reconcileJoinedSseClient(client, joining);
        try {
            client.awaitClose();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception ex2) {
            LOG.log(Level.FINE, "SSE connection ended: " + ex2.getMessage());
        } finally {
            sseHub.unregister(client);
            ex.close();
        }
    }

    @Override
    public void close() {
        if (server != null) {
            server.stop(1);
        }
        executor.shutdownNow();
    }
}
