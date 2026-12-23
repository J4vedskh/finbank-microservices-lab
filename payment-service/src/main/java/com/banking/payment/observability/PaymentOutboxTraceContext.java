package com.banking.payment.observability;

import io.micrometer.tracing.CurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTraceContext;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapGetter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class PaymentOutboxTraceContext {
    private static final String TRACE_PARENT = "traceparent";
    private static final W3CTraceContextPropagator PROPAGATOR = W3CTraceContextPropagator.getInstance();
    private static final TextMapGetter<String> TRACE_PARENT_GETTER = new TextMapGetter<>() {
        @Override
        public Iterable<String> keys(String traceParent) {
            return List.of(TRACE_PARENT);
        }

        @Override
        public String get(String traceParent, String key) {
            return TRACE_PARENT.equals(key) ? traceParent : null;
        }
    };

    private PaymentOutboxTraceContext() {
    }

    public static String captureTraceParent() {
        Map<String, String> headers = new HashMap<>();
        PROPAGATOR.inject(Context.current(), headers, Map::put);
        return headers.get(TRACE_PARENT);
    }

    public static CurrentTraceContext.Scope restoreTraceParent(
            String traceParent, CurrentTraceContext currentTraceContext
    ) {
        if (traceParent == null) {
            return CurrentTraceContext.Scope.NOOP;
        }
        Context extracted = PROPAGATOR.extract(Context.root(), traceParent, TRACE_PARENT_GETTER);
        var parent = Span.fromContext(extracted).getSpanContext();
        return parent.isValid()
                ? currentTraceContext.newScope(OtelTraceContext.fromOtel(parent))
                : CurrentTraceContext.Scope.NOOP;
    }
}
