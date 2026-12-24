package io.ledgercore.domain;

/** Accounting direction measured relative to an account's normal side */
public enum Side {
	/** Debit entry */
	DEBIT,
	/** Credit entry */
	CREDIT;

	/** Returns the accounting direction used to reverse this entry */
	public Side opposite() {
		return this == DEBIT ? CREDIT : DEBIT;
	}
}
