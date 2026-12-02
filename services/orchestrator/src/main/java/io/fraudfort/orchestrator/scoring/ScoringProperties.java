package io.fraudfort.orchestrator.scoring;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/**
 * Configuration for reaching the scoring service. Bound from {@code fraudfort.scoring.*}.
 *
 * <p>Timeouts use Spring Boot's {@link Duration} conversion: {@code 200ms}, {@code 1s},
 * {@code PT2S}; a bare number is milliseconds ({@code 2} = 2 ms). {@code readTimeout}
 * is a deadline for the whole response, not an idle time between reads.
 */
@ConfigurationProperties(prefix = "fraudfort.scoring")
public record ScoringProperties(
        @DefaultValue("http://localhost:8000") String baseUrl,
        @DefaultValue("200ms") Duration connectTimeout,
        @DefaultValue("1s") Duration readTimeout
) {
}
