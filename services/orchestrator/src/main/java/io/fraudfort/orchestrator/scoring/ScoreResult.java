package io.fraudfort.orchestrator.scoring;

import java.time.Instant;
import java.util.List;

/**
 * Outcome of a scoring attempt. Decoupled from the wire {@link ScoreResponse} so
 * the rest of the application has a stable type that also models the
 * "scoring unavailable" fallback explicitly, rather than via null/exceptions.
 *
 * <p>Persisted with the transaction at intake (V3 migration) and read back unchanged.
 *
 * @param available    {@code true} when the scorer returned a usable score
 * @param fraudScore   score in {@code [0, 1]}; {@code null} when unavailable
 * @param modelVersion scorer-reported version of the model / rule set that produced the score
 * @param reasons      signals that drove the score; empty when unavailable
 * @param scoredAt     scorer-reported scoring time; {@code null} when unavailable
 * @param failure      why the score is unavailable (e.g. {@code TIMEOUT}, {@code HTTP_503});
 *                     {@code null} when scored
 */
public record ScoreResult(
        boolean available,
        Double fraudScore,
        String modelVersion,
        List<String> reasons,
        Instant scoredAt,
        String failure
) {
    public static final String STATUS_SCORED = "SCORED";
    public static final String STATUS_UNAVAILABLE = "UNAVAILABLE";

    /** Failure category used when no more specific cause is known. */
    public static final String FAILURE_UNKNOWN = "UNKNOWN";

    public ScoreResult {
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }

    public static ScoreResult scored(double fraudScore, String modelVersion, List<String> reasons) {
        return scored(fraudScore, modelVersion, reasons, null);
    }

    public static ScoreResult scored(double fraudScore, String modelVersion, List<String> reasons, Instant scoredAt) {
        return new ScoreResult(true, fraudScore, modelVersion, reasons, scoredAt, null);
    }

    public static ScoreResult unavailable() {
        return unavailable(FAILURE_UNKNOWN);
    }

    public static ScoreResult unavailable(String failure) {
        return new ScoreResult(false, null, null, List.of(), null,
                failure == null || failure.isBlank() ? FAILURE_UNKNOWN : failure);
    }

    /** Stable string surfaced in the API and persisted on the transaction. */
    public String status() {
        return available ? STATUS_SCORED : STATUS_UNAVAILABLE;
    }
}
