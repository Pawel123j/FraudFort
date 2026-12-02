package io.fraudfort.orchestrator.security;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** FF-01: decoder configuration is fail-closed and tokens must match issuer and audience. */
class SecurityConfigTest {

    private static final String ISSUER = "https://issuer.fraudfort.test/";

    private static Jwt token(String issuer, List<String> audience) {
        return token(issuer, audience, "client-a");
    }

    private static Jwt token(String issuer, List<String> audience, String subject) {
        Instant now = Instant.now();
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "RS256")
                .issuer(issuer).audience(audience)
                .issuedAt(now.minusSeconds(5)).expiresAt(now.plusSeconds(300));
        if (subject != null) {
            builder.subject(subject);
        }
        return builder.build();
    }

    @Test
    void decoderRefusesToStartWithoutIssuerOrAudience() {
        SecurityConfig config = new SecurityConfig();
        assertThatThrownBy(() -> config.jwtDecoder("", "", "fraudfort-api"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("ISSUER");
        assertThatThrownBy(() -> config.jwtDecoder(ISSUER, "https://issuer.fraudfort.test/jwks", ""))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("AUDIENCE");
    }

    @Test
    void validatorAcceptsOnlyMatchingIssuerAndAudience() {
        var validator = SecurityConfig.tokenValidator(ISSUER, "fraudfort-api");
        assertThat(validator.validate(token(ISSUER, List.of("fraudfort-api"))).hasErrors()).isFalse();
        assertThat(validator.validate(token(ISSUER, List.of("other-api"))).hasErrors()).isTrue();
        assertThat(validator.validate(token("https://evil.test/", List.of("fraudfort-api"))).hasErrors()).isTrue();
    }

    /**
     * {@code sub} is the owner key of every transaction (transactions.client_id, varchar 255).
     * A token that cannot name its client is an invalid token (401), not a server error.
     */
    @Test
    void validatorRequiresUsableSubject() {
        var validator = SecurityConfig.tokenValidator(ISSUER, "fraudfort-api");
        List<String> aud = List.of("fraudfort-api");

        assertThat(validator.validate(token(ISSUER, aud, null)).hasErrors()).as("no sub").isTrue();
        assertThat(validator.validate(token(ISSUER, aud, "")).hasErrors()).as("empty sub").isTrue();
        assertThat(validator.validate(token(ISSUER, aud, "   ")).hasErrors()).as("blank sub").isTrue();
        assertThat(validator.validate(token(ISSUER, aud, "c".repeat(256))).hasErrors()).as("256 chars").isTrue();

        assertThat(validator.validate(token(ISSUER, aud, "c".repeat(255))).hasErrors()).as("255 chars").isFalse();
        assertThat(validator.validate(token(ISSUER, aud, "client-a")).hasErrors()).as("typical").isFalse();
    }
}
