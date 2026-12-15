package io.fraudfort.orchestrator.decision;

/** Intake decision, ordered by severity. */
public enum Decision {
    APPROVED,
    REVIEW,
    BLOCKED;

    Decision atLeast(Decision other) {
        return other.ordinal() > ordinal() ? other : this;
    }

    /** REVIEW and BLOCKED go to the analyst queue. */
    public boolean isAlert() {
        return this != APPROVED;
    }
}
