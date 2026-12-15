package io.fraudfort.orchestrator.decision;

import io.fraudfort.orchestrator.scoring.ScoreResult;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns the scoring outcome plus hard business rules into APPROVED / REVIEW / BLOCKED.
 *
 * <p>Rules (all that fire are reported; the most severe decision wins):
 * <ol>
 *   <li>{@code scoring_unavailable}: the scorer could not be used. Fail safe: REVIEW, never a
 *       silent approval and never an automatic block of a customer because a service is down.</li>
 *   <li>{@code score_at_or_above_block_threshold}: score &gt;= block threshold: BLOCKED.</li>
 *   <li>{@code score_at_or_above_review_threshold}: score &gt;= review threshold: REVIEW.</li>
 *   <li>{@code amount_at_or_above_review_limit}: amount &gt;= review amount: at least REVIEW,
 *       whatever the score.</li>
 *   <li>{@code score_below_review_threshold}: nothing else fired: APPROVED.</li>
 * </ol>
 *
 * <p>The score comes from the scoring service's rule-based {@code HeuristicModel}; it is not a
 * trained model. The engine is a pure function: same inputs and thresholds, same outcome.
 */
@Component
@EnableConfigurationProperties(DecisionProperties.class)
public class DecisionEngine {

    public static final String SCORING_UNAVAILABLE = "scoring_unavailable";
    public static final String SCORE_BLOCK = "score_at_or_above_block_threshold";
    public static final String SCORE_REVIEW = "score_at_or_above_review_threshold";
    public static final String AMOUNT_REVIEW = "amount_at_or_above_review_limit";
    public static final String SCORE_BELOW_REVIEW = "score_below_review_threshold";

    private final DecisionProperties props;
    private final String policyVersion;

    public DecisionEngine(DecisionProperties props) {
        this.props = props;
        this.policyVersion = String.format(Locale.ROOT, "rules-1:r=%.2f,b=%.2f,a=%s",
                props.reviewThreshold(), props.blockThreshold(), props.reviewAmount().stripTrailingZeros().toPlainString());
    }

    public String policyVersion() {
        return policyVersion;
    }

    public DecisionOutcome decide(BigDecimal amount, ScoreResult score) {
        Decision decision = Decision.APPROVED;
        List<String> reasons = new ArrayList<>();

        if (score == null || !score.available()) {
            decision = decision.atLeast(Decision.REVIEW);
            reasons.add(SCORING_UNAVAILABLE);
        } else if (score.fraudScore() >= props.blockThreshold()) {
            decision = decision.atLeast(Decision.BLOCKED);
            reasons.add(SCORE_BLOCK);
        } else if (score.fraudScore() >= props.reviewThreshold()) {
            decision = decision.atLeast(Decision.REVIEW);
            reasons.add(SCORE_REVIEW);
        }

        if (amount != null && amount.compareTo(props.reviewAmount()) >= 0) {
            decision = decision.atLeast(Decision.REVIEW);
            reasons.add(AMOUNT_REVIEW);
        }

        if (reasons.isEmpty()) {
            reasons.add(SCORE_BELOW_REVIEW);
        }
        return new DecisionOutcome(decision, reasons, policyVersion);
    }
}
