package io.fraudfort.orchestrator.scoring;

import io.fraudfort.orchestrator.transaction.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Calls the scoring service over HTTP.
 *
 * <p>Never throws on scoring failure: if the service is unreachable, times out, or
 * returns an error, this returns {@link ScoreResult#unavailable()}. Transaction
 * intake must not be coupled to scoring availability — the decision engine
 * (stage 3) decides what to do when a score is missing.
 *
 * <p>The scorer is a separate trust zone: a {@code fraud_score} outside {@code [0, 1]} is not
 * accepted as a score, and its error bodies are never logged (they can echo request data).
 */
@Component
public class ScoringClient {

    private static final Logger log = LoggerFactory.getLogger(ScoringClient.class);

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
                return ScoreResult.unavailable();
            }
            if (!(response.fraudScore() >= 0.0 && response.fraudScore() <= 1.0)) {
                log.warn("Scoring service returned fraud_score outside [0, 1] for tx {} — falling back", tx.getId());
                return ScoreResult.unavailable();
            }
            return ScoreResult.scored(response.fraudScore(), response.modelVersion(), response.reasons());
        } catch (RestClientException ex) {
            log.warn("Scoring service unavailable for tx {} — falling back. Cause: {}", tx.getId(), describe(ex));
            return ScoreResult.unavailable();
        }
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
