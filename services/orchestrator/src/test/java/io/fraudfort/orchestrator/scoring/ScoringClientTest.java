package io.fraudfort.orchestrator.scoring;

import io.fraudfort.orchestrator.transaction.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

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
        assertThat(result.scoredAt()).isEqualTo(Instant.parse("2026-06-10T02:30:00Z"));
        assertThat(result.failure()).isNull();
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
        assertThat(result.failure()).isEqualTo("HTTP_503");
        server.verify();
    }

    /** The persisted failure names the cause category, never the scorer's body. */
    @Test
    void unreachableScorerIsRecordedAsConnectionFailure() {
        ScoringClient unreachable = new ScoringClient(RestClient.builder()
                .baseUrl("http://127.0.0.1:1").build());

        ScoreResult result = unreachable.score(sampleTransaction());

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(result.failure()).isEqualTo("CONNECTION_FAILED");
    }

    @Test
    void timeoutIsRecordedAsTimeout() {
        RestClientException timeout = new ResourceAccessException("I/O error",
                new java.net.http.HttpTimeoutException("request timed out"));

        assertThat(ScoringClient.failureCategory(timeout)).isEqualTo("TIMEOUT");
    }

    /**
     * The outcome is stored, so a scorer cannot make the orchestrator persist unbounded text:
     * an oversized model version or reason list is not a usable score.
     */
    @ParameterizedTest
    @ValueSource(strings = {"version", "reason", "count"})
    void oversizedFreeTextIsNotStoredAsScore(String what) {
        String longText = "x".repeat(ScoringClient.MAX_TEXT_LENGTH + 1);
        String version = what.equals("version") ? longText : "heuristic-0.1.0";
        String reasons = switch (what) {
            case "reason" -> "[\"" + longText + "\"]";
            case "count" -> java.util.stream.IntStream.rangeClosed(0, ScoringClient.MAX_REASONS)
                    .mapToObj(i -> "\"r" + i + "\"")
                    .collect(java.util.stream.Collectors.joining(",", "[", "]"));
            default -> "[]";
        };
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withSuccess("""
                        {"fraud_score": 0.4, "model_version": "%s", "reasons": %s, "scored_at": "2026-06-10T02:30:00Z"}
                        """.formatted(version, reasons), MediaType.APPLICATION_JSON));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(result.failure()).isEqualTo("INVALID_RESPONSE");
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
     * Trust boundary, privacy: a scorer error body is not written to the log. On contract
     * drift FastAPI answers 422 and echoes the whole request (card_id, customer_id, ...) as
     * "input"; logging it would copy those identifiers into the logs for every transaction.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void scorerErrorBodyIsNotLogged(CapturedOutput output) {
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_CONTENT)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("""
                                {"detail":[{"type":"missing","loc":["body","card_id"],"msg":"Field required",
                                  "input":{"card_id_renamed":"tok_card_SYNTHETIC_42","customer_id":"cust-syn-7"}}]}
                                """));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.status()).isEqualTo("UNAVAILABLE");
        assertThat(output.getAll())
                .contains("Scoring service unavailable", "422")
                .doesNotContain("tok_card_SYNTHETIC_42", "cust-syn-7", "card-9", "cust-9");
        server.verify();
    }

    /**
     * Trust boundary, integrity: the contract says fraud_score is a probability in [0, 1].
     * A value outside it is not a score the decision engine may act on.
     */
    @ParameterizedTest
    @CsvSource({
            "0.0,    SCORED",
            "1.0,    SCORED",
            "1.0001, UNAVAILABLE",
            "1.7,    UNAVAILABLE",
            "-0.1,   UNAVAILABLE"
    })
    void fraudScoreOutsideUnitIntervalIsNotAScore(String score, String expectedStatus) {
        server.expect(requestTo("http://scoring.test/score"))
                .andRespond(withSuccess("""
                        {"fraud_score": %s, "model_version": "heuristic-0.1.0", "scored_at": "2026-06-10T02:30:00Z"}
                        """.formatted(score), MediaType.APPLICATION_JSON));

        ScoreResult result = client.score(sampleTransaction());

        assertThat(result.status()).isEqualTo(expectedStatus);
        assertThat(result.failure()).isEqualTo(expectedStatus.equals("SCORED") ? null : "INVALID_SCORE");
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
