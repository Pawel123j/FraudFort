package io.fraudfort.orchestrator.transaction.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.fraudfort.orchestrator.decision.DecisionOutcome;
import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.transaction.Transaction;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * API view of a transaction, including the scoring outcome recorded at intake. Create (POST)
 * and every later read (GET) return the same stored outcome.
 *
 * <p>{@code scoringStatus} is always present:
 * <ul>
 *   <li>{@code SCORED}: {@code fraudScore}, {@code scoreReasons} (possibly empty) and, when
 *       the scorer reported them, {@code scoringModelVersion} and {@code scoredAt};</li>
 *   <li>{@code UNAVAILABLE}: the scorer could not be used; {@code scoringFailure} says why
 *       ({@code TIMEOUT}, {@code CONNECTION_FAILED}, {@code HTTP_503}, ...). No score fields;</li>
 *   <li>{@code NOT_RECORDED}: the transaction was stored before outcomes were persisted.
 *       Nothing was kept, so no score, reasons, version or failure is shown.</li>
 * </ul>
 * <p>{@code decision} is {@code APPROVED}, {@code REVIEW} or {@code BLOCKED} with
 * {@code decisionReasons} and {@code decisionPolicyVersion}, or {@code NOT_RECORDED} for rows
 * stored before the decision engine existed. {@code intakeChannel} is {@code API} or
 * {@code KAFKA}; {@code sourceEventId} is the producer's event id for {@code KAFKA}.
 *
 * Fields that do not apply are omitted.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TransactionResponse(
        UUID id,
        String cardId,
        String customerId,
        BigDecimal amount,
        String currency,
        String merchantCategory,
        String country,
        String deviceId,
        Instant occurredAt,
        Instant createdAt,
        String scoringStatus,
        Double fraudScore,
        List<String> scoreReasons,
        String scoringModelVersion,
        Instant scoredAt,
        String scoringFailure,
        String decision,
        List<String> decisionReasons,
        String decisionPolicyVersion,
        String intakeChannel,
        String sourceEventId
) {
    /** Status of a transaction stored before scoring outcomes were persisted. */
    public static final String NOT_RECORDED = "NOT_RECORDED";

    public static TransactionResponse from(Transaction tx) {
        Optional<ScoreResult> recorded = tx.recordedScore();
        ScoreResult score = recorded.orElse(null);
        DecisionOutcome decision = tx.recordedDecision().orElse(null);
        return new TransactionResponse(
                tx.getId(),
                tx.getCardId(),
                tx.getCustomerId(),
                tx.getAmount(),
                tx.getCurrency(),
                tx.getMerchantCategory(),
                tx.getCountry(),
                tx.getDeviceId(),
                tx.getOccurredAt(),
                tx.getCreatedAt(),
                score == null ? NOT_RECORDED : score.status(),
                score == null ? null : score.fraudScore(),
                score == null || !score.available() ? null : score.reasons(),
                score == null ? null : score.modelVersion(),
                score == null ? null : score.scoredAt(),
                score == null ? null : score.failure(),
                decision == null ? NOT_RECORDED : decision.decision().name(),
                decision == null ? null : decision.reasons(),
                decision == null ? null : decision.policyVersion(),
                tx.getIntakeChannel() == null ? null : tx.getIntakeChannel().name(),
                tx.getSourceEventId()
        );
    }
}
