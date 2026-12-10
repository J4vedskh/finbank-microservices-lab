package com.banking.transaction.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "transaction.kafka.retry", name = "enabled", havingValue = "true")
public class TransactionKafkaRetryConfiguration {
    private static final long DEFAULT_RETRY_ATTEMPTS = 9;
    private static final long MAX_DELAY_MS = 5_000;

    @Bean
    DefaultErrorHandler transactionKafkaErrorHandler(
            @Value("${transaction.kafka.retry.delay-ms:500}") long delayMs
    ) {
        if (delayMs < 1 || delayMs > MAX_DELAY_MS) {
            throw new IllegalArgumentException("transaction.kafka.retry.delay-ms must be between 1 and 5000");
        }
        return new DefaultErrorHandler(new FixedBackOff(delayMs, DEFAULT_RETRY_ATTEMPTS));
    }
}
