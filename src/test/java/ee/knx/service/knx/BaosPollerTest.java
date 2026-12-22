package ee.knx.service.knx;

import ee.knx.baos.BaosRestClient;
import ee.knx.knx.GaValueState;
import ee.knx.model.GroupAddressRegistry;
import ee.knx.service.history.RoomTemperatureLogService;
import ee.knx.service.timer.TimerService;
import ee.knx.service.vallox.ValloxService;
import ee.knx.vallox.DemoValloxClient;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BaosPollerTest {

    @FunctionalInterface
    interface RouteResponder {
        String respond(String method, String path) throws IOException;
    }

    @Test
    void retriesStructuredViewDiscoveryAfterTransientFailureAndIsolatesDeviceInfoFromTimers() throws Exception {
        Path secret = Files.createTempFile("baos-poller-secret-", ".json");
        try {
            Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

            AtomicInteger roomsCalls = new AtomicInteger();
            AtomicInteger deviceCalls = new AtomicInteger();
            AtomicInteger timerCalls = new AtomicInteger();

            HttpClient stubHttp = new StubHttpClient((method, path) -> switch (path) {
                case "/rest/login" -> "\"tok-1\"";
                case "/rest/logout" -> "";
                case "/rest/datapoints/descriptions" -> """
                        {"datapoints_descriptions":[
                          {"id":5,"datapoint_type":"9.001","communication_flags":{"is_transmit":true}}
                        ]}""";
                case "/rest/datapoints/addresses" -> """
                        {"datapoints_addresses":[
                          {"id":5,"addresses":["5/1/7"]}
                        ]}""";
                case "/rest/structured/views/rooms" -> {
                    if (roomsCalls.incrementAndGet() == 1) {
                        throw new IOException("Transient structured view error");
                    }
                    yield """
                            {"groups":[
                              {"id":1,"name":"Apartment 7"},
                              {"id":2,"name":"Sauna Bath","parent":1}
                            ]}""";
                }
                case "/rest/structured/functions" -> """
                        {"functions":[
                          {"id":1,"room":1,"function_datapoints":[1,2]},
                          {"id":2,"room":2,"function_datapoints":[4,5]}
                        ]}""";
                case "/rest/datapoints/values" -> """
                        {"datapoints_values":[{"id":5,"value":23.5}]}""";
                case "/rest/device" -> {
                    if (deviceCalls.incrementAndGet() == 1) {
                        throw new IOException("Transient device info error");
                    }
                    yield """
                            {"device":{"name":"BAOS 777","build_version":"1.0"}}""";
                }
                case "/rest/device/datetime" -> """
                        {"system_time":"2026-12-01 23:00:00","mode":"manual","timezone":"Europe/Tallinn"}""";
                case "/rest/serveritems/values" -> """
                        {"serveritems_values":[{"name":"BusConnectionState","value":true}]}""";
                case "/rest/timers" -> {
                    timerCalls.incrementAndGet();
                    yield """
                            {"timers":[
                              {"id":1,"enabled":true,"configuration":{
                                "description":"Bath Warm",
                                "trigger":{"type":"cron","parameters":{"day_of_week":"mon","hour":7,"minute":0,"second":35}},
                                "job":{"type":"set_datapoint_value","parameters":{"id":5,"value":24.0}}
                              }}
                            ]}""";
                }
                default -> throw new IOException("Unexpected path: " + path);
            });

            Map<String, GaValueState> states = new ConcurrentHashMap<>();
            for (var spec : GroupAddressRegistry.all()) {
                states.put(spec.ga(), new GaValueState());
            }
            Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
            Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
            TimerService timerService = new TimerService(false, discoveredWriteDp, () -> {});
            RoomTemperatureLogService tempLog = RoomTemperatureLogService.inMemory();
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);

            try (ValloxService cooling = new ValloxService(vallox, states, discoveredRoomNames, () -> {});
                 BaosRestClient client = new BaosRestClient("http://127.0.0.1", secret, stubHttp);
                 BaosPoller poller = new BaosPoller(states, discoveredWriteDp, discoveredRoomNames,
                         timerService, tempLog, cooling, () -> {})) {
                poller.attachClient(client);
                timerService.attachBaosClient(client);

                // Poll 1: structured view fails, device info fails, but datapoints + timers STILL succeed
                poller.poll();
                assertEquals(1, timerCalls.get());
                assertEquals(1, timerService.timers().size());
                assertEquals("Bath Warm", timerService.timers().get(0).description());
                assertEquals("KNX Apartment", poller.apartmentTitle());
                assertTrue(discoveredRoomNames.isEmpty());
                assertEquals(23.5, GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_SETPOINT), 0.01);

                // Poll 2: structured view and device info are retried and succeed
                poller.poll();
                assertEquals(2, roomsCalls.get());
                assertEquals("Apartment 7", poller.apartmentTitle());
                assertEquals("Sauna Bath", discoveredRoomNames.get("vannituba"));
                assertNotNull(poller.deviceInfo());
                assertEquals("BAOS 777", poller.deviceInfo().name());
            }
        } finally {
            Files.deleteIfExists(secret);
        }
    }

    @Test
    void stalePollResponseDoesNotOverwriteConcurrentKnxOrUiWritesAndPreservesPollStartTimestamp() throws Exception {
        Path secret = Files.createTempFile("baos-poller-race-", ".json");
        try {
            Files.writeString(secret, "{\"username\":\"admin\",\"password\":\"pw\"}");

            CountDownLatch inFlightEntered = new CountDownLatch(1);
            CountDownLatch releasePoll = new CountDownLatch(1);
            AtomicReference<Instant> midPollInstant = new AtomicReference<>();

            HttpClient stubHttp = new StubHttpClient((method, path) -> switch (path) {
                case "/rest/login" -> "\"tok-race\"";
                case "/rest/logout" -> "";
                case "/rest/datapoints/descriptions" -> """
                        {"datapoints_descriptions":[
                          {"id":5,"datapoint_type":"9.001","communication_flags":{"is_transmit":true}},
                          {"id":8,"datapoint_type":"9.001","communication_flags":{"is_transmit":true}},
                          {"id":19,"datapoint_type":"1.002","communication_flags":{"is_transmit":true}}
                        ]}""";
                case "/rest/datapoints/addresses" -> """
                        {"datapoints_addresses":[
                          {"id":5,"addresses":["5/1/7"]},
                          {"id":8,"addresses":["5/2/2"]},
                          {"id":19,"addresses":["5/0/3"]}
                        ]}""";
                case "/rest/structured/views/rooms" -> "{\"groups\":[]}";
                case "/rest/structured/functions" -> "{\"functions\":[]}";
                case "/rest/datapoints/values" -> {
                    inFlightEntered.countDown();
                    try {
                        releasePoll.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    yield """
                            {"datapoints_values":[
                              {"id":5,"value":21.0},
                              {"id":8,"value":20.5},
                              {"id":19,"value":true}
                            ]}""";
                }
                case "/rest/device" -> "{\"device\":{\"name\":\"BAOS 777\"}}";
                case "/rest/device/datetime" -> "{\"system_time\":\"2026-12-01 23:00:00\"}";
                case "/rest/serveritems/values" -> "{\"serveritems_values\":[]}";
                case "/rest/timers" -> "{\"timers\":[]}";
                default -> throw new IOException("Unexpected path: " + path);
            });

            Map<String, GaValueState> states = new ConcurrentHashMap<>();
            for (var spec : GroupAddressRegistry.all()) {
                states.put(spec.ga(), new GaValueState());
            }
            states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).update(22.0, "initial", "BAOS_REST");
            states.get(GroupAddressRegistry.GA_VENTILATION).update(false, "initial", "BAOS_REST");

            Map<String, Integer> discoveredWriteDp = new ConcurrentHashMap<>();
            Map<String, String> discoveredRoomNames = new ConcurrentHashMap<>();
            TimerService timerService = new TimerService(false, discoveredWriteDp, () -> {});
            RoomTemperatureLogService tempLog = RoomTemperatureLogService.inMemory();
            DemoValloxClient vallox = new DemoValloxClient("127.0.0.1", 80);

            try (ValloxService cooling = new ValloxService(vallox, states, discoveredRoomNames, () -> {});
                 BaosRestClient client = new BaosRestClient("http://127.0.0.1", secret, stubHttp);
                 BaosPoller poller = new BaosPoller(states, discoveredWriteDp, discoveredRoomNames,
                         timerService, tempLog, cooling, () -> {})) {
                poller.attachClient(client);
                timerService.attachBaosClient(client);

                AtomicReference<Throwable> pollErr = new AtomicReference<>();
                Thread pollThread = new Thread(() -> {
                    try {
                        poller.poll();
                    } catch (Throwable t) {
                        pollErr.set(t);
                    }
                }, "test-baos-poll-race");
                pollThread.start();

                assertTrue(inFlightEntered.await(3, TimeUnit.SECONDS), "BAOS poll should be inside readAllValues()");
                Thread.sleep(5L);
                midPollInstant.set(Instant.now());

                // Concurrent KNX bus / UI updates arrive while readAllValues() is still in flight
                states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).update(24.5, "1.1.11", "KNX_BUS");
                states.get(GroupAddressRegistry.GA_VENTILATION).update(false, "UI -> BAOS DP 19", "BAOS_REST");

                releasePoll.countDown();
                pollThread.join(3000L);
                assertNull(pollErr.get(), "Poll failed unexpectedly: " + pollErr.get());

                // Concurrent writes must NOT be overwritten by stale BAOS response
                assertEquals(24.5, GaValueState.doubleVal(states, GroupAddressRegistry.GA_VANNITUBA_SETPOINT), 0.01);
                assertEquals("KNX_BUS", states.get(GroupAddressRegistry.GA_VANNITUBA_SETPOINT).channel());
                assertEquals(Boolean.FALSE, GaValueState.boolVal(states, GroupAddressRegistry.GA_VENTILATION));
                assertEquals("UI -> BAOS DP 19", states.get(GroupAddressRegistry.GA_VENTILATION).lastSource());

                // Untouched GA is updated and stamped with poll-start time (not later than mid-poll)
                assertEquals(20.5, GaValueState.doubleVal(states, GroupAddressRegistry.GA_ELUTUBA_SETPOINT), 0.01);
                Instant elutubaUpdatedAt = states.get(GroupAddressRegistry.GA_ELUTUBA_SETPOINT).updatedAt();
                assertNotNull(elutubaUpdatedAt);
                assertTrue(elutubaUpdatedAt.isBefore(midPollInstant.get()),
                        "Polled GA timestamp must reflect poll start rather than post-HTTP completion");
            }
        } finally {
            Files.deleteIfExists(secret);
        }
    }

    private static final class StubHttpClient extends HttpClient {
        private final RouteResponder responder;

        StubHttpClient(RouteResponder responder) {
            this.responder = responder;
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) throws IOException {
            String path = req.uri().getRawPath();
            String body = responder.respond(req.method(), path);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            HttpResponse.ResponseInfo info = new HttpResponse.ResponseInfo() {
                @Override public int statusCode() { return 200; }
                @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (k, v) -> true); }
                @Override public Version version() { return Version.HTTP_1_1; }
            };
            HttpResponse.BodySubscriber<T> sub = handler.apply(info);
            sub.onSubscribe(new Flow.Subscription() {
                @Override public void request(long n) {}
                @Override public void cancel() {}
            });
            if (bytes.length > 0) {
                sub.onNext(List.of(ByteBuffer.wrap(bytes)));
            }
            sub.onComplete();
            T parsed = sub.getBody().toCompletableFuture().join();
            return new HttpResponse<>() {
                @Override public int statusCode() { return 200; }
                @Override public HttpRequest request() { return req; }
                @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
                @Override public HttpHeaders headers() { return info.headers(); }
                @Override public T body() { return parsed; }
                @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
                @Override public URI uri() { return req.uri(); }
                @Override public Version version() { return Version.HTTP_1_1; }
            };
        }

        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h) {
            throw new UnsupportedOperationException();
        }
        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(
                HttpRequest r, HttpResponse.BodyHandler<T> h, HttpResponse.PushPromiseHandler<T> p) {
            throw new UnsupportedOperationException();
        }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.of(Duration.ofSeconds(5)); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public SSLContext sslContext() { return null; }
        @Override public SSLParameters sslParameters() { return null; }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
    }
}
