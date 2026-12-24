# Test harness

Use JDK 21 or 25, Docker and Maven Wrapper. Python 3.10 or later is required only by the smoke script. The main verification command runs unit and architecture tests, real database and Kafka integration tests, Checkstyle, JaCoCo and DocLint. Testcontainers fails explicitly if Docker is unavailable.

## Host JVM

```sh
./mvnw clean verify
sh scripts/verify.sh
./mvnw -B test
./mvnw -B -Dit.test=LedgerConcurrencyIT verify
```

```powershell
.\mvnw.cmd clean verify
.\scripts\verify.ps1
.\mvnw.cmd -B test
.\mvnw.cmd -B '-Dit.test=LedgerConcurrencyIT' verify
```

The verification wrappers export reports to `test-reports/host/`. Maven writes its own outputs under `target/surefire-reports/`, `target/failsafe-reports/`, and `target/site/jacoco/`. The concurrency suite uses barriers for simultaneous starts and inspects committed projections and journal counts. The generative test uses seed 81037 and mixes transfers, captures, reversals, releases and expiry. The outbox suite exercises network loss through an unreachable Kafka client, an acknowledgement followed by a failed database update, lease takeover, retries, quarantine and interrupt recovery.

## Isolated test image

From the repository root, run the same suite in Java 21 with temporary Compose dependencies. The PostgreSQL and Kafka services have ephemeral data and publish no host ports. The test container connects to the dependencies over its Compose network. It has no host Docker socket.

```sh
docker compose -f compose.test.yaml up --build --abort-on-container-exit --exit-code-from tests
docker compose -f compose.test.yaml logs --no-color
docker compose -f compose.test.yaml down
```

These commands are also valid in PowerShell. The run returns Maven's exit status and copies its XML and coverage reports to `test-reports/container/`. Keep the exit status from `up` when scripting additional logging and cleanup. The GitHub Actions workflow runs both the Java 21 and 25 host tests and the container runner.

## Manual demo

Start Compose using the [quick start](../README.md#quick-start). Use the smoke wrapper with `--recovery` to stop Kafka, verify a committed transfer with an undelivered outbox event, restore Kafka, and restart the app and full stack. The run stops and starts only the named demo project. Record the exact project name if you use an isolated project.

## HTTP load

Use a fresh demo instance. The test creates 16 mixed wallets and one hot wallet with a 5,000-minor-unit starting balance. It warms up for 5 seconds and measures 25 seconds with 8 concurrent clients. About 35% of requests debit the hot account. Wallets use unique idempotency keys across iterations, scenarios and test runs. HTTP 422 is expected when the hot wallet is empty. Any other non-201 response in the measured requests is an error. Teardown checks conservation, nonnegative availability and reconciliation.

For Compose project `ledgercore` with the default tokens, run the following commands. Substitute `NAME_default` for a project started with `-p NAME`. The Docker command mounts only the tests and report output. If you changed credentials, export the matching environment variables before running.

```sh
mkdir -p test-reports
docker run --rm --user "$(id -u):$(id -g)" --network ledgercore_default \
  -e LEDGER_BASE_URL=http://app:8080 -e K6_NO_USAGE_REPORT=true \
  -e LEDGER_CLIENT_TOKEN -e LEDGER_ADMIN_TOKEN \
  -e LEDGER_LOAD_REPORT=/reports/load-summary.json \
  --mount "type=bind,source=$PWD/tests,target=/tests,readonly" \
  --mount "type=bind,source=$PWD/test-reports,target=/reports" \
  grafana/k6:1.5.0 run --quiet /tests/load.js
```

```powershell
New-Item -ItemType Directory -Force test-reports | Out-Null
docker run --rm --user 0:0 --network ledgercore_default `
  -e LEDGER_BASE_URL=http://app:8080 -e K6_NO_USAGE_REPORT=true `
  -e LEDGER_CLIENT_TOKEN -e LEDGER_ADMIN_TOKEN `
  -e LEDGER_LOAD_REPORT=/reports/load-summary.json `
  --mount "type=bind,source=$PWD/tests,target=/tests,readonly" `
  --mount "type=bind,source=$PWD/test-reports,target=/reports" `
  grafana/k6:1.5.0 run --quiet /tests/load.js
```

A host-installed k6 can run `k6 run tests/load.js`. Set `LEDGER_BASE_URL` if you remapped HTTP. Set `LEDGER_LOAD_VUS` and `LEDGER_LOAD_DURATION` for additional trials. The JSON summary reports posted, expected declines and unexpected outcomes, along with transfer median, p95 and p99. Divide the measured transfers by the measurement window in seconds for an approximate throughput for that run.

## PostgreSQL query plans

The plan script seeds temporary tables with the same index access patterns as history, active hold expiry and outbox claims. It uses 250,000 history rows and 150,000 rows for each of the other two tables. It rolls back all temporary fixtures after running `EXPLAIN (ANALYZE, BUFFERS)`.

```sh
docker compose exec -T db psql -U ledger -d ledger < scripts/explain.sql
```

```powershell
Get-Content -Raw scripts/explain.sql | docker compose exec -T db psql -U ledger -d ledger
```

See the [delivery report](../docs/testing/delivery-report.md) for measured results and the [manual record](../docs/testing/manual-verification.md) for workstation checks.
