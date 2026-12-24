# 0005 · Delivery

**Status** Accepted

The ledger transaction writes a versioned event to PostgreSQL. An independent publisher claims a bounded batch with `FOR UPDATE SKIP LOCKED` and a 60-second lease. The claim commits before broker I/O. The producer waits for a Kafka acknowledgement, then sets `published_at` only while its lease token still matches. Broker failure schedules exponential backoff up to five minutes. Exhausted retries quarantine the event for operator review.

A crash or a failed status write after acknowledgement can redeliver the event. The audit listener inserts `processed_events.event_id` and its audit effect in one database transaction. On a duplicate, it commits without inserting a second audit row. The Kafka consumer acknowledges the record after that database commit. A consumer decoding or persistence failure stays eligible to retry.

Writing Kafka messages before the database commit can expose rolled-back money movements. A synchronous send after commit can lose messages if the process restarts between the commit and send. The outbox preserves the intent durably and removes Kafka availability from the posting transaction. This yields at-least-once delivery after recovery and operator remediation where necessary. Concurrent claims and retries can reorder events within or across aggregates despite Kafka's aggregate partition key.
