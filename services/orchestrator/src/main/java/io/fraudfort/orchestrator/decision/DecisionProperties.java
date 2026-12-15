package io.fraudfort.orchestrator.decision;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.math.BigDecimal;

/**
 * Thresholds of the decision policy, bound from {@code fraudfort.decision.*}.
 *
 * <p>{@code 0 < reviewThreshold < blockThreshold <= 1}; {@code reviewAmount} is in major units
 * of the transaction currency (no FX conversion: this is a demo policy, see README limits).
 * Invalid values fail startup instead of silently approving everything.
 */
@ConfigurationProperties(prefix = "fraudfort.decision")
public record DecisionProperties(
        @DefaultValue("0.40") double reviewThreshold,
        @DefaultValue("0.70") double blockThreshold,
        @DefaultValue("10000") BigDecimal reviewAmount
) {
    public DecisionProperties {
        if (!(reviewThreshold > 0.0 && reviewThreshold < blockThreshold && blockThreshold <= 1.0)) {
            throw new IllegalArgumentException(
                    "fraudfort.decision thresholds must satisfy 0 < review-threshold < block-threshold <= 1, was "
                            + reviewThreshold + " / " + blockThreshold);
        }
        if (reviewAmount == null || reviewAmount.signum() <= 0) {
            throw new IllegalArgumentException("fraudfort.decision.review-amount must be positive, was " + reviewAmount);
        }
    }
}
