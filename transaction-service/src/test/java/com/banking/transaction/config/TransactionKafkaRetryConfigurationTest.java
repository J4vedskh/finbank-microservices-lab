package com.banking.transaction.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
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
    @ValueSource(strings = {"payments", "..", "invalid/topic"})
    void rejectsAnInvalidOrRecursiveDeadLetterDestination(String topic) {
        context.withPropertyValues(
                "transaction.kafka.retry.enabled=true",
                "transaction.kafka.retry.dead-letter-topic=" + topic
        ).run(application -> {
            assertThat(application).hasFailed();
            assertThat(application.getStartupFailure()).hasRootCauseMessage(
                    "transaction.kafka.retry.dead-letter-topic must name a distinct Kafka topic");
        });
    }

    @ParameterizedTest
    @CsvSource({
            "spring.kafka.producer.acks=0, Kafka dead-letter publication requires producer acknowledgements",
            "spring.kafka.consumer.enable-auto-commit=true, Kafka dead-letter publication requires container-managed offset commits"
    })
    void rejectsSettingsThatBypassAcknowledgementOrOffsetControl(String property, String reason) {
        context.withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class, JacksonAutoConfiguration.class))
                .withPropertyValues(
                        "transaction.kafka.retry.enabled=true",
                        "transaction.kafka.retry.dead-letter-topic=payments.dead-letter",
                        property
                ).run(application -> {
                    assertThat(application).hasFailed();
                    assertThat(application.getStartupFailure()).hasRootCauseMessage(reason);
                });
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
