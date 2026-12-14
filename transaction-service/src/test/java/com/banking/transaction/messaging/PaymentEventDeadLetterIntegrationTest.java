package com.banking.transaction.messaging;

import com.banking.transaction.config.TransactionKafkaRetryConfiguration;
import com.banking.transaction.observability.TransactionBusinessMetrics;
import com.banking.transaction.repository.TransactionRepository;
import com.banking.transaction.service.TransactionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DataJpaTest(showSql = false, properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.kafka.producer.properties[max.block.ms]=1000",
        "transaction.kafka.retry.enabled=true",
        "transaction.kafka.retry.delay-ms=10",
        "transaction.kafka.retry.dead-letter-topic=payments.dead-letter"
})
@ImportAutoConfiguration({KafkaAutoConfiguration.class, JacksonAutoConfiguration.class})
@Import({
        PaymentEventListener.class,
        TransactionService.class,
        TransactionKafkaRetryConfiguration.class,
        TransactionBusinessMetrics.class
})
@EmbeddedKafka(kraft = true, partitions = 1, topics = PaymentEventListener.PAYMENTS_TOPIC,
        brokerProperties = "auto.create.topics.enable=false",
        bootstrapServersProperty = "spring.embedded.kafka.brokers")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class PaymentEventDeadLetterIntegrationTest {
    private static final String SOURCE = PaymentEventListener.PAYMENTS_TOPIC;
    private static final String DESTINATION = "payments.dead-letter";
    private static final String GROUP = "transaction-group";
    @Autowired
    private KafkaTemplate<String, String> producer;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TransactionRepository ledger;
    @Autowired
    private SimpleMeterRegistry metrics;

    @Test
    void waitsForDeadLetterAcknowledgementThenAdvancesWithoutCopyingThePayment(CapturedOutput output)
            throws Exception {
        var acknowledged = metrics.get(TransactionBusinessMetrics.DEAD_LETTER_PUBLICATIONS_METRIC)
                .tag("outcome", "acknowledged").counter();
        var failed = metrics.get(TransactionBusinessMetrics.DEAD_LETTER_PUBLICATIONS_METRIC)
                .tag("outcome", "failed").counter();
        var source = producer.send(SOURCE, 0, "private-key", "77|private-account|2|750.00")
                .get(15, TimeUnit.SECONDS).getRecordMetadata();
        var next = producer.send(SOURCE, 0, "78", "78|1|2|15.00")
                .get(15, TimeUnit.SECONDS).getRecordMetadata();
        TopicPartition partition = new TopicPartition(SOURCE, source.partition());
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            await().atMost(Duration.ofSeconds(35)).untilAsserted(() -> {
                assertThat(output.getAll()).contains("Kafka dead-letter metadata not acknowledged");
                assertThat(failed.count()).isPositive();
            });
            assertThat(acknowledged.count()).isZero();
            var before = committed(admin, partition);
            if (before != null) {
                assertThat(before.offset()).isLessThanOrEqualTo(source.offset());
            }
            assertThat(ledger.findByPaymentId(78L)).isEmpty();

            broker.addTopics(DESTINATION);
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                    KafkaTestUtils.consumerProps("dead-letter-integration", "false", broker),
                    new StringDeserializer(), new StringDeserializer())) {
                broker.consumeFromAnEmbeddedTopic(consumer, DESTINATION);
                var failure = KafkaTestUtils.getSingleRecord(consumer, DESTINATION, Duration.ofSeconds(30));
                assertThat(failure.key()).isEqualTo(SOURCE + "-" + source.partition() + "@" + source.offset());
                assertThat(failure.value()).doesNotContain("private-key", "private-account", "750.00");
                var metadata = objectMapper.readTree(failure.value());
                assertThat(metadata.size()).isEqualTo(4);
                assertThat(metadata.path("topic").asText()).isEqualTo(SOURCE);
                assertThat(metadata.path("partition").asInt()).isEqualTo(source.partition());
                assertThat(metadata.path("offset").asLong()).isEqualTo(source.offset());
                assertThat(metadata.path("failureType").asText()).isEqualTo("MalformedPaymentEventException");
            }
            await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
                assertThat(ledger.findByPaymentId(78L)).isPresent();
                var after = committed(admin, partition);
                assertThat(after).isNotNull();
                assertThat(after.offset()).isEqualTo(next.offset() + 1);
                assertThat(acknowledged.count()).isEqualTo(1);
            });
        }
        assertThat(ledger.findByPaymentId(77L)).isEmpty();
    }

    private OffsetAndMetadata committed(Admin admin, TopicPartition partition) throws Exception {
        return admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata()
                .get(3, TimeUnit.SECONDS).get(partition);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class MetricsConfiguration {
        @Bean
        SimpleMeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }
}
