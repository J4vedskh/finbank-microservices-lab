package com.banking.payment.messaging;

import com.banking.payment.api.CreatePaymentRequest;
import com.banking.payment.config.PaymentKafkaLoggingConfiguration;
import com.banking.payment.entity.Payment;
import com.banking.payment.entity.PaymentOutboxEvent;
import com.banking.payment.entity.PaymentOutboxStatus;
import com.banking.payment.observability.PaymentBusinessMetrics;
import com.banking.payment.repository.PaymentOutboxDeadLetterHandoffRepository;
import com.banking.payment.repository.PaymentOutboxRecoveryAuditRepository;
import com.banking.payment.repository.PaymentOutboxRepository;
import com.banking.payment.service.PaymentCreationTransaction;
import com.banking.payment.service.PaymentOutboxRecoveryRejectionAuditTransaction;
import com.banking.payment.service.PaymentOutboxRecoveryService;
import com.banking.payment.service.PaymentOutboxRecoveryTransaction;
import com.banking.payment.service.PaymentService;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.TopicConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaProducerException;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@DataJpaTest(showSql = false, properties = {
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "payment.outbox.max-attempts=1",
        "payment.outbox.send-timeout-ms=15000"
})
@ImportAutoConfiguration(KafkaAutoConfiguration.class)
@Import({
        PaymentService.class,
        PaymentCreationTransaction.class,
        PaymentOutboxPublisher.class,
        PaymentKafkaLoggingConfiguration.class,
        PaymentOutboxRecoveryService.class,
        PaymentOutboxRecoveryTransaction.class,
        PaymentOutboxRecoveryRejectionAuditTransaction.class
})
@EmbeddedKafka(
        kraft = true,
        brokerProperties = "auto.create.topics.enable=false",
        bootstrapServersProperty = "spring.embedded.kafka.brokers"
)
@DirtiesContext
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ExtendWith(OutputCaptureExtension.class)
class PaymentOutboxKafkaRejectionIntegrationTest {
    private static final String TOPIC = "payments";
    private static final String RECOVERY_KEY = "embedded-kafka-recovery-key";
    private static final String ACTOR = "test-operator";
    private static final String REASON = "Restored topic batch size";

    @Autowired
    private PaymentService payments;
    @Autowired
    private PaymentOutboxPublisher publisher;
    @Autowired
    private PaymentOutboxRepository outbox;
    @Autowired
    private PaymentOutboxDeadLetterHandoffRepository handoffs;
    @Autowired
    private PaymentOutboxRecoveryService recovery;
    @Autowired
    private PaymentOutboxRecoveryAuditRepository audits;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @MockBean
    private PaymentBusinessMetrics businessMetrics;

    @Test
    void brokerRejectionStagesOneHandoffAndCanBeRecoveredAfterTopicRepair(CapturedOutput output)
            throws Exception {
        // Intentionally smaller than Kafka's record-batch header.
        broker.addTopics(new NewTopic(TOPIC, 1, (short) 1)
                .configs(Map.of(TopicConfig.MAX_MESSAGE_BYTES_CONFIG, "32")));
        Payment payment = payments.create(
                "embedded-kafka-rejection", new CreatePaymentRequest(1L, 2L, new BigDecimal("750.00")));

        assertThat(publisher.publishNext()).isTrue();
        assertThat(publisher.publishNext()).isFalse();

        assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PUBLISH_EXHAUSTED");
        PaymentOutboxEvent exhausted = outbox.findAll().get(0);
        assertThat(exhausted.getAttemptCount()).isEqualTo(1);
        assertThat(exhausted.getExhaustionSequence()).isEqualTo(1);
        assertThat(exhausted.getExhaustedAt()).isNotNull();
        assertThat(exhausted.getPublishedAt()).isNull();
        assertThat(exhausted.getLastError()).isEqualTo(KafkaProducerException.class.getSimpleName());
        assertThat(handoffs.findByOutboxEventId(exhausted.getId())).singleElement().satisfies(handoff -> {
            assertThat(handoff.getAttemptCount()).isEqualTo(1);
            assertThat(handoff.getExhaustionSequence()).isEqualTo(exhausted.getExhaustionSequence());
            assertThat(handoff.getExhaustedAt()).isEqualTo(exhausted.getExhaustedAt());
            assertThat(handoff.getFailureType()).isEqualTo(exhausted.getLastError());
        });
        assertThat(handoffs.count()).isEqualTo(1);

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(output.getAll()).contains(
                        "Kafka payment event publication failed (failureType=RecordTooLargeException)"));
        assertThat(output.getAll()).doesNotContain(
                "with key=",
                payment.getId() + "|1|2|750.00",
                "The request included a message larger");

        restoreTopicBatchLimit();
        var audit = recovery.requeueExhausted(exhausted.getId(), RECOVERY_KEY, ACTOR, REASON);
        assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PENDING_RETRY");
        assertThat(publisher.publishNext()).isTrue();
        assertThat(publisher.publishNext()).isFalse();
        assertPublishedRecord(payment.getId());
        assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PUBLISHED");
        assertThat(outbox.findById(exhausted.getId())).hasValueSatisfying(event -> {
            assertThat(event.getStatus()).isEqualTo(PaymentOutboxStatus.PUBLISHED);
            assertThat(event.getPublishedAt()).isNotNull();
            assertThat(event.getExhaustedAt()).isNull();
        });

        assertThat(recovery.requeueExhausted(exhausted.getId(), RECOVERY_KEY, ACTOR, REASON).getId())
                .isEqualTo(audit.getId());
        assertThat(audits.findAll()).singleElement().satisfies(saved -> {
            assertThat(saved.getPreviousExhaustedAt()).isEqualTo(exhausted.getExhaustedAt());
            assertThat(saved.getPreviousAttemptCount()).isEqualTo(1);
        });
        assertThat(handoffs.findByOutboxEventId(exhausted.getId())).singleElement()
                .satisfies(handoff -> assertThat(handoff.getExhaustionSequence()).isEqualTo(1));
        assertThat(publisher.publishNext()).isFalse();
    }

    private void restoreTopicBatchLimit() throws Exception {
        ConfigResource topic = new ConfigResource(ConfigResource.Type.TOPIC, TOPIC);
        String restoredLimit = "1048588";
        AlterConfigOp change = new AlterConfigOp(
                new ConfigEntry(TopicConfig.MAX_MESSAGE_BYTES_CONFIG, restoredLimit),
                AlterConfigOp.OpType.SET);
        try (Admin admin = Admin.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, broker.getBrokersAsString()))) {
            admin.incrementalAlterConfigs(Map.of(topic, List.of(change))).all().get(15, TimeUnit.SECONDS);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
                    admin.describeConfigs(List.of(topic)).all().get(3, TimeUnit.SECONDS)
                            .get(topic).get(TopicConfig.MAX_MESSAGE_BYTES_CONFIG).value())
                    .isEqualTo(restoredLimit));
        }
    }

    private void assertPublishedRecord(Long paymentId) {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                KafkaTestUtils.consumerProps("outbox-recovery-integration", "false", broker),
                new StringDeserializer(), new StringDeserializer())) {
            broker.consumeFromAnEmbeddedTopic(consumer, TOPIC);
            var record = KafkaTestUtils.getSingleRecord(consumer, TOPIC, Duration.ofSeconds(15));
            assertThat(record.key()).isEqualTo(paymentId.toString());
            assertThat(record.value()).isEqualTo(paymentId + "|1|2|750.00");
        }
    }
}
