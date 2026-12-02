package io.fraudfort.orchestrator.scoring;

import com.sun.net.httpserver.HttpServer;
import io.fraudfort.orchestrator.transaction.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the real {@link ScoringClientConfig} request factory over a loopback socket,
 * which {@code MockRestServiceServer} bypasses: HTTP version and timeouts only exist here.
 * The scoring service (uvicorn) does not accept an HTTP/2 cleartext upgrade and drops the
 * body of such a request.
 */
class ScoringClientConfigTest {

    private static final byte[] RESPONSE = """
            {"fraud_score": 0.2, "model_version": "heuristic-0.1.0",
             "reasons": ["elevated_amount"], "scored_at": "2026-06-10T12:00:00Z"}
            """.getBytes(StandardCharsets.UTF_8);

    /** The production defaults from {@code application.yml}. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(200);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(1);

    /** A scorer far slower than the budget: without the timeout the call would take this long. */
    private static final long SLOW_SCORER_MS = 5_000;
    /** Budget plus generous slack for a loaded CI machine, still well under SLOW_SCORER_MS. */
    private static final Duration MAX_ELAPSED = CONNECT_TIMEOUT.plus(READ_TIMEOUT).plusMillis(1_300);

    private HttpServer server;
    private ExecutorService executor;
    private final AtomicReference<String> upgradeHeader = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();
    private volatile long delayBeforeHeadersMs;
    private volatile long delayInsideBodyMs;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/score", exchange -> {
            upgradeHeader.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                Thread.sleep(delayBeforeHeadersMs);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, RESPONSE.length);
                OutputStream out = exchange.getResponseBody();
                out.write(RESPONSE, 0, 10);
                out.flush();
                Thread.sleep(delayInsideBodyMs);
                out.write(RESPONSE, 10, RESPONSE.length - 10);
            } catch (InterruptedException | IOException ignored) {
                // client gave up (timeout) or the server is stopping
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void sendsPlainHttp11RequestWithBodyToScoringService() {
        ScoreResult result = scoreThroughConfiguredClient();

        assertThat(upgradeHeader.get()).as("Upgrade header").isNull();
        assertThat(body.get()).contains("\"amount\":1000.00");
        assertThat(result.status()).isEqualTo("SCORED");
        assertThat(result.reasons()).containsExactly("elevated_amount");
    }

    @Test
    void scorerAnsweringWithinReadTimeoutIsScored() {
        delayBeforeHeadersMs = 300;

        ScoreResult result = scoreThroughConfiguredClient();

        assertThat(result.status()).isEqualTo("SCORED");
        assertThat(result.fraudScore()).isEqualTo(0.2);
    }

    @Test
    void scorerSlowToRespondFallsBackWithinTimeout() {
        delayBeforeHeadersMs = SLOW_SCORER_MS;

        long start = System.nanoTime();
        ScoreResult result = scoreThroughConfiguredClient();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(elapsed).as("time until fallback").isLessThan(MAX_ELAPSED);
    }

    /**
     * {@code read-timeout} bounds the whole response, not each read: headers on time
     * followed by a stalled body still fall back once the budget is spent.
     */
    @Test
    void scorerStallingMidBodyFallsBackWithinTimeout() {
        delayInsideBodyMs = SLOW_SCORER_MS;

        long start = System.nanoTime();
        ScoreResult result = scoreThroughConfiguredClient();
        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(elapsed).as("time until fallback").isLessThan(MAX_ELAPSED);
    }

    private ScoreResult scoreThroughConfiguredClient() {
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        RestClient restClient = new ScoringClientConfig().scoringRestClient(
                RestClient.builder(), new ScoringProperties(baseUrl, CONNECT_TIMEOUT, READ_TIMEOUT));

        return new ScoringClient(restClient).score(new Transaction(
                UUID.randomUUID(), "client-test", "card-1", "cust-1",
                new BigDecimal("1000.00"), "EUR", "5411", "PL",
                "dev-1", Instant.parse("2026-06-10T12:00:00Z")));
    }
}
