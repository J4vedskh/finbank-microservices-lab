# Runbook

This runbook keeps local build, documentation, and platform commands in one
place so the project is easy to inspect.

## Build

Use JDK 17:

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
mvn -T 1C clean package
```

## Documentation

Install the docs dependencies and build the site:

```bash
pip install -r docs/requirements.txt
mkdocs build --strict
```

Preview locally:

```bash
mkdocs serve
```

The strict build validates the OpenAPI document, unique operation IDs,
per-service server mappings, operator security alternatives, pinned Swagger UI
checksums, schema-valid response examples, example privacy rules, and generated
API Explorer files. The explorer is deliberately read-only, uses a generated
public specification with no authentication schemes, and loads its Swagger UI
code and styles from checked-in assets rather than a CDN.

Public account, payment, transaction, and transaction account-history validation
responses, account/payment/transaction lookup misses, plus payment idempotency
conflicts, use fixed Problem Details payloads. Treat their five fields as public
contract data; do not add rejected values, request bodies, path IDs, idempotency
keys, exception messages, or persistence details to these handlers.
Account-history validation uses the stable `/transactions/account` instance
rather than reflecting the supplied ID. Account, payment, and transaction lookup
misses use the generic `urn:finbank:problem:resource-not-found` HTTP `404`
payload and fixed route instances `/accounts`, `/payments`, and `/transactions`.

Public account, payment, transaction, and transaction account-history reads use
exclusive-ID keyset pagination: default limit 50, maximum 100, ascending `id`,
and no count query. Preserve the JSON array body and emit a fixed-path
`rel="next"` Link only when another row was observed. The account-history target
also preserves its validated positive account ID. Never build a Link from
forwarded host data or unvalidated query strings.

## Payment Outbox Operator Access

The payment service exposes restricted recovery and handoff-inspection routes.
Select exactly one authentication mode. Basic remains the default:

```text
PAYMENT_RECOVERY_AUTHENTICATION_MODE=basic
PAYMENT_RECOVERY_OPERATOR_USERNAME=<dedicated-operator-name>
PAYMENT_RECOVERY_OPERATOR_PASSWORD_HASH=<Spring-style {bcrypt} hash>
```

In Basic mode, when both credential values are blank, no fallback operator
exists and both routes return HTTP `401`. Supplying only one value, an invalid
username, plaintext password, a non-BCrypt value, or credentials without a valid
operator transport stops startup instead of weakening access. Keep the raw
client password in an approved secret store, not in repository files or shell
history.

External JWT mode disables HTTP Basic and requires all three values:

```text
PAYMENT_RECOVERY_AUTHENTICATION_MODE=jwt
PAYMENT_RECOVERY_EXTERNAL_JWT_ISSUER_URI=https://identity.example/issuer
PAYMENT_RECOVERY_EXTERNAL_JWT_JWK_SET_URI=https://identity.example/.well-known/jwks.json
PAYMENT_RECOVERY_EXTERNAL_JWT_AUDIENCE=finbank-payment-operations
```

JWT mode accepts RS256 only. It validates exact issuer and audience, requires
`iat` and `exp`, honors `nbf` when present, and requires a nonblank visible-ASCII
`sub` no longer than 100 characters. Time checks allow 60 seconds of clock skew.
The subject becomes the recovery audit actor. Scope mapping is deliberately
narrow and accepts the standard `scope` string or `scp` collection:

| Scope | Capability |
| --- | --- |
| `payment.outbox.recovery` | Submit an audited recovery command |
| `payment.outbox.handoff-inspection` | Inspect bounded local handoff metadata |

Unknown scopes are ignored. JWT mode rejects local Basic credentials; Basic
mode rejects JWT settings, so a partial or mixed configuration cannot silently
weaken authentication. Bearer tokens must never be stored, logged, or copied
into recovery reasons. IdP provisioning, JWK availability and rotation, and
real-token end-to-end validation remain deployment responsibilities.

### Operator Transport

Direct transport is the default:

```text
PAYMENT_RECOVERY_TRANSPORT_MODE=direct
```

An active operator then requires `server.ssl.enabled=true` and a request through
the application HTTPS connector. Trusted-proxy addresses must be empty. Configure
the standard Spring Boot `server.ssl.*` keystore settings through the deployment
secret mechanism; this repository does not provide a TLS connector.

For deliberate TLS termination at one or more reverse proxies, configure exact
immediate-peer addresses:

```text
PAYMENT_RECOVERY_TRANSPORT_MODE=trusted-proxy
PAYMENT_RECOVERY_TRUSTED_PROXY_ADDRESSES=10.20.30.40,2001:db8::40
```

These values are exact numeric IPv4 or IPv6 literals—not DNS names or CIDRs.
Duplicates, blanks, IPv4-mapped IPv6 aliases, and ambiguous representations stop
startup. Application SSL is optional in this mode, and direct HTTPS still works.
Only `/internal/payment-outbox/**` can be presented as secure by the proxy filter.
The immediate socket peer must match the configured list, there must be exactly
one `X-Forwarded-Proto: https` header value, and no `Forwarded` header may be
present. Missing, non-HTTPS, repeated, comma-separated, or conflicting values
fail the secure-channel check before authentication. `X-Forwarded-For`,
`X-Forwarded-Host`, and `X-Forwarded-Port` never establish trust.

Keep `server.forward-headers-strategy=none`; an active operator refuses startup
if that setting is changed. The reverse proxy must:

1. Strip every client-supplied `Forwarded` and `X-Forwarded-*` header.
2. Add one `X-Forwarded-Proto: https` only after its own TLS handshake succeeds.
3. Be the only network peer allowed to reach the clear-HTTP service listener.
4. Preserve its actual source address so the service sees the configured peer.

Clients must never manufacture the trusted protocol header. Address matching
cannot protect a deployment whose trusted proxy forwards an attacker's header.
Network exposure, certificates, and proxy rules remain deployment
responsibilities. Real IdP/JWK availability, rotation, and token interoperability
remain unqualified. Public payment routes plus health, info, and Prometheus
endpoints remain allowlisted. Apart from the framework `/error` dispatch,
unlisted payment-service paths are denied.

Successful recovery reasons are retained in the successful-command audit table.
Never include credentials, tokens, event payloads, personal data, or secrets.
Rejected business commands use a different journal containing only requested
event id, fixed rejection code, and server time. If that journal is unavailable,
the API returns a generic `503` rather than the original `404` or `409`.

The held Kubernetes Prometheus configuration still uses its default `/metrics` scrape path;
aligning it to `/actuator/prometheus` remains pending until platform work is
released. Both paths stay allowlisted so this security change does not further
restrict the existing scraper.

## Local Dead-Letter Handoffs

Each committed terminal outbox cycle creates one row in
`payment_outbox_dead_letter_handoff`. It contains only the source event id,
exhaustion sequence and time, final attempt count, and safe failure type. The
source outbox row continues to own the topic, key, and payload.

Use the restricted endpoint for normal inspection. Omitting `limit` returns at
most 50 rows; the maximum is 100. When `nextCursor` is non-null, pass it as the
exclusive `afterId` in the next request:

```bash
curl --user "<operator-username>" \
  --cacert "<payment-service-ca.pem>" \
  "https://localhost:8082/internal/payment-outbox/dead-letter-handoffs?limit=50"
```

That localhost example is for Basic authentication over direct application TLS.
In a trusted-proxy deployment, call the proxy's externally managed HTTPS URL and
let the proxy add the protocol header. In JWT mode, use the approved identity
client to send an `Authorization: Bearer` token with
`payment.outbox.handoff-inspection`; do not paste tokens into shell history.

The response contains only handoff id, event id, exhaustion sequence and time,
attempt count, and nullable safe failure type. It does not return topic, event
key, payload, payment/account data, exception messages, or recovery metadata.
A null `nextCursor` means no further row was observed for that request; a later
terminal cycle can still create a newer handoff.

Approved read-only database access remains a break-glass fallback:

```sql
SELECT id,
       outbox_event_id,
       exhaustion_sequence,
       exhausted_at,
       attempt_count,
       failure_type
FROM payment_outbox_dead_letter_handoff
ORDER BY exhausted_at, id;
```

Recovery preserves the prior handoff and appends another only if a later retry
cycle also exhausts. After recovery and successful publication, opt-in outbox
retention deletes the handoffs immediately before deleting the old source event.
Neither the endpoint nor this table is evidence of Kafka DLT publication or
consumer receipt. Independently available external delivery remains future
work.

## Outbox Retention

Published outbox and recovery-journal cleanup is disabled by default. Before
enabling it, choose retention periods that satisfy the audit and incident
investigation policy. The equivalent environment settings are:

```text
PAYMENT_OUTBOX_RETENTION_ENABLED=true
PAYMENT_OUTBOX_RETENTION_PUBLISHED_RETENTION_DAYS=30
PAYMENT_OUTBOX_RETENTION_REJECTION_RETENTION_DAYS=30
PAYMENT_OUTBOX_RETENTION_BATCH_SIZE=100
PAYMENT_OUTBOX_RETENTION_CLEANUP_DELAY_MS=86400000
```

The service accepts retention periods from `1..36500` days and batch sizes from
`1..1000`, and rejects cleanup delays below one second at startup. Each run
claims at most one configured batch of strictly old `PUBLISHED` events and one
batch of old rejection rows. Recovery audits and dead-letter handoffs are
removed before each eligible event. It does not delete payments, pending
retries, or exhausted events; all of those event categories remain in
nonterminal `PENDING` state. Enabling retention permanently removes eligible
local event payloads and recovery history; it does not confirm downstream
consumer completion.

The repository currently validates cleanup behavior with H2. Qualify lock
contention and the new exhaustion-sequence column, handoff table, constraints,
and indexes against the target MySQL version. Use a reviewed schema migration
and explicitly backfill any already-exhausted production rows before treating
the handoff or retention jobs as production-ready.

## Add the Outbox Trace Column

For an existing FinBank payment database on MySQL 8.0, check the target schema
and the column before deploying the payment service version that maps it.

```sql
SELECT DATABASE();
SHOW COLUMNS FROM payment_outbox_event WHERE Field = 'trace_parent';
```

Apply the [trace-column migration](assets/sql/payment-outbox-trace-parent.sql)
once through the database change process if the payment schema is correct and
the column is absent. If `trace_parent` already exists as nullable
`VARCHAR(55)`, the migration is already applied. Resolve any different
definition before continuing.

Run the column check again and confirm the nullable `VARCHAR(55)` definition.
Existing outbox rows start with a null trace parent. The Maven test executes
the migration against the old H2 schema and checks that the column is added
and a queued retry is preserved. Repeat the upgrade on an authorized MySQL
development database to verify MySQL behavior.

## Verify a Payment Trace

Use a development environment where the payment and transaction services share
the same Kafka broker. Start both services with the `tracing` Spring profile.
Set `FINBANK_OTLP_TRACES_ENDPOINT` on both services to the same authorized OTLP
HTTP endpoint ending in `/v1/traces`. Have the trace backend's search page open.

Run this PowerShell example with synthetic accounts. Replace the loopback
addresses if the development services listen elsewhere.

```powershell
$paymentBase = 'http://127.0.0.1:8082'
$transactionBase = 'http://127.0.0.1:8083'
$traceId = [guid]::NewGuid().ToString('N')
$clientSpanId = [guid]::NewGuid().ToString('N').Substring(0, 16)
$headers = @{
    'Idempotency-Key' = "trace-smoke-$traceId"
    traceparent = "00-$traceId-$clientSpanId-01"
}
$request = @{ fromAccount = 4100131; toAccount = 8200927; amount = 1234.56 } | ConvertTo-Json
$payment = Invoke-RestMethod -Method Post -Uri "$paymentBase/payments" `
    -ContentType 'application/json' -Headers $headers -Body $request
$payment.id
$traceId
```

Allow the outbox and ledger to process the event. Repeat the following reads
until the payment is `PUBLISHED` and the matching transaction is `COMPLETED`.

```powershell
Invoke-RestMethod -Uri "$paymentBase/payments/$($payment.id)"
$transactions = Invoke-RestMethod -Uri "$transactionBase/transactions/account/4100131"
$transactions | Where-Object { $_.paymentId -eq $payment.id }
```

Find `$traceId` in the trace backend and confirm these relationships.

1. The `payment-service` HTTP server span begins the request branch. Its parent ID matches `$clientSpanId` if the backend displays it. The synthetic client span exists only in the request header.
2. The Kafka producer span descends from the HTTP server span. Request filters may create spans between them.
3. The `transaction-service` Kafka consumer span names the producer span as its parent.
4. The Kafka spans omit the payment ID, account IDs, and amount from their attributes.

Record the trace ID, payment and transaction statuses, and the producer and
consumer span IDs. A successful payment response alone leaves trace delivery
unverified. The local smoke check uses H2, embedded Kafka, and a loopback OTLP
receiver. Run the checks against the live backend to qualify collector delivery.

## Local Metrics Verification

With the three services running locally, verify the Prometheus-format Actuator
export directly before configuring a scraper:

```bash
curl --fail http://localhost:8081/actuator/prometheus
curl --fail http://localhost:8082/actuator/prometheus
curl --fail http://localhost:8083/actuator/prometheus
```

Each endpoint returns framework/runtime metrics. The payment and transaction
endpoints also expose their business metrics:

```bash
curl --fail http://localhost:8082/actuator/prometheus | rg 'finbank_payment_outbox_(retries_total|stuck)'
curl --fail http://localhost:8083/actuator/prometheus | rg 'finbank_transaction_duplicate_events_total'
```

`PAYMENT_STUCK_AFTER_MS` defaults to `300000`. The gauge counts non-exhausted
`PENDING` outbox events with `createdAt` older than that threshold, including
pending retries; it is not a customer-facing SLA result. The application meters
add no custom tags. Prometheus still supplies the bounded scrape-target labels
used by the dashboard filters. A repository read failure exports `NaN`, which
the stuck-outbox panel maps to **No data** rather than a false zero.

Before production-scale use, qualify the scrape-time count with representative
MySQL volume. If the query plan scans too many rows, add a reviewed
`(status, exhausted_at, created_at)` index through the normal schema-migration
process.

The payment service allowlists exactly `/actuator/prometheus`, so this local
verification does not need operator credentials. Do not use the legacy
`/metrics` route: it returns `404`.

Keep these operational endpoints on a trusted network. The account and
transaction services do not add application authentication, and the payment
endpoint is deliberately anonymous.

The Kubernetes Prometheus manifest is intentionally unchanged and still
scrapes `/metrics`. Align it to `/actuator/prometheus` only when the held
platform work is released; until then, use the local curl checks above to
verify the export.

## Grafana Runtime Dashboard

After a Prometheus data source can scrape the Actuator endpoints, import
`ops/grafana/finbank-service-overview.json` from Grafana's **Dashboards** page
with **New** then **Import**. Choose that Prometheus data source when Grafana
prompts for it, then use the `$job` and `$instance` filters to select targets.
The `$service_group` filter defaults to the repository's `microservices` scrape
label; select the matching FinBank group first if your Prometheus labels differ.
If the target label key itself is not `group`, adapt the dashboard JSON selectors
before import; choosing another value cannot repair a missing or renamed key.
The [Grafana dashboard guide](grafana-dashboard.md) lists all thirteen panels and
explains its direct **UP**, **DOWN**, and **No data** states.

Until the held Kubernetes scrape path changes from `/metrics` to
`/actuator/prometheus`, imported Kubernetes-backed panels are expected to show
**DOWN** or **No data**. Do not interpret that as zero traffic or create a live
screenshot from it. The overview displays a mean HTTP duration, not p95, and
contains no alerts.

## Local Infrastructure

```bash
docker-compose up -d
```

The compose file starts MySQL, Kafka, Zookeeper, Prometheus, Grafana, and Jaeger.
It does not start the three FinBank Spring Boot services or provide a complete
end-to-end local environment.

## Kubernetes Starter Manifests

The apply order below is future reference, not a verified deployment procedure.
The starter manifests still use placeholder service images, omit in-cluster
Kafka and database initialization, use inline development credentials and
ephemeral MySQL storage, expose only ClusterIP services, and lack health probes
and resource limits. The repository also has no Kubernetes Prometheus workload,
and its scrape configuration must be aligned to `/actuator/prometheus`.

Do not treat this as a runnable Minikube quick start. When the platform hold is
released, the deployment procedure must add the missing prerequisites and
readiness gates before these resources are applied. The five currently tracked
manifest files are listed below for reference only; this is not a complete
deployment sequence:

```bash
kubectl apply -f k8s/namespace.yaml
kubectl apply -f k8s/mysql-deployment.yaml
kubectl apply -f k8s/account-deployment.yaml
kubectl apply -f k8s/payment-deployment.yaml
kubectl apply -f k8s/transaction-deployment.yaml
```

## Useful Ports

| Tool or service | Port |
| --- | ---: |
| Account Service | 8081 |
| Payment Service | 8082 |
| Transaction Service | 8083 |
| MySQL | 3306 |
| Kafka | 9092 |
| Prometheus | 9090 |
| Grafana | 3000 |
| Jaeger | 16686 |
