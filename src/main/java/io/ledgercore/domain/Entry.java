package io.ledgercore.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * One positive posting to a ledger account
 *
 * @param accountId destination of the accounting entry
 * @param side accounting direction
 * @param amount positive amount
 */
public record Entry(UUID accountId, Side side, Money amount) {
	/** Validates the account, side, and positive entry amount */
	public Entry {
		Objects.requireNonNull(accountId, "accountId");
		Objects.requireNonNull(side, "side");

		Money.positive(amount.currency(), amount.minor());
	}

	/** Returns the opposite posting for the same amount and account */
	public Entry opposite() {
		return new Entry(accountId, side.opposite(), amount);
	}
}
