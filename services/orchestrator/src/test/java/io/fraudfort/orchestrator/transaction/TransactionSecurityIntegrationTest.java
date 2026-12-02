package io.fraudfort.orchestrator.transaction;

import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.scoring.ScoringClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static io.fraudfort.orchestrator.transaction.TransactionApiIntegrationTest.client;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** FF-01 / FF-02 regressions: authentication, scopes, data ownership, actuator exposure. */
@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class TransactionSecurityIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TransactionRepository repository;

    @MockitoBean
    private ScoringClient scoringClient;

    private Transaction ownedByB;

    @BeforeEach
    void seed() {
        repository.deleteAll();
        repository.save(tx("client-a"));
        ownedByB = repository.save(tx("client-b"));
        when(scoringClient.score(any())).thenReturn(ScoreResult.scored(0.1, "test", List.of()));
    }

    private static Transaction tx(String owner) {
        return new Transaction(UUID.randomUUID(), owner, "card-1", "cust-1", new BigDecimal("1.00"),
                "EUR", "5411", "PL", null, Instant.parse("2026-06-10T08:00:00Z"));
    }

    @Test
    void anonymousRequestsAreRejected() throws Exception {
        mockMvc.perform(get("/api/v1/transactions")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/transactions/" + ownedByB.getId())).andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/v1/transactions").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void missingScopeIsForbidden() throws Exception {
        mockMvc.perform(get("/api/v1/transactions").with(client("client-a", "transactions:write")))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/transactions").with(client("client-a", "transactions:read"))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void clientCannotReadAnotherClientsTransaction() throws Exception {
        mockMvc.perform(get("/api/v1/transactions/" + ownedByB.getId()).with(client("client-a", "transactions:read")))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/transactions").with(client("client-a", "transactions:read")))
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].id").value(org.hamcrest.Matchers.not(ownedByB.getId().toString())));
    }

    /**
     * Two synthetic clients with identical card/customer data stay separate: each sees only
     * its own rows, and the page metadata counts only those rows too (no cross-client count
     * leak). The owner key is the exact JWT subject, so "CLIENT-A" is a different client.
     */
    @Test
    void twoClientsWithIdenticalDataSeeOnlyTheirOwnRecords() throws Exception {
        mockMvc.perform(get("/api/v1/transactions").with(client("client-a", "transactions:read")))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content", hasSize(1)));
        mockMvc.perform(get("/api/v1/transactions").with(client("client-b", "transactions:read")))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].id").value(ownedByB.getId().toString()));
        mockMvc.perform(get("/api/v1/transactions").with(client("CLIENT-A", "transactions:read")))
                .andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(get("/api/v1/transactions/" + ownedByB.getId()).with(client("CLIENT-B", "transactions:read")))
                .andExpect(status().isNotFound());
    }

    @Test
    void analystReadsAcrossClients() throws Exception {
        mockMvc.perform(get("/api/v1/transactions").with(client("soc-1", "transactions:read", "transactions:analyst")))
                .andExpect(jsonPath("$.totalElements").value(2));
        mockMvc.perform(get("/api/v1/transactions/" + ownedByB.getId())
                        .with(client("soc-1", "transactions:read", "transactions:analyst")))
                .andExpect(status().isOk());
    }

    @Test
    void createdTransactionIsOwnedByTheCaller() throws Exception {
        String body = """
                {"cardId":"card-9","customerId":"cust-9","amount":10.00,"currency":"EUR",
                 "merchantCategory":"5411","country":"PL","occurredAt":"2026-06-10T08:00:00Z"}""";
        mockMvc.perform(post("/api/v1/transactions").with(client("client-c", "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated());
        assert repository.findAll().stream().anyMatch(t -> "client-c".equals(t.getClientId()));
    }

    @Test
    void metricsRequireScopeButHealthIsPublic() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
        mockMvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics").with(client("client-a", "transactions:read")))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/metrics").with(client("prometheus", "metrics:read")))
                .andExpect(status().isOk());
    }

    /**
     * Access matrix of SecurityConfig#apiSecurity: protected API routes, the public probes
     * and the deny-all fallback, per caller. 401 = no/invalid credentials, 403 = valid token
     * without the required scope or a route outside the allowlist. Other codes mean the
     * request got past security (404: the {id} does not exist). An invalid bearer token is
     * rejected even on public routes: public means "no credentials needed", not "bad
     * credentials ignored".
     */
    @ParameterizedTest(name = "{0} {1} as {2} -> {3}")
    @CsvSource({
            // protected API: scope decides
            "GET,    /api/v1/transactions,           anonymous, 401",
            "GET,    /api/v1/transactions,           bad-token, 401",
            "GET,    /api/v1/transactions,           no-scope,  403",
            "GET,    /api/v1/transactions,           read,      200",
            "GET,    /api/v1/transactions,           write,     403",
            "GET,    /api/v1/transactions/{id},      anonymous, 401",
            "GET,    /api/v1/transactions/{id},      read,      404",
            "GET,    /api/v1/transactions/{id},      write,     403",
            "POST,   /api/v1/transactions,           anonymous, 401",
            "POST,   /api/v1/transactions,           bad-token, 401",
            "POST,   /api/v1/transactions,           read,      403",
            "POST,   /api/v1/transactions,           write,     201",
            // methods and paths outside the allowlist, whatever the scope
            "PUT,    /api/v1/transactions/{id},      write,     403",
            "DELETE, /api/v1/transactions/{id},      write,     403",
            "DELETE, /api/v1/transactions/{id},      anonymous, 401",
            "GET,    /api/v1/transactions/{id}/x,    read,      403",
            "GET,    /api/v1/other,                  read,      403",
            "GET,    /actuator,                      read,      403",
            "GET,    /actuator/env,                  anonymous, 401",
            // public probes
            "GET,    /actuator/health,               anonymous, 200",
            "GET,    /actuator/health/liveness,      anonymous, 200",
            "GET,    /actuator/health/readiness,     anonymous, 200",
            "GET,    /actuator/info,                 anonymous, 200",
            "GET,    /actuator/health,               no-scope,  200",
            "GET,    /actuator/health,               bad-token, 401",
            // metrics: dedicated scope
            "GET,    /actuator/metrics,              anonymous, 401",
            "GET,    /actuator/metrics,              write,     403",
            "GET,    /actuator/metrics,              metrics,   200",
            "GET,    /actuator/prometheus,           read,      403"
    })
    void accessMatrix(String method, String path, String caller, int expectedStatus) throws Exception {
        MockHttpServletRequestBuilder request = request(HttpMethod.valueOf(method),
                path.replace("{id}", "00000000-0000-0000-0000-000000000001"));
        if (method.equals("POST") || method.equals("PUT")) {
            request.contentType(MediaType.APPLICATION_JSON).content("""
                    {"cardId":"card-9","customerId":"cust-9","amount":10.00,"currency":"EUR",
                     "merchantCategory":"5411","country":"PL","occurredAt":"2026-06-10T08:00:00Z"}""");
        }
        switch (caller) {
            case "anonymous" -> { }
            case "bad-token" -> request.header("Authorization", "Bearer not-a-jwt");
            case "no-scope" -> request.with(client("client-a"));
            case "read" -> request.with(client("client-a", "transactions:read"));
            case "write" -> request.with(client("client-a", "transactions:write"));
            case "metrics" -> request.with(client("prometheus", "metrics:read"));
            default -> throw new IllegalArgumentException(caller);
        }

        mockMvc.perform(request).andExpect(status().is(expectedStatus));
    }

    @Test
    void unknownEndpointsAreDenied() throws Exception {
        mockMvc.perform(get("/actuator/env").with(client("client-a", "transactions:read")))
                .andExpect(status().isForbidden());
    }
}
