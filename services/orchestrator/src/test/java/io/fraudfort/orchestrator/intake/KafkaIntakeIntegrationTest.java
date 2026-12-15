package io.fraudfort.orchestrator.intake;

import com.sun.net.httpserver.HttpServer;
import io.fraudfort.orchestrator.transaction.IntakeChannel;
import io.fraudfort.orchestrator.transaction.Transaction;
import io.fraudfort.orchestrator.transaction.TransactionRepository;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Event intake against a real broker and database: Kafka (KRaft) and PostgreSQL in containers,
 * the real listener, error handler, scoring client and decision engine. The scorer is a local
 * HTTP stub that answers like the heuristic for the amounts used here.
 */
@SpringBootTest(properties = {
        "fraudfort.kafka.enabled=true",
        "fraudfort.kafka.topic=it.transactions",
        "spring.kafka.consumer.group-id=it-orchestrator",
})
@Testcontainers
class KafkaIntakeIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:4.1.1");

    static HttpServer scorer = startScorer();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", kafka::getBootstrapServers);
        registry.add("fraudfort.scoring.base-url", () -> "http://127.0.0.1:" + scorer.getAddress().getPort());
    }

    @AfterAll
    static void stopScorer() {
        scorer.stop(0);
    }

    /** 7500 EUR at a gambling MCC -> 0.7 like HeuristicModel; anything else -> 0.0. */
    static HttpServer startScorer() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/score", exchange -> {
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean risky = request.contains("\"merchant_category\":\"7995\"");
                byte[] body = (risky
                        ? "{\"fraud_score\":0.7,\"model_version\":\"stub\",\"reasons\":[\"high_amount\",\"high_risk_mcc:gambling\"],\"scored_at\":\"2026-06-10T12:00:00Z\"}"
                        : "{\"fraud_score\":0.0,\"model_version\":\"stub\",\"reasons\":[],\"scored_at\":\"2026-06-10T12:00:00Z\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Autowired
    KafkaTemplate<String, String> template;

    @Autowired
    TransactionRepository repository;

    static String event(String eventId, String amount, String mcc) {
        return """
                {"eventId":"%s","transaction":{"cardId":"tok_syn_k1","customerId":"syn-cust-k1","amount":"%s",
                 "currency":"EUR","merchantCategory":"%s","country":"PL","deviceId":"syn-dev-k1",
                 "occurredAt":"2026-06-10T14:00:00Z"}}""".formatted(eventId, amount, mcc);
    }

    Optional<Transaction> stored(String eventId) {
        return repository.findByClientIdAndSourceEventId("kafka:tx-generator", eventId);
    }

    @Test
    void eventIsScoredDecidedAndStoredOnceAndPoisonGoesToDeadLetterTopic() throws Exception {
        template.send("it.transactions", "tok_syn_k1", event("it-block-1", "7500.00", "7995")).get();
        template.send("it.transactions", "tok_syn_k1", event("it-approve-1", "45.00", "5411")).get();

        await().atMost(Duration.ofSeconds(60)).until(() -> stored("it-block-1").isPresent()
                && stored("it-approve-1").isPresent());

        Transaction blocked = stored("it-block-1").orElseThrow();
        assertThat(blocked.getIntakeChannel()).isEqualTo(IntakeChannel.KAFKA);
        assertThat(blocked.getClientId()).isEqualTo("kafka:tx-generator");
        assertThat(blocked.recordedScore().orElseThrow().fraudScore()).isEqualTo(0.7);
        assertThat(blocked.recordedDecision().orElseThrow().decision().name()).isEqualTo("BLOCKED");
        assertThat(stored("it-approve-1").orElseThrow().recordedDecision().orElseThrow().decision().name())
                .isEqualTo("APPROVED");

        // At-least-once delivery: the same event again must not create a second transaction.
        long before = repository.count();
        template.send("it.transactions", "tok_syn_k1", event("it-block-1", "7500.00", "7995")).get();
        // Poison: not JSON, missing transaction, negative amount, and an unknown field.
        List<String> poison = List.of(
                "not json",
                "{\"eventId\":\"it-poison-1\"}",
                event("it-poison-2", "-5.00", "5411"),
                event("it-poison-3", "5.00", "5411").replace("\"eventId\"", "\"ownerOverride\":\"x\",\"eventId\""));
        for (String p : poison) {
            template.send("it.transactions", "tok_syn_k1", p).get();
        }
        // A marker after them proves the partition kept flowing past the bad records.
        template.send("it.transactions", "tok_syn_k1", event("it-after-poison", "12.00", "5411")).get();
        await().atMost(Duration.ofSeconds(60)).until(() -> stored("it-after-poison").isPresent());

        assertThat(repository.count()).isEqualTo(before + 1);
        assertThat(stored("it-poison-2")).isEmpty();
        assertThat(stored("it-poison-3")).isEmpty();

        List<ConsumerRecord<String, String>> dead = readAll("it.transactions.DLT", poison.size());
        assertThat(dead).extracting(ConsumerRecord::value).containsExactlyInAnyOrderElementsOf(poison);
        assertThat(dead).allSatisfy(r -> assertThat(r.headers().lastHeader("kafka_dlt-exception-fqcn"))
                .isNotNull());
    }

    private static List<ConsumerRecord<String, String>> readAll(String topic, int expected) {
        List<ConsumerRecord<String, String>> out = new ArrayList<>();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ConsumerConfig.GROUP_ID_CONFIG, "it-dlt-reader",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class))) {
            consumer.subscribe(List.of(topic));
            long deadline = System.currentTimeMillis() + 60_000;
            while (out.size() < expected && System.currentTimeMillis() < deadline) {
                consumer.poll(Duration.ofMillis(500)).forEach(out::add);
            }
        }
        return out;
    }
}
