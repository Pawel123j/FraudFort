package io.fraudfort.orchestrator.scoring;

import io.fraudfort.orchestrator.transaction.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Pure unit test of the HTTP layer — no Spring context, no Docker. Uses
 * {@link MockRestServiceServer} bound to the same {@link RestClient.Builder} the
 * client is built from, so we assert on the exact request and drive responses.
 */
class ScoringClientTest {

    /** Smallest body the Python ScoreResponse can produce: its three required fields. */
    private static final String MINIMAL_RESPONSE = """
            {"fraud_score": 0.3, "model_version": "heuristic-0.1.0", "scored_at": "2026-06-10T02:30:00Z"}
            """;

    private MockRestServiceServer server;
    private ScoringClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://scoring.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new ScoringClient(builder.build());
    }

    @Test
    void returnsScoredResultOnSuccess() {
        server.expect(once(), requestTo("http://scoring.test/score"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.card_id").value("card-9"))
                .andExpect(jsonPath("$.merchant_category").value("7995"))
                // the API client that owns the transaction is not part of the scoring contract
                .andExpect(jsonPath("$.client_id").doesNotExist())
                .andExpect(jsonPath("$.clientId").doesNotExist())
                .andExpect(content().string(not(containsString("client-test"))))
                .andRespond(withSuccess("""
                        {
                          "fraud_score": 0.82,
                          "model_version": "heuristic-0.1.0",
                          "reasons": ["high_amount", "off_hours_utc"],
                          "scored_at": "2026-06-10T02:30:00Z"
                        }
                        """, MediaType.APPLICATION_JSON));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.available()).isTrue();
        assertThat(result.status()).isEqualTo("SCORED");
        assertThat(result.fraudScore()).isEqualTo(0.82);
        assertThat(result.modelVersion()).isEqualTo("heuristic-0.1.0");
        assertThat(result.reasons()).containsExactly("high_amount", "off_hours_utc");
        server.verify();
    }

    @Test
    void fallsBackToUnavailableOnServerError() {
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.available()).isFalse();
        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(result.fraudScore()).isNull();
        assertThat(result.reasons()).isEmpty();
        server.verify();
    }

    /** {@code reasons} has a default on the Python side, so it may be absent. */
    @Test
    void minimalResponseWithoutReasonsIsScored() {
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withSuccess(MINIMAL_RESPONSE, MediaType.APPLICATION_JSON));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.status()).isEqualTo("SCORED");
        assertThat(result.fraudScore()).isEqualTo(0.3);
        assertThat(result.modelVersion()).isEqualTo("heuristic-0.1.0");
        assertThat(result.reasons()).isEmpty();
        server.verify();
    }

    /**
     * A 2xx body without a usable {@code fraud_score} is not a score. It must take the
     * same fallback as an outage — never become SCORED with 0.0 ("no risk"), which is
     * what a lenient mapper would produce for the primitive {@code double} field.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"model_version\": \"heuristic-0.1.0\", \"reasons\": [], \"scored_at\": \"2026-06-10T02:30:00Z\"}",
            "{\"fraud_score\": null, \"model_version\": \"heuristic-0.1.0\", \"scored_at\": \"2026-06-10T02:30:00Z\"}",
            "{}"
    })
    void responseWithoutFraudScoreFallsBackToUnavailable(String body) {
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(result.fraudScore()).isNull();
        assertThat(result.modelVersion()).isNull();
        assertThat(result.reasons()).isEmpty();
        server.verify();
    }

    /**
     * The amount crosses the wire in the same unit the API accepted it in (major units
     * of {@code currency}), as an unquoted JSON number with the BigDecimal's scale kept.
     * Distinguishes it from a minor-unit (100000) or string ("1000.0000") encoding,
     * either of which the scoring service would read differently.
     */
    @ParameterizedTest
    @CsvSource({
            "1000.0000, \"amount\":1000.0000",
            "999.9999,  \"amount\":999.9999",
            "129.90,    \"amount\":129.90",
            "1E+3,      \"amount\":1E+3"
    })
    void sendsAmountUnchangedInMajorUnitsAsJsonNumber(String amount, String expectedWireFragment) {
        server.expect(requestTo("http://scoring.test/score"))
                .andExpect(content().string(containsString(expectedWireFragment)))
                .andExpect(content().string(containsString("\"currency\":\"EUR\"")))
                .andRespond(withSuccess(MINIMAL_RESPONSE, MediaType.APPLICATION_JSON));

        client.score(sampleTransaction(new BigDecimal(amount)));

        server.verify();
    }

    private Transaction sampleTransaction() {
        return sampleTransaction(new BigDecimal("7500.00"));
    }

    private Transaction sampleTransaction(BigDecimal amount) {
        return new Transaction(
                UUID.randomUUID(),
                "client-test", "card-9", "cust-9",
                amount, "EUR", "7995", "PL",
                null, Instant.parse("2026-06-10T02:30:00Z"));
    }
}
