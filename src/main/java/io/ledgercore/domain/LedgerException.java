package io.ledgercore.domain;

/** A rejected ledger operation with a stable client-facing reason */
public final class LedgerException extends RuntimeException {
	/** Reasons that callers can handle without parsing prose */
	public enum Code {
		/** An input violates the operation contract */
		INVALID_REQUEST,
		/** The requested resource does not exist */
		NOT_FOUND,
		/** The operation conflicts with resource state */
		STATE_CONFLICT,
		/** The idempotency key belongs to a different request */
		IDEMPOTENCY_CONFLICT,
		/** Available funds cannot cover a debit or reservation */
		INSUFFICIENT_FUNDS,
		/** The caller supplied no valid credentials */
		UNAUTHORIZED,
		/** The caller lacks the required role */
		FORBIDDEN,
		/** The ledger could not complete the request */
		INTERNAL_ERROR
	}

	private final Code code;

	/**
	 * Creates a rejection with a safe client-facing description
	 *
	 * @param code stable reason
	 * @param message safe description
	 */
	public LedgerException(Code code, String message) {
		super(message);
		this.code = code;
	}

	/** Returns the stable reason for this rejection */
	public Code code() {
		return code;
	}
}
