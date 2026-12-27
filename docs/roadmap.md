# Roadmap

The project grows through small, reviewable changes so progress remains visible
without sacrificing code quality.

```mermaid
gantt
    title Historical 60-day portfolio growth plan
    dateFormat  YYYY-MM-DD
    section Foundation
    Buildable scaffold and docs portal      :done, foundation, 2026-05-27, 3d
    Service validation and DTOs             :done, dto, 2026-05-30, 7d
    section Platform
    Docker Compose hardening                :compose, after dto, 7d
    Kubernetes manifests and probes         :k8s, after compose, 10d
    section Quality
    Unit and integration tests              :done, tests, 2026-06-03, 20d
    CI quality gates                        :ci, after tests, 7d
    section Observability
    Local metrics and dashboard starter     :done, metrics, 2026-06-15, 12d
    OpenTelemetry tracing                   :tracing, after metrics, 10d
```

## Near-Term Backlog

| Priority | Improvement |
| --- | --- |
| 1 | Completed: add DTOs and validation to account and payment APIs |
| 2 | Completed: add service-layer boundaries for account, payment, and transaction flows |
| 3 | Completed: add H2 persistence coverage for account, payment, and transaction data |
| 4 | Completed: persist payment event identity and prevent duplicate ledger entries |
| 5 | Completed: add hashed idempotency-key handling for payment creation |
| 6 | Completed: add a transactional outbox with acknowledged Kafka relay |
| 7 | Completed: add capped exponential outbox retry and terminal exhaustion |
| 8 | Completed: add an internal row-locked, audited, idempotent recovery command |
| 9 | Completed: add a fail-closed HTTP Basic operator recovery adapter |
| 10 | Completed: journal business-level recovery rejections without sensitive request data |
| 11 | Completed: add mutually exclusive external JWT identity for operator routes |
| 12 | Completed: add route-scoped, exact-address trusted-proxy HTTPS scheme support |
| 13 | Completed: add opt-in bounded retention for published outbox and recovery-audit data |
| 14 | Completed: persist an atomic local dead-letter handoff for each terminal publication cycle |
| 15 | Completed: add HTTPS-only bounded operator inspection for retained handoffs |
| 16 | Add independently available dead-letter delivery and MySQL qualification |
| 17 | Completed: add a read-only Swagger UI and offline OpenAPI validation |
| 18 | Add health probes and resource limits to Kubernetes manifests |
| 19 | Add a verified Prometheus dashboard screenshot after live scrape-path alignment (dashboard documentation is complete; screenshots remain pending) |
| 20 | Completed: add validated synthetic response examples for every public API operation |
| 21 | Completed: standardize public validation and idempotency-conflict Problem Details |
| 22 | Completed: replace public JPA entity serialization with explicit response DTOs |
| 23 | Completed: validate transaction account-history IDs with public Problem Details |
| 24 | Completed: add bounded keyset pagination to public collection endpoints |
| 25 | Completed: add bounded keyset pagination to transaction account-history reads |
| 26 | Completed: add single-resource account and payment lookups with safe public `404` Problem Details |
| 27 | Completed: add single-resource transaction lookup with safe public `404` Problem Details |
| 28 | Completed: expose framework Prometheus metrics through the local Actuator endpoint in all three services |
| 29 | Completed: add a deployment-independent, importable Grafana runtime-dashboard starter using verified framework metrics |
| 30 | Completed: add zero-tag payment retry, duplicate-event, and old pending-outbox metrics with Grafana panels |
| 31 | Completed: add opt-in OpenTelemetry tracing for payment outbox Kafka sends and verify the W3C header with embedded Kafka |
| 32 | Completed: continue incoming W3C Kafka traces in the transaction service and verify the ledger write with embedded Kafka |
| 33 | Completed: verify payment outbox producer span export over OTLP HTTP using a loopback receiver |
| 34 | Completed: verify transaction consumer span export over OTLP HTTP using a loopback receiver |
| 35 | Completed: continue the HTTP request trace across the committed payment outbox and Kafka send, verified with H2 and embedded Kafka |
| 36 | Completed: verify the H2 upgrade with a pending outbox row and a new row carrying trace context |
| 37 | Completed: add the explicit outbox trace-column migration and test its SQL against the old H2 schema |
| 38 | Completed: verify the shared request-to-ledger trace locally and document the live acceptance check |
| 39 | Verify live request-to-ledger trace delivery from both services and qualify the outbox trace column on MySQL |

## Commit Standard

Daily commits should be genuine, focused, and easy to review. A good commit
changes one thing, includes verification notes in the PR, and improves either the
runtime system or the public portfolio story.
