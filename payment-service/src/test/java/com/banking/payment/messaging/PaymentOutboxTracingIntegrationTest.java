package com.banking.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.banking.payment.api.CreatePaymentRequest;
import com.banking.payment.entity.Payment;
import com.banking.payment.service.PaymentService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {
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
    private static final String TRACE_PATH = "/v1/traces";
    private static final String PROTOBUF_MEDIA_TYPE = "application/x-protobuf";
    private static final Queue<TraceExport> EXPORTS = new ConcurrentLinkedQueue<>();
    private static HttpServer receiver;

    @Autowired
    private PaymentService payments;
    @Autowired
    private EmbeddedKafkaBroker broker;

    @DynamicPropertySource
    static void useLoopbackTraceReceiver(DynamicPropertyRegistry registry) throws IOException {
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext(TRACE_PATH, PaymentOutboxTracingIntegrationTest::receiveTrace);
        receiver.start();
        String endpoint = "http://127.0.0.1:" + receiver.getAddress().getPort() + TRACE_PATH;
        registry.add("FINBANK_OTLP_TRACES_ENDPOINT", () -> endpoint);
    }

    @AfterAll
    static void stopTraceReceiver() {
        if (receiver != null) {
            receiver.stop(0);
        }
    }

    @Test
    void exportsTheScheduledOutboxProducerSpanAndPropagatesItInKafka() {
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

            await().atMost(Duration.ofSeconds(25)).untilAsserted(() ->
                    assertThat(EXPORTS).anySatisfy(export -> {
                        assertThat(export.method()).isEqualTo("POST");
                        assertThat(export.path()).isEqualTo(TRACE_PATH);
                        assertThat(export.contentType()).isEqualTo(PROTOBUF_MEDIA_TYPE);
                        var spans = export.payload().getResourceSpansList().stream()
                                .flatMap(resource -> resource.getScopeSpansList().stream())
                                .flatMap(scope -> scope.getSpansList().stream()).toList();
                        assertThat(spans).anySatisfy(span -> {
                            assertThat(span.getKind()).isEqualTo(Span.SpanKind.SPAN_KIND_PRODUCER);
                            var hex = HexFormat.of();
                            String traceId = hex.formatHex(span.getTraceId().toByteArray());
                            String spanId = hex.formatHex(span.getSpanId().toByteArray());
                            assertThat(traceparent).isEqualTo("00-" + traceId + "-" + spanId + "-01");
                            assertThat(span.getAttributesList()).noneMatch(attribute ->
                                    eventKey.equals(attribute.getValue().getStringValue())
                                            || attribute.getValue().getIntValue() == payment.getId());
                            assertThat(span.getAttributesList().toString())
                                    .doesNotContain(payload, "4100131", "8200927", "1234.56");
                        });
                    }));
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(payments.findById(payment.getId()).getStatus()).isEqualTo("PUBLISHED"));
        }
    }

    private static void receiveTrace(HttpExchange exchange) throws IOException {
        try (exchange) {
            TraceExport export = new TraceExport(
                    exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Content-Type"),
                    ExportTraceServiceRequest.parseFrom(exchange.getRequestBody()));
            exchange.getResponseHeaders().set("Content-Type", PROTOBUF_MEDIA_TYPE);
            // An empty protobuf body represents a successful ExportTraceServiceResponse.
            exchange.sendResponseHeaders(200, -1);
            EXPORTS.add(export);
        }
    }

    private record TraceExport(String method, String path, String contentType, ExportTraceServiceRequest payload) {}
}
