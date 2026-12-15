package io.fraudfort.orchestrator.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.util.StringUtils;

import java.util.Collection;

/**
 * FF-01: the transaction API is an OAuth2 resource server.
 *
 * <ul>
 *   <li>Every {@code /api/**} request needs a valid JWT from the configured issuer
 *       ({@code FRAUDFORT_JWT_ISSUER_URI}) with the configured audience
 *       ({@code FRAUDFORT_JWT_AUDIENCE}). There are no defaults and no shared secret: the
 *       service does not start without an issuer (fail-closed).</li>
 *   <li>Function-level authorization by scope: {@code transactions:write} for POST,
 *       {@code transactions:read} for GET. Object-level authorization (a client sees only
 *       its own transactions unless it has {@code transactions:analyst}) is enforced in
 *       {@code TransactionService}.</li>
 *   <li>Analyst API ({@code /api/v1/alerts}, {@code /api/v1/transactions/{id}/review},
 *       {@code /api/v1/monitoring/**}) needs {@code transactions:analyst}.</li>
 *   <li>The analyst panel's static files ({@code /panel/**}) are public: they hold no data, and
 *       every call they make needs the analyst's bearer token. Strict CSP: same-origin only.</li>
 *   <li>Actuator: health/info are public probes; metrics/prometheus need
 *       {@code SCOPE_metrics:read}. Anything else is denied.</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable()) // stateless bearer-token API, no cookies
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                        "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                                + "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")))
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.POST, "/api/v1/transactions")
                        .hasAuthority("SCOPE_transactions:write")
                        .requestMatchers(HttpMethod.GET, "/api/v1/transactions", "/api/v1/transactions/*")
                        .hasAuthority("SCOPE_transactions:read")
                        .requestMatchers(HttpMethod.GET, "/api/v1/alerts", "/api/v1/monitoring/drift")
                        .hasAuthority("SCOPE_transactions:analyst")
                        .requestMatchers("/api/v1/transactions/*/review")
                        .hasAuthority("SCOPE_transactions:analyst")
                        .requestMatchers(HttpMethod.GET, "/panel", "/panel/", "/panel/*").permitAll()
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers("/actuator/metrics", "/actuator/metrics/**", "/actuator/prometheus")
                        .hasAuthority("SCOPE_metrics:read")
                        .requestMatchers("/error").permitAll()
                        .anyRequest().denyAll())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> { }));
        return http.build();
    }

    /**
     * Decoder bound to the configured issuer and audience. Keys come from the issuer's
     * JWKS (resolved lazily on first use), never from a value in this repository.
     */
    @Bean
    JwtDecoder jwtDecoder(@Value("${spring.security.oauth2.resourceserver.jwt.issuer-uri:}") String issuer,
                          @Value("${spring.security.oauth2.resourceserver.jwt.jwk-set-uri:}") String jwkSetUri,
                          @Value("${fraudfort.security.jwt.audience:}") String audience) {
        if (!StringUtils.hasText(issuer)) {
            throw new IllegalStateException("FRAUDFORT_JWT_ISSUER_URI is required");
        }
        if (!StringUtils.hasText(audience)) {
            throw new IllegalStateException("FRAUDFORT_JWT_AUDIENCE is required");
        }
        NimbusJwtDecoder decoder = StringUtils.hasText(jwkSetUri)
                ? NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build()
                : NimbusJwtDecoder.withIssuerLocation(issuer).build();
        decoder.setJwtValidator(tokenValidator(issuer, audience));
        return decoder;
    }

    /** Longest subject that fits transactions.client_id (V2 migration: varchar(255)). */
    static final int MAX_SUBJECT_LENGTH = 255;

    /**
     * Issuer, expiry/not-before (default validators) and audience must all match, and the
     * subject must be usable as the data owner: present, not blank, at most 255 characters.
     * Without this a token lacking a usable {@code sub} passed authentication and failed later
     * with a 500 (ClientPrincipal / database) instead of a 401.
     */
    static OAuth2TokenValidator<Jwt> tokenValidator(String issuer, String audience) {
        OAuth2TokenValidator<Jwt> audienceValidator = new JwtClaimValidator<Collection<String>>(
                "aud", aud -> aud != null && aud.contains(audience));
        OAuth2TokenValidator<Jwt> subjectValidator = new JwtClaimValidator<Object>(
                "sub", sub -> sub instanceof String s && !s.isBlank() && s.length() <= MAX_SUBJECT_LENGTH);
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer), audienceValidator, subjectValidator);
    }
}
