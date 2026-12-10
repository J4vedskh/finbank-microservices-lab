package com.banking.transaction.messaging;

import com.banking.transaction.config.TransactionKafkaRetryConfiguration;
import com.banking.transaction.entity.Transaction;
import com.banking.transaction.observability.TransactionBusinessMetrics;
import com.banking.transaction.repository.TransactionRepository;
import com.banking.transaction.service.TransactionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DataJpaTest(showSql = false, properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "transaction.kafka.retry.enabled=true",
        "transaction.kafka.retry.delay-ms=500"
})
@ImportAutoConfiguration(KafkaAutoConfiguration.class)
@Import({
        PaymentEventListener.class,
        TransactionService.class,
        TransactionBusinessMetrics.class,
        TransactionKafkaRetryConfiguration.class
})
@EmbeddedKafka(
        kraft = true, partitions = 1, topics = "payments",
        bootstrapServersProperty = "spring.embedded.kafka.brokers"
)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentEventKafkaIntegrationTest {
    @Autowired
    private KafkaTemplate<String, String> producer;
    @Autowired
    private TransactionRepository transactions;
    @Autowired
    private SimpleMeterRegistry meters;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @SpyBean
    private TransactionService transactionService;

    @Test
    void recordsPaymentFromKafkaAndKeepsTheOriginalRowOnReplay() throws Exception {
        var duplicates = meters.get(TransactionBusinessMetrics.DUPLICATE_EVENTS_METRIC).counter();
        assertThat(duplicates.count()).isZero();

        publishPayment();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(
                () -> assertThat(transactions.findByPaymentId(42L)).isPresent());
        Transaction original = transactions.findByPaymentId(42L).orElseThrow();
        assertThat(original.getFromAccount()).isEqualTo(1L);
        assertThat(original.getToAccount()).isEqualTo(2L);
        assertThat(original.getAmount()).isEqualByComparingTo("750.00");
        assertThat(original.getStatus()).isEqualTo("COMPLETED");

        publishPayment();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(
                () -> assertThat(duplicates.count()).isEqualTo(1.0));
        assertThat(transactions.findAll()).filteredOn(row -> Long.valueOf(42L).equals(row.getPaymentId()))
                .singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo(original.getId());
            assertThat(row.getCreatedAt()).isEqualTo(original.getCreatedAt());
        });
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void malformedPaymentLogsSafelyAndDoesNotBlockTheNextRecord(CapturedOutput output) throws Exception {
        String invalidField = "private-field-sentinel";
        producer.send("payments", 0, "77", "77|" + invalidField + "|2|750.00")
                .get(15, TimeUnit.SECONDS);
        var next = producer.send("payments", 0, "78", "78|1|2|15.00")
                .get(15, TimeUnit.SECONDS).getRecordMetadata();

        await().atMost(Duration.ofSeconds(25)).untilAsserted(() ->
                assertThat(output.getAll()).contains(
                        "FixedBackOff{interval=500, currentAttempts=10, maxAttempts=9} exhausted for payments",
                        "Invalid payment event: expected paymentId|fromAccount|toAccount|amount"));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(transactions.findByPaymentId(78L)).hasValueSatisfying(row ->
                        assertThat(row.getStatus()).isEqualTo("COMPLETED")));
        try (Admin admin = brokerAdmin()) {
            awaitCommittedOffset(admin, next);
        }
        assertThat(output.getAll()).doesNotContain(invalidField);
        assertThat(transactions.findByPaymentId(77L)).isEmpty();
    }

    @Test
    void transientFailureIsRedeliveredBeforeTheOffsetAdvances() throws Exception {
        String payload = "79|1|2|25.00";
        var retryStarted = new CountDownLatch(1);
        var resumeRetry = new CountDownLatch(1);
        doThrow(new TransientDataAccessResourceException("Simulated first-attempt failure"))
                .doAnswer(invocation -> {
                    retryStarted.countDown();
                    assertThat(resumeRetry.await(30, TimeUnit.SECONDS)).isTrue();
                    return invocation.callRealMethod();
                }).when(transactionService).recordPaymentEvent(payload);

        try (Admin admin = brokerAdmin()) {
            RecordMetadata record;
            try {
                record = producer.send("payments", 0, "79", payload)
                        .get(15, TimeUnit.SECONDS).getRecordMetadata();
                assertThat(retryStarted.await(25, TimeUnit.SECONDS)).isTrue();
                assertThat(transactions.findByPaymentId(79L)).isEmpty();
                var committed = committedOffset(admin, record);
                if (committed != null) {
                    assertThat(committed.offset()).isLessThanOrEqualTo(record.offset());
                }
            } finally {
                resumeRetry.countDown();
            }
            awaitCommittedOffset(admin, record);
        }

        assertThat(transactions.findByPaymentId(79L)).hasValueSatisfying(row -> {
            assertThat(row.getStatus()).isEqualTo("COMPLETED");
            assertThat(row.getAmount()).isEqualByComparingTo("25.00");
        });
        verify(transactionService, times(2)).recordPaymentEvent(payload);
    }

    private Admin brokerAdmin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()));
    }

    private void awaitCommittedOffset(Admin admin, RecordMetadata record) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            var committed = committedOffset(admin, record);
            assertThat(committed).isNotNull();
            assertThat(committed.offset()).isEqualTo(record.offset() + 1);
        });
    }

    private OffsetAndMetadata committedOffset(Admin admin, RecordMetadata record) throws Exception {
        return admin.listConsumerGroupOffsets("transaction-group")
                .partitionsToOffsetAndMetadata().get(3, TimeUnit.SECONDS)
                .get(new TopicPartition(record.topic(), record.partition()));
    }

    private void publishPayment() throws Exception {
        producer.send("payments", "42", "42|1|2|750.00").get(15, TimeUnit.SECONDS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MetricsConfiguration {
        @Bean
        SimpleMeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }
}
