package io.ledgercore.application;

import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import io.ledgercore.domain.Account;
import io.ledgercore.domain.Currency;
import io.ledgercore.domain.Entry;
import io.ledgercore.domain.Hold;
import io.ledgercore.domain.Journal;

/** Persists ledger state within an application-managed transaction */
public interface LedgerStore {
	/** Returns a persisted journal entry and its stable history position */
	record Posting(long sequence, UUID journalId, Entry entry) { }

	/** Reports a projection whose balances differ from independent source totals */
	record Mismatch(UUID accountId, Currency currency, long postedMinor, BigInteger journalMinor,
			long heldMinor, BigInteger activeHoldsMinor) { }

	/** Inserts a new zero-balance wallet */
	void create(Account account);

	/** Finds an account projection without acquiring a write lock */
	Optional<Account> account(UUID id);

	/** Finds the demo clearing account identifier for the currency */
	UUID clearingId(Currency currency);

	/** Locks one account exclusively until the enclosing transaction completes */
	Account lockAccount(UUID id);

	/** Replaces the projection of an account locked by the current transaction */
	void project(Account account);

	/** Finds a posted journal and its ordered postings */
	Optional<Journal> journal(UUID id);

	/** Returns the next page of postings, newest first */
	List<Posting> history(UUID accountId, Long before, int limit);

	/** Checks whether an original journal has a full reversal */
	boolean hasReversal(UUID id);

	/** Appends and seals a balanced journal */
	void append(Journal journal);

	/** Persists a new active reservation */
	void insert(Hold hold);

	/** Returns a reservation snapshot without a write lock */
	Optional<Hold> hold(UUID id);

	/** Locks a reservation after its account has been locked */
	Hold lockHold(UUID id);

	/** Persists the terminal state of a locked active reservation */
	void finish(Hold hold);

	/** Returns a bounded list of expiry candidates without acquiring locks */
	List<UUID> due(Instant now, int limit);

	/** Compares the projection to independent journal and reservation aggregates in one snapshot */
	List<Mismatch> reconcile();

	/**
	 * Executes a request once or returns its stored response in the same enclosing transaction.
	 * Implementations must reject a different request hash before running the operation
	 */
	<T> T once(RequestKey key, String operation, byte[] hash, Class<T> responseType, Supplier<T> action);

	/** Inserts a durable event in the same transaction as the ledger mutation */
	void enqueue(LedgerEvent event);
}
