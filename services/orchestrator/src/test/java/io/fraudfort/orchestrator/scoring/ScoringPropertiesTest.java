package io.fraudfort.orchestrator.scoring;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins how timeout values are read. Spring Boot's default unit for a {@link Duration}
 * is milliseconds, so a bare number means ms: {@code 2} is 2 ms, not 2 s.
 */
class ScoringPropertiesTest {

    @Test
    void defaultsMatchDocumentedValues() {
        ScoringProperties props = bind(Map.of());

        assertThat(props.baseUrl()).isEqualTo("http://localhost:8000");
        assertThat(props.connectTimeout()).isEqualTo(Duration.ofMillis(200));
        assertThat(props.readTimeout()).isEqualTo(Duration.ofSeconds(1));
    }

    @ParameterizedTest
    @CsvSource({
            "1s,     1000",
            "1500ms, 1500",
            "PT2S,   2000",
            "1000,   1000",  // bare number = milliseconds
            "2,      2"      // NOT two seconds
    })
    void readTimeoutUnitDefaultsToMilliseconds(String configured, long expectedMillis) {
        ScoringProperties props = bind(Map.of("fraudfort.scoring.read-timeout", configured));

        assertThat(props.readTimeout()).isEqualTo(Duration.ofMillis(expectedMillis));
    }

    @Test
    void environmentVariableUsesTheSameUnitRules() {
        var env = new SystemEnvironmentPropertySource("env", Map.of(
                "FRAUDFORT_SCORING_READ_TIMEOUT", "2",
                "FRAUDFORT_SCORING_CONNECT_TIMEOUT", "1s"));

        ScoringProperties props = new Binder(ConfigurationPropertySources.from(env))
                .bindOrCreate("fraudfort.scoring", ScoringProperties.class);

        assertThat(props.readTimeout()).isEqualTo(Duration.ofMillis(2));
        assertThat(props.connectTimeout()).isEqualTo(Duration.ofSeconds(1));
    }

    private static ScoringProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("fraudfort.scoring", ScoringProperties.class);
    }
}
