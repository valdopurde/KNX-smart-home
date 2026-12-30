package ee.knx.web;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import ee.knx.json.Json;
import ee.knx.service.ApartmentController;

import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pure HTTP request router dispatching static UI assets, SSE live streams, and REST route handlers
 * without binding a socket or managing an {@link com.sun.net.httpserver.HttpServer}.
 */
final class WebRouter {

    private static final Logger LOG = Logger.getLogger(WebRouter.class.getName());

    private final ApartmentController controller;
    private final SseHub sseHub;
    private final StaticAssetHandler staticAssets;
    private final KnxRoutes knxRoutes;
    private final ValloxRoutes valloxRoutes;
    private final TimerRoutes timerRoutes;

    WebRouter(ApartmentController controller, SseHub sseHub, StaticAssetHandler staticAssets) {
        this.controller = controller;
        this.sseHub = sseHub;
        this.staticAssets = staticAssets;
        this.knxRoutes = new KnxRoutes(
                controller.writeRouter(),
                controller.vacationModeService(),
                controller.heatingFinetuneService(),
                controller::refreshAll);
        this.valloxRoutes = new ValloxRoutes(controller.valloxService(), controller.co2AutoControlService());
        this.timerRoutes = new TimerRoutes(
                controller.timerService(), controller.valloxTempTimerService());
    }

    String uiHash() {
        return staticAssets.uiHash();
    }

    void dispatch(HttpExchange ex) {
        String path = ex.getRequestURI().getPath();
        if (path != null && path.startsWith("/api/")) {
            handleApi(ex);
        } else {
            staticAssets.handle(ex);
        }
    }

    void handleStatic(HttpExchange ex) {
        staticAssets.handle(ex);
    }

    void handleApi(HttpExchange ex) {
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
            client = reservation.activate(clientId, out, new SseHub.InitialEvent("state", initialStateJson));
        }
        if (client == null) {
            ex.close();
            return;
        }
        try {
            controller.reconcileJoinedSseClient(client, joining);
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
}
