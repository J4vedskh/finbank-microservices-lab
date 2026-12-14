package com.banking.transaction.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

@Component
public class TransactionBusinessMetrics {

    public static final String DUPLICATE_EVENTS_METRIC =
            "finbank.transaction.duplicate.events";
    public static final String DEAD_LETTER_PUBLICATIONS_METRIC =
            "finbank.transaction.dead.letter.publications";

    private final Counter duplicateEvents;
    private final Counter acknowledgedDeadLetters;
    private final Counter failedDeadLetters;

    public TransactionBusinessMetrics(MeterRegistry meterRegistry) {
        this.duplicateEvents = Counter.builder(DUPLICATE_EVENTS_METRIC)
                .description("Exact payment event replays ignored by the transaction ledger.")
                .register(meterRegistry);
        this.acknowledgedDeadLetters = deadLetterCounter(meterRegistry, "acknowledged");
        this.failedDeadLetters = deadLetterCounter(meterRegistry, "failed");
    }

    public void recordDuplicateEvent() {
        duplicateEvents.increment();
    }

    public void recordDeadLetterPublication(boolean acknowledged) {
        (acknowledged ? acknowledgedDeadLetters : failedDeadLetters).increment();
    }

    private static Counter deadLetterCounter(MeterRegistry registry, String outcome) {
        return Counter.builder(DEAD_LETTER_PUBLICATIONS_METRIC)
                .description("Transaction-consumer dead-letter publication attempts by outcome.")
                .tag("outcome", outcome)
                .register(registry);
    }
}
