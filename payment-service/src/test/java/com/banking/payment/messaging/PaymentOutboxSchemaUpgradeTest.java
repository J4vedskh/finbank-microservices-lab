package com.banking.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.banking.payment.entity.Payment;
import com.banking.payment.entity.PaymentOutboxEvent;
import com.banking.payment.entity.PaymentOutboxStatus;
import com.banking.payment.observability.PaymentBusinessMetrics;
import com.banking.payment.repository.PaymentOutboxRepository;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;

@DataJpaTest(showSql = false, properties = {
        "spring.sql.init.schema-locations=classpath:payment-outbox-before-tracing.sql",
        "spring.jpa.hibernate.ddl-auto=update",
        "spring.jpa.properties.hibernate.hbm2ddl.halt_on_error=true"
})
@Import(PaymentOutboxPublisher.class)
class PaymentOutboxSchemaUpgradeTest {
    @Autowired
    private PaymentOutboxRepository outbox;
    @Autowired
    private PaymentOutboxPublisher publisher;
    @Autowired
    private TestEntityManager entityManager;
    @MockBean
    private KafkaTemplate<String, String> kafkaTemplate;
    @MockBean
    private PaymentBusinessMetrics businessMetrics;

    @Test
    void upgradesTheExistingTableAndKeepsPendingPaymentsPublishable() {
        assertThat(outbox.findById(200L)).hasValueSatisfying(event -> {
            assertThat(event.getTraceParent()).isNull();
            assertThat(event.getStatus()).isEqualTo(PaymentOutboxStatus.PENDING);
            assertThat(event.getAttemptCount()).isEqualTo(1);
            assertThat(event.getLastError()).isEqualTo("TimeoutException");
            assertThat(event.getPayment().getId()).isEqualTo(100L);
        });

        when(kafkaTemplate.send("payments", "100", "100|11|22|75.00"))
                .thenReturn(CompletableFuture.completedFuture(null));
        assertThat(publisher.publishNext()).isTrue();
        verify(kafkaTemplate).send("payments", "100", "100|11|22|75.00");
        entityManager.flush();
        entityManager.clear();

        assertThat(outbox.findById(200L)).hasValueSatisfying(event -> {
            assertThat(event.getTraceParent()).isNull();
            assertThat(event.getStatus()).isEqualTo(PaymentOutboxStatus.PUBLISHED);
            assertThat(event.getAttemptCount()).isEqualTo(2);
            assertThat(event.getPublishedAt()).isNotNull();
            assertThat(event.getPayment().getStatus()).isEqualTo("PUBLISHED");
        });

        Payment payment = new Payment();
        payment.setFromAccount(33L);
        payment.setToAccount(44L);
        payment.setAmount(new BigDecimal("25.00"));
        payment.setStatus("CREATED");
        entityManager.persistAndFlush(payment);
        String traceParent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String paymentId = payment.getId().toString();
        PaymentOutboxEvent event = entityManager.persistAndFlush(new PaymentOutboxEvent(
                payment, "payments", paymentId, paymentId + "|33|44|25.00", Instant.now(), traceParent));
        entityManager.clear();

        assertThat(outbox.findById(event.getId())).hasValueSatisfying(saved ->
                assertThat(saved.getTraceParent()).isEqualTo(traceParent));
    }
}
