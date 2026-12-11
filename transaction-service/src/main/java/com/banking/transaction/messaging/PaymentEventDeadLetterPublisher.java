package com.banking.transaction.messaging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class PaymentEventDeadLetterPublisher implements ConsumerRecordRecoverer {
    private static final String NOT_ACKNOWLEDGED = "Kafka dead-letter metadata not acknowledged";

    private final String topic;
    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public PaymentEventDeadLetterPublisher(
            String topic, KafkaTemplate<Object, Object> kafkaTemplate, ObjectMapper objectMapper
    ) {
        this.topic = topic;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void accept(ConsumerRecord<?, ?> record, Exception failure) {
        String failureType = NestedExceptionUtils.getMostSpecificCause(failure).getClass().getSimpleName();
        var metadata = new FailureMetadata(record.topic(), record.partition(), record.offset(), failureType);
        String key = record.topic() + "-" + record.partition() + "@" + record.offset();
        try {
            var sent = kafkaTemplate.send(topic, key, objectMapper.writeValueAsString(metadata))
                    .get(5, TimeUnit.SECONDS);
            if (!sent.getRecordMetadata().hasOffset()) {
                throw new IllegalStateException("Kafka dead-letter broker returned no offset");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(NOT_ACKNOWLEDGED, exception);
        } catch (ExecutionException | TimeoutException | JsonProcessingException | RuntimeException exception) {
            throw new IllegalStateException(NOT_ACKNOWLEDGED, exception);
        }
    }

    private record FailureMetadata(String topic, int partition, long offset, String failureType) {
    }
}
