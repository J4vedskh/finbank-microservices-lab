package com.banking.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.banking.payment.api.CreatePaymentRequest;
import com.banking.payment.api.PaymentResponse;
import com.banking.payment.repository.PaymentOutboxRepository;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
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
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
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
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String CLIENT_SPAN_ID = "00f067aa0ba902b7";
    private static final String TRACE_PATH = "/v1/traces";
    private static final String PROTOBUF_MEDIA_TYPE = "application/x-protobuf";
    private static final Queue<TraceExport> EXPORTS = new ConcurrentLinkedQueue<>();
    private static HttpServer receiver;

    @Autowired
    private PaymentService payments;
    @Autowired
    private PaymentOutboxRepository outbox;
    @Autowired
    private TestRestTemplate http;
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
    void continuesTheHttpRequestTraceAcrossTheCommittedOutboxAndKafka() {
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                KafkaTestUtils.consumerProps("outbox-tracing", "false", broker),
                new StringDeserializer(), new StringDeserializer())) {
            broker.consumeFromAnEmbeddedTopic(consumer, "payments");
            var headers = new HttpHeaders();
            headers.set("Idempotency-Key", "trace-test");
            headers.set("traceparent", "00-" + TRACE_ID + "-" + CLIENT_SPAN_ID + "-01");
            headers.set("tracestate", "testvendor=synthetic");
            headers.set("baggage", "customer=synthetic");
            var request = new CreatePaymentRequest(4100131L, 8200927L, new BigDecimal("1234.56"));
            var response = http.postForEntity("/payments", new HttpEntity<>(request, headers), PaymentResponse.class);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
            PaymentResponse payment = response.getBody();
            assertThat(payment).isNotNull();
            String eventKey = payment.id().toString();
            String payload = eventKey + "|4100131|8200927|1234.56";

            var record = KafkaTestUtils.getSingleRecord(consumer, "payments", Duration.ofSeconds(25));
            assertThat(record.key()).isEqualTo(eventKey);
            assertThat(record.value()).isEqualTo(payload);
            var traceHeader = record.headers().lastHeader("traceparent");
            assertThat(traceHeader).isNotNull();
            assertThat(record.headers().lastHeader("baggage")).isNull();
            assertThat(record.headers().lastHeader("tracestate")).isNull();
            String traceparent = new String(traceHeader.value(), StandardCharsets.UTF_8);

            var hex = HexFormat.of();
            await().atMost(Duration.ofSeconds(25)).untilAsserted(() -> {
                var requestSpans = EXPORTS.stream().flatMap(export -> export.spans().stream())
                        .filter(span -> hex.formatHex(span.getTraceId().toByteArray()).equals(TRACE_ID))
                        .toList();
                var serverSpan = requestSpans.stream()
                        .filter(span -> span.getKind() == Span.SpanKind.SPAN_KIND_SERVER)
                        .findFirst().orElseThrow(() -> new AssertionError("No server span for the payment request"));
                assertThat(hex.formatHex(serverSpan.getParentSpanId().toByteArray())).isEqualTo(CLIENT_SPAN_ID);
                var events = outbox.findAll();
                assertThat(events).hasSize(1);
                String persistedTraceParent = events.get(0).getTraceParent();
                assertThat(persistedTraceParent).matches("00-" + TRACE_ID + "-[0-9a-f]{16}-01");
                String savedSpanId = persistedTraceParent.split("-")[2];

                var parents = new HashMap<String, String>();
                requestSpans.forEach(span -> parents.put(hex.formatHex(span.getSpanId().toByteArray()),
                        hex.formatHex(span.getParentSpanId().toByteArray())));
                assertThat(parents).containsKey(savedSpanId);
                // A request filter may be the active span when the payment is committed.
                var ancestors = new HashSet<String>();
                for (String ancestor = savedSpanId; ancestor != null && ancestors.add(ancestor); ) {
                    ancestor = parents.get(ancestor);
                }
                assertThat(ancestors).contains(hex.formatHex(serverSpan.getSpanId().toByteArray()));

                assertThat(EXPORTS).anySatisfy(export -> {
                    assertThat(export.method()).isEqualTo("POST");
                    assertThat(export.path()).isEqualTo(TRACE_PATH);
                    assertThat(export.contentType()).isEqualTo(PROTOBUF_MEDIA_TYPE);
                    assertThat(export.spans()).anySatisfy(span -> {
                        assertThat(span.getKind()).isEqualTo(Span.SpanKind.SPAN_KIND_PRODUCER);
                        assertThat(hex.formatHex(span.getTraceId().toByteArray())).isEqualTo(TRACE_ID);
                        assertThat(hex.formatHex(span.getParentSpanId().toByteArray())).isEqualTo(savedSpanId);
                        String spanId = hex.formatHex(span.getSpanId().toByteArray());
                        assertThat(traceparent).isEqualTo("00-" + TRACE_ID + "-" + spanId + "-01");
                        assertThat(span.getAttributesList()).noneMatch(attribute ->
                                eventKey.equals(attribute.getValue().getStringValue())
                                        || attribute.getValue().getIntValue() == payment.id());
                        assertThat(span.getAttributesList().toString())
                                .doesNotContain(payload, "4100131", "8200927", "1234.56");
                    });
                });
            });
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(payments.findById(payment.id()).getStatus()).isEqualTo("PUBLISHED"));

            var untracedPayment = payments.create("trace-free", request);
            var nextRecord = KafkaTestUtils.getSingleRecord(consumer, "payments", Duration.ofSeconds(25));
            assertThat(nextRecord.key()).isEqualTo(untracedPayment.getId().toString());
            var nextTraceHeader = nextRecord.headers().lastHeader("traceparent");
            assertThat(nextTraceHeader).isNotNull();
            assertThat(new String(nextTraceHeader.value(), StandardCharsets.UTF_8)).doesNotContain(TRACE_ID);
            assertThat(outbox.findAll()).filteredOn(event -> event.getEventKey().equals(nextRecord.key()))
                    .singleElement().satisfies(event -> assertThat(event.getTraceParent()).isNull());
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

    private record TraceExport(String method, String path, String contentType, ExportTraceServiceRequest payload) {
        List<Span> spans() {
            return payload.getResourceSpansList().stream()
                    .flatMap(resource -> resource.getScopeSpansList().stream())
                    .flatMap(scope -> scope.getSpansList().stream()).toList();
        }
    }
}
