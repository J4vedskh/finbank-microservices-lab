package com.banking.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.banking.payment.api.CreatePaymentRequest;
import com.banking.payment.entity.Payment;
import com.banking.payment.service.PaymentService;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpAutoConfiguration",
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "payment.outbox.poll-delay-ms=200",
        "payment.outbox.send-timeout-ms=15000",
        "management.tracing.sampling.probability=1.0"
})
@AutoConfigureTestDatabase
@AutoConfigureObservability
@ActiveProfiles("tracing")
@EmbeddedKafka(kraft = true, partitions = 1, topics = "payments",
        bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class PaymentOutboxTracingIntegrationTest {
    @Autowired
    private PaymentService payments;
    @Autowired
    private EmbeddedKafkaBroker broker;
    @Autowired
    private InMemorySpanExporter exporter;

    @Test
    void carriesTheScheduledOutboxProducerSpanInThePublishedRecord() {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                KafkaTestUtils.consumerProps("outbox-tracing", "false", broker),
                new StringDeserializer(), new StringDeserializer())) {
            broker.consumeFromAnEmbeddedTopic(consumer, "payments");
            Payment payment = payments.create("trace-test", new CreatePaymentRequest(
                    4100131L, 8200927L, new BigDecimal("1234.56")));
            String eventKey = payment.getId().toString();
            String payload = eventKey + "|4100131|8200927|1234.56";

            var record = KafkaTestUtils.getSingleRecord(consumer, "payments", Duration.ofSeconds(25));
            assertThat(record.key()).isEqualTo(eventKey);
            assertThat(record.value()).isEqualTo(payload);
            var traceHeader = record.headers().lastHeader("traceparent");
            assertThat(traceHeader).isNotNull();
            assertThat(record.headers().lastHeader("baggage")).isNull();
            String traceparent = new String(traceHeader.value(), StandardCharsets.UTF_8);

            await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                    assertThat(exporter.getFinishedSpanItems()).anySatisfy(span -> {
                        assertThat(span.getKind()).isEqualTo(SpanKind.PRODUCER);
                        assertThat(traceparent).isEqualTo(
                                "00-" + span.getTraceId() + "-" + span.getSpanId() + "-01");
                        var attributes = span.getAttributes().asMap();
                        assertThat(attributes.values()).doesNotContain(eventKey, payment.getId(), payload);
                        assertThat(attributes.values().toString())
                                .doesNotContain("4100131", "8200927", "1234.56");
                    }));
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PUBLISHED"));
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SpanExporterConfiguration {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }
}
