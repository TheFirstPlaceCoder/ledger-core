# LedgerCore

A transactional double-entry ledger with atomic transfers, idempotent operations, reservations, and reliable event delivery.

## What LedgerCore is for

LedgerCore is the accounting backend for an application with wallets or stored balances. Use its HTTP API to track where money came from, where it went, and how much a wallet can spend. For example, a checkout can reserve funds while an order is pending, then capture the reservation when the order is confirmed or release it if the order is canceled.

Each transfer records matching debit and credit entries and updates both wallets together. If a client times out, it can send the same request with the same idempotency key and recover the original result. Version 0.1.0 runs as a shared local ledger. The demo uses synthetic funds.

### How to use it

From the repository root, start the services with `docker compose up --build -d --wait`. Run `.\scripts\smoke.ps1` in PowerShell or `sh scripts/smoke.sh` on Linux or macOS to try the full wallet flow. See the [quick start](#quick-start) for prerequisites and local settings.

To use the service from your own application, create wallets with `POST /api/v1/accounts`, move funds with `POST /api/v1/transfers`, and read balances with `GET /api/v1/accounts/{id}`. The [API section](#api) explains authentication and links the OpenAPI contract.

### Expected demo result

The smoke script creates two USD wallets, funds wallet A with USD 100.00, sends USD 25.00 to wallet B, then reserves and captures another USD 10.00. The table shows dollars. The API sends and returns cents.

| After this step | Wallet A posted | Wallet A reserved | Wallet A available | Wallet B posted |
| --- | ---: | ---: | ---: | ---: |
| Fund wallet A | 100.00 | 0.00 | 100.00 | 0.00 |
| Transfer to wallet B | 75.00 | 0.00 | 75.00 | 25.00 |
| Retry the transfer with the same key | 75.00 | 0.00 | 75.00 | 25.00 |
| Reserve funds in wallet A | 75.00 | 10.00 | 65.00 | 25.00 |
| Capture the reservation to wallet B | 65.00 | 0.00 | 65.00 | 35.00 |

An attempt to spend USD 65.01 from wallet A at the end of the demo returns HTTP `422` with `INSUFFICIENT_FUNDS`. Reconciliation returns `{"mismatchCount":0,"mismatches":[]}`. A successful smoke run prints `PASS` for each check. See the [recorded local run](docs/testing/manual-verification.md).

## Architecture

```mermaid
flowchart LR
    HTTP[HTTP clients] --> API[Spring MVC API]
    API --> APP[Transactional ledger service]
    APP --> DOMAIN[Money and accounting rules]
    APP --> PG[(PostgreSQL)]
    EXPIRY[Hold expiry worker] --> APP
    PG --> PUBLISHER[Outbox publisher]
    PUBLISHER --> KAFKA[(Kafka)]
    KAFKA --> AUDIT[Audit consumer]
    AUDIT --> PG
```

### Atomic transfer

```mermaid
sequenceDiagram
    participant C as Client
    participant L as Ledger API and service
    participant D as PostgreSQL
    participant W as Outbox publisher
    participant K as Kafka
    C->>L: POST transfer with Idempotency-Key
    L->>D: Begin and insert scoped idempotency key
    alt New key with sufficient funds
        L->>D: Lock both accounts in UUID order
        L->>D: Append and seal journal
        L->>D: Update both projections, response snapshot and outbox
        L->>D: Commit with deferred balance check
        D-->>L: Committed
        L-->>C: 201 with journal
        W->>D: Claim committed event with a lease
        W->>K: Publish using aggregate ID as key
        K-->>W: Broker acknowledgement
        W->>D: Mark published with matching lease token
    else Matching committed request
        L->>D: Read stored response
        L-->>C: 201 with original journal
    else Conflicting key or insufficient funds
        L->>D: Roll back
        L-->>C: 409 or 422 Problem Details
    end
```

### Hold lifecycle

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: Reserve funds
    ACTIVE --> CAPTURED: Post full amount before expiry
    ACTIVE --> RELEASED: Release before expiry
    ACTIVE --> EXPIRED: Worker at or after expiry
    CAPTURED --> [*]
    RELEASED --> [*]
    EXPIRED --> [*]
```

## Quick start

Use Docker Compose with support for `up --wait` and `start --wait`. Install JDK 21 or 25 for the Maven build and Python 3.10 or later for the smoke script. Run the Compose and smoke commands from the repository root.

```sh
git clone https://github.com/TheFirstPlaceCoder/ledger-core.git
cd ledger-core
docker compose up --build -d --wait
curl -fsS http://localhost:8080/actuator/health/readiness
sh scripts/smoke.sh
```

```powershell
docker compose up --build -d --wait
Invoke-RestMethod http://localhost:8080/actuator/health/readiness
.\scripts\smoke.ps1
```

The health response is `{"status":"UP"}`. Compose publishes HTTP `8080`, PostgreSQL `5432`, and Kafka `9092` on loopback. Copy [.env.example](.env.example) to `.env` to override local ports or credentials. Export matching token values for smoke and load commands when you override them. Compose enables the `demo` profile and sets sample client and admin tokens.

Run `sh scripts/smoke.sh --recovery` on POSIX or `.\scripts\smoke.ps1 --recovery` on Windows to exercise broker interruption, outbox recovery and process restarts. This option stops and restarts services under the specified Compose project. Use `--project NAME` if you started it with `docker compose -p NAME`.

```sh
docker compose stop
docker compose start --wait
docker compose down
```

For a fresh local database and Kafka log, run `docker compose down --volumes` against your isolated demonstration project. This deletes that project's database and message volumes.

## API

The [OpenAPI contract](docs/api/openapi.json) also serves at [localhost:8080/openapi.json](http://localhost:8080/openapi.json). Use `Authorization: Bearer local-ledger-client` for wallet, transfer and hold operations. Demo funding and reconciliation require `local-ledger-admin`. An unconfigured token disables its role. Use a fresh `Idempotency-Key` for each monetary mutation and reuse it when retrying that same mutation.

```sh
curl -fsS http://localhost:8080/api/v1/accounts \
  -H 'Authorization: Bearer local-ledger-client' \
  -H 'Content-Type: application/json' \
  -d '{"currency":"USD"}'
```

```powershell
$headers = @{ Authorization = 'Bearer local-ledger-client' }
$wallet = Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/v1/accounts `
  -Headers $headers -ContentType 'application/json' -Body '{"currency":"USD"}'
$wallet
```

The create response uses status 201 and a resource URL in `Location`. The ID varies per wallet.

```json
{"id":"4d56c38a-ff7b-4c91-83e0-2c8da4606720","currency":"USD","status":"ACTIVE",
 "postedMinor":0,"heldMinor":0,"availableMinor":0}
```

| Method and path under `/api/v1` | Behavior |
| --- | --- |
| `POST /accounts` · `GET /accounts/{id}` | Create or read a wallet |
| `GET /accounts/{id}/entries?limit=25&before=…` | Descending history using the prior page's exclusive `nextBefore` |
| `POST /fundings` | Post demo funding against the currency's clearing account |
| `POST /transfers` · `GET /transactions/{id}` | Post a transfer or read its journal |
| `POST /transactions/{id}/reversals` | Post a full linked reversal if its debits are covered |
| `POST /holds` · `GET /holds/{id}` | Reserve funds or read a caller-owned hold |
| `POST /holds/{id}/capture` · `POST /holds/{id}/release` | Settle or release the full reservation |
| `POST /admin/reconciliation` | Compare projections to independently rebuilt journal and active-hold totals |

Use JSON integers up to 9,000,000,000,000,000 minor units per amount or balance. USD and EUR use two minor-unit places, JPY uses zero, and KWD uses three. Amounts in writes are positive. Each wallet has one currency.

A wallet is a liability with a credit normal side. A clearing account is an asset with a debit normal side. A transfer debits the sending wallet and credits the receiving wallet. Available funds equal posted funds minus active reservations. The expiry job returns reserved funds to availability. Capture and release both require the current time under lock to be earlier than the deadline. A reversal swaps the sides of the original entries. Reversing a capture leaves the hold closed.

Validation failures return 400. Missing resources return 404. A conflicting key or state returns 409. Insufficient funds return 422. Problem Details include a stable `code` and the UUID from the `X-Request-Id` response header. A replay with matching input returns the original status and body, including the original journal or hold ID. The HTTP response header correlates the replay request separately.

## Engineering decisions

**Account lock order.** Sorting all affected UUIDs before acquiring account locks gives opposite-direction transfers the same acquisition order. Contention on a hot wallet deliberately serializes its writes. The journal and both projections share the same transaction. [LedgerService.java](src/main/java/io/ledgercore/application/LedgerService.java)

![IntelliJ IDEA showing how LedgerService locks the accounts before posting a transfer](docs/assets/code/lock-order.png)

**Outbox claim.** Workers use one bounded update with `FOR UPDATE SKIP LOCKED`. The database commits the claim before the send starts. A publisher with an expired lease can still produce a duplicate, so the consumer deduplicates by event ID. [OutboxRepository.java](src/main/java/io/ledgercore/infrastructure/OutboxRepository.java)

![IntelliJ IDEA showing the bounded SQL claim in OutboxRepository](docs/assets/code/outbox-claim.png)

Read the [architecture decisions](docs/adr/README.md) for lock order, accounting invariants, replay behavior and delivery guarantees. See the [event contract](docs/api/events.md) for Kafka schemas and retry behavior.

## Development and verification

| Package | Responsibility |
| --- | --- |
| `io.ledgercore.domain` | Exact money, account rules, entries, journals and reservations |
| `io.ledgercore.application` | Transactional use cases and persistence port |
| `io.ledgercore.infrastructure` | PostgreSQL, Flyway, scheduler, outbox and Kafka audit |
| `io.ledgercore.api` | HTTP contract, role checks, correlation and application startup |

Run `./mvnw clean verify` on POSIX or `.\mvnw.cmd clean verify` in PowerShell with Docker running. Maven executes unit, architecture, OpenAPI and integration tests, Checkstyle, JaCoCo gates and Javadoc. Host integration tests start PostgreSQL and Kafka in Testcontainers. The independent [test harness](tests/README.md) includes the Compose test runner and k6 scenario. [Development guide](docs/development.md) · [Delivery report](docs/testing/delivery-report.md) · [Local smoke record](docs/testing/manual-verification.md)

## Reliability and scope

PostgreSQL is the authority for funds, journals, holds and successful replay responses. The app can post during a Kafka outage. The publisher retries with bounded backoff and quarantines events that exhaust the configured attempt limit. An acknowledged Kafka send can be repeated after a publisher crash. The consumer commits its audit effect and deduplication row together before the offset advances. The delivery contract is at least once and events can arrive out of order.

The demo uses one database, one Kafka broker and static local credentials. Client and admin tokens grant shared ledger access, with caller-scoped reservations and idempotency. There is no per-user wallet authorization, FX, payment processing, cluster failover or automated financial repair. Idempotency snapshots, journal rows and outbox events remain stored until an operator implements and applies a retention policy. Reconciliation is read-only. See the [operating notes](docs/development.md#operating-notes).

## Contributing

See the [development guide](docs/development.md) for setup and verification. LedgerCore uses the [Apache License 2.0](LICENSE).
