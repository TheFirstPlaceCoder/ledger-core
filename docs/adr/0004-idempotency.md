# 0004 · Idempotency

**Status** Accepted

A PostgreSQL primary key scopes the opaque key to the authenticated caller and operation kind. The request hash is SHA-256 over ordered, length-prefixed canonical fields. Typed UUIDs, enum currencies, minor units and the millisecond expiry value remove JSON field ordering and formatting from the hash.

`INSERT ON CONFLICT DO NOTHING` waits for the unique-key owner. A subsequent statement gets a fresh Read Committed snapshot. It compares the committed request hash before reading its saved response. Different input yields a 409 without exposing the previous command or resource ID. A valid successful request stores a serialized response snapshot in the same transaction as its business state. A replay can return the original ACTIVE hold after a later command closes it. A new GET reads the current state.

A rolled-back transaction releases its key. Invalid requests and business rejections can be retried and leave no stored response. There is no durable in-progress state during ordinary service operation. A lost HTTP response or uncertain commit result can be retried using the same key. Replays do not update the original timestamp.

Database retention is indefinite in 0.1.0. Deleting a key can permit the same command to post again. Redis and process-local caches were considered for cheaper lookup, but they cannot share the ledger transaction. The database cost is an indexed insert and the response snapshot per successful keyed operation.
