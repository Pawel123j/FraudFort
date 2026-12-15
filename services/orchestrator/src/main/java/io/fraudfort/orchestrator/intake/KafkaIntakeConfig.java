package io.fraudfort.orchestrator.intake;

import io.fraudfort.orchestrator.transaction.TransactionService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.validation.Validator;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wiring for event intake; active only with {@code fraudfort.kafka.enabled=true}.
 *
 * <p>Error handling: an {@link InvalidEventException} goes straight to {@code <topic>.DLT};
 * other failures are retried twice (1 s apart) and then dead-lettered too. The DLT record keeps
 * the original value and Spring's exception headers (class and message, never the payload).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(KafkaIntakeProperties.class)
@ConditionalOnProperty(prefix = "fraudfort.kafka", name = "enabled", havingValue = "true")
class KafkaIntakeConfig {

    @Bean
    NewTopic transactionsTopic(KafkaIntakeProperties props) {
        return TopicBuilder.name(props.topic()).partitions(props.partitions()).replicas(1).build();
    }

    @Bean
    NewTopic transactionsDeadLetterTopic(KafkaIntakeProperties props) {
        return TopicBuilder.name(props.deadLetterTopic()).partitions(props.partitions()).replicas(1).build();
    }

    @Bean
    DefaultErrorHandler kafkaErrorHandler(KafkaOperations<Object, Object> template, KafkaIntakeProperties props) {
        // Explicit destination: same partition number on <topic>.DLT (created above with the same
        // partition count), instead of relying on the library's default suffix.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (record, ex) -> new TopicPartition(props.deadLetterTopic(), record.partition()));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 2L));
        handler.addNotRetryableExceptions(InvalidEventException.class);
        return handler;
    }

    @Bean
    TransactionEventListener transactionEventListener(TransactionService service, Validator validator,
                                                      JsonMapper json, KafkaIntakeProperties props,
                                                      MeterRegistry meters) {
        return new TransactionEventListener(service, validator, json, props, meters);
    }
}
