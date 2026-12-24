package io.ledgercore.application;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The versioned envelope shared by the outbox and audit consumer
 *
 * @param eventId unique delivery and deduplication identifier
 * @param aggregateId journal or hold identifier
 * @param eventType event discriminator
 * @param schemaVersion envelope and data contract version
 * @param occurredAt ledger operation time
 * @param data event-specific immutable fields
 */
public record LedgerEvent(UUID eventId, UUID aggregateId, Type eventType, int schemaVersion,
		Instant occurredAt, Map<String, Object> data) {

	/** Event types emitted by the application */
	public enum Type {
		/** A balanced journal was posted */
		JOURNAL_POSTED,
		/** A new reservation was placed */
		HOLD_PLACED,
		/** An active reservation entered a terminal state */
		HOLD_CLOSED
	}

	/** Takes an immutable copy of the event data */
	public LedgerEvent {
		data = Map.copyOf(data);
	}

	/** Constructs a new version-one event with a fresh delivery identifier */
	public static LedgerEvent create(UUID aggregateId, Type type, Instant now, Map<String, Object> data) {
		return new LedgerEvent(UUID.randomUUID(), aggregateId, type, 1, now, data);
	}
}
