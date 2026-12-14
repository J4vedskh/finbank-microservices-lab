package com.banking.transaction.observability;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class TransactionBusinessMetricsTest {

    @Test
    void recordsAcceptedDuplicateEventsWithoutCustomTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TransactionBusinessMetrics metrics = new TransactionBusinessMetrics(registry);
        Counter counter = registry.get(TransactionBusinessMetrics.DUPLICATE_EVENTS_METRIC)
                .counter();

        assertThat(counter.count()).isZero();

        metrics.recordDuplicateEvent();

        assertThat(counter.count()).isEqualTo(1.0);
        assertThat(counter.getId().getTags()).isEmpty();
    }

    @Test
    void recordsDeadLetterAttemptsUsingOnlyTheTwoOutcomeTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try {
            TransactionBusinessMetrics metrics = new TransactionBusinessMetrics(registry);
            var publications = registry.find(TransactionBusinessMetrics.DEAD_LETTER_PUBLICATIONS_METRIC);
            assertThat(publications.counters()).hasSize(2).allSatisfy(counter ->
                    assertThat(counter.count()).isZero());

            metrics.recordDeadLetterPublication(false);
            metrics.recordDeadLetterPublication(false);
            metrics.recordDeadLetterPublication(true);

            assertThat(publications.counters()).allSatisfy(counter ->
                    assertThat(counter.getId().getTags()).hasSize(1));
            assertThat(publications.counters()).extracting(counter -> counter.getId().getTags().get(0))
                    .containsExactlyInAnyOrder(Tag.of("outcome", "acknowledged"), Tag.of("outcome", "failed"));
            assertThat(registry.get(TransactionBusinessMetrics.DEAD_LETTER_PUBLICATIONS_METRIC)
                    .tag("outcome", "acknowledged").counter().count()).isEqualTo(1);
            assertThat(registry.get(TransactionBusinessMetrics.DEAD_LETTER_PUBLICATIONS_METRIC)
                    .tag("outcome", "failed").counter().count()).isEqualTo(2);
        } finally {
            registry.close();
        }
    }
}
