package com.banking.payment.messaging;

import com.banking.payment.api.CreatePaymentRequest;
import com.banking.payment.entity.Payment;
import com.banking.payment.entity.PaymentOutboxStatus;
import com.banking.payment.observability.PaymentBusinessMetrics;
import com.banking.payment.repository.PaymentOutboxRepository;
import com.banking.payment.service.PaymentCreationTransaction;
import com.banking.payment.service.PaymentService;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "payment.outbox.send-timeout-ms=15000"
})
@ImportAutoConfiguration(KafkaAutoConfiguration.class)
@Import({PaymentService.class, PaymentCreationTransaction.class, PaymentOutboxPublisher.class})
@EmbeddedKafka(
        kraft = true, partitions = 1, topics = "payments",
        bootstrapServersProperty = "spring.embedded.kafka.brokers"
)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PaymentOutboxKafkaIntegrationTest {
    @Autowired
    private PaymentService payments;
    @Autowired
    private PaymentOutboxRepository outbox;
    @Autowired
    private PaymentOutboxPublisher publisher;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @MockBean
    private PaymentBusinessMetrics businessMetrics;

    @Test
    void publishesCommittedOutboxEventAndPersistsBrokerAcknowledgement() {
        Payment payment = payments.create(
                "embedded-kafka-outbox", new CreatePaymentRequest(1L, 2L, new BigDecimal("750.00")));
        assertThat(outbox.findAll()).singleElement()
                .satisfies(event -> {
                    assertThat(event.getStatus()).isEqualTo(PaymentOutboxStatus.PENDING);
                    assertThat(event.getTraceParent()).isNull();
                });

        assertThat(publisher.publishNext()).isTrue();
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                KafkaTestUtils.consumerProps("outbox-integration", "false", broker),
                new StringDeserializer(), new StringDeserializer())) {
            broker.consumeFromAnEmbeddedTopic(consumer, "payments");
            ConsumerRecord<String, String> record =
                    KafkaTestUtils.getSingleRecord(consumer, "payments", Duration.ofSeconds(15));
            assertThat(record.key()).isEqualTo(payment.getId().toString());
            assertThat(record.value()).isEqualTo(payment.getId() + "|1|2|750.00");
            assertThat(record.headers().lastHeader("traceparent")).isNull();
        }

        assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PUBLISHED");
        assertThat(outbox.findAll()).singleElement().satisfies(event -> {
            assertThat(event.getStatus()).isEqualTo(PaymentOutboxStatus.PUBLISHED);
            assertThat(event.getAttemptCount()).isEqualTo(1);
            assertThat(event.getPublishedAt()).isNotNull();
        });
        assertThat(publisher.publishNext()).isFalse();
    }
}
