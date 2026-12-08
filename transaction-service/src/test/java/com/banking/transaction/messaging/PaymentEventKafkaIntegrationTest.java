package com.banking.transaction.messaging;

import com.banking.transaction.entity.Transaction;
import com.banking.transaction.observability.TransactionBusinessMetrics;
import com.banking.transaction.repository.TransactionRepository;
import com.banking.transaction.service.TransactionService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DataJpaTest(showSql = false, properties = "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}")
@ImportAutoConfiguration(KafkaAutoConfiguration.class)
@Import({PaymentEventListener.class, TransactionService.class, TransactionBusinessMetrics.class})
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
                        "exhausted for payments", "Invalid payment event: expected paymentId|fromAccount|toAccount|amount"));
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(transactions.findByPaymentId(78L)).hasValueSatisfying(row ->
                        assertThat(row.getStatus()).isEqualTo("COMPLETED")));
        TopicPartition partition = new TopicPartition(next.topic(), next.partition());
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
                var committed = admin.listConsumerGroupOffsets("transaction-group")
                        .partitionsToOffsetAndMetadata().get(3, TimeUnit.SECONDS);
                assertThat(committed.get(partition)).isNotNull();
                assertThat(committed.get(partition).offset()).isEqualTo(next.offset() + 1);
            });
        }
        assertThat(output.getAll()).doesNotContain(invalidField);
        assertThat(transactions.findByPaymentId(77L)).isEmpty();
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
