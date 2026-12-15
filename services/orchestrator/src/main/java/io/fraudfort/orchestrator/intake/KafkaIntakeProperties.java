package io.fraudfort.orchestrator.intake;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Event intake from Kafka, bound from {@code fraudfort.kafka.*}. Off by default: the API alone
 * needs no broker. The stack in docker-compose.yml turns it on.
 *
 * @param enabled  start the consumer
 * @param topic    transactions topic; rejected events go to {@code <topic>.DLT}
 * @param clientId owner ({@code client_id}) recorded for every event from this topic. The topic
 *                 is an internal, trusted channel (compose network only); events cannot choose
 *                 their owner.
 */
@ConfigurationProperties(prefix = "fraudfort.kafka")
public record KafkaIntakeProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("fraudfort.transactions.v1") String topic,
        @DefaultValue("kafka:tx-generator") String clientId,
        @DefaultValue("3") int partitions
) {
    public String deadLetterTopic() {
        return topic + ".DLT";
    }
}
