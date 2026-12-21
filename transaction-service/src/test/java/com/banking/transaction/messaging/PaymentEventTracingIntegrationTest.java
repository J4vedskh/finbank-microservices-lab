package com.banking.transaction.messaging;

import static com.banking.transaction.messaging.PaymentEventListener.PAYMENTS_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.banking.transaction.repository.TransactionRepository;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.autoconfigure.exclude=org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpAutoConfiguration",
        "spring.kafka.bootstrap-servers=${spring.embedded.kafka.brokers}",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@AutoConfigureTestDatabase
@AutoConfigureObservability
@ActiveProfiles("tracing")
@EmbeddedKafka(kraft = true, partitions = 1, topics = PAYMENTS_TOPIC,
        bootstrapServersProperty = "spring.embedded.kafka.brokers")
@DirtiesContext
class PaymentEventTracingIntegrationTest {
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PRODUCER_SPAN_ID = "00f067aa0ba902b7";

    @Autowired
    private KafkaTemplate<String, String> producer;
    @Autowired
    private TransactionRepository transactions;
    @Autowired
    private InMemorySpanExporter exporter;

    @Test
    void continuesTheIncomingTraceWhenThePaymentIsRecorded() throws Exception {
        var record = new ProducerRecord<>(PAYMENTS_TOPIC, "6400371", "6400371|4100131|8200927|1234.56");
        record.headers().add("traceparent",
                ("00-" + TRACE_ID + "-" + PRODUCER_SPAN_ID + "-01").getBytes(StandardCharsets.UTF_8));
        producer.send(record).get(15, TimeUnit.SECONDS);

        await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
            assertThat(transactions.findByPaymentId(6400371L)).hasValueSatisfying(transaction -> {
                assertThat(transaction.getFromAccount()).isEqualTo(4100131L);
                assertThat(transaction.getToAccount()).isEqualTo(8200927L);
                assertThat(transaction.getAmount()).isEqualByComparingTo("1234.56");
                assertThat(transaction.getStatus()).isEqualTo("COMPLETED");
            });
            assertThat(exporter.getFinishedSpanItems()).anySatisfy(span -> {
                assertThat(span.getKind()).isEqualTo(SpanKind.CONSUMER);
                assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
                assertThat(span.getParentSpanId()).isEqualTo(PRODUCER_SPAN_ID);
                assertThat(span.getParentSpanContext().isRemote()).isTrue();
                assertThat(span.getAttributes().asMap().values().toString())
                        .doesNotContain("6400371", "4100131", "8200927", "1234.56");
            });
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SpanExporterConfiguration {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }
}
