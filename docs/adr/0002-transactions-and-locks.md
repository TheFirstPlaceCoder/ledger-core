# 0002 · Transaction and lock order

**Status** Accepted

The HTTP API, use cases and persistence adapter are packages in one Spring Boot application. ArchUnit enforces the dependency direction. One PostgreSQL transaction covers each write because the journal, wallet projections, reservation, idempotency response and outbox must commit or roll back together.

Read Committed is sufficient with the following discipline.

1. Insert the idempotency key first for client-initiated monetary writes. A replay returns the response before taking account locks.
2. Read immutable identifiers needed to determine the affected accounts. Capture, release and expiry read the hold owner account without a write lock.
3. Acquire account rows one at a time in Java UUID natural order with `FOR UPDATE`. Both directions of a transfer use the same comparator. Funding, reversals and reservations use the same account-lock protocol.
4. Acquire the hold row after its accounts. Evaluate the mutable hold state and expiry under those locks. New hold rows belong to accounts already locked.
5. Append the journal and entries, update projections, finalize the idempotency response and enqueue the event. Commit before any network send.

Reversal uniqueness is checked after locking original accounts. The unique reference on `journals.reverses` provides a second database check. Scheduled expiry uses one transaction per candidate. It takes no idempotency lock and obeys the same account-before-hold ordering. The outbox worker locks only outbox rows in its claim. Its broker call runs after the claim commits.

Serializable isolation would require retries and would still leave hot-account contention. Splitting the ledger into database-per-service transactions would require a distributed commit or a different business contract. Explicit row locks keep financial correctness local and make the intended contention visible in tests. External SQL writers must respect the same write discipline. Account lock acquisition can wait on a slow writer.
