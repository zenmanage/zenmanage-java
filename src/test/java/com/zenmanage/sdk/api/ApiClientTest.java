package com.zenmanage.sdk.api;

import com.sun.net.httpserver.HttpServer;
import com.zenmanage.sdk.config.Logger;
import com.zenmanage.sdk.context.Context;
import com.zenmanage.sdk.errors.FetchRulesException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.IntUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiClientTest {
    private HttpServer server;
    private BlockingQueue<Map<String, List<String>>> capturedHeaders;
    private String endpoint;

    @BeforeEach
    void startServer() throws IOException {
        capturedHeaders = new ArrayBlockingQueue<>(10);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            capturedHeaders.offer(exchange.getRequestHeaders());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404})
    void rulesRejectedByTheApiAreNotRetried(int status) {
        List<String> requests = serveRules(attempt -> status, 200);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertEquals(status, error.getStatusCode());
        assertEquals("Failed to fetch rules: API metadata request failed with status " + status, error.getMessage());
        assertEquals(List.of("/v1/flag-json"), requests);
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404})
    void rulesRejectedByTheCdnAreNotRetried(int status) {
        List<String> requests = serveRules(attempt -> 200, status);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertEquals(status, error.getStatusCode());
        assertEquals(List.of("/v1/flag-json", "/rules.json"), requests);
    }

    @ParameterizedTest
    @ValueSource(ints = {429, 500, 503})
    void otherRulesFailuresAreTriedThreeTimes(int status) {
        List<String> requests = serveRules(attempt -> status, 200);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertEquals(status, error.getStatusCode());
        assertEquals(status, assertInstanceOf(FetchRulesException.class, error.getCause()).getStatusCode());
        assertEquals("Failed to fetch rules after retries", error.getMessage());
        assertEquals(3, requests.size());
    }

    @Test
    void aRejectionAfterAServerErrorStopsThere() {
        List<String> requests = serveRules(attempt -> attempt == 1 ? 500 : 401, 200);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertEquals(401, error.getStatusCode());
        assertEquals(2, requests.size());
    }

    @Test
    void aRulesFetchWithoutAnAnswerHasNoStatus() {
        server.stop(0);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertNull(error.getStatusCode());
        assertNotNull(error.getCause());
    }

    @Test
    void anUnreadableRulesFileIsTriedThreeTimesAndHasNoStatus() {
        List<String> requests = serveRules(attempt -> 200, 200);

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertNull(error.getStatusCode());
        assertNotNull(error.getCause());
        assertEquals(6, requests.size());
    }

    @Test
    void everyWarningAboutAFailedLoadMentionsTheRules() {
        for (int status : new int[] {401, 500}) {
            serveRules(attempt -> status, 200);
            List<String> warnings = new CopyOnWriteArrayList<>();
            ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger() {
                @Override
                public void warn(String message) {
                    warnings.add(message);
                }
            }, false, "0.1.0", "zenmanage-java");

            assertThrows(FetchRulesException.class, client::getRules);
            assertEquals(status == 401 ? 1 : 3, warnings.size());
            assertTrue(warnings.stream().allMatch(warning -> warning.contains("rules")), warnings.toString());
        }
    }

    @Test
    void aLoggerThatThrowsDoesNotStopTheNextAttempt() {
        List<String> requests = serveRules(attempt -> 500, 200);
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger() {
            @Override
            public void warn(String message) {
                throw new IllegalStateException("no disk");
            }
        }, false, "0.1.0", "zenmanage-java");

        assertEquals(500, assertThrows(FetchRulesException.class, client::getRules).getStatusCode());
        assertEquals(3, requests.size());
    }

    @Test
    void anInterruptEndsTheFetchAndStaysSet() {
        List<String> requests = serveRules(attempt -> 500, 200);
        Thread.currentThread().interrupt();

        FetchRulesException error = assertThrows(FetchRulesException.class, () -> rulesClient().getRules());

        assertTrue(Thread.interrupted());
        assertInstanceOf(InterruptedException.class, error.getCause());
        assertTrue(requests.size() <= 1);
    }

    private ApiClient rulesClient() {
        return new ApiClient("srv_test", endpoint, new TestLogger(), false, "0.1.0", "zenmanage-java");
    }

    /**
     * Replaces the default handler with one that answers the metadata request with
     * {@code apiStatus} (given the attempt number) and the rules file with {@code cdnStatus}.
     *
     * @return the paths requested, in order.
     */
    private List<String> serveRules(IntUnaryOperator apiStatus, int cdnStatus) {
        List<String> requests = new CopyOnWriteArrayList<>();
        server.removeContext("/");
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            requests.add(path);
            boolean metadata = path.equals("/v1/flag-json");
            int status = metadata ? apiStatus.applyAsInt(requests.size()) : cdnStatus;
            byte[] body = metadata && status == 200
                ? ("{\"data\":{\"cdn\":\"" + endpoint + "\",\"path\":\"/rules.json\"}}").getBytes(StandardCharsets.UTF_8)
                : new byte[0];
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        return requests;
    }

    @Test
    void reportUsageSendsDefaultValueHeader() throws InterruptedException {
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger(), true, "0.1.0", "zenmanage-java");

        client.reportUsage("new-ui", null, true);

        Map<String, List<String>> headers = capturedHeaders.poll(5, TimeUnit.SECONDS);
        assertNotNull(headers);
        assertEquals("{\"new-ui\":true}", headers.get("X-Zen-Default-Value").get(0));
    }

    @Test
    void reportUsageSendsNonBooleanDefaultValueHeader() throws InterruptedException {
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger(), true, "0.1.0", "zenmanage-java");

        client.reportUsage("num-flag", null, 42);

        Map<String, List<String>> headers = capturedHeaders.poll(5, TimeUnit.SECONDS);
        assertNotNull(headers);
        assertEquals("{\"num-flag\":42}", headers.get("X-Zen-Default-Value").get(0));
    }

    @Test
    void reportUsageOmitsDefaultValueHeaderWhenNotProvided() throws InterruptedException {
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger(), true, "0.1.0", "zenmanage-java");

        client.reportUsage("new-ui", null);

        Map<String, List<String>> headers = capturedHeaders.poll(5, TimeUnit.SECONDS);
        assertNotNull(headers);
        assertFalse(headers.containsKey("X-Zen-Default-Value"));
    }

    @Test
    void reportUsageSendsBothContextAndDefaultValueHeaders() throws InterruptedException {
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger(), true, "0.1.0", "zenmanage-java");

        client.reportUsage("num-flag", Context.single("user", "u-1"), 42);

        Map<String, List<String>> headers = capturedHeaders.poll(5, TimeUnit.SECONDS);
        assertNotNull(headers);
        assertEquals("{\"num-flag\":42}", headers.get("X-Zen-Default-Value").get(0));
        assertNotNull(headers.get("X-Zen-Context"));
    }

    @Test
    void reportUsageDisabledSkipsRequest() throws InterruptedException {
        ApiClient client = new ApiClient("srv_test", endpoint, new TestLogger(), false, "0.1.0", "zenmanage-java");

        client.reportUsage("new-ui", null, true);

        assertEquals(null, capturedHeaders.poll(500, TimeUnit.MILLISECONDS));
    }

    private static class TestLogger implements Logger {
        @Override
        public void debug(String message) {
        }

        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void error(String message, Throwable throwable) {
        }
    }
}
