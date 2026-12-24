# 0001 · Money and accounting sides

**Status** Accepted

Amounts are signed integers in the domain and positive integers for write requests. Every value includes a supported ISO 4217 currency. A ledger account or entry is bounded to 9,000,000,000,000,000 minor units. The limit keeps individual JSON values exactly representable in common client runtimes. Java uses exact addition and subtraction. Journal totals use `BigInteger` and the database uses PostgreSQL's numeric result for `sum(bigint)`.

A wallet has a credit normal side because it is a liability. Clearing assets have a debit normal side, so demo funding debits clearing and credits the wallet. Wallets require a nonnegative available balance. Clearing balances can be signed. Each account has one currency and each currency in a journal balances independently.

Fixed-scale decimal storage was considered. The supported currencies already specify the change unit, so integer values avoid rounding policy and ambiguous scales at the API boundary. Adding a currency requires an enum change, a new Flyway migration and OpenAPI changes. FX would require a separate accounting and pricing policy.
