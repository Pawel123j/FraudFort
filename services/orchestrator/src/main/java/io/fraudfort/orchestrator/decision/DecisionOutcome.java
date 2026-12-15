package io.fraudfort.orchestrator.decision;

import java.util.List;

/**
 * What the decision engine decided for one transaction and why.
 *
 * @param decision      APPROVED / REVIEW / BLOCKED
 * @param reasons       rule identifiers that fired, never empty
 * @param policyVersion rule set and thresholds that were applied, e.g. {@code rules-1:r=0.40,b=0.70,a=10000}
 */
public record DecisionOutcome(Decision decision, List<String> reasons, String policyVersion) {

    public DecisionOutcome {
        if (decision == null) {
            throw new IllegalArgumentException("decision is required");
        }
        if (reasons == null || reasons.isEmpty()) {
            throw new IllegalArgumentException("a decision needs at least one reason");
        }
        if (policyVersion == null || policyVersion.isBlank()) {
            throw new IllegalArgumentException("policyVersion is required");
        }
        reasons = List.copyOf(reasons);
    }
}
