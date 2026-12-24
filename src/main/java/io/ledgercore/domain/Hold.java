package io.ledgercore.domain;

import java.time.Instant;
import java.util.UUID;

import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;

/**
 * A wallet reservation with one terminal transition
 *
 * @param id reservation identifier
 * @param accountId wallet that owns the reservation
 * @param owner creating client scope
 * @param amount original positive amount
 * @param expiresAt exclusive cutoff for capture and release
 * @param status current reservation state
 * @param captureId journal created on capture
 */
public record Hold(UUID id, UUID accountId, String owner, Money amount, Instant expiresAt, Status status,
		UUID captureId) {

	/** Reservation lifecycle states */
	public enum Status {
		/** Funds remain reserved */
		ACTIVE,
		/** The full reservation was posted */
		CAPTURED,
		/** The client returned the reservation to available funds */
		RELEASED,
		/** The expiry worker returned the reservation to available funds */
		EXPIRED
	}

	/** Returns the outstanding amount in minor units */
	public long remainingMinor() {
		return status == Status.ACTIVE ? amount.minor() : 0;
	}

	/** Tests whether the expiry worker can close this reservation at the supplied time */
	public boolean isDue(Instant now) {
		return status == Status.ACTIVE && !now.isBefore(expiresAt);
	}

	/**
	 * Returns the terminal reservation state after validating the transition at the supplied time
	 *
	 * @param target terminal state
	 * @param now time sampled after obtaining the write locks
	 * @param journalId capture journal identifier for a capture
	 * @return transitioned reservation
	 * @throws LedgerException if this reservation cannot transition at that time
	 */
	public Hold finish(Status target, Instant now, UUID journalId) {
		if (status != Status.ACTIVE || target == Status.ACTIVE
				|| (target == Status.CAPTURED) != (journalId != null)
				|| (target == Status.EXPIRED) != isDue(now)) {
			throw new LedgerException(STATE_CONFLICT, "Hold cannot transition at this time.");
		}

		return new Hold(id, accountId, owner, amount, expiresAt, target, journalId);
	}
}
