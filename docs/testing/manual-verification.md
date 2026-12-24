# Workstation verification

**Result** PASS on December 25, 2026 local time. The machine ran Windows 11 Home build 26300, Docker Desktop engine 29.5.3, Compose 5.1.4 and Python 3.14.3. Host builds used JDK 21.0.9 and 25.0.4.1. The app image ran Temurin Java 21. The database and broker were PostgreSQL 17.10 and Kafka 4.1.2. The isolated Compose project was `ledgercore-uat` and used synthetic wallets and funds.

## Commands

```powershell
docker compose -p ledgercore-uat down --volumes
docker compose -p ledgercore-uat up --build -d --wait --wait-timeout 100
.\scripts\smoke.ps1 --project ledgercore-uat --recovery
docker compose -p ledgercore-uat logs --no-color
```

The cleanup command targets only the disposable verification project. The clean startup sequence completed in 58.6 seconds. The smoke command completed in 261.5 seconds with exit code 0. The local evidence files are `test-reports/uat-start-clean.log`, `test-reports/uat-smoke.log` and `test-reports/uat-logs.log`.

On POSIX, the three Compose commands stay the same. Use `sh scripts/smoke.sh --project ledgercore-uat --recovery` for the smoke step.

## Observed checks

The smoke wrapper made the HTTP requests and ran the service commands below. Startup logs showed Flyway V1 applied on the clean database. Subsequent starts validated the existing schema.

| Step or command | Expected | Observed | Result |
| --- | --- | --- | --- |
| `GET /actuator/health/readiness` and `GET /openapi.json` | `UP` and an OpenAPI document | Status `UP` and OpenAPI 3.0.3 | PASS |
| `POST /api/v1/accounts` twice and `POST /api/v1/fundings` | Admin posts 10,000 minor units to the first USD wallet. Client funding gets 403 | Posted 10,000 and 0. Client got `FORBIDDEN` | PASS |
| `POST /api/v1/transfers` for 2,500 and retry with original key | Posted 7,500 and 2,500. Same response. Different payload gets 409 | Posted 7,500 and 2,500. Replay body matched. Conflict code `IDEMPOTENCY_CONFLICT` | PASS |
| `POST /api/v1/holds` for 1,000, followed by capture and replay | First wallet holds 1,000 while posted stays 7,500. After capture, posted 6,500 and 3,500 with held 0 | All balances and the capture replay body matched | PASS |
| Debit 6,501 and transfer to an EUR wallet | HTTP 422 and 400 respectively | `INSUFFICIENT_FUNDS` and `INVALID_REQUEST` | PASS |
| Get journal entries, paginate history, then `POST /api/v1/admin/reconciliation` | Per-currency totals balance. Descending cursor. Zero mismatches | All three checks matched | PASS |
| `docker compose -p ledgercore-uat stop kafka` and transfer 100 | Readiness stays UP. Posted 6,400 and 3,600. Outbox row pending | Transfer committed. The database showed one unpublished row for the transfer | PASS |
| `docker compose -p ledgercore-uat start --wait --wait-timeout 90 kafka` | Pending event published and consumed | One published event joined to one audit row by ID | PASS |
| `docker compose -p ledgercore-uat restart app` | Readiness returns. Balance and replay remain stable | Posted 6,400 and 3,600. Original replay body matched | PASS |
| `docker compose -p ledgercore-uat stop`, then `docker compose -p ledgercore-uat start --wait --wait-timeout 90` | All services recover using existing data. Audit and reconciliation survive | All services healthy, same balances, existing audit row and zero mismatches | PASS |

The application logged graceful Tomcat shutdown and expected producer connection warnings during the forced broker outage. The final smoke run showed no application error-level entries.

A supplemental scheduled-expiry check funded a fresh wallet with 100 minor units and reserved 30 for 15 seconds. The background job changed the hold to EXPIRED and restored availability to 100 while posted funds stayed at 100. Held funds returned to zero and reconciliation still reported zero mismatches. The local evidence is `test-reports/expiry-probe.log`.

A separate container ran the same app image with the demo profile inactive. Authenticated funding returned HTTP 404 and administrator reconciliation returned zero mismatches. The local evidence is `test-reports/non-demo.log`. The disposable demo volumes were removed after all 2,971 events had been audited.

After increasing the Kafka health probe timeout, `docker compose -p ledgercore-uat up --build -d --wait --wait-timeout 120` started a clean stack in 50.5 seconds. The basic smoke command `.\scripts\smoke.ps1 --project ledgercore-uat` passed all six checks in 58.2 seconds. Both commands exited 0. The local evidence is `test-reports/uat-final-probe-start.log` and `test-reports/uat-final-probe-smoke.log`. This second disposable stack was also removed.

The [delivery report](delivery-report.md) records automated tests, initial failures and the separate load runs.
