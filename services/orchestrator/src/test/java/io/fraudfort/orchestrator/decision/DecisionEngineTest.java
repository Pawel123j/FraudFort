package io.fraudfort.orchestrator.decision;

import io.fraudfort.orchestrator.scoring.ScoreResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DecisionEngineTest {

    private final DecisionEngine engine =
            new DecisionEngine(new DecisionProperties(0.40, 0.70, new BigDecimal("10000")));

    @ParameterizedTest(name = "score {0}, amount {1} -> {2}")
    @CsvSource({
            "0.0,    45.00,    APPROVED, score_below_review_threshold",
            "0.3999, 45.00,    APPROVED, score_below_review_threshold",
            "0.40,   1500.00,  REVIEW,   score_at_or_above_review_threshold",
            "0.6999, 1500.00,  REVIEW,   score_at_or_above_review_threshold",
            "0.70,   7500.00,  BLOCKED,  score_at_or_above_block_threshold",
            "1.0,    1.00,     BLOCKED,  score_at_or_above_block_threshold",
            "0.0,    9999.99,  APPROVED, score_below_review_threshold",
            "0.0,    10000.00, REVIEW,   amount_at_or_above_review_limit",
    })
    void thresholdsAreInclusive(double score, String amount, Decision expected, String reason) {
        DecisionOutcome outcome = engine.decide(new BigDecimal(amount), ScoreResult.scored(score, "v", List.of()));
        assertThat(outcome.decision()).isEqualTo(expected);
        assertThat(outcome.reasons()).containsExactly(reason);
        assertThat(outcome.policyVersion()).isEqualTo("rules-1:r=0.40,b=0.70,a=10000");
    }

    @Test
    void allFiringRulesAreReportedAndTheMostSevereWins() {
        DecisionOutcome outcome = engine.decide(new BigDecimal("12000"), ScoreResult.scored(0.9, "v", List.of()));
        assertThat(outcome.decision()).isEqualTo(Decision.BLOCKED);
        assertThat(outcome.reasons()).containsExactly(
                DecisionEngine.SCORE_BLOCK, DecisionEngine.AMOUNT_REVIEW);
    }

    @Test
    void unavailableScoreGoesToReviewNeverApprovedNorBlocked() {
        DecisionOutcome outcome = engine.decide(new BigDecimal("5.00"), ScoreResult.unavailable("TIMEOUT"));
        assertThat(outcome.decision()).isEqualTo(Decision.REVIEW);
        assertThat(outcome.reasons()).containsExactly(DecisionEngine.SCORING_UNAVAILABLE);
        assertThat(outcome.decision().isAlert()).isTrue();
    }

    @Test
    void invalidPolicyFailsFast() {
        assertThatThrownBy(() -> new DecisionProperties(0.7, 0.4, BigDecimal.TEN))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review-threshold");
        assertThatThrownBy(() -> new DecisionProperties(0.0, 0.4, BigDecimal.TEN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DecisionProperties(0.4, 1.1, BigDecimal.TEN))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DecisionProperties(0.4, 0.7, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review-amount");
    }

    @Test
    void policyVersionReflectsConfiguredThresholds() {
        DecisionEngine custom = new DecisionEngine(new DecisionProperties(0.5, 0.95, new BigDecimal("2500.50")));
        assertThat(custom.policyVersion()).isEqualTo("rules-1:r=0.50,b=0.95,a=2500.5");
    }
}
