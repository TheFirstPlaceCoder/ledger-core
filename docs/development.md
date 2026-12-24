# Development guide

## Host development

Use JDK 21 or 25 with Docker running. Maven Wrapper downloads the pinned Maven distribution and verifies its archive checksum. The base package `io.ledgercore` is a neutral namespace until the repository owner chooses a permanent GitHub namespace.

Start the dependencies using `docker compose up -d --wait db kafka`. For an IDE run, import the Maven project and launch `io.ledgercore.api.LedgerCoreApplication` with the environment below. The Java application uses loopback for PostgreSQL and Kafka by default. Set `LEDGER_JDBC_URL` or `LEDGER_KAFKA_BOOTSTRAP` if you remapped their host ports.

```sh
export SPRING_PROFILES_ACTIVE=demo
export LEDGER_DB_PASSWORD=local-ledger-db
export LEDGER_CLIENT_TOKEN=local-ledger-client
export LEDGER_ADMIN_TOKEN=local-ledger-admin
./mvnw spring-boot:run
```

```powershell
$env:SPRING_PROFILES_ACTIVE = 'demo'
$env:LEDGER_DB_PASSWORD = 'local-ledger-db'
$env:LEDGER_CLIENT_TOKEN = 'local-ledger-client'
$env:LEDGER_ADMIN_TOKEN = 'local-ledger-admin'
.\mvnw.cmd spring-boot:run
```

Stop the host app with Ctrl+C and use `docker compose stop` to shut down the dependencies. The [test harness](../tests/README.md) has separate host and container commands.

## Changing the ledger

1. Model the accounting rule in the domain package and verify its exact arithmetic and currency checks.
2. Include every affected account in the application lock set, then load mutable hold state under the hold lock.
3. Add a new Flyway migration in `src/main/resources/db/migration` for any persisted change. Leave applied migrations immutable.
4. Add request and response details to OpenAPI. Use a new event schema version if a consumer must change to interpret events correctly.
5. Run the domain and architecture gates, then real PostgreSQL and Kafka tests. For a changed query, evaluate affected indexes and record a representative execution plan.

Javadoc lands in `target/reports/apidocs` after `verify`, with DocLint checked by Maven. The principal contracts are `Money`, `Account`, `Journal`, `Hold`, `LedgerService`, `LedgerStore`, `RequestKey` and `LedgerEvent`.

## Operating notes

The Hikari default is 12 connections with two idle slots and a five-second acquisition timeout. Adjust `LEDGER_DB_POOL_SIZE` for experiments. Run the same load scenario for each setting and record the host, CPU allocation and results before drawing conclusions. HTTP and workers share this pool. There are two scheduler threads, one fixed-delay publisher task, and one audit listener thread per application instance. The publisher takes up to eight claims per batch and uses bounded broker waits. Multiple app instances can compete for claims.

`/actuator/health/readiness` checks PostgreSQL and the app readiness state. `/actuator/metrics` and `/actuator/prometheus` expose HTTP, pool and worker metrics. Useful custom counters are `ledger.outbox.published`, `ledger.outbox.failures`, `ledger.audit.duplicates` and `ledger.holds.expired`. A structured HTTP log includes the request UUID when it records an internal failure.

Publisher options include `--ledger.outbox.batch-size=8`, `--ledger.outbox.max-attempts=12`, `--ledger.outbox.backoff-ms=1000` and `--ledger.outbox.interval=250`. Expiry uses the injected UTC clock and processes batches every second by default. Clock synchronization matters when multiple JVMs write against one database. Reservation expiry is evaluated with millisecond precision after account and hold locks. Availability returns when the worker commits the expiry.

Operators can inspect pending and quarantined events with read-only SQL. Investigate the broker, topic and last failure before redriving a quarantined event. Requeue by making the existing event ID eligible again to preserve consumer deduplication. Quarantined events have no lease. Replace the example UUID before using the command against your local database.

```sql
SELECT event_id, event_type, attempts, next_attempt_at, last_error
FROM outbox_events
WHERE published_at IS NULL
ORDER BY next_attempt_at, event_id
LIMIT 100;

UPDATE outbox_events
SET failed_at = NULL, last_error = NULL, attempts = 0, next_attempt_at = clock_timestamp()
WHERE event_id = 'a5e70a23-40dc-4ac5-b6f6-0af1d55a803f' AND failed_at IS NOT NULL;
```

Use `POST /api/v1/admin/reconciliation` to compare the read models with source records. The report covers the full ledger in one statement, so budget for a full scan on large data sets. Restore or correct provably damaged state with a reviewed database recovery procedure. Legitimate accounting corrections use a linked reversal.
