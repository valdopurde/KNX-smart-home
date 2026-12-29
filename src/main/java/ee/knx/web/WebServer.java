package ee.knx.web;

import com.sun.net.httpserver.HttpServer;
import ee.knx.service.ApartmentController;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/**
 * Lightweight embedded Java 21 HTTP server using virtual threads, delegating request routing
 * to {@link WebRouter}.
 */
public final class WebServer implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(WebServer.class.getName());

    private final HttpServer server;
    private final ExecutorService executor;
    private final WebRouter router;

    public WebServer(String bindAddress, int port, ApartmentController controller, SseHub sseHub) throws IOException {
        this(bindAddress, port, controller, sseHub, new StaticAssetHandler());
    }

    public WebServer(
            String bindAddress,
            int port,
            ApartmentController controller,
            SseHub sseHub,
            StaticAssetHandler staticAssets
    ) throws IOException {
        this.router = new WebRouter(controller, sseHub, staticAssets);
        this.server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(executor);
        this.server.createContext("/api/", router::handleApi);
        this.server.createContext("/", router::handleStatic);
    }

    public String uiHash() {
        return router.uiHash();
    }

    public void start() {
        server.start();
        InetSocketAddress addr = server.getAddress();
        LOG.info("KNX Control UI listening on http://" + addr.getHostString() + ":" + addr.getPort());
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(1);
        executor.shutdownNow();
    }
}
