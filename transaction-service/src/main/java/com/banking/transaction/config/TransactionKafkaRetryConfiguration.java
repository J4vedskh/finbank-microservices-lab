package com.banking.transaction.config;

import com.banking.transaction.messaging.PaymentEventDeadLetterPublisher;
import com.banking.transaction.messaging.PaymentEventListener;
import com.banking.transaction.observability.TransactionBusinessMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "transaction.kafka.retry", name = "enabled", havingValue = "true")
public class TransactionKafkaRetryConfiguration {
    private static final long DEFAULT_RETRY_ATTEMPTS = 9;
    private static final long MAX_DELAY_MS = 5_000;

    @Bean
    DefaultErrorHandler transactionKafkaErrorHandler(
            @Value("${transaction.kafka.retry.delay-ms:500}") long delayMs,
            @Value("${transaction.kafka.retry.dead-letter-topic:}") String deadLetterTopic,
            ObjectProvider<KafkaTemplate<Object, Object>> templates,
            ObjectProvider<ConsumerFactory<?, ?>> consumerFactories,
            ObjectProvider<ObjectMapper> objectMappers,
            ObjectProvider<TransactionBusinessMetrics> businessMetrics
    ) {
        if (delayMs < 1 || delayMs > MAX_DELAY_MS) {
            throw new IllegalArgumentException("transaction.kafka.retry.delay-ms must be between 1 and 5000");
        }
        FixedBackOff backOff = new FixedBackOff(delayMs, DEFAULT_RETRY_ATTEMPTS);
        if (deadLetterTopic.isBlank()) {
            return new DefaultErrorHandler(backOff);
        }
        if (PaymentEventListener.PAYMENTS_TOPIC.equals(deadLetterTopic)
                || !deadLetterTopic.matches("[a-zA-Z0-9._-]{1,249}")
                || ".".equals(deadLetterTopic) || "..".equals(deadLetterTopic)) {
            throw new IllegalArgumentException("transaction.kafka.retry.dead-letter-topic must name a distinct Kafka topic");
        }
        KafkaTemplate<Object, Object> template = templates.getObject();
        if ("0".equals(String.valueOf(template.getProducerFactory()
                .getConfigurationProperties().get(ProducerConfig.ACKS_CONFIG)).strip())) {
            throw new IllegalArgumentException("Kafka dead-letter publication requires producer acknowledgements");
        }
        if (Boolean.parseBoolean(String.valueOf(
                consumerFactories.getObject().getConfigurationProperties().get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG)))) {
            throw new IllegalArgumentException("Kafka dead-letter publication requires container-managed offset commits");
        }
        return new DefaultErrorHandler(
                new PaymentEventDeadLetterPublisher(
                        deadLetterTopic, template, objectMappers.getObject(), businessMetrics.getObject()),
                backOff);
    }
}
