package io.ledgercore.domain;

import java.util.Objects;

import static io.ledgercore.domain.LedgerException.Code.INVALID_REQUEST;

/**
 * A signed currency amount measured in integer minor units
 *
 * @param currency supported currency
 * @param minor signed minor units
 */
public record Money(Currency currency, long minor) {
	/** Largest absolute monetary value supported by a ledger account or entry */
	public static final long MAX_MINOR = 9_000_000_000_000_000L;

	/** Checks the currency and explicit minor-unit bounds */
	public Money {
		Objects.requireNonNull(currency, "currency");
		if (minor < -MAX_MINOR || minor > MAX_MINOR) {
			throw new LedgerException(INVALID_REQUEST, "Amount exceeds the ledger limit.");
		}
	}

	/** Returns an amount suitable for a monetary operation or journal entry */
	public static Money positive(Currency currency, long minor) {
		if (minor <= 0) {
			throw new LedgerException(INVALID_REQUEST, "Amount must be positive.");
		}

		return new Money(currency, minor);
	}

	/** Adds amounts of the same currency with exact arithmetic */
	public Money add(Money other) {
		requireSameCurrency(other.currency);

		return new Money(currency, Math.addExact(minor, other.minor));
	}

	/** Subtracts an amount of the same currency with exact arithmetic */
	public Money subtract(Money other) {
		requireSameCurrency(other.currency);

		return new Money(currency, Math.subtractExact(minor, other.minor));
	}

	/** Rejects a currency different from this amount's currency */
	public void requireSameCurrency(Currency other) {
		if (currency != other) {
			throw new LedgerException(INVALID_REQUEST, "Account and operation currencies must match.");
		}
	}
}
