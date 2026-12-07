package io.fraudfort.orchestrator.transaction;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import io.fraudfort.orchestrator.OrchestratorApplication;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The scoring outcome taken at intake is the record of what the scorer decided. This test runs
 * the real application twice against one PostgreSQL database, with a real HTTP scorer stub and
 * the real {@code ScoringClient} (no mocks), to show that:
 * <ul>
 *   <li>the score, reasons, rule-set version and scoring time read back unchanged after a restart;</li>
 *   <li>a scorer outage is stored as {@code UNAVAILABLE} with its cause, and reads back the same;</li>
 *   <li>a row written before V3 (migrated from a V2 database) reads back as {@code NOT_RECORDED},
 *       with no invented score;</li>
 *   <li>the database refuses to rewrite or back-fill a recorded outcome.</li>
 * </ul>
 */
@Testcontainers
class ScoringOutcomePersistenceIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    static final String CLIENT = "client-a";
    static final UUID LEGACY_ID = UUID.fromString("00000000-0000-4000-8000-0000000000a1");
    static final String SCORER_BODY = """
            {"fraud_score": 0.65, "model_version": "heuristic-0.1.0",
             "reasons": ["high_amount", "high_risk_mcc:gambling"],
             "scored_at": "2026-06-10T02:30:00.123456Z"}""";
    static final List<String> SCORING_FIELDS = List.of(
            "scoringStatus", "fraudScore", "scoreReasons", "scoringModelVersion", "scoredAt", "scoringFailure");

    static HttpServer scorer;

    @BeforeAll
    static void databaseAtV2WithALegacyRowAndARunningScorer() throws Exception {
        // A database as it was before scoring outcomes were stored.
        Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target("2")
                .load()
                .migrate();
        try (Connection c = jdbc()) {
            c.createStatement().executeUpdate("""
                    INSERT INTO transactions (id, client_id, card_id, customer_id, amount, currency,
                        merchant_category, country, device_id, occurred_at)
                    VALUES ('%s', '%s', 'tok_card_legacy', 'cust-legacy', 50.00, 'EUR', '5411', 'PL',
                        'dev-legacy', '2026-06-01T10:00:00Z')""".formatted(LEGACY_ID, CLIENT));
        }

        scorer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        scorer.createContext("/score", exchange -> {
            byte[] body = SCORER_BODY.getBytes(StandardCharsets.UTF_8);
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        scorer.start();
    }

    @AfterAll
    static void stopScorer() {
        if (scorer != null) {
            scorer.stop(0);
        }
    }

    @Test
    void recordedOutcomeSurvivesRestartAndLegacyRowsStayHonest() throws Exception {
        String scorerUrl = "http://127.0.0.1:" + scorer.getAddress().getPort();
        String scoredCreate;
        String unavailableCreate;

        try (ConfigurableApplicationContext first = start(scorerUrl)) {
            MockMvc api = mockMvc(first);

            // Migrated pre-V3 row: nothing was recorded, nothing is invented.
            api.perform(get("/api/v1/transactions/" + LEGACY_ID).with(client("transactions:read")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.scoringStatus").value("NOT_RECORDED"))
                    .andExpect(jsonPath("$.fraudScore").doesNotExist())
                    .andExpect(jsonPath("$.scoreReasons").doesNotExist())
                    .andExpect(jsonPath("$.scoringModelVersion").doesNotExist())
                    .andExpect(jsonPath("$.scoringFailure").doesNotExist());

            scoredCreate = api.perform(create("7500.00", "7995"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.scoringStatus").value("SCORED"))
                    .andExpect(jsonPath("$.fraudScore").value(0.65))
                    .andExpect(jsonPath("$.scoreReasons", contains("high_amount", "high_risk_mcc:gambling")))
                    .andExpect(jsonPath("$.scoringModelVersion").value("heuristic-0.1.0"))
                    .andExpect(jsonPath("$.scoredAt").value("2026-06-10T02:30:00.123456Z"))
                    .andExpect(jsonPath("$.scoringFailure").doesNotExist())
                    .andReturn().getResponse().getContentAsString();

            // Scoring service goes down: intake continues and the outage itself is recorded.
            scorer.stop(0);
            unavailableCreate = api.perform(create("20.00", "5411"))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.scoringStatus").value("UNAVAILABLE"))
                    .andExpect(jsonPath("$.scoringFailure").value("CONNECTION_FAILED"))
                    .andExpect(jsonPath("$.fraudScore").doesNotExist())
                    .andExpect(jsonPath("$.scoreReasons").doesNotExist())
                    .andReturn().getResponse().getContentAsString();
        }

        // Restart: a new application instance on the same database, scorer still down.
        try (ConfigurableApplicationContext second = start(scorerUrl)) {
            MockMvc api = mockMvc(second);
            for (String created : List.of(scoredCreate, unavailableCreate)) {
                String id = JsonPath.read(created, "$.id");
                String read = api.perform(get("/api/v1/transactions/" + id).with(client("transactions:read")))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString();
                assertThat(scoringFields(read)).as("scoring outcome of %s after restart", id)
                        .isEqualTo(scoringFields(created));
            }
            api.perform(get("/api/v1/transactions/" + LEGACY_ID).with(client("transactions:read")))
                    .andExpect(jsonPath("$.scoringStatus").value("NOT_RECORDED"));
        }

        // The recorded outcome cannot be rewritten, and a legacy row cannot be back-filled.
        String scoredId = JsonPath.read(scoredCreate, "$.id");
        try (Connection c = jdbc()) {
            assertThatThrownBy(() -> c.createStatement().executeUpdate(
                    "UPDATE transactions SET fraud_score = 0.01 WHERE id = '" + scoredId + "'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("immutable");
            assertThatThrownBy(() -> c.createStatement().executeUpdate(
                    "UPDATE transactions SET scoring_status = 'UNAVAILABLE', scoring_failure = 'UNKNOWN'"
                            + " WHERE id = '" + LEGACY_ID + "'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("immutable");
        }
    }

    private static Map<String, Object> scoringFields(String json) {
        Map<String, Object> all = JsonPath.read(json, "$");
        Map<String, Object> picked = new java.util.LinkedHashMap<>();
        for (String field : SCORING_FIELDS) {
            picked.put(field, all.get(field));
        }
        return picked;
    }

    private static ConfigurableApplicationContext start(String scorerUrl) {
        // Command-line arguments: they outrank application.yml (builder "properties" would not).
        return new SpringApplicationBuilder(OrchestratorApplication.class).run(
                "--spring.datasource.url=" + postgres.getJdbcUrl(),
                "--spring.datasource.username=" + postgres.getUsername(),
                "--spring.datasource.password=" + postgres.getPassword(),
                "--fraudfort.scoring.base-url=" + scorerUrl,
                "--server.port=0");
    }

    private static MockMvc mockMvc(ConfigurableApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup((WebApplicationContext) context)
                .apply(springSecurity())
                .build();
    }

    private static org.springframework.test.web.servlet.RequestBuilder create(String amount, String mcc) {
        return post("/api/v1/transactions").with(client("transactions:write"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"cardId":"tok_card_syn_1","customerId":"cust-syn-1","amount":%s,"currency":"EUR",
                         "merchantCategory":"%s","country":"PL","deviceId":"dev-syn-1",
                         "occurredAt":"2026-06-10T12:00:00Z"}""".formatted(amount, mcc));
    }

    private static RequestPostProcessor client(String scope) {
        return jwt().jwt(j -> j.subject(CLIENT))
                .authorities(new SimpleGrantedAuthority("SCOPE_" + scope));
    }

    private static Connection jdbc() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }
}
