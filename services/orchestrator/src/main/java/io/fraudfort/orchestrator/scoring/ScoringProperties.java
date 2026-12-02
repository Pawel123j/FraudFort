package io.fraudfort.orchestrator.scoring;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Configuration for reaching the scoring service. Bound from {@code fraudfort.scoring.*}.
 *
 * <p>Timeouts use Spring Boot's {@link Duration} conversion: {@code 200ms}, {@code 1s},
 * {@code PT2S}; a bare number is milliseconds ({@code 2} = 2 ms). {@code readTimeout}
 * is a deadline for the whole response, not an idle time between reads. Both timeouts
 * must be positive; anything else fails startup instead of silently disabling scoring.
 */
@ConfigurationProperties(prefix = "fraudfort.scoring")
public record ScoringProperties(
        @DefaultValue("http://localhost:8000") String baseUrl,
        @DefaultValue("200ms") Duration connectTimeout,
        @DefaultValue("1s") Duration readTimeout
) {
    public ScoringProperties {
        requirePositive("fraudfort.scoring.connect-timeout", connectTimeout);
        requirePositive("fraudfort.scoring.read-timeout", readTimeout);
    }

    private static void requirePositive(String property, Duration value) {
        if (value == null || value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(
                    property + " must be a positive duration (e.g. 200ms, 1s), was: " + value);
        }
    }
}
