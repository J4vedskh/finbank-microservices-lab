package com.banking.transaction.messaging;

import com.banking.transaction.observability.TransactionBusinessMetrics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConsumerRecordRecoverer;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class PaymentEventDeadLetterPublisher implements ConsumerRecordRecoverer {
    private static final String NOT_ACKNOWLEDGED = "Kafka dead-letter metadata not acknowledged";
    private static final Logger LOGGER = LoggerFactory.getLogger(PaymentEventDeadLetterPublisher.class);

    private final String topic;
    private final KafkaTemplate<Object, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionBusinessMetrics businessMetrics;

    public PaymentEventDeadLetterPublisher(
            String topic,
            KafkaTemplate<Object, Object> kafkaTemplate,
            ObjectMapper objectMapper,
            TransactionBusinessMetrics businessMetrics
    ) {
        this.topic = topic;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.businessMetrics = businessMetrics;
    }

    @Override
    public void accept(ConsumerRecord<?, ?> record, Exception failure) {
        String failureType = NestedExceptionUtils.getMostSpecificCause(failure).getClass().getSimpleName();
        var metadata = new FailureMetadata(record.topic(), record.partition(), record.offset(), failureType);
        String key = record.topic() + "-" + record.partition() + "@" + record.offset();
        boolean acknowledged = false;
        try {
            var sent = kafkaTemplate.send(topic, key, objectMapper.writeValueAsString(metadata))
                    .get(5, TimeUnit.SECONDS);
            if (!sent.getRecordMetadata().hasOffset()) {
                throw new IllegalStateException("Kafka dead-letter broker returned no offset");
            }
            acknowledged = true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(NOT_ACKNOWLEDGED, exception);
        } catch (ExecutionException | TimeoutException | JsonProcessingException | RuntimeException exception) {
            throw new IllegalStateException(NOT_ACKNOWLEDGED, exception);
        } finally {
            recordPublicationOutcome(acknowledged);
        }
    }

    private void recordPublicationOutcome(boolean acknowledged) {
        try {
            businessMetrics.recordDeadLetterPublication(acknowledged);
        } catch (RuntimeException exception) {
            LOGGER.warn("Unable to record dead-letter publication metric (failureType={})",
                    exception.getClass().getSimpleName());
        }
    }

    private record FailureMetadata(String topic, int partition, long offset, String failureType) {
    }
}
