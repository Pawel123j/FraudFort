package io.fraudfort.orchestrator.review;

/** Analyst's label for a transaction. */
public enum Verdict {
    /** Confirmed fraud. */
    FRAUD,
    /** Legitimate; the alert was a false positive. */
    LEGIT
}
