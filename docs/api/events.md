# Ledger events

The default Kafka topic is `ledger.events.v1`, with three partitions and one replica in Compose. The record key is the aggregate UUID. The JSON record value follows [the version-one envelope schema](ledger-event-v1.json). Consumers deduplicate by `eventId`. Broker acknowledgement can precede the database status update, so receivers may see repeated and out-of-order events.

| Type | Aggregate | Data fields |
| --- | --- | --- |
| `JOURNAL_POSTED` | Journal UUID | `journalType`, `requestId`, optionally `reverses` |
| `HOLD_PLACED` | Hold UUID | `accountId`, `status` as `ACTIVE`, `requestId` |
| `HOLD_CLOSED` | Hold UUID | `accountId`, terminal `status`, `requestId`, `captureId` for capture |

A capture creates a journal event and a hold-closed event in the same database transaction. The event envelope contains the operation time. The audit consumer stores the event identity, type, aggregate and operation time.

```json
{
  "eventId": "a5e70a23-40dc-4ac5-b6f6-0af1d55a803f",
  "aggregateId": "cc76710e-95e3-4c14-8c57-eb66d75dede0",
  "eventType": "JOURNAL_POSTED",
  "schemaVersion": 1,
  "occurredAt": "2026-12-25T12:00:00Z",
  "data": {
    "journalType": "TRANSFER",
    "requestId": "d031f19f-9728-44e8-a5a9-57f66ab32ef8"
  }
}
```

The demo uses a producer with all-broker acknowledgements and a single broker. An event that remains quarantined needs operator review before requeue. Kafka retention and a new audit consumer group are separate from database retention.
