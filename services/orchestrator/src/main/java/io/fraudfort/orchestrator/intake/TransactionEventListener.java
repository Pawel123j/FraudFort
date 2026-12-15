package io.fraudfort.orchestrator.intake;

import io.fraudfort.orchestrator.transaction.ClientPrincipal;
import io.fraudfort.orchestrator.transaction.TransactionService;
import jakarta.validation.ConstraintViolation;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Validator;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Consumes transaction events and runs them through the same score → decide → store path as the
 * API. Invalid events raise {@link InvalidEventException}, which the error handler sends to the
 * dead-letter topic without retries. A failure that may be transient (e.g. the database is down)
 * is retried, then dead-lettered as well, so one bad record never blocks the partition.
 */
class TransactionEventListener {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventListener.class);

    private final TransactionService service;
    private final Validator validator;
    private final JsonMapper json;
    private final ClientPrincipal owner;
    private final Counter rejected;

    TransactionEventListener(TransactionService service, Validator validator, JsonMapper json,
                             KafkaIntakeProperties props, MeterRegistry meters) {
        this.rejected = Counter.builder("fraudfort.intake.rejected")
                .description("Events refused as invalid and sent to the dead-letter topic").register(meters);
        this.service = service;
        this.validator = validator;
        // Same contract as the API: unknown fields are a contract violation, not silently dropped.
        this.json = json.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        this.owner = new ClientPrincipal(props.clientId(), false);
    }

    @KafkaListener(topics = "${fraudfort.kafka.topic:fraudfort.transactions.v1}",
            groupId = "${spring.kafka.consumer.group-id:fraudfort-orchestrator}")
    void onEvent(ConsumerRecord<String, String> record) {
        TransactionEvent event = parse(record.value());
        var result = service.ingestEvent(event.eventId(), event.transaction(), owner);
        if (result.duplicate()) {
            log.info("Event {} already stored as tx {}, skipped (partition {}, offset {})",
                    event.eventId(), result.transaction().getId(), record.partition(), record.offset());
        } else {
            log.debug("Event {} stored as tx {}", event.eventId(), result.transaction().getId());
        }
    }

    TransactionEvent parse(String payload) {
        try {
            return parseOrThrow(payload);
        } catch (InvalidEventException ex) {
            rejected.increment();
            throw ex;
        }
    }

    private TransactionEvent parseOrThrow(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new InvalidEventException("empty event");
        }
        TransactionEvent event;
        try {
            event = json.readValue(payload, TransactionEvent.class);
        } catch (JacksonException ex) {
            // Never echo the payload: it carries card/customer identifiers.
            throw new InvalidEventException("event is not valid JSON for the contract ("
                    + ex.getClass().getSimpleName() + ")");
        }
        if (event == null) {
            throw new InvalidEventException("empty event");
        }
        Set<ConstraintViolation<TransactionEvent>> violations = validator.validate(event);
        if (!violations.isEmpty()) {
            throw new InvalidEventException("event violates the contract: " + violations.stream()
                    .map(v -> v.getPropertyPath() + " " + v.getMessage())
                    .sorted()
                    .collect(Collectors.joining("; ")));
        }
        return event;
    }
}
