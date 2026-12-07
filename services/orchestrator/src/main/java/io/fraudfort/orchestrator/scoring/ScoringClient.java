package io.fraudfort.orchestrator.scoring;

import io.fraudfort.orchestrator.transaction.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.List;

/**
 * Calls the scoring service over HTTP.
 *
 * <p>Never throws on scoring failure: if the service is unreachable, times out, or
 * returns an error, this returns {@link ScoreResult#unavailable(String)}. Transaction
 * intake must not be coupled to scoring availability — the decision engine
 * (stage 3) decides what to do when a score is missing.
 *
 * <p>The scorer is a separate trust zone: a {@code fraud_score} outside {@code [0, 1]} is not
 * accepted as a score, and its error bodies are never logged (they can echo request data).
 * Because the result is persisted with the transaction, the free-text parts of a response
 * are bounded too: at most {@value #MAX_REASONS} reasons and {@value #MAX_TEXT_LENGTH}
 * characters per reason and per model version.
 *
 * <p>An unavailable result carries a coarse failure category ({@code TIMEOUT},
 * {@code CONNECTION_FAILED}, {@code HTTP_<code>}, {@code EMPTY_RESPONSE},
 * {@code INVALID_SCORE}, {@code INVALID_RESPONSE}) that is safe to store and return:
 * it never contains the scorer's response body.
 */
@Component
public class ScoringClient {

    private static final Logger log = LoggerFactory.getLogger(ScoringClient.class);

    static final int MAX_REASONS = 32;
    static final int MAX_TEXT_LENGTH = 128;

    private final RestClient restClient;

    public ScoringClient(@Qualifier("scoringRestClient") RestClient restClient) {
        this.restClient = restClient;
    }

    public ScoreResult score(Transaction tx) {
        try {
            ScoreResponse response = restClient.post()
                    .uri("/score")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(ScoreRequest.from(tx))
                    .retrieve()
                    .body(ScoreResponse.class);

            if (response == null) {
                log.warn("Scoring service returned an empty body for tx {}", tx.getId());
                return ScoreResult.unavailable("EMPTY_RESPONSE");
            }
            if (!(response.fraudScore() >= 0.0 && response.fraudScore() <= 1.0)) {
                log.warn("Scoring service returned fraud_score outside [0, 1] for tx {} — falling back", tx.getId());
                return ScoreResult.unavailable("INVALID_SCORE");
            }
            if (!withinBounds(response)) {
                log.warn("Scoring service returned oversized model_version/reasons for tx {} — falling back", tx.getId());
                return ScoreResult.unavailable("INVALID_RESPONSE");
            }
            return ScoreResult.scored(response.fraudScore(), response.modelVersion(), response.reasons(),
                    response.scoredAt());
        } catch (RestClientException ex) {
            log.warn("Scoring service unavailable for tx {} — falling back. Cause: {}", tx.getId(), describe(ex));
            return ScoreResult.unavailable(failureCategory(ex));
        }
    }

    private static boolean withinBounds(ScoreResponse response) {
        if (response.modelVersion() != null && response.modelVersion().length() > MAX_TEXT_LENGTH) {
            return false;
        }
        List<String> reasons = response.reasons();
        if (reasons == null) {
            return true;
        }
        return reasons.size() <= MAX_REASONS
                && reasons.stream().allMatch(r -> r != null && r.length() <= MAX_TEXT_LENGTH);
    }

    /** Coarse, storable category of a failed call. Never includes the response body. */
    static String failureCategory(RestClientException ex) {
        if (ex instanceof RestClientResponseException http) {
            return "HTTP_" + http.getStatusCode().value();
        }
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof HttpTimeoutException || t instanceof SocketTimeoutException) {
                return "TIMEOUT";
            }
        }
        if (ex instanceof ResourceAccessException) {
            return "CONNECTION_FAILED";
        }
        // 2xx with a body that does not map onto the contract (e.g. missing fraud_score).
        return "INVALID_RESPONSE";
    }

    /**
     * Names the failure without its message: an HTTP error message embeds the scorer's response
     * body, and FastAPI's 422 body echoes the request (card_id, customer_id, ...) back.
     */
    static String describe(RestClientException ex) {
        String cause = ex.getMostSpecificCause().getClass().getSimpleName();
        if (ex instanceof RestClientResponseException http) {
            return "HTTP " + http.getStatusCode().value() + " (" + cause + ")";
        }
        return cause;
    }
}
