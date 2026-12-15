package io.fraudfort.orchestrator.intake;

/** The event can never be processed (bad JSON or contract violation): not retried, sent to the DLT. */
public class InvalidEventException extends RuntimeException {
    public InvalidEventException(String message) {
        super(message);
    }
}
