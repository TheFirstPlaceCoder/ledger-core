# LedgerCore 0.1.0 delivery report

## Implemented

| Layer | Delivered behavior | Source |
| --- | --- | --- |
| Domain | Exact minor units, normal-side accounting, per-currency journal validation and terminal hold states | [Money](../../src/main/java/io/ledgercore/domain/Money.java), [Account](../../src/main/java/io/ledgercore/domain/Account.java), [Journal](../../src/main/java/io/ledgercore/domain/Journal.java), [Hold](../../src/main/java/io/ledgercore/domain/Hold.java) |
| Application | Wallets, funding, atomic transfers, cursor history, full reversals, full holds and read-only reconciliation | [LedgerService](../../src/main/java/io/ledgercore/application/LedgerService.java) |
| Persistence | Row locks, immutable committed journal, commit-time checks, idempotency snapshots and balance projections | [PostgresLedgerStore](../../src/main/java/io/ledgercore/infrastructure/PostgresLedgerStore.java), [Flyway V1](../../src/main/resources/db/migration/V1__ledger.sql) |
| Delivery | Commit-coupled outbox, leased publishing, exponential retries, quarantine and deduplicated audit | [OutboxRepository](../../src/main/java/io/ledgercore/infrastructure/OutboxRepository.java), [OutboxPublisher](../../src/main/java/io/ledgercore/infrastructure/OutboxPublisher.java), [AuditListener](../../src/main/java/io/ledgercore/infrastructure/AuditListener.java) |
| API | HTTP status and Problem Details contract, bearer roles, demo profile, correlation and Actuator | [OpenAPI](../api/openapi.json), [Controller](../../src/main/java/io/ledgercore/api/LedgerController.java) |

The project uses one Maven artifact with four package boundaries verified by ArchUnit. The temporary Java namespace is `io.ledgercore` and the initial version is 0.1.0. The [README](../../README.md) links the architecture diagrams, [source screenshots](../assets/code/) and [ADRs](../adr/README.md). The [test harness](../../tests/README.md) covers the host and test-container run modes.

## Automated verification

The verification suite contains 14 unit, architecture and OpenAPI cases plus 21 integration cases. Integration comprises 7 PostgreSQL migration, constraint and rollback cases, 6 real PostgreSQL concurrency and generative cases, 5 Kafka/outbox cases and 3 HTTP end-to-end cases. Both Testcontainers and the Linux test image use PostgreSQL 17.10 and Kafka 4.1.2.

| Command | Environment | Tests | Failures / errors / skipped | Elapsed | Exit |
| --- | --- | ---: | --- | ---: | ---: |
| `.\scripts\verify.ps1` | Windows 11, host JDK 21.0.9, Testcontainers | 35 | 0 / 0 / 0 | 195.1 s | 0 |
| `.\scripts\verify.ps1` | Windows 11, host JDK 25.0.4.1, Testcontainers | 35 | 0 / 0 / 0 | 163.7 s | 0 |
| `docker compose -f compose.test.yaml up --build --abort-on-container-exit --exit-code-from tests` | Linux Java 21 test image with isolated Compose dependencies on the same Windows workstation | 35 | 0 / 0 / 0 | 147.8 s | 0 |

Maven passed Checkstyle, ArchUnit, OpenAPI validation, JaCoCo and Javadoc with DocLint. Domain coverage was 122/122 lines (100%) and 65/66 branches (98.48%) on both JDKs. Aggregate line coverage was 572/631 on JDK 21 (90.65%) and 571/631 on JDK 25 (90.49%). Both had 162/201 branches (80.60%). The packaged JAR contained the Flyway V1 SQL and served the embedded OpenAPI contract. Generated Javadoc is in `target/reports/apidocs/`.

The concurrent scenarios cover 64 limited-funds debits, 40 simultaneous same-key requests, 60 opposing transfers, 30 reversal attempts, and races between capture, release and expiry. The fixed-seed scenario generated 220 steps across two currencies. Assertions checked stored journal cardinality, balances, active reservations and reconciliation. The outbox suite injected an acknowledgement followed by a database failure and verified a single audit effect on redelivery.

Three source Mermaid diagrams parsed successfully. The two code screenshots were rendered from the actual Java lines and inspected. A JSON Schema validator accepted real PostgreSQL samples for all three event types. The final run logs, XML reports and coverage files are stored in the ignored `test-reports/` directory on the workstation. The repository includes the scripts and workflow to reproduce them.

## Workstation verification

**PASS** on December 25, 2026 local time. The [manual verification record](manual-verification.md) contains exact PowerShell and POSIX commands and observed HTTP and database state. The Compose demo started from a fresh PostgreSQL database and Kafka log on Windows 11. The smoke command returned 0 in 261.5 seconds. It verified each requested monetary step, a real broker outage, delivery after restore, app replay after restart, and a full Compose stop and start. Reconciliation returned zero mismatches.

## HTTP load and query plans

Environment was Windows 11 Home build 26300 with an AMD Ryzen 7 7735H, 8 cores and 16 logical processors. Docker's Linux VM exposed 16 CPUs and 7.38 GiB RAM. The app ran Temurin 21.0.13.1. k6 1.5.0 ran on the demo Compose network. Each trial used 8 virtual users, a 5-second warmup and a 25-second measured interval, with 16 standard wallets and one constrained hot wallet. Each trial used fresh wallet data and unique keys. Actuator reported the configured pool maxima.

| Hikari maximum | Requests | Posted | Expected HTTP 422 | Unexpected | Approx. requests/s | Median ms | p95 ms | p99 ms |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 12 | 2,986 | 1,937 | 1,049 | 0 | 119.4 | 50.27 | 174.36 | 282.60 |
| 6 | 960 | 632 | 328 | 0 | 38.4 | 162.39 | 515.70 | 695.95 |

Successful transfers had p95/p99 of 192.24/298.02 ms with 12 connections and 545.17/860.95 ms with 6. Expected declines were 35.1% and 34.2% respectively. The commands exited 0 in 40.8 and 48.6 seconds including setup and teardown. Both trials passed teardown conservation and reconciliation. These are two local trials with a fixed order on a shared workstation. They provide a baseline for reproduction and no guaranteed throughput.

The outbox had 1,732 pending rows after the first trial and 1,993 cumulative pending rows after the second. The bounded publisher let posting continue while Kafka delivery caught up. The final SQL check reported 2,971 published events and 2,971 audit records with zero pending or quarantined rows. Raw summaries are in `test-reports/k6-pool12.json` and `test-reports/k6-pool6.json`. The command was the [documented PowerShell k6 invocation](../../tests/README.md#http-load) on `ledgercore-uat_default`, with `LEDGER_LOAD_REPORT=/reports/k6-pool12.json` and then `/reports/k6-pool6.json`. The app was recreated between trials via `$env:LEDGER_DB_POOL_SIZE = '6'` and `docker compose -p ledgercore-uat up -d --no-deps --wait --wait-timeout 90 app`.

The query-plan command was `Get-Content -Raw scripts/explain.sql | docker compose -p ledgercore-uat exec -T db psql -U ledger -d ledger`. It exited 0. On temporary synthetic tables, PostgreSQL selected the history and expiry indexes with index-only scans and used the partial outbox index for the claim scan. Recorded execution times were 0.583 ms for history, 27.984 ms for expiry and 0.158 ms for the claim selection. The script rolled back its temporary fixtures.

## Issues found during verification

- A first database run lacked the migration resource in the build. The corrected resource layout packaged Flyway V1, and a repeat run verified clean migration and existing-schema validation.
- Spring MVC found a filter bean name collision. The ledger now uses a distinct bean name. Kafka Admin also rejected the initial timeout combination. The request and API timeouts now satisfy the client's validation.
- The POSIX wrapper selected a tar archive on the Linux build image. Maven Wrapper now verifies the platform-selected archive with its matching checksum. The demo Kafka volume now uses the image's writable data directory.
- A JDK 21 race run under simultaneous local builds hit Hikari's five-second acquisition timeout while all 12 connections were taken. The concurrency fixture now uses platform threads and a 20-second test acquisition bound, with the same synchronized start and strict database assertions. Load testing records the app's separate pool behavior.
- A later test-container launch was stopped before running Maven because the Kafka health probe repeatedly hit its five-second timeout under shared VM load. The same broker metadata command returned successfully in 15.6 seconds when run directly. Both Compose configurations now allow 25 seconds per Kafka health probe.

## Javadoc and source notes

The public Javadoc covers [Money](../../src/main/java/io/ledgercore/domain/Money.java) for units and arithmetic, [Journal](../../src/main/java/io/ledgercore/domain/Journal.java) for balance and reversal, [Hold](../../src/main/java/io/ledgercore/domain/Hold.java) for transition timing, [LedgerStore](../../src/main/java/io/ledgercore/application/LedgerStore.java) for transaction responsibilities, and [LedgerEvent](../../src/main/java/io/ledgercore/application/LedgerEvent.java) for delivery identity. Maven runs DocLint as part of verification.

| Engineering note | Why it is in the source |
| --- | --- |
| `LedgerService.java:246` — `// Общий порядок блокировок не даёт встречным переводам удерживать по счёту и ждать друг друга` | Explains how one UUID ordering prevents cyclic waits between opposing transfers |
| `PostgresLedgerStore.java:231` — `// Отдельный SELECT берёт свежий снимок после ожидания коммита по уникальному ключу` | Explains why a new statement sees the winning transaction's committed idempotency result |

There are no humorous TODO comments.

## Run and scope

```powershell
docker compose up --build -d --wait
.\scripts\smoke.ps1 --recovery
.\scripts\verify.ps1
docker compose -f compose.test.yaml up --build --abort-on-container-exit --exit-code-from tests
```

The results above were recorded on the local workstation. See [GitHub Actions](https://github.com/TheFirstPlaceCoder/ledger-core/actions) for remote verification runs. The demo retains idempotency responses and outbox rows indefinitely. Quarantine recovery needs operator review. The deployment uses one database, one broker and shared ledger roles. Kafka delivery is at least once with consumer deduplication and possible reordering. See the [operating notes](../development.md#operating-notes) for configuration and recovery boundaries.
