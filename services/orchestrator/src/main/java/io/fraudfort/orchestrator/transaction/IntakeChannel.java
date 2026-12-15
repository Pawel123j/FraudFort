package io.fraudfort.orchestrator.transaction;

/** How a transaction reached the orchestrator. */
public enum IntakeChannel {
    /** {@code POST /api/v1/transactions} with a client token. */
    API,
    /** An event on the Kafka transactions topic (synthetic generator). */
    KAFKA
}
