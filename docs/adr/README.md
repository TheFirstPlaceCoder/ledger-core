# Architecture decisions

| Decision | Scope |
| --- | --- |
| [0001 · Money and accounting sides](0001-money.md) | Amounts, currency and balance arithmetic |
| [0002 · Transaction and lock order](0002-transactions-and-locks.md) | PostgreSQL consistency and module boundaries |
| [0003 · Journal and projection](0003-journal-and-projection.md) | Durable records, reversals and reconciliation |
| [0004 · Idempotency](0004-idempotency.md) | Caller scope, concurrent requests and replay |
| [0005 · Delivery](0005-event-delivery.md) | Outbox leasing, retries and consumer deduplication |
