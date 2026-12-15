package io.fraudfort.orchestrator.review;

import com.jayway.jsonpath.JsonPath;
import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.scoring.ScoringClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Intake → decision → analyst queue → verdict → monitoring, on a real PostgreSQL (Flyway V1-V6).
 * Only the scorer is stubbed, so each case gets a known score.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class AnalystWorkflowIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @MockitoBean
    ScoringClient scoringClient;

    static RequestPostProcessor as(String subject, String... scopes) {
        return jwt().jwt(j -> j.subject(subject)).authorities(Arrays.stream(scopes)
                .<GrantedAuthority>map(s -> new SimpleGrantedAuthority("SCOPE_" + s)).toList());
    }

    static final RequestPostProcessor ANALYST = as("analyst-1", "transactions:read", "transactions:analyst");
    static final RequestPostProcessor CLIENT = as("client-a", "transactions:write", "transactions:read");

    @BeforeEach
    void clean() {
        jdbc.update("DELETE FROM analyst_reviews");
        jdbc.update("DELETE FROM transactions");
        jdbc.update("DELETE FROM drift_reports");
    }

    private String create(String amount, double score, List<String> reasons) throws Exception {
        when(scoringClient.score(any())).thenReturn(ScoreResult.scored(score, "heuristic-0.1.0", reasons));
        return mvc.perform(post("/api/v1/transactions").with(CLIENT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cardId":"tok_syn_t1","customerId":"syn-cust-1","amount":%s,"currency":"EUR",
                                 "merchantCategory":"7995","country":"PL","deviceId":"syn-dev-1",
                                 "occurredAt":"2026-06-10T12:00:00Z"}""".formatted(amount)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    @Test
    void decisionIsStoredWithReasonsAndReturnedOnEveryRead() throws Exception {
        String blocked = create("7500.00", 0.7, List.of("high_amount", "high_risk_mcc:gambling"));
        String id = JsonPath.read(blocked, "$.id");
        mvc.perform(get("/api/v1/transactions/" + id).with(CLIENT))
                .andExpect(jsonPath("$.decision").value("BLOCKED"))
                .andExpect(jsonPath("$.decisionReasons", contains("score_at_or_above_block_threshold")))
                .andExpect(jsonPath("$.decisionPolicyVersion").value("rules-1:r=0.40,b=0.70,a=10000"))
                .andExpect(jsonPath("$.intakeChannel").value("API"))
                .andExpect(jsonPath("$.sourceEventId").doesNotExist());

        when(scoringClient.score(any())).thenReturn(ScoreResult.unavailable("TIMEOUT"));
        mvc.perform(post("/api/v1/transactions").with(CLIENT).contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cardId":"tok_syn_t2","customerId":"syn-cust-2","amount":5.00,"currency":"EUR",
                                 "merchantCategory":"5411","country":"PL","occurredAt":"2026-06-10T12:00:00Z"}"""))
                .andExpect(jsonPath("$.scoringStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.decision").value("REVIEW"))
                .andExpect(jsonPath("$.decisionReasons", contains("scoring_unavailable")));

        // The decision is part of the intake record: the database refuses to rewrite it.
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE transactions SET decision = 'APPROVED' WHERE id = ?::uuid", id))
                .hasMessageContaining("immutable");
    }

    @Test
    void alertQueueReviewAndConflict() throws Exception {
        create("45.00", 0.0, List.of());
        String blockedId = JsonPath.read(create("7500.00", 0.7, List.of("high_amount")), "$.id");
        String reviewId = JsonPath.read(create("1500.00", 0.4, List.of("elevated_amount", "off_hours_utc")), "$.id");

        // Clients without the analyst scope never see the queue.
        mvc.perform(get("/api/v1/alerts").with(CLIENT)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/transactions/" + blockedId + "/review").with(CLIENT)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"verdict\":\"LEGIT\"}"))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/alerts").with(ANALYST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.content[*].transaction.id", contains(reviewId, blockedId)))
                .andExpect(jsonPath("$.content[0].review").doesNotExist());

        mvc.perform(post("/api/v1/transactions/" + blockedId + "/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"verdict\":\"FRAUD\",\"note\":\"  card testing pattern  \"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verdict").value("FRAUD"))
                .andExpect(jsonPath("$.note").value("card testing pattern"))
                .andExpect(jsonPath("$.analystId").value("analyst-1"));

        // One verdict per transaction: a second analyst cannot overwrite it.
        mvc.perform(post("/api/v1/transactions/" + blockedId + "/review")
                        .with(as("analyst-2", "transactions:analyst"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"verdict\":\"LEGIT\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail", containsString("FRAUD")));

        mvc.perform(get("/api/v1/alerts?state=OPEN").with(ANALYST))
                .andExpect(jsonPath("$.content[*].transaction.id", contains(reviewId)));
        mvc.perform(get("/api/v1/alerts?state=REVIEWED").with(ANALYST))
                .andExpect(jsonPath("$.content[*].transaction.id", contains(blockedId)))
                .andExpect(jsonPath("$.content[0].review.verdict").value("FRAUD"));
        mvc.perform(get("/api/v1/transactions/" + blockedId + "/review").with(ANALYST))
                .andExpect(jsonPath("$.verdict").value("FRAUD"));
        // The verdict does not change the intake decision.
        mvc.perform(get("/api/v1/transactions/" + blockedId).with(ANALYST))
                .andExpect(jsonPath("$.decision").value("BLOCKED"));
    }

    @Test
    void reviewInputErrors() throws Exception {
        mvc.perform(post("/api/v1/transactions/00000000-0000-4000-8000-000000000001/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"verdict\":\"FRAUD\"}"))
                .andExpect(status().isNotFound());
        String id = JsonPath.read(create("7500.00", 0.9, List.of()), "$.id");
        mvc.perform(post("/api/v1/transactions/" + id + "/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"verdict\":\"MAYBE\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/transactions/" + id + "/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/transactions/" + id + "/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"verdict\":\"FRAUD\",\"note\":\"" + "x".repeat(501) + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/alerts?state=SOMETIMES").with(ANALYST)).andExpect(status().isBadRequest());
    }

    @Test
    void preDecisionRowsAreNotRecordedAndCannotBeReviewed() throws Exception {
        jdbc.update("""
                INSERT INTO transactions (id, client_id, card_id, customer_id, amount, currency, merchant_category,
                    country, occurred_at, intake_channel)
                VALUES ('00000000-0000-4000-8000-0000000000b1', 'client-a', 'tok_old', 'cust-old', 10, 'EUR',
                    '5411', 'PL', '2026-01-01T00:00:00Z', 'API')""");
        mvc.perform(get("/api/v1/transactions/00000000-0000-4000-8000-0000000000b1").with(ANALYST))
                .andExpect(jsonPath("$.decision").value("NOT_RECORDED"))
                .andExpect(jsonPath("$.decisionReasons").doesNotExist());
        mvc.perform(post("/api/v1/transactions/00000000-0000-4000-8000-0000000000b1/review").with(ANALYST)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"verdict\":\"LEGIT\"}"))
                .andExpect(status().isConflict());
    }

    @Test
    void latestDriftReportIsServedToAnalystsOnly() throws Exception {
        mvc.perform(get("/api/v1/monitoring/drift").with(ANALYST)).andExpect(status().isNotFound());
        jdbc.update("""
                INSERT INTO drift_reports (status, reference_size, current_size, psi, ks_statistic, js_divergence,
                    details, created_at)
                VALUES ('OK', 200, 200, 0.05, 0.03, 0.01, '{"breaches": []}', NOW() - INTERVAL '1 hour'),
                       ('DRIFT', 200, 200, 2.2, 0.63, 0.37, '{"breaches": ["psi"], "model_kind": "rule-based"}', NOW())""");
        mvc.perform(get("/api/v1/monitoring/drift").with(ANALYST))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DRIFT"))
                .andExpect(jsonPath("$.psi").value(2.2))
                .andExpect(jsonPath("$.details.breaches", contains("psi")));
        mvc.perform(get("/api/v1/monitoring/drift").with(CLIENT)).andExpect(status().isForbidden());
    }

    @Test
    void panelIsServedWithoutTokenAndWithStrictCsp() throws Exception {
        mvc.perform(get("/panel")).andExpect(redirectedUrl("/panel/index.html"));
        mvc.perform(get("/panel/index.html"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Security-Policy", containsString("default-src 'self'")))
                .andExpect(header().string("Content-Security-Policy", containsString("frame-ancestors 'none'")));
        mvc.perform(get("/panel/panel.js")).andExpect(status().isOk());
        mvc.perform(get("/panel/panel-core.js")).andExpect(status().isOk());
        // Static files only: the API behind them still needs a token.
        mvc.perform(get("/api/v1/alerts")).andExpect(status().isUnauthorized());
    }
}
