package com.banking.transaction.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.kafka.listener.CommonErrorHandler;

import static org.assertj.core.api.Assertions.assertThat;

class TransactionKafkaRetryConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(TransactionKafkaRetryConfiguration.class);

    @Test
    void keepsTheFrameworkHandlerByDefault() {
        context.run(application -> assertThat(application).doesNotHaveBean(CommonErrorHandler.class));
    }

    @Test
    void enablingRetryUsesTheDefaultDelayWhenNoOverrideIsSet() {
        context.withPropertyValues("transaction.kafka.retry.enabled=true")
                .run(application -> assertThat(application).hasSingleBean(CommonErrorHandler.class));
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5_001})
    void rejectsAnOutOfRangeDelay(long delayMs) {
        context.withPropertyValues(
                "transaction.kafka.retry.enabled=true",
                "transaction.kafka.retry.delay-ms=" + delayMs
        ).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage(
                    "transaction.kafka.retry.delay-ms must be between 1 and 5000");
        });
    }
}
