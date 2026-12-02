package io.fraudfort.orchestrator.scoring;

import com.sun.net.httpserver.HttpServer;
import io.fraudfort.orchestrator.transaction.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the real {@link ScoringClientConfig} request factory over a loopback socket,
 * which {@code MockRestServiceServer} bypasses. The scoring service (uvicorn) does not
 * accept an HTTP/2 cleartext upgrade and drops the body of such a request.
 */
class ScoringClientConfigTest {

    private HttpServer server;
    private final AtomicReference<String> upgradeHeader = new AtomicReference<>();
    private final AtomicReference<String> body = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/score", exchange -> {
            upgradeHeader.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"fraud_score": 0.2, "model_version": "heuristic-0.1.0",
                     "reasons": ["elevated_amount"], "scored_at": "2026-06-10T12:00:00Z"}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsPlainHttp11RequestWithBodyToScoringService() {
        String baseUrl = "http://localhost:" + server.getAddress().getPort();
        RestClient restClient = new ScoringClientConfig().scoringRestClient(
                RestClient.builder(),
                new ScoringProperties(baseUrl, Duration.ofSeconds(1), Duration.ofSeconds(2)));

        ScoreResult result = new ScoringClient(restClient).score(new Transaction(
                UUID.randomUUID(), "client-test", "card-1", "cust-1",
                new BigDecimal("1000.00"), "EUR", "5411", "PL",
                "dev-1", Instant.parse("2026-06-10T12:00:00Z")));

        assertThat(upgradeHeader.get()).as("Upgrade header").isNull();
        assertThat(body.get()).contains("\"amount\":1000.00");
        assertThat(result.status()).isEqualTo("SCORED");
        assertThat(result.reasons()).containsExactly("elevated_amount");
    }
}
