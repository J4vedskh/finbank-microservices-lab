package com.banking.transaction.messaging;

import static com.banking.transaction.messaging.PaymentEventListener.PAYMENTS_TOPIC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.banking.transaction.repository.TransactionRepository;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest;
import io.opentelemetry.proto.trace.v1.Span;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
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
    private static final String TRACE_PATH = "/v1/traces";
    private static final String PROTOBUF_MEDIA_TYPE = "application/x-protobuf";
    private static final CompletableFuture<TraceExport> EXPORT = new CompletableFuture<>();
    private static HttpServer receiver;

    @Autowired
    private KafkaTemplate<String, String> producer;
    @Autowired
    private TransactionRepository transactions;
    @Autowired
    private InMemorySpanExporter exporter;

    @DynamicPropertySource
    static void useLoopbackTraceReceiver(DynamicPropertyRegistry registry) throws IOException {
        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext(TRACE_PATH, PaymentEventTracingIntegrationTest::receiveTrace);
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
    void exportsTheContinuedTraceWhenThePaymentIsRecorded() throws Exception {
        var record = new ProducerRecord<>(PAYMENTS_TOPIC, "6400371", "6400371|4100131|8200927|1234.56");
        record.headers().add("traceparent",
                ("00-" + TRACE_ID + "-" + PRODUCER_SPAN_ID + "-01").getBytes(StandardCharsets.UTF_8));
        producer.send(record).get(15, TimeUnit.SECONDS);

        await().atMost(Duration.ofSeconds(25)).untilAsserted(() ->
                assertThat(transactions.findByPaymentId(6400371L)).hasValueSatisfying(transaction -> {
                    assertThat(transaction.getFromAccount()).isEqualTo(4100131L);
                    assertThat(transaction.getToAccount()).isEqualTo(8200927L);
                    assertThat(transaction.getAmount()).isEqualByComparingTo("1234.56");
                    assertThat(transaction.getStatus()).isEqualTo("COMPLETED");
                }));

        TraceExport export = EXPORT.get(25, TimeUnit.SECONDS);
        assertThat(export.method()).isEqualTo("POST");
        assertThat(export.path()).isEqualTo(TRACE_PATH);
        assertThat(export.contentType()).isEqualTo(PROTOBUF_MEDIA_TYPE);

        var spans = export.payload().getResourceSpansList().stream()
                .filter(resource -> resource.getResource().getAttributesList().stream().anyMatch(attribute ->
                        attribute.getKey().equals("service.name")
                                && attribute.getValue().getStringValue().equals("transaction-service")))
                .flatMap(resource -> resource.getScopeSpansList().stream())
                .flatMap(scope -> scope.getSpansList().stream())
                .filter(span -> span.getKind() == Span.SpanKind.SPAN_KIND_CONSUMER)
                .toList();
        assertThat(spans).hasSize(1);
        Span exportedSpan = spans.get(0);
        var hex = HexFormat.of();
        assertThat(hex.formatHex(exportedSpan.getTraceId().toByteArray())).isEqualTo(TRACE_ID);
        assertThat(hex.formatHex(exportedSpan.getParentSpanId().toByteArray())).isEqualTo(PRODUCER_SPAN_ID);
        assertThat(exportedSpan.getAttributesList().toString())
                .doesNotContain("6400371", "4100131", "8200927", "1234.56");

        String consumerSpanId = hex.formatHex(exportedSpan.getSpanId().toByteArray());
        // The SDK exposes parent locality even when the older OTLP exporter omits it.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(exporter.getFinishedSpanItems()).anySatisfy(span -> {
                    assertThat(span.getSpanId()).isEqualTo(consumerSpanId);
                    assertThat(span.getParentSpanContext().isRemote()).isTrue();
                }));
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
            EXPORT.complete(export);
        }
    }

    private record TraceExport(String method, String path, String contentType, ExportTraceServiceRequest payload) {}

    @TestConfiguration(proxyBeanMethods = false)
    static class SpanExporterConfiguration {
        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }
}
