package io.ledgercore.domain;

import java.util.UUID;

import static io.ledgercore.domain.LedgerException.Code.INSUFFICIENT_FUNDS;
import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;
import static io.ledgercore.domain.LedgerException.Code.STATE_CONFLICT;

/**
 * The current projection and disposition of a ledger account
 *
 * @param id account identifier
 * @param type accounting classification
 * @param status whether the account accepts new postings
 * @param posted posted amount on the account's normal side
 * @param heldMinor reserved minor units
 */
public record Account(UUID id, Type type, Status status, Money posted, long heldMinor) {
	/** Account classes and their normal sides */
	public enum Type {
		/** Customer liability with a credit normal balance */
		WALLET(Side.CREDIT),
		/** Demo settlement asset with a debit normal balance */
		CLEARING(Side.DEBIT);

		private final Side normalSide;

		Type(Side normalSide) {
			this.normalSide = normalSide;
		}

		/** Returns the accounting side that increases this type's balance */
		public Side normalSide() {
			return normalSide;
		}
	}

	/** Posting availability of an account */
	public enum Status {
		/** Accepts new postings and holds */
		ACTIVE,
		/** Rejects new postings and holds */
		FROZEN
	}

	/** Returns the posted balance minus active reservations in minor units */
	public long availableMinor() {
		return Math.subtractExact(posted.minor(), heldMinor);
	}

	/** Requires an active customer account in the operation currency */
	public void requireWallet(Currency currency) {
		if (type != Type.WALLET) {
			throw new LedgerException(INVALID_REQUEST, "The operation requires a wallet.");
		}

		posted.requireSameCurrency(currency);
		requireActive();
	}

	/** Applies a journal entry and enforces coverage of any remaining reservations */
	public Account post(Entry entry) {
		requireActive();
		if (!id.equals(entry.accountId())) {
			throw new LedgerException(INVALID_REQUEST, "Entry belongs to another account.");
		}

		Money balance = entry.side() == type.normalSide()
				? posted.add(entry.amount()) : posted.subtract(entry.amount());
		checkAvailable(balance.minor(), heldMinor);

		return new Account(id, type, status, balance, heldMinor);
	}

	/** Adds a wallet reservation when available funds cover it */
	public Account reserve(Money amount) {
		requireWallet(amount.currency());
		Money.positive(amount.currency(), amount.minor());

		long newHeld = Math.addExact(heldMinor, amount.minor());
		checkAvailable(posted.minor(), newHeld);

		return new Account(id, type, status, posted, newHeld);
	}

	/** Removes a reservation without posting money, even on a frozen wallet */
	public Account unreserve(Money amount) {
		posted.requireSameCurrency(amount.currency());
		Money.positive(amount.currency(), amount.minor());

		long newHeld = Math.subtractExact(heldMinor, amount.minor());
		if (type != Type.WALLET || newHeld < 0) {
			throw new IllegalStateException("Reservation projection is inconsistent.");
		}

		return new Account(id, type, status, posted, newHeld);
	}

	private void requireActive() {
		if (status != Status.ACTIVE) {
			throw new LedgerException(STATE_CONFLICT, "Account is frozen.");
		}
	}

	private void checkAvailable(long balance, long reserved) {
		if (type == Type.WALLET && balance < reserved) {
			throw new LedgerException(INSUFFICIENT_FUNDS, "Available funds are insufficient.");
		}
	}
}
