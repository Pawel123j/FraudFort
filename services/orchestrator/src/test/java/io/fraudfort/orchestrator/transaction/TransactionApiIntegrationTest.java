package io.fraudfort.orchestrator.transaction;

import com.jayway.jsonpath.JsonPath;
import io.fraudfort.orchestrator.scoring.ScoreResult;
import io.fraudfort.orchestrator.scoring.ScoringClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@Testcontainers
class TransactionApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TransactionRepository repository;

    @MockitoBean
    private ScoringClient scoringClient;

    static final String CLIENT = "client-a";

    static RequestPostProcessor client(String subject, String... scopes) {
        return jwt().jwt(j -> j.subject(subject)).authorities(
                java.util.Arrays.stream(scopes)
                        .<org.springframework.security.core.GrantedAuthority>map(s -> new SimpleGrantedAuthority("SCOPE_" + s))
                        .toList());
    }

    @BeforeEach
    void cleanDb() {
        repository.deleteAll();
    }

    @Test
    void postCreatesTransactionAndReturns201WithScore() throws Exception {
        when(scoringClient.score(any()))
                .thenReturn(ScoreResult.scored(0.73, "heuristic-0.1.0", List.of("high_amount")));

        String json = """
                {
                  "cardId": "4111111111111111",
                  "customerId": "c-001",
                  "amount": 129.90,
                  "currency": "EUR",
                  "merchantCategory": "5411",
                  "country": "PL",
                  "deviceId": "dev-abc",
                  "occurredAt": "2026-06-10T12:34:56Z"
                }
                """;

        mockMvc.perform(post("/api/v1/transactions").with(client(CLIENT, "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json))
                .andExpect(status().isCreated())
                .andExpect(header().exists("Location"))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.cardId").value("4111111111111111"))
                .andExpect(jsonPath("$.amount").value(129.90))
                .andExpect(jsonPath("$.currency").value("EUR"))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.fraudScore").value(0.73))
                .andExpect(jsonPath("$.scoringStatus").value("SCORED"))
                .andExpect(jsonPath("$.scoreReasons[0]").value("high_amount"));
    }

    @Test
    void postWithInvalidPayloadReturns400ProblemDetail() throws Exception {
        String badJson = """
                {
                  "cardId": "",
                  "customerId": "c-001",
                  "amount": -1.0,
                  "currency": "eur",
                  "merchantCategory": "12345",
                  "country": "POL",
                  "occurredAt": "2026-06-10T12:34:56Z"
                }
                """;

        mockMvc.perform(post("/api/v1/transactions").with(client(CLIENT, "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badJson))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Validation failed"))
                .andExpect(jsonPath("$.errors").isArray());
    }

    /**
     * The smallest invalid document: well-formed JSON, every required field missing.
     * The error list is complete and sorted, so the body is deterministic.
     */
    @Test
    void emptyObjectReturnsSortedValidationProblem() throws Exception {
        mockMvc.perform(post("/api/v1/transactions").with(client(CLIENT, "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Validation failed"))
                .andExpect(jsonPath("$.instance").value("/api/v1/transactions"))
                .andExpect(jsonPath("$.errors").value(contains(
                        "amount: must not be null",
                        "cardId: must not be blank",
                        "country: must not be blank",
                        "currency: must not be blank",
                        "customerId: must not be blank",
                        "merchantCategory: must not be blank",
                        "occurredAt: must not be null")));
    }

    /**
     * A document that cannot be read at all gets the same problem+json shape as a
     * validation failure (not the container's default error page), names the field when
     * one is known, and never echoes parser internals such as Java class names.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("unreadableDocuments")
    void unreadableDocumentReturnsMalformedBodyProblem(String body, List<String> expectedErrors) throws Exception {
        mockMvc.perform(post("/api/v1/transactions").with(client(CLIENT, "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentType(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Malformed request body"))
                .andExpect(jsonPath("$.instance").value("/api/v1/transactions"))
                .andExpect(jsonPath("$.errors").value(expectedErrors.isEmpty() ? empty() : contains(expectedErrors.toArray())))
                .andExpect(content().string(not(containsString("io.fraudfort"))))
                .andExpect(content().string(not(containsString("jackson"))));
    }

    static Stream<Arguments> unreadableDocuments() {
        String valid = """
                {"cardId":"tok_card_1","customerId":"c-001","amount":129.90,"currency":"EUR",
                 "merchantCategory":"5411","country":"PL","occurredAt":"2026-06-10T12:34:56Z"}""";
        return Stream.of(
                Arguments.of("{", List.of()),
                Arguments.of("", List.of()),
                Arguments.of("[]", List.of()),
                Arguments.of(valid.replace("129.90", "\"abc\""), List.of("amount: invalid value")),
                Arguments.of(valid.replace("2026-06-10T12:34:56Z", "yesterday"), List.of("occurredAt: invalid value")));
    }

    /**
     * The create response describes the stored record: a later GET returns the same value for
     * every record field. Amounts are compared numerically (the column has scale 4, so 129.90
     * reads back as 129.9000). The scoring outcome is stored with the transaction (V3), so
     * GET returns the same score, reasons and model version as the create response.
     */
    @ParameterizedTest(name = "occurredAt {0}")
    @CsvSource({
            "2026-06-10T12:34:56Z,              2026-06-10T12:34:56Z",         // typical: whole seconds
            "2026-06-10T12:34:56.123456Z,       2026-06-10T12:34:56.123456Z",  // already at storage precision
            "2026-06-10T12:34:56.123456789Z,    2026-06-10T12:34:56.123457Z",  // nanoseconds: rounded to micros
            "2026-06-10T12:34:56.1234565Z,      2026-06-10T12:34:56.123457Z",  // exactly half: rounds up
            "2026-06-10T05:59:59.9999996Z,      2026-06-10T06:00:00Z"          // rounding crosses the second
    })
    void createResponseMatchesLaterRead(String sentOccurredAt, String storedOccurredAt) throws Exception {
        when(scoringClient.score(any()))
                .thenReturn(ScoreResult.scored(0.2, "heuristic-0.1.0", List.of("elevated_amount")));
        String json = """
                {"cardId":"tok_card_1","customerId":"c-001","amount":129.90,"currency":"EUR",
                 "merchantCategory":"5411","country":"PL","deviceId":"dev-1","occurredAt":"%s"}"""
                .formatted(sentOccurredAt);

        String created = mockMvc.perform(post("/api/v1/transactions").with(client(CLIENT, "transactions:write"))
                        .contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.occurredAt").value(storedOccurredAt))
                .andExpect(jsonPath("$.scoringStatus").value("SCORED"))
                .andReturn().getResponse().getContentAsString();
        String id = JsonPath.read(created, "$.id");

        String read = mockMvc.perform(get("/api/v1/transactions/" + id).with(client(CLIENT, "transactions:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fraudScore").value(0.2))
                .andExpect(jsonPath("$.scoringStatus").value("SCORED"))
                .andExpect(jsonPath("$.scoreReasons", contains("elevated_amount")))
                .andExpect(jsonPath("$.scoringModelVersion").value("heuristic-0.1.0"))
                .andReturn().getResponse().getContentAsString();

        for (String field : List.of("id", "cardId", "customerId", "currency", "merchantCategory",
                "country", "deviceId", "occurredAt", "createdAt",
                "scoringStatus", "fraudScore", "scoreReasons", "scoringModelVersion")) {
            assertThat((Object) JsonPath.read(read, "$." + field)).as(field)
                    .isEqualTo(JsonPath.read(created, "$." + field));
        }
        assertThat(new BigDecimal(JsonPath.read(read, "$.amount").toString()))
                .isEqualByComparingTo(new BigDecimal(JsonPath.read(created, "$.amount").toString()));
    }

    @Test
    void getByIdReturnsTransaction() throws Exception {
        Transaction saved = repository.save(new Transaction(
                UUID.randomUUID(), CLIENT, "card-1", "cust-1",
                new BigDecimal("42.00"), "USD", "5411", "US",
                "dev-1", Instant.parse("2026-06-10T08:00:00Z")
        ));

        mockMvc.perform(get("/api/v1/transactions/" + saved.getId()).with(client(CLIENT, "transactions:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(saved.getId().toString()))
                .andExpect(jsonPath("$.amount").value(42.00))
                .andExpect(jsonPath("$.currency").value("USD"));
    }

    @Test
    void getByUnknownIdReturns404() throws Exception {
        mockMvc.perform(get("/api/v1/transactions/" + UUID.randomUUID()).with(client(CLIENT, "transactions:read")))
                .andExpect(status().isNotFound());
    }

    @Test
    void listReturnsPagedResults() throws Exception {
        for (int i = 0; i < 3; i++) {
            repository.save(new Transaction(
                    UUID.randomUUID(), CLIENT, "card-" + i, "cust-" + i,
                    new BigDecimal("10.00"), "EUR", "5411", "PL",
                    null, Instant.parse("2026-06-10T08:00:00Z")
            ));
        }

        mockMvc.perform(get("/api/v1/transactions").with(client(CLIENT, "transactions:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(3)))
                .andExpect(jsonPath("$.totalElements").value(3));
    }

    @Test
    void listCanBeSortedByAnAllowedProperty() throws Exception {
        for (String amount : List.of("10.00", "30.00", "20.00")) {
            repository.save(new Transaction(
                    UUID.randomUUID(), CLIENT, "card-s", "cust-s",
                    new BigDecimal(amount), "EUR", "5411", "PL",
                    null, Instant.parse("2026-06-10T08:00:00Z")
            ));
        }

        mockMvc.perform(get("/api/v1/transactions").param("sort", "amount,desc")
                        .with(client(CLIENT, "transactions:read")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(3)))
                .andExpect(jsonPath("$.content[0].amount").value(30.00))
                .andExpect(jsonPath("$.content[2].amount").value(10.00));
    }

    @Test
    void listRejectsUnknownAndNonSortableProperties() throws Exception {
        // An unknown name used to bubble up as an unhandled exception (HTTP 500);
        // identifiers are deliberately not sortable either.
        for (String property : List.of("doesNotExist", "cardId", "clientId", "customerId")) {
            mockMvc.perform(get("/api/v1/transactions").param("sort", property + ",asc")
                            .with(client(CLIENT, "transactions:read")))
                    .andExpect(status().isBadRequest());
        }
    }
}
